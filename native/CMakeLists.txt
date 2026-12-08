cmake_minimum_required(VERSION 3.22)
project(nhupscale_native LANGUAGES CXX)

# Windows x64: native\build.cmd (MSVC). Linux x86_64: native/build-linux.sh (GCC, e.g. in WSL Ubuntu).
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
# nvsdk_ngx_s.lib is built against the static MSVC runtime.
set(CMAKE_MSVC_RUNTIME_LIBRARY "MultiThreaded")

# The NVIDIA DLSS SDK lives OUTSIDE this repo (its license forbids redistributing it here).
set(DLSS_SDK "C:/Users/amirw/sdk/DLSS" CACHE PATH "NVIDIA DLSS SDK checkout")
set(JDK_HOME "$ENV{JAVA_HOME}" CACHE PATH "Any JDK, for jni.h")
# AMD FidelityFX SDK (frame generation, Windows only) also lives OUTSIDE this repo; only its ffx-api headers are used,
# amd_fidelityfx_vk.dll is loaded at runtime.
set(FFX_SDK "C:/Users/amirw/sdk/FidelityFX" CACHE PATH "AMD FidelityFX SDK checkout")

find_package(Vulkan REQUIRED)

add_library(nhupscale_native SHARED src/nhupscale_native.cpp)
target_include_directories(nhupscale_native PRIVATE "${DLSS_SDK}/include" "${JDK_HOME}/include")
target_link_libraries(nhupscale_native PRIVATE Vulkan::Vulkan)

# AMD FSR SDK 2.4 headers (the ffx API: FSR upscaling 4.1.2 / 3.1.6 / 2.3.4 through amd_fidelityfx_loader_vk.dll on
# Windows; on Linux the same API reaches an FSR 4 provider .so or our FSR 3.1 build), OUTSIDE this repo.
# Its headers clash with SDK 1.1.4's, so only fsr_upscaler.cpp sees them.
set(FFX24_SDK "C:/Users/amirw/sdk/FidelityFX-2.4/FidelityFX-SDK-2.4.0" CACHE PATH "AMD FSR SDK 2.4 checkout")
target_sources(nhupscale_native PRIVATE src/fsr_upscaler.cpp)
set_source_files_properties(src/fsr_upscaler.cpp PROPERTIES INCLUDE_DIRECTORIES "${FFX24_SDK}/Kits/FidelityFX")

if(WIN32)
    target_include_directories(nhupscale_native PRIVATE "${JDK_HOME}/include/win32" "${FFX_SDK}/ffx-api/include")
    target_link_libraries(nhupscale_native PRIVATE "${DLSS_SDK}/lib/Windows_x86_64/x64/nvsdk_ngx_s.lib" opengl32)
    target_compile_definitions(nhupscale_native PRIVATE NOMINMAX WIN32_LEAN_AND_MEAN)
else()
    target_include_directories(nhupscale_native PRIVATE "${JDK_HOME}/include/linux")
    target_link_libraries(nhupscale_native PRIVATE "${DLSS_SDK}/lib/Linux_x86_64/libnvsdk_ngx.a" dl pthread)
    # No libstdc++ version requirement on the player's distro; fail the link on missing symbols.
    target_link_options(nhupscale_native PRIVATE -Wl,--no-undefined -static-libstdc++ -static-libgcc -Wl,--exclude-libs,ALL
        "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports-linux.map")
    # Only the JNI functions are exported (no libstdc++ template instantiations leaking into the dynamic table).
endif()
