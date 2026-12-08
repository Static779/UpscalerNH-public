# Notices

NH Upscale, Copyright (c) 2026 whalestorm, is licensed LGPL-3.0-only (see LICENSE). The jar carries every
notice below in `META-INF/licenses/`.

| Component | Used for | License | File in the jar |
|---|---|---|---|
| **Angelica** PR #1929 (GTNewHorizons, philipxjm) | Framebuffer-swap render scale, FSR 1 GLSL ports (`easu.fsh`, `rcas.fsh`) | LGPL-3.0 | `LGPL-3.0.txt`, `GPL-3.0.txt` |
| **AMD FidelityFX Super Resolution 1.0** | The FSR 1 algorithm (EASU + RCAS) | MIT, (c) 2021 Advanced Micro Devices, Inc. | `AMD-FSR.txt` |
| **Amplio** by Z1xus (https://github.com/Z1xus/amplio) | Design of the OpenGL <-> Vulkan bridge, camera jitter, motion-vector reprojection | MIT, (c) 2026 Z1xus | `AMPLIO.txt` |
| **NVIDIA DLSS SDK** 310.9.16 | DLSS: the native bridge links NVIDIA's NGX library; full builds bundle NVIDIA's **release** DLSS library (`nvngx_dlss.dll`, `libnvidia-ngx-dlss.so.310.9.16`) | NVIDIA RTX SDKs license | `NVIDIA-DLSS.txt` (only in builds that bundle NVIDIA's library) |

- No NVIDIA SDK files are in this repository. The build reads them from a local SDK folder outside it
  (`addon.gradle`, `native/CMakeLists.txt`). Share builds (`-PnoNvidia`) contain no NVIDIA files at all; players
  add NVIDIA's library to `.minecraft/nhupscale/dlss/` themselves.
- NVIDIA's development DLLs ("DO NOT DISTRIBUTE") are never bundled by default (`-PwithDevDll` is for local testing only).
- NVIDIA, DLSS and RTX are trademarks of NVIDIA Corporation. AMD and FidelityFX are trademarks of Advanced Micro
  Devices, Inc. This project is not sponsored or endorsed by either.
