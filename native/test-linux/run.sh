#!/usr/bin/env bash
# Headless test of the Linux bridge + FSR library chain, in WSL Ubuntu 22.04 with no GPU: Mesa llvmpipe (OpenGL,
# EGL surfaceless) + lavapipe (Vulkan), openjdk-17.
#   bash native/test-linux/run.sh [bundled FSR 4 .so | -] [own FSR 4 dir for RX_FSR4_DIR | -]
# Uses native/build-linux/libnhupscale_native.so and native/build-linux/fsr3/libnhupscale_fsr3.so.
set -euo pipefail
cd "$(dirname "$0")/.."
FSR4="${1:--}"
OWN="${2:--}"
JDK_HOME="${JDK_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}"
out=build-linux/headless
mkdir -p "$out/classes" build-linux/ngx-data build-linux/game
javac -d "$out/classes" ../src/main/java/dev/whalestorm/nhupscale/bridge/NativeBridge.java \
    ../src/main/java/dev/whalestorm/nhupscale/bridge/FsrLibraries.java test-linux/BridgeHeadlessTest.java
g++ -std=c++17 -O1 -o "$out/headless_host" test-linux/headless_host.cpp -I"$JDK_HOME/include" -I"$JDK_HOME/include/linux" \
    -L"$JDK_HOME/lib/server" -Wl,-rpath,"$JDK_HOME/lib/server" -ljvm -ldl
# Software drivers only (never WSL's d3d12 GPU driver): lavapipe for Vulkan; for OpenGL, Mesa's zink (GL on top of
# that same lavapipe device) because llvmpipe has GL_EXT_memory_object_fd but no GL_EXT_semaphore_fd (measured with
# Mesa 23.2 and 25.2). GL_DRIVER=llvmpipe shows that refusal.
export VK_ICD_FILENAMES="$(ls /usr/share/vulkan/icd.d/lvp_icd*.json | head -1)"
GL_DRIVER="${GL_DRIVER:-zink}"
export MESA_LOADER_DRIVER_OVERRIDE="$GL_DRIVER" GALLIUM_DRIVER="$GL_DRIVER"
# Software mode for both (zink only accepts a CPU Vulkan device such as lavapipe in software mode).
export LIBGL_ALWAYS_SOFTWARE=1
"$out/headless_host" "$out/classes" build-linux/libnhupscale_native.so "$FSR4" build-linux/fsr3/libnhupscale_fsr3.so "$OWN"
