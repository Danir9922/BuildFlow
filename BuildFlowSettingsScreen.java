package dev.danirgame.buildflow;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.lang.reflect.Method;

/**
 * Dependency-free settings screen for BuildFlow 1.3.0.
 *
 * The screen intentionally uses only vanilla 26.2 screen/button APIs so BuildFlow
 * does not require Mod Menu or a config library.
 */
public final class BuildFlowSettingsScreen extends Screen {
    private final Object parent;

    public BuildFlowSettingsScreen(Object parent) {
        super(Component.literal("BuildFlow Settings"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        int center = this.width / 2;
        int left = center - 155;
        int right = center + 5;
        int y = Math.max(48, this.height / 2 - 100);

        addButton(left, y, 150, autoLabel(), btn -> {
            BuildFlowClient.settingsToggleAutoRefill();
            setButtonMessage(btn, autoLabel());
        });
        addButton(right, y, 150, smartLabel(), btn -> {
            BuildFlowClient.settingsToggleSmartPreRefill();
            setButtonMessage(btn, smartLabel());
        });

        y += 24;
        addButton(left, y, 150, hudLabel(), btn -> {
            BuildFlowClient.settingsToggleHud();
            setButtonMessage(btn, hudLabel());
        });
        addButton(right, y, 150, paletteLabel(), btn -> {
            BuildFlowClient.settingsTogglePalette();
            setButtonMessage(btn, paletteLabel());
        });

        y += 24;
        addButton(left, y, 150, compactLabel(), btn -> {
            BuildFlowClient.settingsToggleCompactHud();
            setButtonMessage(btn, compactLabel());
        });
        addButton(right, y, 150, anchorLabel(), btn -> {
            BuildFlowClient.settingsCycleHudAnchor();
            setButtonMessage(btn, anchorLabel());
        });

        y += 24;
        addButton(left, y, 150, smartThresholdLabel(), btn -> {
            BuildFlowClient.settingsCycleSmartThreshold();
            setButtonMessage(btn, smartThresholdLabel());
        });
        addButton(right, y, 150, lowThresholdLabel(), btn -> {
            BuildFlowClient.settingsCycleLowThreshold();
            setButtonMessage(btn, lowThresholdLabel());
        });

        y += 30;
        addButton(left, y, 150, "Reset session stats", btn -> {
            BuildFlowClient.settingsResetSessionStats();
            setButtonMessage(btn, "Stats reset!");
        });
        addButton(right, y, 150, "Done", btn -> onClose());
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        super.extractRenderState(graphics, mouseX, mouseY, delta);
        int center = this.width / 2;
        graphics.text(this.font, "BuildFlow 1.3.0", center - 48, 18, 0xFF55FFAA, true);
        graphics.text(this.font, "Release Candidate settings", center - 69, 31, 0xFFAAAAAA, true);
        graphics.text(this.font, "Tip: every option saves instantly to config/buildflow.properties",
                center - 171, Math.max(205, this.height / 2 + 104), 0xFF999999, true);
    }

    @Override
    public void onClose() {
        BuildFlowClient.setClientScreen(parent);
    }

    private void addButton(int x, int y, int width, String label, Button.OnPress action) {
        Button button = Button.builder(Component.literal(label), action)
                .bounds(x, y, width, 20)
                .build();
        addRenderableReflective(button);
    }

    private void addRenderableReflective(Object widget) {
        try {
            Class<?> type = this.getClass();
            while (type != null) {
                for (Method method : type.getDeclaredMethods()) {
                    if (!method.getName().equals("addRenderableWidget") || method.getParameterCount() != 1) continue;
                    method.setAccessible(true);
                    method.invoke(this, widget);
                    return;
                }
                type = type.getSuperclass();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void setButtonMessage(Object button, String text) {
        try {
            Class<?> type = button.getClass();
            while (type != null) {
                for (Method method : type.getDeclaredMethods()) {
                    if (!method.getName().equals("setMessage") || method.getParameterCount() != 1) continue;
                    method.setAccessible(true);
                    method.invoke(button, Component.literal(text));
                    return;
                }
                type = type.getSuperclass();
            }
        } catch (Throwable ignored) {
        }
    }

    private static String autoLabel() {
        return "Auto-Refill: " + onOff(BuildFlowClient.settingAutoRefill());
    }

    private static String smartLabel() {
        return "Smart Pre-Refill: " + onOff(BuildFlowClient.settingSmartPreRefill());
    }

    private static String hudLabel() {
        return "HUD: " + onOff(BuildFlowClient.settingHud());
    }

    private static String paletteLabel() {
        return "Recent Palette: " + onOff(BuildFlowClient.settingPalette());
    }

    private static String compactLabel() {
        return "Compact HUD: " + onOff(BuildFlowClient.settingCompactHud());
    }

    private static String anchorLabel() {
        return "HUD Position: " + BuildFlowClient.prettyAnchor(BuildFlowClient.settingHudAnchor());
    }

    private static String smartThresholdLabel() {
        return "Pre-Refill At: " + BuildFlowClient.settingSmartThreshold();
    }

    private static String lowThresholdLabel() {
        return "Low Warning At: " + BuildFlowClient.settingLowThreshold();
    }

    private static String onOff(boolean value) {
        return value ? "ON" : "OFF";
    }
}
