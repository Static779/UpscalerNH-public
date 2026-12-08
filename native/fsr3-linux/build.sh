#!/usr/bin/env bash
# Step 2 of the Linux FSR 3.1 build (in WSL Ubuntu 22.04 for glibc 2.35-era compatibility):
#   bash native/fsr3-linux/build.sh  -> native/build-linux/fsr3/libnhupscale_fsr3.so
set -euo pipefail
cd "$(dirname "$0")"
FFX_SDK="${FFX_SDK:-/mnt/c/Users/amirw/sdk/FidelityFX}"
VULKAN_HEADERS="${VULKAN_HEADERS:-$(ls -d /mnt/c/VulkanSDK/*/Include | tail -1)}"
cmake -S . -B ../build-linux/fsr3 -G Ninja -DCMAKE_BUILD_TYPE=Release "-DFFX_SDK=$FFX_SDK" "-DVULKAN_HEADERS=$VULKAN_HEADERS"
cmake --build ../build-linux/fsr3
echo "BUILT $(cd ../build-linux/fsr3 && pwd)/libnhupscale_fsr3.so"
