# NH Upscale

A client-side addon for **Angelica** (GTNH 2.9.1) that renders the world at a lower resolution and
scales it back up **before** the HUD draws, so chat and the hotbar stay sharp.

**Status: Phase 1 of the DLSS plan.** The upscaler is FSR 1 (or a plain bilinear stretch for
comparison). DLSS replaces the upscale step in Phase 4. The framebuffer-swap part stays.

Works with any shader pack, or none: every Iris render target follows the main framebuffer size.

---

## 1. Build it (Windows)

1. Install a **JDK 21 or newer** (for example Eclipse Temurin 21) if `java -version` in a terminal
   doesn't already show 17+.
2. Open a terminal in this folder and run:

   ```
   gradlew.bat build
   ```

   The first run downloads Gradle, Minecraft 1.7.10 and Forge, which takes a while.
3. The mod is `build\libs\nhupscale-<version>.jar`. Ignore the `-dev` and `-sources` jars.

If the build fails, send the last ~40 lines of the output.

## 2. Install

1. **Back up your instance** (or at least `config/` and `mods/`).
2. Copy the jar into your GTNH instance's `mods` folder.
3. Start the game. The log (`logs/fml-client-latest.log`) should contain a line like
   `NH Upscale ... loading next to Angelica 2.2.46`. Search for `NH Upscale` to see it.

## 3. Use

- Options → Controls → category **NH Upscale**: bind
  - **Cycle render scale**: Off → 77% → 67% → 59% → 50% → Off
  - **Switch upscaler**: FSR1 ↔ bilinear
- Or edit `config/nhupscale.cfg` (`renderScale`, `upscaler`, `sharpness`).

| Preset | Scale | Pixels drawn | At 3440×1440 |
|---|---|---|---|
| Ultra Quality | 77% | ~59% | 2649×1109 |
| Quality | 67% | ~45% | 2305×965 |
| Balanced | 59% | ~35% | 2030×850 |
| Performance | 50% | 25% | 1720×720 |

## 4. Phase 1 test checklist

Do each test with a shader pack on, then once with shaders off.

| # | Test | Pass if |
|---|---|---|
| 1 | Cycle through all presets | World gets softer as scale drops; **HUD, chat and hotbar stay crisp** |
| 2 | Look at SSAO, reflections, water, sky | Effects line up with blocks (not shifted or stretched) |
| 3 | Resize the window ~10 times, toggle fullscreen (F11) | No crash, no black screen |
| 4 | Switch shader packs while scaled | Pack reloads and still renders correctly |
| 5 | Press F2 for a screenshot | Screenshot is full resolution with the HUD |
| 6 | Same spot, same view: note FPS at 100% and 67% | Record both, in a busy base and outdoors |
| 7 | Switch FSR1 ↔ bilinear | FSR1 looks sharper on block edges |

If something breaks, render scale turns itself off and the log says why (search `NH Upscale`).

Test 6 decides whether the DLSS phases are worth it. If FPS barely moves at 67%, your scene is
CPU-limited, and DLSS won't help there either.

## Known limits (Phase 1)

- Per-pack TAA is still on, and that's fine here: there's no jitter or DLSS yet.
- Shadow-map resolution isn't affected; the pack sizes it itself.
- Tested against Angelica 2.2.46 source only, not in-game yet.
