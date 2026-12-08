// AMD FSR upscaling (FSR SDK 2.4 "Redstone", Vulkan) behind a small interface with no FidelityFX types.
//
// Lives in its own translation unit because the frame-generation code in nhupscale_native.cpp is built
// against the older FidelityFX SDK 1.1.4 headers, whose structs share names with SDK 2.4's.
// Windows: AMD's signed SDK 2.4 loader DLL. Linux: any library exporting the ffx API entry points - an FSR 4 provider
// .so speaking the SDK 2.4 API, or our own FSR 3.1 build from AMD's SDK 1.1.4 source ("legacy": that API generation
// knows only the old Vulkan backend descriptor and no upscaler-version header; struct layouts are otherwise identical).
#pragma once

#include <vulkan/vulkan.h>

#include <cstdint>
#include <string>

namespace fsr {

struct Image {
    VkImage image = VK_NULL_HANDLE;
    VkFormat format = VK_FORMAT_UNDEFINED;
    uint32_t width = 0, height = 0;
    VkImageUsageFlags usage = 0;
};

// Create flags (our own numbering, translated to FfxApiCreateContextUpscaleFlags inside).
enum : uint32_t {
    CREATE_DEPTH_INFINITE = 1,   // depth uses an infinite far plane (Distant Horizons encoding)
    CREATE_DEBUG_VIEW = 2,       // allow the debug view (more memory)
    CREATE_DEBUG_CHECKING = 4,   // the runtime checks inputs and reports problems through the message callback
    CREATE_DYNAMIC_RES = 8,      // render size changes per frame inside the max-size inputs
    CREATE_LINEAR_COLOR = 16,    // colour is linear (default: perceptual / gamma, FFX_UPSCALE_ENABLE_NON_LINEAR_COLORSPACE)
};

// Dispatch flags.
enum : uint32_t {
    DISPATCH_DEBUG_VIEW = 1,
};

struct Dispatch {
    VkCommandBuffer cmd = VK_NULL_HANDLE;
    Image color, depth, motion, output;
    float jitterX = 0, jitterY = 0;      // render pixels, as applied to the projection (FSR convention)
    float mvScaleX = 1, mvScaleY = 1;    // motion vectors are in render pixels already
    uint32_t renderW = 0, renderH = 0;   // this frame's render rectangle at the origin of the inputs
    uint32_t outW = 0, outH = 0;
    float sharpness = -1;                // < 0: no RCAS pass; 0..1 otherwise
    float frameMs = 16.7F;
    bool reset = false;
    float cameraNear = 0.05F, cameraFar = 1000.F, fovY = 1.2F;
    uint32_t flags = 0;
};

struct State;

/**
 * Loads a library exporting ffxCreateContext/ffxDestroyContext/ffxConfigure/ffxQuery/ffxDispatch (on Windows
 * amd_fidelityfx_loader_vk.dll, which finds the upscaler DLL next to itself). legacy: the library speaks the
 * FidelityFX SDK 1.1.x API. Null on failure (err set).
 */
State *load(const std::u16string &path, bool legacy, std::string &err);
void unload(State *s);

/** The VkInstance of the device (Linux: passed to FSR 4 providers in an optional instance block). */
void setInstance(State *s, VkInstance instance);

/** Every upscaler version the runtime offers for this device, "name (id)" comma separated. */
std::string versions(State *s, VkPhysicalDevice pd, VkDevice dev);

/**
 * Creates (or re-creates) the upscaling context. wantVersion: empty = let the API choose (newest available),
 * otherwise the first offered version whose name contains it. info gets the chosen provider and the
 * hardware path. Returns false with err set on failure.
 */
bool create(State *s, VkPhysicalDevice pd, VkDevice dev, uint32_t maxRenderW, uint32_t maxRenderH, uint32_t outW, uint32_t outH,
    uint32_t flags, const std::string &wantVersion, std::string &info, std::string &err);
void destroyContext(State *s);
bool hasContext(State *s);

/** Records the upscale into d.cmd. */
bool dispatch(State *s, const Dispatch &d, std::string &err);

/** Render size the API recommends for an output size and FfxApiUpscaleQualityMode (0 NativeAA .. 4 UltraPerformance). */
bool renderSize(State *s, VkPhysicalDevice pd, VkDevice dev, uint32_t outW, uint32_t outH, uint32_t quality, uint32_t &w, uint32_t &h);

/** Messages the runtime sent since the last call (errors and warnings), newline separated. */
std::string takeMessages();

} // namespace fsr
