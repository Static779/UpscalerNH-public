#!/usr/bin/env bash
# Builds native/build-linux/libnhupscale_native.so (Linux x86_64). Use WSL Ubuntu 22.04 (glibc 2.35 host; the result
# needs glibc >= 2.34). Packages: build-essential cmake ninja-build libvulkan-dev openjdk-17-jdk-headless
#   bash native/build-linux.sh
# The NVIDIA DLSS SDK, the AMD FSR SDK 2.4 headers and the Vulkan headers stay OUTSIDE this repo. Ubuntu 22.04's own
# Vulkan headers (1.3.204) are too old for the FSR device features: the Windows Vulkan SDK's Include folder is used.
# The FSR 3.1 library is separate: native/fsr3-linux (gen-shaders.sh on Windows, then build.sh here).
set -euo pipefail
cd "$(dirname "$0")"
DLSS_SDK="${DLSS_SDK:-/mnt/c/Users/amirw/sdk/DLSS}"
FFX24_SDK="${FFX24_SDK:-/mnt/c/Users/amirw/sdk/FidelityFX-2.4/FidelityFX-SDK-2.4.0}"
VULKAN_HEADERS="${VULKAN_HEADERS:-$(ls -d /mnt/c/VulkanSDK/*/Include | tail -1)}"
JDK_HOME="${JDK_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}"
cmake -S . -B build-linux/native -G Ninja -DCMAKE_BUILD_TYPE=Release "-DDLSS_SDK=$DLSS_SDK" "-DJDK_HOME=$JDK_HOME" \
    "-DFFX24_SDK=$FFX24_SDK" "-DVulkan_INCLUDE_DIR=$VULKAN_HEADERS"
cmake --build build-linux/native
cp build-linux/native/libnhupscale_native.so build-linux/libnhupscale_native.so
echo "BUILT $(pwd)/build-linux/libnhupscale_native.so"
