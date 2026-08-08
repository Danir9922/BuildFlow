# BuildFlow 1.0.0 — Release Candidate

## Added
- In-game BuildFlow settings screen (`O` by default).
- HUD position selector: top-left, top-right, bottom-left, bottom-right.
- Compact HUD mode.
- Configurable Smart Pre-Refill threshold: 4 / 8 / 16 / 32.
- Configurable low-material warning threshold: 8 / 16 / 32 / 64.
- Supply ETA based on your last 60 seconds of building.
- Peak build-rate stat for the current session.
- Reset-session-stats button.

## Improved
- HUD layout and readability.
- Settings save instantly to `config/buildflow.properties`.
- The settings GUI uses only vanilla Minecraft screen APIs; no Mod Menu/YACL dependency is required.
- Existing 1.2.0 features remain: Auto-Refill, Quick Restock, Smart Palette, pinned material, build rate and recent materials.

## Target
- Minecraft 26.2
- Fabric Loader 0.19.3+
- Fabric API 0.154.2+26.2 or newer compatible 26.2 build
- Java 25
