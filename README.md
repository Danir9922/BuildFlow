# BuildFlow 1.0.0

BuildFlow is a client-side building quality-of-life mod for Minecraft 26.2 + Fabric.

## Main features

- **Smart Auto-Refill** — swaps in the fullest matching stack before or after your hotbar stack runs out.
- **Quick Restock (`R`)** — immediately grab the fullest stack of the current building block.
- **Smart Palette (`V`)** — cycle through recently used building materials.
- **Pin Material (`G`)** — keep one material's inventory count visible while holding tools or other items.
- **Build HUD** — material total, stack breakdown, 60-second build rate, peak rate, refill stats and supply ETA.
- **Settings (`O`)** — change BuildFlow options without editing files.
- **HUD Positions** — top-left, top-right, bottom-left and bottom-right.
- **Compact HUD** — a small mode for screenshots and normal gameplay.
- **Client-side** — the server does not need BuildFlow installed.

## Default keys

- `B` — Toggle Auto-Refill
- `H` — Toggle HUD
- `P` — Toggle Recent Palette
- `R` — Quick Restock
- `V` — Cycle Smart Palette
- `G` — Pin / Unpin Material
- `O` — Open BuildFlow Settings

All keys can be changed in Minecraft Controls.

## Settings

Open the in-game settings screen with `O`.

You can configure:
- Auto-Refill
- Smart Pre-Refill
- HUD
- Recent Palette
- Compact HUD
- HUD position
- Smart pre-refill threshold
- Low-material warning threshold
- Reset session statistics

Settings are saved to `config/buildflow.properties`.

## Requirements

- Minecraft 26.2
- Fabric Loader 0.19.3+
- Fabric API for Minecraft 26.2
- Java 25

## License

MIT
