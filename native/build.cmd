@echo off
rem Builds native\build\nhupscale_native.dll with the VS 2022 Build Tools (x64).
rem The DLSS SDK is NOT in this repo: set DLSS_SDK to your checkout (default C:\Users\amirw\sdk\DLSS).
setlocal
if "%DLSS_SDK%"=="" set DLSS_SDK=C:/Users/amirw/sdk/DLSS
if "%VULKAN_SDK%"=="" for /d %%D in (C:\VulkanSDK\*) do set VULKAN_SDK=%%D
if "%JDK_HOME%"=="" set "JDK_HOME=C:/Program Files/Eclipse Adoptium/jdk-25.0.3.9-hotspot"
call "C:\Program Files (x86)\Microsoft Visual Studio\2022\BuildTools\VC\Auxiliary\Build\vcvars64.bat" >nul || exit /b 1
cd /d "%~dp0"
cmake -S . -B build -G Ninja -DCMAKE_BUILD_TYPE=Release "-DDLSS_SDK=%DLSS_SDK%" "-DJDK_HOME=%JDK_HOME%" || exit /b 1
cmake --build build || exit /b 1
echo BUILT %~dp0build\nhupscale_native.dll
