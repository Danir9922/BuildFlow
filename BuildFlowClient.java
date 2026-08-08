package dev.danirgame.buildflow;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Properties;

/**
 * BuildFlow 1.3.0 - release-candidate client-side building quality-of-life for Fabric 26.2.
 *
 * Features:
 * - automatic hotbar refill for the currently-used block;
 * - live material counter and low-stock warning;
 * - recent-material palette with live totals;
 * - build-session counters (materials used + refills);
 * - configurable key mappings for auto-refill, HUD and palette;
 * - smart pre-refill before the selected stack reaches zero;
 * - one-key quick restock and recent-palette cycling;
 * - pin-able material HUD with stack breakdown and 60-second build rate;
 * - in-game settings screen (O by default), configurable HUD anchor and compact mode;
 * - supply ETA and peak build-rate stats;
 * - tiny persistent config stored in config/buildflow.properties;
 * - defensive reflection around vanilla internals so BuildFlow fails soft.
 */
public final class BuildFlowClient implements ClientModInitializer {
    public static final String MOD_ID = "buildflow";
    private static final int DEFAULT_LOW_THRESHOLD = 16;
    private static final int PALETTE_SIZE = 5;
    private static final int DEFAULT_SMART_REFILL_THRESHOLD = 8;
    private static final long RATE_WINDOW_NANOS = 60_000_000_000L;
    private static final String[] HUD_ANCHORS = {"TOP_LEFT", "TOP_RIGHT", "BOTTOM_LEFT", "BOTTOM_RIGHT"};
    private static final int[] SMART_THRESHOLDS = {4, 8, 16, 32};
    private static final int[] LOW_THRESHOLDS = {8, 16, 32, 64};

    private static Object trackedBlockItem;
    private static String trackedName = "";
    private static int trackedTotal;
    private static int selectedSlot = -1;
    private static int refillCooldown;
    private static int refillFlashTicks;
    private static int noticeTicks;
    private static String noticeText = "";
    private static int paletteRefreshCooldown;
    private static boolean compatibilityIssue;
    private static boolean hadPlayer;
    private static int quickActionCooldown;

    private static Object lastObservedItem;
    private static int lastObservedTotal = -1;
    private static int sessionMaterialsUsed;
    private static int sessionRefills;
    private static int sessionQuickRestocks;
    private static int sessionPeakRate;
    private static final Deque<Long> PLACEMENT_TIMES = new ArrayDeque<>();

    private static boolean autoRefillEnabled = true;
    private static boolean hudEnabled = true;
    private static boolean paletteExpanded = true;
    private static boolean smartPreRefillEnabled = true;
    private static int lowThreshold = DEFAULT_LOW_THRESHOLD;
    private static int smartRefillThreshold = DEFAULT_SMART_REFILL_THRESHOLD;
    private static boolean compactHud;
    private static String hudAnchor = "TOP_LEFT";
    private static Object pinnedItem;
    private static String pinnedName = "";

    private static KeyMapping toggleRefillKey;
    private static KeyMapping toggleHudKey;
    private static KeyMapping togglePaletteKey;
    private static KeyMapping quickRestockKey;
    private static KeyMapping cyclePaletteKey;
    private static KeyMapping pinMaterialKey;
    private static KeyMapping settingsKey;

    private static final Deque<MaterialEntry> RECENT = new ArrayDeque<>();

    @Override
    public void onInitializeClient() {
        loadConfig();

        try {
            KeyMapping.Category category = KeyMapping.Category.register(
                    Identifier.fromNamespaceAndPath(MOD_ID, "buildflow")
            );

            // B, H, P are only defaults; players can remap them in Controls.
            toggleRefillKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                    "key.buildflow.toggle_refill", InputConstants.Type.KEYSYM, 66, category
            ));
            toggleHudKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                    "key.buildflow.toggle_hud", InputConstants.Type.KEYSYM, 72, category
            ));
            togglePaletteKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                    "key.buildflow.toggle_palette", InputConstants.Type.KEYSYM, 80, category
            ));
            quickRestockKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                    "key.buildflow.quick_restock", InputConstants.Type.KEYSYM, 82, category
            ));
            cyclePaletteKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                    "key.buildflow.cycle_palette", InputConstants.Type.KEYSYM, 86, category
            ));
            pinMaterialKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                    "key.buildflow.pin_material", InputConstants.Type.KEYSYM, 71, category
            ));
            settingsKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                    "key.buildflow.settings", InputConstants.Type.KEYSYM, 79, category
            ));
        } catch (Throwable t) {
            compatibilityIssue = true;
        }

        try {
            ClientTickEvents.END_CLIENT_TICK.register(BuildFlowClient::onEndTick);
        } catch (Throwable t) {
            compatibilityIssue = true;
        }

        try {
            HudElementRegistry.addLast(
                    Identifier.fromNamespaceAndPath(MOD_ID, "buildflow_hud"),
                    BuildFlowClient::renderHud
            );
        } catch (Throwable t) {
            compatibilityIssue = true;
        }
    }

    private static void onEndTick(Minecraft client) {
        if (refillCooldown > 0) refillCooldown--;
        if (refillFlashTicks > 0) refillFlashTicks--;
        if (noticeTicks > 0) noticeTicks--;
        if (paletteRefreshCooldown > 0) paletteRefreshCooldown--;
        if (quickActionCooldown > 0) quickActionCooldown--;
        purgePlacementTimes();
        sessionPeakRate = Math.max(sessionPeakRate, PLACEMENT_TIMES.size());

        handleKeys(client);

        try {
            Object player = getFieldValueOrNull(client, "player");
            if (player == null) {
                if (hadPlayer) resetSession();
                hadPlayer = false;
                clearTrackedState();
                return;
            }
            hadPlayer = true;

            Object inventory = invokeNoArg(player, "getInventory");
            if (inventory == null) {
                compatibilityIssue = true;
                return;
            }

            if (paletteRefreshCooldown <= 0) {
                refreshPaletteTotals(inventory);
                if (pinnedItem != null) {
                    int pinnedTotal = countItem(inventory, pinnedItem);
                    updatePaletteTotal(pinnedItem, pinnedTotal);
                }
                paletteRefreshCooldown = 10;
            }

            int nowSelected = readSelectedSlot(inventory);
            if (nowSelected < 0 || nowSelected > 8) return;

            Object stack = invokeIntArg(inventory, "getItem", nowSelected);
            boolean stackEmpty = isEmpty(stack);

            if (nowSelected != selectedSlot) {
                selectedSlot = nowSelected;
                if (!stackEmpty && isBlockStack(stack)) {
                    track(stack, inventory, true);
                } else {
                    stopTrackingCurrent();
                }
                return;
            }

            if (!stackEmpty) {
                if (isBlockStack(stack)) {
                    track(stack, inventory, false);

                    if (autoRefillEnabled && smartPreRefillEnabled && refillCooldown <= 0 && !isScreenOpen(client)) {
                        int currentCount = getCount(stack);
                        if (currentCount > 0 && currentCount <= smartRefillThreshold) {
                            Object item = invokeNoArg(stack, "getItem");
                            StackLocation best = findBestMainInventoryStack(inventory, item);
                            if (best.index >= 9 && best.count > currentCount) {
                                Object gameMode = getFieldValueOrNull(client, "gameMode");
                                if (gameMode != null && swapIntoHotbar(gameMode, player, best.index, nowSelected)) {
                                    refillCooldown = 5;
                                    refillFlashTicks = 28;
                                    sessionRefills++;
                                    showNotice("Smart refill: " + best.count + " ready");
                                }
                            }
                        }
                    }
                } else if (pinnedItem == null) {
                    stopTrackingCurrent();
                }
                return;
            }

            if (trackedBlockItem == null) return;
            updateTrackedTotal(inventory, trackedBlockItem);
            if (!autoRefillEnabled || trackedTotal <= 0 || refillCooldown > 0) return;

            // Never manipulate slots while any menu/screen is open.
            if (isScreenOpen(client)) return;

            StackLocation best = findBestMainInventoryStack(inventory, trackedBlockItem);
            int sourceInventoryIndex = best.index;
            if (sourceInventoryIndex < 9) return;

            Object gameMode = getFieldValueOrNull(client, "gameMode");
            if (gameMode == null) return;

            if (swapIntoHotbar(gameMode, player, sourceInventoryIndex, nowSelected)) {
                refillCooldown = 4;
                refillFlashTicks = 28;
                sessionRefills++;
                showNotice("Hotbar refilled");
            }
        } catch (Throwable ignored) {
            compatibilityIssue = true;
        }
    }

    private static void handleKeys(Minecraft client) {
        try {
            if (toggleRefillKey != null) {
                while (toggleRefillKey.consumeClick()) {
                    autoRefillEnabled = !autoRefillEnabled;
                    showNotice("Auto-refill " + (autoRefillEnabled ? "ON" : "OFF"));
                    saveConfig();
                }
            }
            if (toggleHudKey != null) {
                while (toggleHudKey.consumeClick()) {
                    hudEnabled = !hudEnabled;
                    showNotice("HUD " + (hudEnabled ? "ON" : "OFF"));
                    saveConfig();
                }
            }
            if (togglePaletteKey != null) {
                while (togglePaletteKey.consumeClick()) {
                    paletteExpanded = !paletteExpanded;
                    showNotice("Palette " + (paletteExpanded ? "ON" : "OFF"));
                    saveConfig();
                }
            }
            if (quickRestockKey != null) {
                while (quickRestockKey.consumeClick()) quickRestock(client);
            }
            if (cyclePaletteKey != null) {
                while (cyclePaletteKey.consumeClick()) cycleRecentPalette(client);
            }
            if (pinMaterialKey != null) {
                while (pinMaterialKey.consumeClick()) togglePinnedMaterial(client);
            }
            if (settingsKey != null) {
                while (settingsKey.consumeClick()) openSettingsScreen(client);
            }
        } catch (Throwable ignored) {
            compatibilityIssue = true;
        }
    }

    private static void quickRestock(Minecraft client) {
        if (quickActionCooldown > 0 || client == null || isScreenOpen(client)) return;
        try {
            Object player = getFieldValueOrNull(client, "player");
            if (player == null) return;
            Object inventory = invokeNoArg(player, "getInventory");
            int slot = readSelectedSlot(inventory);
            if (slot < 0 || slot > 8) return;
            Object stack = invokeIntArg(inventory, "getItem", slot);
            if (stack == null || isEmpty(stack) || !isBlockStack(stack)) {
                showNotice("Hold a building block first");
                return;
            }
            Object item = invokeNoArg(stack, "getItem");
            int currentCount = getCount(stack);
            StackLocation best = findBestMainInventoryStack(inventory, item);
            if (best.index < 9 || best.count <= currentCount) {
                showNotice("Already using the fullest stack");
                return;
            }
            Object gameMode = getFieldValueOrNull(client, "gameMode");
            if (gameMode != null && swapIntoHotbar(gameMode, player, best.index, slot)) {
                quickActionCooldown = 5;
                refillCooldown = 5;
                refillFlashTicks = 28;
                sessionRefills++;
                sessionQuickRestocks++;
                showNotice("Quick restock: " + best.count + " blocks");
            }
        } catch (Throwable ignored) {
            compatibilityIssue = true;
        }
    }

    private static void togglePinnedMaterial(Minecraft client) {
        try {
            if (pinnedItem != null) {
                pinnedItem = null;
                pinnedName = "";
                showNotice("Material unpinned");
                return;
            }
            if (client == null) return;
            Object player = getFieldValueOrNull(client, "player");
            if (player == null) return;
            Object inventory = invokeNoArg(player, "getInventory");
            int slot = readSelectedSlot(inventory);
            if (slot < 0 || slot > 8) return;
            Object stack = invokeIntArg(inventory, "getItem", slot);
            if (stack == null || isEmpty(stack) || !isBlockStack(stack)) {
                showNotice("Hold a block to pin it");
                return;
            }
            pinnedItem = invokeNoArg(stack, "getItem");
            pinnedName = stackDisplayName(stack);
            showNotice("Pinned: " + trim(pinnedName, 24));
        } catch (Throwable ignored) {
            compatibilityIssue = true;
        }
    }

    private static void cycleRecentPalette(Minecraft client) {
        if (quickActionCooldown > 0 || client == null || RECENT.isEmpty() || isScreenOpen(client)) return;
        try {
            Object player = getFieldValueOrNull(client, "player");
            if (player == null) return;
            Object inventory = invokeNoArg(player, "getInventory");
            int selected = readSelectedSlot(inventory);
            if (selected < 0 || selected > 8) return;

            Object currentItem = null;
            Object currentStack = invokeIntArg(inventory, "getItem", selected);
            if (currentStack != null && !isEmpty(currentStack)) currentItem = invokeNoArg(currentStack, "getItem");

            List<MaterialEntry> entries = new ArrayList<>(RECENT);
            if (entries.size() < 2) {
                showNotice("Use more block types to build a palette");
                return;
            }
            int currentIndex = -1;
            for (int i = 0; i < entries.size(); i++) {
                if (entries.get(i).item == currentItem) { currentIndex = i; break; }
            }

            for (int step = 1; step <= entries.size(); step++) {
                MaterialEntry target = entries.get((currentIndex + step + entries.size()) % entries.size());
                int hotbar = findHotbarStack(inventory, target.item);
                if (hotbar >= 0) {
                    if (writeSelectedSlot(inventory, hotbar)) {
                        quickActionCooldown = 3;
                        showNotice("Palette: " + trim(target.name, 24));
                        return;
                    }
                }
                StackLocation main = findBestMainInventoryStack(inventory, target.item);
                if (main.index >= 9) {
                    Object gameMode = getFieldValueOrNull(client, "gameMode");
                    if (gameMode != null && swapIntoHotbar(gameMode, player, main.index, selected)) {
                        quickActionCooldown = 5;
                        refillCooldown = 5;
                        showNotice("Palette: " + trim(target.name, 24));
                        return;
                    }
                }
            }
            showNotice("Palette materials are out of stock");
        } catch (Throwable ignored) {
            compatibilityIssue = true;
        }
    }

    private static void track(Object stack, Object inventory, boolean forceNewObservation) throws Exception {
        Object item = invokeNoArg(stack, "getItem");
        if (item == null) return;

        String name = stackDisplayName(stack);
        int total = countItem(inventory, item);

        boolean itemChanged = trackedBlockItem != item;
        trackedBlockItem = item;
        trackedName = name;
        trackedTotal = total;

        rememberMaterial(item, name, total);

        if (forceNewObservation || itemChanged || lastObservedItem != item || lastObservedTotal < 0) {
            lastObservedItem = item;
            lastObservedTotal = total;
        } else {
            observeUsage(item, total);
        }

        compatibilityIssue = false;
    }

    private static void updateTrackedTotal(Object inventory, Object item) throws Exception {
        int total = countItem(inventory, item);
        trackedTotal = total;
        observeUsage(item, total);
        updatePaletteTotal(item, total);
    }

    private static void observeUsage(Object item, int total) {
        if (lastObservedItem != item || lastObservedTotal < 0) {
            lastObservedItem = item;
            lastObservedTotal = total;
            return;
        }

        int used = lastObservedTotal - total;
        if (used > 0 && used <= 64) {
            sessionMaterialsUsed += used;
            long now = System.nanoTime();
            for (int i = 0; i < used; i++) PLACEMENT_TIMES.addLast(now);
            purgePlacementTimes();
        }
        lastObservedTotal = total;
    }

    private static void rememberMaterial(Object item, String name, int total) {
        MaterialEntry existing = null;
        for (MaterialEntry entry : RECENT) {
            if (entry.item == item) {
                existing = entry;
                break;
            }
        }
        if (existing != null) RECENT.remove(existing);
        RECENT.addFirst(new MaterialEntry(item, name, total));
        while (RECENT.size() > PALETTE_SIZE) RECENT.removeLast();
    }

    private static void updatePaletteTotal(Object item, int total) {
        for (MaterialEntry entry : RECENT) {
            if (entry.item == item) {
                entry.total = total;
                return;
            }
        }
    }

    private static void refreshPaletteTotals(Object inventory) {
        try {
            for (MaterialEntry entry : RECENT) {
                entry.total = countItem(inventory, entry.item);
            }
        } catch (Throwable ignored) {
            compatibilityIssue = true;
        }
    }

    private static boolean isBlockStack(Object stack) throws Exception {
        if (stack == null || isEmpty(stack)) return false;
        Object item = invokeNoArg(stack, "getItem");
        if (item == null) return false;
        try {
            Class<?> blockItemClass = Class.forName("net.minecraft.world.item.BlockItem");
            return blockItemClass.isInstance(item);
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    private static boolean isEmpty(Object stack) throws Exception {
        if (stack == null) return true;
        Object value = invokeNoArg(stack, "isEmpty");
        if (value instanceof Boolean b) return b;
        return getCount(stack) <= 0;
    }

    private static int getCount(Object stack) throws Exception {
        if (stack == null) return 0;
        Object value = invokeNoArg(stack, "getCount");
        return value instanceof Number n ? n.intValue() : 0;
    }

    private static int countItem(Object inventory, Object wantedItem) throws Exception {
        int size = inventorySize(inventory);
        int total = 0;
        for (int i = 0; i < size; i++) {
            Object stack = invokeIntArg(inventory, "getItem", i);
            if (stack == null || isEmpty(stack)) continue;
            Object item = invokeNoArg(stack, "getItem");
            if (item == wantedItem) total += getCount(stack);
        }
        return total;
    }

    private static StackLocation findBestMainInventoryStack(Object inventory, Object wantedItem) throws Exception {
        int size = Math.min(inventorySize(inventory), 36);
        int bestIndex = -1;
        int bestCount = -1;
        for (int i = 9; i < size; i++) {
            Object stack = invokeIntArg(inventory, "getItem", i);
            if (stack == null || isEmpty(stack)) continue;
            Object item = invokeNoArg(stack, "getItem");
            int count = getCount(stack);
            if (item == wantedItem && count > bestCount) {
                bestIndex = i;
                bestCount = count;
            }
        }
        return new StackLocation(bestIndex, Math.max(0, bestCount));
    }

    private static int findHotbarStack(Object inventory, Object wantedItem) throws Exception {
        for (int i = 0; i < 9; i++) {
            Object stack = invokeIntArg(inventory, "getItem", i);
            if (stack == null || isEmpty(stack)) continue;
            if (invokeNoArg(stack, "getItem") == wantedItem) return i;
        }
        return -1;
    }

    private static boolean writeSelectedSlot(Object inventory, int value) {
        for (String fieldName : new String[]{"selected", "selectedSlot"}) {
            Class<?> type = inventory.getClass();
            while (type != null) {
                try {
                    Field field = type.getDeclaredField(fieldName);
                    if (field.getType() != int.class) break;
                    field.setAccessible(true);
                    field.setInt(inventory, value);
                    return true;
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    type = type.getSuperclass();
                }
            }
        }
        return false;
    }

    private static int inventorySize(Object inventory) throws Exception {
        for (String name : new String[]{"getContainerSize", "size"}) {
            try {
                Object value = invokeNoArg(inventory, name);
                if (value instanceof Number n) return n.intValue();
            } catch (ReflectiveOperationException ignored) {
            }
        }
        return 41;
    }

    private static int readSelectedSlot(Object inventory) throws Exception {
        for (String field : new String[]{"selected", "selectedSlot"}) {
            Object value = getFieldValueOrNull(inventory, field);
            if (value instanceof Number n) return n.intValue();
        }
        for (String method : new String[]{"getSelectedSlot", "getSelected"}) {
            try {
                Object value = invokeNoArg(inventory, method);
                if (value instanceof Number n) return n.intValue();
            } catch (ReflectiveOperationException ignored) {
            }
        }
        return -1;
    }

    private static boolean isScreenOpen(Minecraft client) {
        try {
            for (String field : new String[]{"currentScreen", "screen"}) {
                Object value = getFieldValueOrNull(client, field);
                if (value != null) return true;
            }

            Object gui = getFieldValueOrNull(client, "gui");
            if (gui != null) {
                for (String field : new String[]{"currentScreen", "screen"}) {
                    Object value = getFieldValueOrNull(gui, field);
                    if (value != null) return true;
                }
                for (String method : new String[]{"getScreen", "currentScreen"}) {
                    try {
                        Object value = invokeNoArg(gui, method);
                        if (value != null) return true;
                    } catch (ReflectiveOperationException ignored) {
                    }
                }
            }
        } catch (Throwable ignored) {
            // If screen detection moves again, don't disable the whole mod.
        }
        return false;
    }

    private static boolean swapIntoHotbar(Object gameMode, Object player, int sourceInventoryIndex, int hotbarSlot) {
        try {
            Class<?> clickTypeClass = Class.forName("net.minecraft.world.inventory.ClickType");
            @SuppressWarnings({"rawtypes", "unchecked"})
            Object swap = Enum.valueOf((Class<? extends Enum>) clickTypeClass.asSubclass(Enum.class), "SWAP");

            for (Method method : gameMode.getClass().getMethods()) {
                if (!method.getName().equals("handleInventoryMouseClick")) continue;
                Class<?>[] p = method.getParameterTypes();
                if (p.length != 5) continue;
                if (p[0] != int.class || p[1] != int.class || p[2] != int.class) continue;
                if (!p[3].isAssignableFrom(clickTypeClass) && !clickTypeClass.isAssignableFrom(p[3])) continue;
                method.invoke(gameMode, 0, sourceInventoryIndex, hotbarSlot, swap, player);
                return true;
            }
        } catch (Throwable ignored) {
            compatibilityIssue = true;
        }
        return false;
    }

    private static String stackDisplayName(Object stack) {
        for (String method : new String[]{"getHoverName", "getDisplayName", "getItemName"}) {
            try {
                Object component = invokeNoArg(stack, method);
                if (component == null) continue;
                Object text = invokeNoArg(component, "getString");
                if (text instanceof String s && !s.isBlank()) return s;
            } catch (Throwable ignored) {
            }
        }
        return "Building blocks";
    }

    private static void renderHud(GuiGraphicsExtractor graphics, DeltaTracker deltaTracker) {
        try {
            if (!hudEnabled) return;
            Minecraft client = Minecraft.getInstance();
            if (client == null) return;

            if (trackedBlockItem == null && RECENT.isEmpty()) {
                if (noticeTicks <= 0 && !compatibilityIssue) return;
                int width = 230;
                int height = 30;
                int[] pos = panelPosition(client, width, height);
                int x = pos[0], y = pos[1];
                graphics.fill(x, y, x + width, y + height, 0xB0101010);
                graphics.outline(x, y, width, height, compatibilityIssue ? 0xFFFF7755 : 0xFF55FFAA);
                graphics.text(client.font, "BuildFlow", x + 5, y + 5, 0xFF55FFAA, true);
                String status = noticeTicks > 0 ? noticeText : "Compatibility check failed";
                graphics.text(client.font, status, x + 63, y + 5, compatibilityIssue ? 0xFFFFAA66 : 0xFFFFFFFF, true);
                return;
            }

            Object displayItem = pinnedItem != null ? pinnedItem : trackedBlockItem;
            String displayName = pinnedItem != null ? pinnedName : trackedName;
            int displayTotal = trackedTotal;
            if (pinnedItem != null) {
                for (MaterialEntry entry : RECENT) {
                    if (entry.item == pinnedItem) { displayTotal = entry.total; break; }
                }
            }

            boolean low = displayItem != null && displayTotal <= lowThreshold;
            int paletteRows = (!compactHud && paletteExpanded) ? Math.min(PALETTE_SIZE, RECENT.size()) : 0;
            int extraStatusRows = (low || refillFlashTicks > 0 || noticeTicks > 0) ? 1 : 0;
            int width = compactHud ? 248 : 308;
            int height = compactHud ? (50 + extraStatusRows * 12) : (74 + extraStatusRows * 12 + paletteRows * 11);
            int[] pos = panelPosition(client, width, height);
            int x = pos[0], y0 = pos[1];

            graphics.fill(x, y0, x + width, y0 + height, 0xB0101010);
            graphics.outline(x, y0, width, height, low ? 0xFFFF5555 : 0xFF55FFAA);

            graphics.text(client.font, "BuildFlow", x + 5, y0 + 5, 0xFF55FFAA, true);
            graphics.text(client.font, "AUTO " + (autoRefillEnabled ? "ON" : "OFF"), x + 71, y0 + 5,
                    autoRefillEnabled ? 0xFFAAFFAA : 0xFFFFAA66, true);
            graphics.text(client.font, "[O] Settings", x + width - 82, y0 + 5, 0xFF88CCFF, true);

            String materialLine = displayItem == null
                    ? "No building block selected"
                    : (pinnedItem != null ? "[PIN] " : "") + trim(displayName, compactHud ? 19 : 27) + "  x" + displayTotal;
            graphics.text(client.font, materialLine, x + 5, y0 + 17, low ? 0xFFFF7777 : 0xFFFFFFFF, true);

            if (compactHud) {
                String compactStats = stackBreakdown(displayTotal) + " | " + buildRate() + "/min";
                graphics.text(client.font, compactStats, x + 5, y0 + 29, 0xFFB8D8FF, true);
                int sy = y0 + 41;
                if (noticeTicks > 0) {
                    graphics.text(client.font, noticeText, x + 5, sy, 0xFFFFFF99, true);
                } else if (low) {
                    graphics.text(client.font, "LOW MATERIALS", x + 5, sy, 0xFFFF5555, true);
                } else if (refillFlashTicks > 0) {
                    graphics.text(client.font, "REFILLED hotbar", x + 5, sy, 0xFFAAFFAA, true);
                }
                return;
            }

            graphics.text(client.font, displayItem == null ? "Ready to build" : stackBreakdown(displayTotal),
                    x + 5, y0 + 29, 0xFFB8D8FF, true);
            graphics.text(client.font,
                    "Rate " + buildRate() + "/min | Peak " + sessionPeakRate + "/min | " + supplyEta(displayTotal),
                    x + 5, y0 + 41, 0xFFCCCCCC, true);
            graphics.text(client.font,
                    "Used " + sessionMaterialsUsed + " | Refills " + sessionRefills + " | Quick " + sessionQuickRestocks,
                    x + 5, y0 + 53, 0xFFCCCCCC, true);

            int y = y0 + 65;
            if (noticeTicks > 0) {
                graphics.text(client.font, noticeText, x + 5, y, 0xFFFFFF99, true);
                y += 12;
            } else if (low) {
                graphics.text(client.font, "LOW MATERIALS - only " + displayTotal + " left", x + 5, y, 0xFFFF5555, true);
                y += 12;
            } else if (refillFlashTicks > 0) {
                graphics.text(client.font, "REFILLED hotbar", x + 5, y, 0xFFAAFFAA, true);
                y += 12;
            }

            if (paletteExpanded && !RECENT.isEmpty()) {
                graphics.text(client.font, "Recent palette", x + 5, y, 0xFF88CCFF, true);
                y += 11;
                int index = 1;
                for (MaterialEntry entry : RECENT) {
                    if (index > PALETTE_SIZE) break;
                    int color = entry.total <= lowThreshold ? 0xFFFF8888 : 0xFFDDDDDD;
                    graphics.text(client.font,
                            index + ". " + trim(entry.name, 25) + "  x" + entry.total,
                            x + 10, y, color, true);
                    y += 11;
                    index++;
                }
            }
        } catch (Throwable ignored) {
            compatibilityIssue = true;
        }
    }

    private static int[] panelPosition(Minecraft client, int width, int height) {
        int screenWidth = 854;
        int screenHeight = 480;
        try {
            Object window = invokeNoArg(client, "getWindow");
            Object w = invokeNoArg(window, "getGuiScaledWidth");
            Object h = invokeNoArg(window, "getGuiScaledHeight");
            if (w instanceof Number n) screenWidth = Math.max(320, n.intValue());
            if (h instanceof Number n) screenHeight = Math.max(240, n.intValue());
        } catch (Throwable ignored) {
        }

        int margin = 7;
        int x = hudAnchor.endsWith("RIGHT") ? Math.max(margin, screenWidth - width - margin) : margin;
        int y = hudAnchor.startsWith("BOTTOM") ? Math.max(margin, screenHeight - height - margin) : margin;
        return new int[]{x, y};
    }

    private static String supplyEta(int total) {
        int rate = buildRate();
        if (total <= 0) return "Supply empty";
        if (rate <= 0) return "Supply ETA --";
        int seconds = (int) Math.ceil((total * 60.0) / rate);
        if (seconds < 60) return "Supply ~" + seconds + "s";
        if (seconds < 3600) {
            int minutes = seconds / 60;
            int rem = seconds % 60;
            return "Supply ~" + minutes + "m" + (rem > 0 ? " " + rem + "s" : "");
        }
        int hours = seconds / 3600;
        int minutes = (seconds % 3600) / 60;
        return "Supply ~" + hours + "h" + (minutes > 0 ? " " + minutes + "m" : "");
    }

    private static void openSettingsScreen(Minecraft client) {
        try {
            Object parent = currentScreenObject(client);
            setClientScreen(new BuildFlowSettingsScreen(parent));
        } catch (Throwable ignored) {
            compatibilityIssue = true;
            showNotice("Settings screen unavailable");
        }
    }

    static Object currentScreenObject(Minecraft client) {
        if (client == null) return null;
        Object screen = getFieldValueOrNull(client, "currentScreen");
        if (screen == null) screen = getFieldValueOrNull(client, "screen");
        return screen;
    }

    static void setClientScreen(Object screen) {
        try {
            Minecraft client = Minecraft.getInstance();
            if (client == null) return;
            if (invokeSingleCompatibleArg(client, "setScreen", screen)) return;
            Object gui = getFieldValueOrNull(client, "gui");
            if (gui != null) invokeSingleCompatibleArg(gui, "setScreen", screen);
        } catch (Throwable ignored) {
            compatibilityIssue = true;
        }
    }

    private static boolean invokeSingleCompatibleArg(Object target, String name, Object argument) throws ReflectiveOperationException {
        Class<?> type = target.getClass();
        while (type != null) {
            for (Method method : type.getDeclaredMethods()) {
                if (!method.getName().equals(name) || method.getParameterCount() != 1) continue;
                Class<?> param = method.getParameterTypes()[0];
                if (argument != null && !param.isInstance(argument)) continue;
                method.setAccessible(true);
                method.invoke(target, argument);
                return true;
            }
            type = type.getSuperclass();
        }
        return false;
    }

    // Settings-screen bridge. Kept package-private so the GUI stays tiny and dependency-free.
    static boolean settingAutoRefill() { return autoRefillEnabled; }
    static boolean settingSmartPreRefill() { return smartPreRefillEnabled; }
    static boolean settingHud() { return hudEnabled; }
    static boolean settingPalette() { return paletteExpanded; }
    static boolean settingCompactHud() { return compactHud; }
    static int settingSmartThreshold() { return smartRefillThreshold; }
    static int settingLowThreshold() { return lowThreshold; }
    static String settingHudAnchor() { return hudAnchor; }

    static void settingsToggleAutoRefill() {
        autoRefillEnabled = !autoRefillEnabled;
        showNotice("Auto-refill " + (autoRefillEnabled ? "ON" : "OFF"));
        saveConfig();
    }

    static void settingsToggleSmartPreRefill() {
        smartPreRefillEnabled = !smartPreRefillEnabled;
        showNotice("Smart pre-refill " + (smartPreRefillEnabled ? "ON" : "OFF"));
        saveConfig();
    }

    static void settingsToggleHud() {
        hudEnabled = !hudEnabled;
        showNotice("HUD " + (hudEnabled ? "ON" : "OFF"));
        saveConfig();
    }

    static void settingsTogglePalette() {
        paletteExpanded = !paletteExpanded;
        showNotice("Palette " + (paletteExpanded ? "ON" : "OFF"));
        saveConfig();
    }

    static void settingsToggleCompactHud() {
        compactHud = !compactHud;
        showNotice("Compact HUD " + (compactHud ? "ON" : "OFF"));
        saveConfig();
    }

    static void settingsCycleSmartThreshold() {
        smartRefillThreshold = nextValue(SMART_THRESHOLDS, smartRefillThreshold);
        showNotice("Pre-refill at " + smartRefillThreshold);
        saveConfig();
    }

    static void settingsCycleLowThreshold() {
        lowThreshold = nextValue(LOW_THRESHOLDS, lowThreshold);
        showNotice("Low warning at " + lowThreshold);
        saveConfig();
    }

    static void settingsCycleHudAnchor() {
        int index = 0;
        for (int i = 0; i < HUD_ANCHORS.length; i++) {
            if (HUD_ANCHORS[i].equals(hudAnchor)) { index = i; break; }
        }
        hudAnchor = HUD_ANCHORS[(index + 1) % HUD_ANCHORS.length];
        showNotice("HUD: " + prettyAnchor(hudAnchor));
        saveConfig();
    }

    static void settingsResetSessionStats() {
        sessionMaterialsUsed = 0;
        sessionRefills = 0;
        sessionQuickRestocks = 0;
        sessionPeakRate = 0;
        PLACEMENT_TIMES.clear();
        showNotice("Session stats reset");
    }

    static String prettyAnchor(String anchor) {
        return switch (normalizeAnchor(anchor)) {
            case "TOP_RIGHT" -> "Top right";
            case "BOTTOM_LEFT" -> "Bottom left";
            case "BOTTOM_RIGHT" -> "Bottom right";
            default -> "Top left";
        };
    }

    private static String normalizeAnchor(String anchor) {
        if (anchor != null) {
            for (String value : HUD_ANCHORS) if (value.equalsIgnoreCase(anchor.trim())) return value;
        }
        return "TOP_LEFT";
    }

    private static int nextValue(int[] values, int current) {
        for (int i = 0; i < values.length; i++) {
            if (values[i] == current) return values[(i + 1) % values.length];
        }
        return values[0];
    }

    private static String stackBreakdown(int total) {
        if (total <= 0) return "0 blocks";
        int stacks = total / 64;
        int remainder = total % 64;
        if (stacks <= 0) return total + " blocks";
        if (remainder == 0) return total + " blocks = " + stacks + (stacks == 1 ? " stack" : " stacks");
        return total + " blocks = " + stacks + (stacks == 1 ? " stack + " : " stacks + ") + remainder;
    }

    private static void purgePlacementTimes() {
        long cutoff = System.nanoTime() - RATE_WINDOW_NANOS;
        while (!PLACEMENT_TIMES.isEmpty() && PLACEMENT_TIMES.peekFirst() < cutoff) PLACEMENT_TIMES.removeFirst();
    }

    private static int buildRate() {
        purgePlacementTimes();
        return PLACEMENT_TIMES.size();
    }

    private static String trim(String value, int max) {
        if (value == null) return "";
        if (value.length() <= max) return value;
        return value.substring(0, Math.max(0, max - 1)) + "…";
    }

    private static void showNotice(String text) {
        noticeText = text;
        noticeTicks = 45;
    }

    private static void stopTrackingCurrent() {
        trackedBlockItem = null;
        trackedName = "";
        trackedTotal = 0;
        lastObservedItem = null;
        lastObservedTotal = -1;
    }

    private static void clearTrackedState() {
        stopTrackingCurrent();
        selectedSlot = -1;
        refillCooldown = 0;
        refillFlashTicks = 0;
        paletteRefreshCooldown = 0;
        quickActionCooldown = 0;
    }

    private static void resetSession() {
        sessionMaterialsUsed = 0;
        sessionRefills = 0;
        sessionQuickRestocks = 0;
        sessionPeakRate = 0;
        PLACEMENT_TIMES.clear();
        RECENT.clear();
        lastObservedItem = null;
        lastObservedTotal = -1;
    }

    private static void loadConfig() {
        Path path = configPath();
        if (path == null || !Files.isRegularFile(path)) return;
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(path)) {
            props.load(in);
            autoRefillEnabled = bool(props, "autoRefill", true);
            hudEnabled = bool(props, "hud", true);
            paletteExpanded = bool(props, "palette", true);
            smartPreRefillEnabled = bool(props, "smartPreRefill", true);
            lowThreshold = clampInt(props.getProperty("lowThreshold"), DEFAULT_LOW_THRESHOLD, 1, 256);
            smartRefillThreshold = clampInt(props.getProperty("smartRefillThreshold"), DEFAULT_SMART_REFILL_THRESHOLD, 1, 32);
            compactHud = bool(props, "compactHud", false);
            hudAnchor = normalizeAnchor(props.getProperty("hudAnchor"));
        } catch (IOException ignored) {
        }
    }

    private static void saveConfig() {
        Path path = configPath();
        if (path == null) return;
        Properties props = new Properties();
        props.setProperty("autoRefill", Boolean.toString(autoRefillEnabled));
        props.setProperty("hud", Boolean.toString(hudEnabled));
        props.setProperty("palette", Boolean.toString(paletteExpanded));
        props.setProperty("smartPreRefill", Boolean.toString(smartPreRefillEnabled));
        props.setProperty("lowThreshold", Integer.toString(lowThreshold));
        props.setProperty("smartRefillThreshold", Integer.toString(smartRefillThreshold));
        props.setProperty("compactHud", Boolean.toString(compactHud));
        props.setProperty("hudAnchor", hudAnchor);
        try {
            Files.createDirectories(path.getParent());
            try (OutputStream out = Files.newOutputStream(path)) {
                props.store(out, "BuildFlow client settings");
            }
        } catch (IOException ignored) {
        }
    }

    private static Path configPath() {
        try {
            Class<?> loaderClass = Class.forName("net.fabricmc.loader.api.FabricLoader");
            Object loader = loaderClass.getMethod("getInstance").invoke(null);
            Object dir = loaderClass.getMethod("getConfigDir").invoke(loader);
            if (dir instanceof Path path) return path.resolve("buildflow.properties");
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean bool(Properties props, String key, boolean fallback) {
        String value = props.getProperty(key);
        return value == null ? fallback : Boolean.parseBoolean(value);
    }

    private static int clampInt(String value, int fallback, int min, int max) {
        if (value == null) return fallback;
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(value.trim())));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static Object getFieldValueOrNull(Object target, String name) {
        if (target == null) return null;
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                type = type.getSuperclass();
            }
        }
        return null;
    }

    private static Object invokeNoArg(Object target, String name) throws ReflectiveOperationException {
        Method method = findMethod(target.getClass(), name, 0);
        method.setAccessible(true);
        return method.invoke(target);
    }

    private static Object invokeIntArg(Object target, String name, int value) throws ReflectiveOperationException {
        Class<?> type = target.getClass();
        while (type != null) {
            for (Method method : type.getDeclaredMethods()) {
                if (!method.getName().equals(name) || method.getParameterCount() != 1) continue;
                if (method.getParameterTypes()[0] != int.class) continue;
                method.setAccessible(true);
                return method.invoke(target, value);
            }
            type = type.getSuperclass();
        }
        throw new NoSuchMethodException(name + "(int)");
    }

    private static Method findMethod(Class<?> start, String name, int parameterCount) throws NoSuchMethodException {
        Class<?> type = start;
        while (type != null) {
            for (Method method : type.getDeclaredMethods()) {
                if (method.getName().equals(name) && method.getParameterCount() == parameterCount) return method;
            }
            type = type.getSuperclass();
        }
        throw new NoSuchMethodException(name);
    }

    private static final class StackLocation {
        private final int index;
        private final int count;

        private StackLocation(int index, int count) {
            this.index = index;
            this.count = count;
        }
    }

    private static final class MaterialEntry {
        private final Object item;
        private final String name;
        private int total;

        private MaterialEntry(Object item, String name, int total) {
            this.item = item;
            this.name = name;
            this.total = total;
        }
    }
}
