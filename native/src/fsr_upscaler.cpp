// AMD FSR upscaling through the ffx API: the FSR SDK 2.4 loader on Windows (amd_fidelityfx_loader_vk.dll ->
// amd_fidelityfx_upscaler_vk.dll); on Linux an FSR 4 provider .so or our FSR 3.1 build (see fsr_upscaler.h).
// Only SDK 2.4 headers are included here (the Windows frame-generation code uses SDK 1.1.4).
#include "fsr_upscaler.h"

#ifdef _WIN32
#include <windows.h>
#else
#include <dlfcn.h>
#endif

#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <cwchar>
#include <mutex>
#include <vector>

// SDK 2.4 structs share names with SDK 1.1.4's (used in the other translation unit): keep them in their own namespace.
#ifndef _WIN32
#define __declspec(x) // ffx_api.h marks its prototypes dllexport; we only use its types and load the functions
#endif
namespace ffx24 {
#include <api/include/ffx_api.h>
#include <api/include/ffx_api_types.h>
#include <api/include/vk/ffx_api_vk.h>
#include <upscalers/include/ffx_upscale.h>
} // namespace ffx24

using namespace ffx24;

namespace fsr {

struct State {
#ifdef _WIN32
    HMODULE dll = nullptr;
#else
    void *dll = nullptr;
#endif
    bool legacy = false; // FidelityFX SDK 1.1.x API (our Linux FSR 3.1 build)
    VkInstance instance = VK_NULL_HANDLE; // Linux: handed to FSR 4 providers that accept an instance block
    PfnFfxCreateContext CreateContext = nullptr;
    PfnFfxDestroyContext DestroyContext = nullptr;
    PfnFfxConfigure Configure = nullptr;
    PfnFfxQuery Query = nullptr;
    PfnFfxDispatch Dispatch = nullptr;
    ffxContext context = nullptr;
    VkDeviceContext device{};
};

namespace {

std::mutex g_msgLock;
std::string g_messages;

void onMessage(uint32_t type, const wchar_t *message) {
    std::string m = type == FFX_API_MESSAGE_TYPE_ERROR ? "error: " : "warning: ";
    for (const wchar_t *p = message; p && *p; p++) m.push_back(*p < 128 ? static_cast<char>(*p) : '?');
    std::lock_guard<std::mutex> l(g_msgLock);
    if (g_messages.size() < 16384) g_messages += m + "\n";
}

// The FidelityFX backend resolves every Vulkan call through this and may call a KHR-suffixed name whose
// extension was promoted to core and not enabled: fall back to the core name instead of returning null.
PFN_vkVoidFunction VKAPI_CALL procAddr(VkDevice device, const char *name) {
    PFN_vkVoidFunction f = vkGetDeviceProcAddr(device, name);
    if (f) return f;
    std::string n(name);
    for (const char *suffix : {"KHR", "EXT"}) {
        size_t l = std::strlen(suffix);
        if (n.size() > l && n.compare(n.size() - l, l, suffix) == 0) {
            f = vkGetDeviceProcAddr(device, n.substr(0, n.size() - l).c_str());
            if (f) return f;
        }
    }
    std::wstring w = L"asked for an unavailable Vulkan function: ";
    for (const char *c = name; *c; c++) w.push_back(static_cast<wchar_t>(*c));
    onMessage(FFX_API_MESSAGE_TYPE_WARNING, w.c_str());
    return nullptr;
}

std::string code(ffxReturnCode_t r) {
    switch (r) {
        case FFX_API_RETURN_OK: return "OK";
        case FFX_API_RETURN_ERROR: return "ERROR";
        case FFX_API_RETURN_ERROR_UNKNOWN_DESCTYPE: return "UNKNOWN_DESCTYPE";
        case FFX_API_RETURN_ERROR_RUNTIME_ERROR: return "RUNTIME_ERROR";
        case FFX_API_RETURN_NO_PROVIDER: return "NO_PROVIDER";
        case FFX_API_RETURN_ERROR_MEMORY: return "ERROR_MEMORY";
        case FFX_API_RETURN_ERROR_PARAMETER: return "ERROR_PARAMETER";
        case FFX_API_RETURN_PROVIDER_NO_SUPPORT_NEW_DESCTYPE: return "PROVIDER_NO_SUPPORT_NEW_DESCTYPE";
        default: return std::to_string(r);
    }
}

struct Version {
    uint64_t id;
    std::string name;
};

/** The Vulkan backend descriptor the library understands (SDK 2.x id 0x01000003, SDK 1.1.x id 0x3; same device data). */
struct Backend {
    ffxCreateBackendVKDesc modern{};
    ffxCreateBackendVKDesc_DEPRECATED old{};
    ffxApiHeader *header(State *s, VkDevice dev, VkPhysicalDevice pd) {
        if (s->legacy) {
            old.header.type = FFX_API_CREATE_CONTEXT_DESC_TYPE_BACKEND_VK_DEPRECATED;
            old.vkDevice = dev;
            old.vkPhysicalDevice = pd;
            old.vkDeviceProcAddr = procAddr;
            return &old.header;
        }
        modern.header.type = FFX_API_CREATE_CONTEXT_DESC_TYPE_BACKEND_VK;
        modern.deviceContext = VkDeviceContext{dev, pd, procAddr};
        return &modern.header;
    }
};

std::vector<Version> queryVersions(State *s, VkPhysicalDevice pd, VkDevice dev, ffxReturnCode_t &r) {
    VkDeviceContext dc{dev, pd, procAddr};
    ffxQueryDescGetVersions q{};
    q.header.type = FFX_API_QUERY_DESC_TYPE_GET_VERSIONS;
    q.createDescType = FFX_API_CREATE_CONTEXT_DESC_TYPE_UPSCALE;
    q.device = &dc;
    uint64_t count = 0;
    q.outputCount = &count;
    r = s->Query(nullptr, &q.header);
    std::vector<Version> out;
    if (r != FFX_API_RETURN_OK || count == 0) return out;
    std::vector<uint64_t> ids(count);
    std::vector<const char *> names(count);
    q.versionIds = ids.data();
    q.versionNames = names.data();
    r = s->Query(nullptr, &q.header);
    if (r != FFX_API_RETURN_OK) return out;
    // Names may live in global memory that a later query overwrites (SDK note): copy them now.
    for (uint64_t i = 0; i < count; i++) out.push_back({ids[i], names[i] ? names[i] : "?"});
    return out;
}

std::string hexId(uint64_t v) {
    char b[32];
    std::snprintf(b, sizeof b, "0x%llX", static_cast<unsigned long long>(v));
    return b;
}

/** Which ML/analytical path a version runs on this GPU. FSR 4 picks its model itself; this reads the same device facts. */
std::string hardwarePath(VkPhysicalDevice pd, const std::string &version) {
    VkPhysicalDeviceProperties p;
    vkGetPhysicalDeviceProperties(pd, &p);
    bool fsr4 = version.find(" 4.") != std::string::npos || version.rfind("4.", 0) == 0;
    if (!fsr4) return "analytical (no ML model)";
    bool fp8 = false;
#ifdef VK_EXT_shader_float8
    VkPhysicalDeviceShaderFloat8FeaturesEXT f8{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_FLOAT8_FEATURES_EXT};
    VkPhysicalDeviceFeatures2 f2{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2};
    f2.pNext = &f8;
    vkGetPhysicalDeviceFeatures2(pd, &f2);
    fp8 = f8.shaderFloat8 && f8.shaderFloat8CooperativeMatrix;
#endif
    return std::string(fp8 ? "ML FP8" : "ML INT8") + " (inferred from VK_EXT_shader_float8 support; vendor " + hexId(p.vendorID) + ")";
}

FfxApiResource resource(const Image &i, bool output) {
    VkImageCreateInfo ci{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    ci.imageType = VK_IMAGE_TYPE_2D;
    ci.format = i.format;
    ci.extent = {i.width, i.height, 1};
    ci.mipLevels = 1;
    ci.arrayLayers = 1;
    ci.usage = i.usage;
    FfxApiResourceDescription d = ffxApiGetImageResourceDescriptionVK(i.image, ci, output ? FFX_API_RESOURCE_USAGE_UAV : 0);
    // Shared images stay in VK_IMAGE_LAYOUT_GENERAL (what OpenGL announces): COMMON maps to GENERAL.
    return ffxApiGetResourceVK(reinterpret_cast<void *>(i.image), d, FFX_API_RESOURCE_STATE_COMMON);
}

} // namespace

#ifndef _WIN32
std::string utf8(const std::u16string &w) {
    std::string out;
    for (size_t i = 0; i < w.size(); i++) {
        uint32_t c = w[i];
        if (c >= 0xD800 && c < 0xDC00 && i + 1 < w.size()) c = 0x10000 + ((c - 0xD800) << 10) + (w[++i] - 0xDC00);
        if (c < 0x80) {
            out += static_cast<char>(c);
        } else if (c < 0x800) {
            out += static_cast<char>(0xC0 | c >> 6);
            out += static_cast<char>(0x80 | (c & 63));
        } else if (c < 0x10000) {
            out += static_cast<char>(0xE0 | c >> 12);
            out += static_cast<char>(0x80 | (c >> 6 & 63));
            out += static_cast<char>(0x80 | (c & 63));
        } else {
            out += static_cast<char>(0xF0 | c >> 18);
            out += static_cast<char>(0x80 | (c >> 12 & 63));
            out += static_cast<char>(0x80 | (c >> 6 & 63));
            out += static_cast<char>(0x80 | (c & 63));
        }
    }
    return out;
}
#endif

State *load(const std::u16string &path, bool legacy, std::string &err) {
    auto *s = new State();
    s->legacy = legacy;
#ifdef _WIN32
    std::wstring wpath(path.begin(), path.end());
    HMODULE m = LoadLibraryW(wpath.c_str());
    if (!m) {
        err = "cannot load the FSR library, Windows error " + std::to_string(GetLastError());
        delete s;
        return nullptr;
    }
    auto sym = [&](const char *n) { return reinterpret_cast<void *>(GetProcAddress(m, n)); };
#else
    // RTLD_LOCAL: the library's own ffx* symbols never resolve against another FSR library loaded before it.
    void *m = dlopen(utf8(path).c_str(), RTLD_NOW | RTLD_LOCAL);
    if (!m) {
        const char *e = dlerror();
        err = std::string("cannot load the FSR library: ") + (e ? e : "unknown dlopen error");
        delete s;
        return nullptr;
    }
    auto sym = [&](const char *n) { return dlsym(m, n); };
#endif
    s->dll = m;
    s->CreateContext = reinterpret_cast<PfnFfxCreateContext>(sym("ffxCreateContext"));
    s->DestroyContext = reinterpret_cast<PfnFfxDestroyContext>(sym("ffxDestroyContext"));
    s->Configure = reinterpret_cast<PfnFfxConfigure>(sym("ffxConfigure"));
    s->Query = reinterpret_cast<PfnFfxQuery>(sym("ffxQuery"));
    s->Dispatch = reinterpret_cast<PfnFfxDispatch>(sym("ffxDispatch"));
    if (!s->CreateContext || !s->DestroyContext || !s->Configure || !s->Query || !s->Dispatch) {
        err = "the FSR library has no ffx entry points (ffxCreateContext/ffxDestroyContext/ffxConfigure/ffxQuery/ffxDispatch)";
        unload(s);
        return nullptr;
    }
    return s;
}

void unload(State *s) {
    if (!s) return;
    destroyContext(s);
#ifdef _WIN32
    if (s->dll) FreeLibrary(s->dll);
#else
    if (s->dll) dlclose(s->dll);
#endif
    delete s;
}

std::string versions(State *s, VkPhysicalDevice pd, VkDevice dev) {
    ffxReturnCode_t r = FFX_API_RETURN_OK;
    std::vector<Version> v = queryVersions(s, pd, dev, r);
    if (r != FFX_API_RETURN_OK) return "version query failed: " + code(r);
    std::string out;
    for (const Version &x : v) out += (out.empty() ? "" : ", ") + x.name + " (" + hexId(x.id) + ")";
    return out.empty() ? "none" : out;
}

void setInstance(State *s, VkInstance instance) {
    if (s) s->instance = instance;
}

bool hasContext(State *s) {
    return s && s->context;
}

void destroyContext(State *s) {
    if (s && s->context) {
        s->DestroyContext(&s->context, nullptr);
        s->context = nullptr;
    }
}

bool create(State *s, VkPhysicalDevice pd, VkDevice dev, uint32_t maxRenderW, uint32_t maxRenderH, uint32_t outW, uint32_t outH,
    uint32_t flags, const std::string &wantVersion, std::string &info, std::string &err) {
    destroyContext(s);
    s->device = VkDeviceContext{dev, pd, procAddr};

    ffxReturnCode_t r = FFX_API_RETURN_OK;
    std::vector<Version> offered = queryVersions(s, pd, dev, r);
    std::string list;
    for (const Version &x : offered) list += (list.empty() ? "" : ", ") + x.name;
    if (r != FFX_API_RETURN_OK) list = "query failed: " + code(r);

    Backend backend;
    ffxApiHeader *backendHeader = backend.header(s, dev, pd);

    ffxCreateContextDescUpscaleVersion headerVersion{};
    headerVersion.header.type = FFX_API_CREATE_CONTEXT_DESC_TYPE_UPSCALE_VERSION;
    headerVersion.version = FFX_UPSCALER_VERSION;

    ffxCreateContextDescUpscale cd{};
    cd.header.type = FFX_API_CREATE_CONTEXT_DESC_TYPE_UPSCALE;
    cd.maxRenderSize = {maxRenderW, maxRenderH};
    cd.maxUpscaleSize = {outW, outH};
    // LDR colour after the pack's tonemap, not inverted depth, motion vectors at render resolution without jitter.
    cd.flags = FFX_UPSCALE_ENABLE_AUTO_EXPOSURE;
    if (!(flags & CREATE_LINEAR_COLOR)) cd.flags |= FFX_UPSCALE_ENABLE_NON_LINEAR_COLORSPACE;
    if (flags & CREATE_DEPTH_INFINITE) cd.flags |= FFX_UPSCALE_ENABLE_DEPTH_INFINITE;
    // SDK 1.1.x has no debug-visualisation create flag (its debug view needs none).
    if ((flags & CREATE_DEBUG_VIEW) && !s->legacy) cd.flags |= FFX_UPSCALE_ENABLE_DEBUG_VISUALIZATION;
    if (flags & CREATE_DEBUG_CHECKING) cd.flags |= FFX_UPSCALE_ENABLE_DEBUG_CHECKING;
    if (flags & CREATE_DYNAMIC_RES) cd.flags |= FFX_UPSCALE_ENABLE_DYNAMIC_RESOLUTION;
    cd.fpMessage = onMessage;

    ffxOverrideVersion override{};
    override.header.type = FFX_API_DESC_TYPE_OVERRIDE_VERSION;
    const Version *pinned = nullptr;
    std::string pinNote;
    if (!wantVersion.empty()) {
        for (const Version &x : offered)
            if (x.name.find(wantVersion) != std::string::npos) {
                pinned = &x;
                break;
            }
        // A pin this GPU does not offer (e.g. "4." on an NVIDIA card) is not an error: fall back to the API's choice
        // (the newest offered version: FSR 3.1.x there) and say so in the context info (QA2 FV-4, 2026-12-01).
        if (!pinned) pinNote = "pinned FSR version '" + wantVersion + "' is not offered for this GPU (offered: " + list
            + "), using the API's choice instead";
        else override.versionId = pinned->id;
    }
    // Chain: upscale -> backend -> header version [-> override]. SDK 1.1.x: no header-version descriptor.
    cd.header.pNext = backendHeader;
    if (s->legacy) {
        backendHeader->pNext = pinned ? &override.header : nullptr;
    } else {
        backendHeader->pNext = &headerVersion.header;
        headerVersion.header.pNext = pinned ? &override.header : nullptr;
    }
#ifndef _WIN32
    // Linux FSR 4 providers (fsr4-vk, measured) look for the OLD Vulkan backend block (type 3) plus an optional
    // instance block (type 4: VkInstance + vkGetInstanceProcAddr, lets it probe cooperative-matrix tiles), not SDK
    // 2.4's 0x01000003: chain both after the 2.4 block. Windows keeps exactly the chain AMD's loader was tested with.
    ffxCreateBackendVKDesc_DEPRECATED oldBackend{};
    struct {
        ffxCreateContextDescHeader header;
        VkInstance instance;
        PFN_vkGetInstanceProcAddr getInstanceProcAddr;
    } instanceBlock{};
    if (!s->legacy) {
        oldBackend.header.type = FFX_API_CREATE_CONTEXT_DESC_TYPE_BACKEND_VK_DEPRECATED;
        oldBackend.vkDevice = dev;
        oldBackend.vkPhysicalDevice = pd;
        oldBackend.vkDeviceProcAddr = procAddr;
        oldBackend.header.pNext = backendHeader->pNext;
        backendHeader->pNext = &oldBackend.header;
        if (s->instance) {
            instanceBlock.header.type = 4u;
            instanceBlock.instance = s->instance;
            instanceBlock.getInstanceProcAddr = vkGetInstanceProcAddr;
            instanceBlock.header.pNext = oldBackend.header.pNext;
            oldBackend.header.pNext = &instanceBlock.header;
        }
    }
#endif

    r = s->CreateContext(&s->context, &cd.header, nullptr);
    if (r != FFX_API_RETURN_OK) {
        s->context = nullptr;
        err = "ffxCreateContext(upscale" + std::string(pinned ? ", pinned " + pinned->name : "") + ") failed: " + code(r)
            + " (offered: " + list + ")";
        return false;
    }
    ffxQueryGetProviderVersion pv{};
    pv.header.type = FFX_API_QUERY_DESC_TYPE_GET_PROVIDER_VERSION;
    r = s->Query(&s->context, &pv.header);
    std::string name = (r == FFX_API_RETURN_OK && pv.versionName) ? pv.versionName : "unknown";
    FfxApiEffectMemoryUsage mem{};
    ffxQueryDescUpscaleGetGPUMemoryUsage mq{};
    mq.header.type = FFX_API_QUERY_DESC_TYPE_UPSCALE_GPU_MEMORY_USAGE;
    mq.gpuMemoryUsageUpscaler = &mem;
    bool memOk = s->Query(&s->context, &mq.header) == FFX_API_RETURN_OK;
    char b[96] = "";
    if (memOk) std::snprintf(b, sizeof b, " vram=%.1f MB", mem.totalUsageInBytes / 1048576.0);
    info = "provider=" + name + " id=" + hexId(pv.versionId) + (pinned ? " (pinned)" : " (API choice)") + " path=" + hardwarePath(pd, name)
        + " offered=[" + list + "]" + b + (pinNote.empty() ? "" : " | " + pinNote);
    return true;
}

bool dispatch(State *s, const Dispatch &d, std::string &err) {
    if (!s || !s->context) {
        err = "no FSR context";
        return false;
    }
    ffxDispatchDescUpscale u{};
    u.header.type = FFX_API_DISPATCH_DESC_TYPE_UPSCALE;
    u.commandList = d.cmd;
    u.color = resource(d.color, false);
    u.depth = resource(d.depth, false);
    u.motionVectors = resource(d.motion, false);
    u.output = resource(d.output, true);
    u.jitterOffset = {d.jitterX, d.jitterY};
    u.motionVectorScale = {d.mvScaleX, d.mvScaleY};
    u.renderSize = {d.renderW, d.renderH};
    u.upscaleSize = {d.outW, d.outH};
    u.enableSharpening = d.sharpness >= 0;
    u.sharpness = d.sharpness < 0 ? 0 : (d.sharpness > 1 ? 1 : d.sharpness);
    u.frameTimeDelta = d.frameMs;
    u.preExposure = 1.0F;
    u.reset = d.reset;
    u.cameraNear = d.cameraNear;
    u.cameraFar = d.cameraFar;
    u.cameraFovAngleVertical = d.fovY;
    u.viewSpaceToMetersFactor = 1.0F; // one Minecraft block = one metre
    u.flags = (d.flags & DISPATCH_DEBUG_VIEW) ? FFX_UPSCALE_FLAG_DRAW_DEBUG_VIEW : 0;
    ffxReturnCode_t r = s->Dispatch(&s->context, &u.header);
    if (r != FFX_API_RETURN_OK) {
        err = "ffxDispatch(upscale) failed: " + code(r);
        return false;
    }
    return true;
}

bool renderSize(State *s, VkPhysicalDevice pd, VkDevice dev, uint32_t outW, uint32_t outH, uint32_t quality, uint32_t &w, uint32_t &h) {
    if (!s) return false;
    Backend backend;
    ffxQueryDescUpscaleGetRenderResolutionFromQualityMode q{};
    q.header.type = FFX_API_QUERY_DESC_TYPE_UPSCALE_GETRENDERRESOLUTIONFROMQUALITYMODE;
    q.displayWidth = outW;
    q.displayHeight = outH;
    q.qualityMode = quality;
    q.pOutRenderWidth = &w;
    q.pOutRenderHeight = &h;
    // With a context the query goes to its provider; without one the backend struct routes it to a device provider.
    if (s->context) return s->Query(&s->context, &q.header) == FFX_API_RETURN_OK && w && h;
    q.header.pNext = backend.header(s, dev, pd);
    return s->Query(nullptr, &q.header) == FFX_API_RETURN_OK && w && h;
}

std::string takeMessages() {
    std::lock_guard<std::mutex> l(g_msgLock);
    std::string m;
    m.swap(g_messages);
    return m;
}

} // namespace fsr
