#!/usr/bin/env bash
# Vulkan-only FSR test on lavapipe (no GPU): the bridge's fsr_upscaler.cpp + each FSR library, in chain order.
#   bash native/test-linux/fsr-test.sh [library[:legacy] ...]
# Default: the bundled FSR 3.1 build (native/build-linux/fsr3/libnhupscale_fsr3.so:legacy).
set -euo pipefail
cd "$(dirname "$0")/.."
FFX24_SDK="${FFX24_SDK:-/mnt/c/Users/amirw/sdk/FidelityFX-2.4/FidelityFX-SDK-2.4.0}"
VULKAN_HEADERS="${VULKAN_HEADERS:-$(ls -d /mnt/c/VulkanSDK/*/Include | tail -1)}"
out=build-linux/headless
mkdir -p "$out"
g++ -std=c++20 -O1 -o "$out/fsr_vulkan_test" test-linux/fsr_vulkan_test.cpp src/fsr_upscaler.cpp \
    -I"$VULKAN_HEADERS" -I"$FFX24_SDK/Kits/FidelityFX" -lvulkan -ldl
export VK_ICD_FILENAMES="$(ls /usr/share/vulkan/icd.d/lvp_icd*.json | head -1)"
if [ $# -eq 0 ]; then set -- build-linux/fsr3/libnhupscale_fsr3.so:legacy; fi
"$out/fsr_vulkan_test" "$@"
