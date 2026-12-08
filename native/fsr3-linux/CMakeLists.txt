# libnhupscale_fsr3.so: AMD FSR 3.1 upscaling (Vulkan) for Linux x86_64, built from the OFFICIAL AMD FidelityFX SDK
# 1.1.4 source (MIT) in a local checkout OUTSIDE this repo. AMD ships no Linux binaries; this is our own build of their
# source. It exports the same ffx API entry points as AMD's amd_fidelityfx_vk.dll (ffxCreateContext, ffxQuery, ...).
# Shaders: run gen-shaders.sh on Windows first (SPIR-V permutation headers -> ../build-linux/ffx-shaders).
cmake_minimum_required(VERSION 3.22)
project(nhupscale_fsr3 LANGUAGES C CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_C_VISIBILITY_PRESET hidden)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(FFX_SDK "/mnt/c/Users/amirw/sdk/FidelityFX" CACHE PATH "AMD FidelityFX SDK 1.1.4 checkout")
set(VULKAN_HEADERS "" CACHE PATH "Vulkan-Headers include dir (>= 1.3.250), e.g. the Windows Vulkan SDK's Include")
set(FFX_SHADERS "${CMAKE_CURRENT_SOURCE_DIR}/../build-linux/ffx-shaders" CACHE PATH "generated permutation headers")

set(S "${FFX_SDK}/sdk/src")
# One MSVC-only literal suffix (0x...ui64) that no header trick can replace: compile a copy with "ull".
file(READ "${FFX_SDK}/ffx-api/src/ffx_provider_fsr3upscale.cpp" P)
string(REPLACE "ui64" "ull" P "${P}")
file(WRITE "${CMAKE_BINARY_DIR}/patched/ffx_provider_fsr3upscale.cpp" "${P}")
# wchar_t is 4 bytes on Linux (2 on Windows), so the private FSR context (resource names) outgrows the fixed-size
# public one (static_assert in ffx_fsr3upscaler.cpp). The context never leaves this library: compile against a copy
# of the SDK's include tree with a larger default context size.
# Unified memory (every memory type host-visible: lavapipe, some integrated GPUs): the VK backend skips host-visible
# types when it wants device-local memory and then finds none ("RUNTIME_ERROR" at context creation, measured on
# lavapipe). Compile a copy that falls back to any device-local type in that case; discrete GPUs never reach it.
file(READ "${FFX_SDK}/sdk/src/backends/vk/ffx_vk.cpp" V)
set(V_OLD "    return bestCandidate;\n}\n\nVkBufferUsageFlags ffxGetVKBufferUsageFlagsFromResourceUsage")
set(V_NEW "    if (bestCandidate == UINT32_MAX && requestedProperties == VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) {\n        for (uint32_t i = 0; i < memProperties.memoryTypeCount; i++) {\n            if ((memRequirements.memoryTypeBits & (1u << i)) && (memProperties.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)) {\n                outProperties = memProperties.memoryTypes[i].propertyFlags;\n                return i;\n            }\n        }\n    }\n    return bestCandidate;\n}\n\nVkBufferUsageFlags ffxGetVKBufferUsageFlagsFromResourceUsage")
string(FIND "${V}" "${V_OLD}" V_AT)
if(V_AT EQUAL -1)
    message(FATAL_ERROR "ffx_vk.cpp: findMemoryTypeIndex not as expected (SDK changed?)")
endif()
string(REPLACE "${V_OLD}" "${V_NEW}" V "${V}")
# The backend carves its arrays out of one scratch buffer aligned only to 4 bytes; GCC -O3 then stores to them with
# aligned SSE moves (movaps) and crashes in CreateBackendContextVK (measured). Align each array to 64 bytes: the size
# function (ffxGetScratchMemorySizeVK) and the carving use the same expressions, so both change together.
string(REPLACE "), sizeof(uint32_t));" "), 64);" V "${V}")
string(REPLACE "FFX_CONSTANT_BUFFER_RING_BUFFER_SIZE, sizeof(uint32_t));" "FFX_CONSTANT_BUFFER_RING_BUFFER_SIZE, 64);" V "${V}")
# ... and the first array starts right after BackendContext_VK (17016 bytes on Linux = 8 mod 16): start it on a
# 64-byte boundary too, with 64 bytes more scratch.
macro(patch_vk from to)
    string(FIND "${V}" "${from}" at)
    if(at EQUAL -1)
        message(FATAL_ERROR "ffx_vk.cpp: '${from}' not found (SDK changed?)")
    endif()
    string(REPLACE "${from}" "${to}" V "${V}")
endmacro()
patch_vk([=[uint8_t* pMem = (uint8_t*)((BackendContext_VK*)(backendContext + 1))]=]
    [=[uint8_t* pMem = (uint8_t*)((reinterpret_cast<uintptr_t>(backendContext + 1) + 63) & ~static_cast<uintptr_t>(63))]=])
patch_vk([=[sizeof(BackendContext_VK) + extensionPropArraySize]=] [=[sizeof(BackendContext_VK) + 64 + extensionPropArraySize]=])
file(WRITE "${CMAKE_BINARY_DIR}/patched/ffx_vk.cpp" "${V}")
set(INC "${CMAKE_BINARY_DIR}/patched/include")
file(COPY "${FFX_SDK}/sdk/include/FidelityFX" DESTINATION "${INC}")
file(READ "${INC}/FidelityFX/host/ffx_types.h" T)
string(REPLACE "#define FFX_SDK_DEFAULT_CONTEXT_SIZE (1024 * 128)" "#define FFX_SDK_DEFAULT_CONTEXT_SIZE (1024 * 256)" T "${T}")
file(WRITE "${INC}/FidelityFX/host/ffx_types.h" "${T}")
set(A "${FFX_SDK}/ffx-api/src")
add_library(nhupscale_fsr3 SHARED
    ${A}/ffx_api.cpp
    ${A}/backends.cpp
    ${A}/validation.cpp
    ${CMAKE_BINARY_DIR}/patched/ffx_provider_fsr3upscale.cpp
    ffx_provider_linux.cpp
    ${CMAKE_BINARY_DIR}/patched/ffx_vk.cpp
    ${S}/backends/shared/ffx_shader_blobs.cpp
    ${S}/backends/shared/blob_accessors/ffx_fsr3upscaler_shaderblobs.cpp
    ${S}/components/fsr3upscaler/ffx_fsr3upscaler.cpp
    ${S}/shared/ffx_assert.cpp
    ${S}/shared/ffx_message.cpp
    ${S}/shared/ffx_object_management.cpp
    ${S}/shared/ffx_breadcrumbs_list.cpp)

# The SDK includes <FidelityFx/...> in one place (MSVC ignores case): give Linux a matching folder name.
set(CASE_FIX "${CMAKE_BINARY_DIR}/casefix")
file(MAKE_DIRECTORY "${CASE_FIX}")
if(NOT EXISTS "${CASE_FIX}/FidelityFx")
    file(CREATE_LINK "${INC}/FidelityFX" "${CASE_FIX}/FidelityFx" SYMBOLIC)
endif()

target_include_directories(nhupscale_fsr3 PRIVATE
    "${VULKAN_HEADERS}"
    "${FFX_SDK}/ffx-api/include"
    "${A}"
    "${INC}"
    "${CASE_FIX}"
    "${S}/backends/shared"
    "${S}/components"
    "${S}/shared"
    "${S}"
    "${FFX_SHADERS}")
target_compile_definitions(nhupscale_fsr3 PRIVATE FFX_BACKEND_VK=1 FFX_FSR3UPSCALER=1 FFX_GCC=1 FFX_API_VK=1)
target_compile_options(nhupscale_fsr3 PRIVATE -include "${CMAKE_CURRENT_SOURCE_DIR}/ffx_linux_compat.h"
    -Wno-deprecated-declarations -Wno-unused-result -fno-strict-aliasing)
target_link_options(nhupscale_fsr3 PRIVATE -Wl,--no-undefined -static-libstdc++ -static-libgcc -Wl,--exclude-libs,ALL
    "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map") # only the 5 ffx entry points
target_link_libraries(nhupscale_fsr3 PRIVATE vulkan dl pthread)
