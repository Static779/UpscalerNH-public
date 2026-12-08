#!/usr/bin/env bash
# Step 1 of the Linux FSR 3.1 build (run on WINDOWS, Git Bash): compiles AMD's FSR 3.1 upscaler GLSL shaders from the
# FidelityFX SDK 1.1.4 source into SPIR-V permutation headers with the SDK's own FidelityFX_SC.exe (+ glslang), exactly
# as the SDK's CMake does (CMakeCompileFSR3UpscalerShaders.txt + CMakeShadersFSR3Upscaler.txt, 4 variants per pass).
# Output: native/build-linux/ffx-shaders/*.h (generated from the SDK; never committed). Step 2: build-linux.sh in WSL.
set -euo pipefail
cd "$(dirname "$0")/.."
FFX_SDK="${FFX_SDK:-C:/Users/amirw/sdk/FidelityFX}"
SC="$FFX_SDK/sdk/tools/binary_store/FidelityFX_SC.exe"
GPU="$FFX_SDK/sdk/include/FidelityFX/gpu"
SRC="$FFX_SDK/sdk/src/backends/vk/shaders/fsr3upscaler"
OUT="build-linux/ffx-shaders"
mkdir -p "$OUT"
OUTW="$(cygpath -m "$(pwd)/$OUT")"
BASE=(-reflection -deps=gcc -DFFX_GPU=1
  -DFFX_FSR3UPSCALER_OPTION_UPSAMPLE_SAMPLERS_USE_DATA_HALF=0
  -DFFX_FSR3UPSCALER_OPTION_ACCUMULATE_SAMPLERS_USE_DATA_HALF=0
  -DFFX_FSR3UPSCALER_OPTION_REPROJECT_SAMPLERS_USE_DATA_HALF=1
  -DFFX_FSR3UPSCALER_OPTION_POSTPROCESSLOCKSTATUS_SAMPLERS_USE_DATA_HALF=0
  -DFFX_FSR3UPSCALER_OPTION_UPSAMPLE_USE_LANCZOS_TYPE=2
  -compiler=glslang -e CS --target-env vulkan1.2 -S comp -Os -DFFX_GLSL=1
  "-DFFX_FSR3UPSCALER_OPTION_REPROJECT_USE_LANCZOS_TYPE={0,1}"
  "-DFFX_FSR3UPSCALER_OPTION_HDR_COLOR_INPUT={0,1}"
  "-DFFX_FSR3UPSCALER_OPTION_LOW_RESOLUTION_MOTION_VECTORS={0,1}"
  "-DFFX_FSR3UPSCALER_OPTION_JITTERED_MOTION_VECTORS={0,1}"
  "-DFFX_FSR3UPSCALER_OPTION_INVERTED_DEPTH={0,1}"
  "-DFFX_FSR3UPSCALER_OPTION_APPLY_SHARPENING={0,1}")
INC=("-I$GPU" "-I$GPU/fsr3upscaler")
for f in "$SRC"/*.glsl; do
  n="$(basename "$f" .glsl)"
  for v in ":0" "_wave64:0" "_16bit:1" "_wave64_16bit:1"; do
    suffix="${v%%:*}"; half="${v##*:}"
    [ -f "$OUT/${n}${suffix}_permutations.h" ] && continue
    MSYS_NO_PATHCONV=1 "$SC" "${BASE[@]}" "-name=${n}${suffix}" "-DFFX_HALF=$half" "${INC[@]}" "-output=$OUTW" "$(cygpath -m "$f")" >/dev/null
    echo "built ${n}${suffix}"
  done
done
ls "$OUT"/*_permutations.h | wc -l
