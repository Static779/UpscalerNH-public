# NH Upscale

A client-side addon for **Angelica** in **GregTech: New Horizons 2.9** (Minecraft 1.7.10). It draws the world at a
lower resolution and scales it back up **before** the HUD is drawn, so chat, the hotbar and menus stay sharp.

It can upscale with:

| Upscaler | What it is | GPU |
|---|---|---|
| **DLSS** | NVIDIA's temporal AI upscaler (also DLAA at native resolution) | NVIDIA RTX |
| **FSR 3.1 / FSR 4** | AMD's temporal upscaler, used in place of DLSS on other GPUs | Any Vulkan GPU (FSR 4 needs AMD) |
| **FSR 1** | Sharp, edge-aware spatial upscaler | Any |
| **Bilinear** | Plain stretch, for comparison | Any |

Minecraft and Angelica are OpenGL, but DLSS and the newer FSR only run on Vulkan. NH Upscale shares the frame
between OpenGL and a small private Vulkan device each frame, runs the upscaler there, and hands the result back.

It works with a shader pack or without one: every Iris render target follows the main framebuffer size.

---

## Status

| Part | Status |
|---|---|
| Render scale + FSR 1 / bilinear | Working, tested in game |
| DLSS / DLAA (Windows, NVIDIA RTX) | Working, tested in game |
| Options menu, chat warnings, automatic retry | Working, tested in game |
| Distant Horizons support | Working without shaders; seen working with shaders |
| Dynamic resolution | Working, **only with a shader pack** |
| FSR 3.1 backend (Windows) | Runs on an NVIDIA RTX 3070; **not tested on AMD hardware** |
| FSR 4 | Needs AMD hardware; **not tested yet** |
| Linux x86_64 | Builds; **not run on a real Linux GPU yet** |
| Frame generation (FSR 3.1, Windows) | **Known issue:** it runs but lowers the real frame rate, so it is greyed out |
| Variable Rate Shading (VRS) | Works on NVIDIA Turing or newer, off by default; no FPS gain measured so far |

### Not merged yet

These live on their own branches and are not in the main build:

| Branch | What it adds | Status |
|---|---|---|
| `vrs-extended` | VRS for world passes and every post pass, each with its own rate image; brightness- and motion-aware thresholds; settings switch live on the Performance+ page; its own log file `logs/nhupscale-vrs.log` | Built, not tested in game |
| `entity-shadow-pass` | **On-demand shadows** (`shadows.onDemandShadows`, off by default, experimental): terrain shadows are redrawn only when something changed (sun angle, nearby chunk rebuilt, world or size change), while mobs, players, items, block entities and water/glass shadows are still redrawn every frame | Built, not tested in game |

Self-tuning VRS and more detailed per-topic logging are being worked on and are not in any build yet.

---

## Requirements

- **GTNH 2.9.x** with **Angelica 2.2.47**. Built and tested against stock Angelica 2.2.47; other versions are untested.
- **lwjgl3ify**: tested with 3.1.0. VRS needs it (LWJGL 3).
- **Windows x64.** Linux x86_64 builds exist but are untested on real hardware.
- For DLSS or FSR 3.1/4: OpenGL 4.5 with `GL_EXT_memory_object` and `GL_EXT_semaphore` sharing, plus a Vulkan driver.
  NH Upscale checks this at startup and writes the result to the log. FSR 1 and bilinear need neither.
- For DLSS: an NVIDIA RTX card.

**Back up your instance** (at least `config/` and `mods/`) before you install.

---

## Install

1. Put the NH Upscale jar in your instance's `mods` folder, next to Angelica.
2. Start the game. `logs/fml-client-latest.log` should contain a line starting with `NH Upscale`.
3. **DLSS library.** A full build carries NVIDIA's release DLSS library inside the jar. A *share* build carries no
   NVIDIA files: place NVIDIA's `nvngx_dlss.dll` (Linux: `libnvidia-ngx-dlss.so.310.9.16`) in
   `.minecraft/nhupscale/dlss/` yourself. Without it, DLSS stays off and FSR keeps running.

Out of the box nothing changes: quality starts at **Native** (100%). Pick an upscaler and a quality to turn it on.

---

## Settings

Three ways in:

- **Esc → Mod Options → NH Upscale**: upscaler, quality, sharpness and the DLSS/FSR sub-page.
- **Video Settings → Performance+** (a page NH Upscale adds to Angelica's video settings): every option, grouped,
  with tooltips. Options your setup can't use are greyed out.
- **`config/nhupscale.cfg`** in a text editor.

Most settings apply live. Settings in the `modules` category need a restart.

### Keys

Options → Controls → category **NH Upscale**. Both are **unbound** by default.

- **Cycle render scale**
- **Switch upscaler** (FSR1 → DLSS → bilinear)

### Main settings

| Setting | Default | What it does |
|---|---|---|
| `upscaler` | `FSR1` | `FSR1`, `DLSS` (the temporal upscaler: DLSS or FSR 3.1/4, see `backend`) or `BILINEAR` |
| `quality` | `Native` | Native 100%, UltraQuality 77%, Quality 67%, Balanced 59%, Performance 50%, UltraPerformance 33%, Custom |
| `customScale` | `100` | Scale when quality = Custom, 33 to 200. Above 100 supersamples (slow, more VRAM) |
| `sharpness` | `75` | FSR 1 sharpening, 0 to 100 |
| `mipBias` | on | Keeps textures sharp while the world is drawn below screen resolution |
| `chatWarnings` | on | Says in chat when part of NH Upscale turns itself off, and how to fix it |
| `frameGeneration` | off | FSR 3.1 frame generation (Windows, needs the temporal upscaler). See Status |

### DLSS / FSR (`dlss` category)

| Setting | Default | What it does |
|---|---|---|
| `backend` | `Auto` | `Auto` = DLSS on NVIDIA RTX, FSR on every other GPU. Or force `DLSS` / `FSR` |
| `dlssPreset` | `K` | DLSS model: `K`, `J`, `Default` (driver decides), `M` / `L` (DLSS 4.5, much costlier on RTX 30) |
| `fsrQuality` | `SameAsQuality` | FSR's own quality mode, or follow the main `quality` |
| `fsrSharpness` | `0` | FSR sharpening, 0 to 100 |
| `fsrVersion` | empty | Pin an FSR version by part of its name, e.g. `3.1.6`. Empty = newest your GPU can run |
| `fsrLibraryDir` | empty | Linux only: folder with your own FSR 4 library |
| `dynamicResolution` | off | Moves the render size every few frames to hold `dynTargetFps` (shader pack needed) |
| `dynTargetFps` | `60` | Frame rate dynamic resolution aims for |
| `dynMinScale` / `dynMaxScale` | `0.5` / `0.67` | Smallest and largest render scale it may use |
| `dynHoldMs` | `2000` | How long it holds a size before the next step |
| `dlssDevDll` | off | NVIDIA's development library (watermark + debug hotkeys). Only in builds that include it; restart needed |

### Other categories

| Category | What's in it |
|---|---|
| `features` | Master switch `nhupscaleOn` plus one switch per feature (upscaler, jitter, mip bias, DH, dynamic resolution, frame generation, VRS, shadow throttle, fixes, profiler, overlay, chat warnings). All on by default. A feature that was off at startup needs a restart to come back |
| `perf` | `flushAfterTerrain` (on), `recreateAfterResize` (on), `dhDepthPrefill` (off), `tesrThrottle` (off, skips block entities whose renderer drew nothing) |
| `shadows` | `shadowUpdateInterval`: redraw the shader shadow map every Nth frame (1 = every frame) |
| `vrs` | `enableVRS` (off), `vrsMaxRate`, `vrsColorEdgeThreshold`, pass lists per pack |
| `dynres_pinning` | `pinTargets` (experimental): keeps Iris render targets at the max size during dynamic resolution |
| `modules` (restart) | Turns whole hook sets on or off: shadow throttle, VRS, dynres pinning, frame profiler, HoloInventory fog fix, Chroma Patch HUD fix, PhotonicsNH + GTNH-HDR fix |
| `debug` | Test views (motion vectors, bridge test box, FSR debug view, performance overlay). Leave off for normal play |

---

## Mod compatibility notes

- **Distant Horizons:** LOD terrain gets jitter and motion vectors. With a shader pack, Angelica 2.2.47 can drop DH's
  projection matrix when the pack's shadows are off, which makes LODs invisible; NH Upscale re-uploads it
  (`featureDhMatrixFix`).
- **HoloInventory, Chroma Patch, PhotonicsNH + GTNH-HDR:** small fixes are built in (see the `modules` category). Each
  does nothing when its mod isn't installed.
- **Eclipse shader pack:** dynamic-resolution pinning gives a wrong image there, so it is skipped for packs named Eclipse.

If something breaks, the affected part turns itself off, tries again once after 10 seconds, and the log says why
(search for `NH Upscale`). Failures that can't fix themselves (no RTX card, old driver, no GL/Vulkan sharing) are not
retried.

---

## Build from source

You need a JDK, the **Vulkan SDK**, and (for the Windows native library) **Visual Studio 2022 Build Tools**. The
NVIDIA DLSS SDK and AMD FidelityFX SDKs are **not in this repository**; download them yourself and point the build at
them.

1. Build the native bridge: `native\build.cmd` on Windows (set `DLSS_SDK`, and `VULKAN_SDK` / `JDK_HOME` if they
   aren't found), or `native/build-linux.sh` on Linux.
2. Build the mod with `gradlew build`. Point Gradle at your local files with `-P` properties:

| Property | What it points at |
|---|---|
| `dlssSdk` | NVIDIA DLSS SDK folder |
| `ffxSdk` | AMD FidelityFX SDK 1.1.x folder (frame generation) |
| `fsrSdk` | AMD FidelityFX SDK 2.4 folder (FSR upscaler backend) |
| `fsr4vkDist` | Optional: built fsr4-vk files for Linux FSR 4 |
| `angelicaJar` | A stock `angelica-2.2.47.jar` (compile only, never shipped) |
| `lwjgl3Libs` | Folder holding the LWJGL 3.4.3 jars (`lwjgl`, `lwjgl-opengl`) |
| `lwjgl3ifyJar` | A `lwjgl3ify` jar |

Build variants:

| Command | Result |
|---|---|
| `gradlew build` | Full build: bundles NVIDIA's release DLSS library |
| `gradlew build -PnoNvidia` | Share build: no NVIDIA files at all |
| `gradlew build -PwithDevDll` | Also bundles NVIDIA's development library. For local testing only; never share it |

The jar is `build/libs/nhupscale-<version>.jar`. Ignore the `-dev` and `-sources` jars. If formatting fails the build,
run `gradlew spotlessApply build`.

---

## License and credits

NH Upscale is **LGPL-3.0-only**. Every third-party notice ships in the jar under `META-INF/licenses/`; see
[NOTICE.md](NOTICE.md).

- Framebuffer-swap render scale and FSR 1 GLSL from Angelica PR #1929 (LGPL-3.0).
- OpenGL ↔ Vulkan bridge, jitter and motion vectors after [Amplio](https://github.com/Z1xus/amplio) by Z1xus (MIT).
- AMD FidelityFX Super Resolution (MIT).
- NVIDIA DLSS (NVIDIA RTX SDK license). No NVIDIA SDK files are in this repository.

NVIDIA, DLSS and RTX are trademarks of NVIDIA Corporation. AMD and FidelityFX are trademarks of Advanced Micro
Devices, Inc. This project is not sponsored or endorsed by either, and it is not part of Angelica or GTNH.
