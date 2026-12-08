// NH Upscale native bridge (Windows x64 and Linux x86_64).
//
// A private Vulkan device on the same GPU as the game's OpenGL context, images and semaphores shared
// between the two APIs, and (from Phase 4) NVIDIA NGX / DLSS on top. Structure follows Amplio
// (github.com/Z1xus/amplio, MIT) with two differences:
//   1. Java talks to this DLL through plain JNI (the mod compiles against LWJGL 2, which has no
//      EXT_memory_object bindings).
//   2. The OpenGL side of the sharing (memory import, textures, framebuffers, semaphore signal/wait)
//      is done here with direct-state-access calls that never change a binding, so Angelica's GL
//      state tracker (GLSM) never sees its cached bindings go stale. Java only binds the resulting
//      framebuffers through normal (GLSM-redirected) calls.
//
// Every entry point must be called on the game's render thread (the GL context is current there).

#include <jni.h>

#ifdef _WIN32
#include <windows.h>
#include <vulkan/vulkan.h>
#include <vulkan/vulkan_win32.h>
#define GLAPIENTRY WINAPI
#else
#include <dlfcn.h>
#include <pthread.h>
#include <unistd.h>
#include <vulkan/vulkan.h>
#define GLAPIENTRY
#endif

#ifdef _WIN32
#include <ffx_api/ffx_api.h>
#include <ffx_api/ffx_framegeneration.h>
#include <ffx_api/vk/ffx_api_vk.h>
#include <ffx_api/ffx_api_loader.h>
#endif
#include <nvsdk_ngx_helpers.h>
#include <nvsdk_ngx_helpers_vk.h>
#include "fsr_upscaler.h"

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <deque>
#include <mutex>
#include <thread>
#include <cstdio>
#include <type_traits>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

namespace {

// ------------------------------------------------------------------ OpenGL entry points (loaded at runtime)

using GLenum = unsigned int;
using GLuint = unsigned int;
using GLint = int;
using GLsizei = int;
using GLubyte = unsigned char;
using GLuint64 = unsigned long long;

constexpr GLenum GL_VERSION_ = 0x1F02, GL_RENDERER_ = 0x1F01, GL_EXTENSIONS_ = 0x1F03, GL_NUM_EXTENSIONS = 0x821D;
constexpr GLenum GL_MAJOR_VERSION = 0x821B, GL_MINOR_VERSION = 0x821C;
constexpr GLenum GL_DEVICE_UUID_EXT = 0x9597, GL_DEDICATED_MEMORY_OBJECT_EXT = 0x9581;
constexpr GLenum GL_HANDLE_TYPE_OPAQUE_WIN32_EXT = 0x9587, GL_HANDLE_TYPE_OPAQUE_FD_EXT = 0x9586, GL_LAYOUT_GENERAL_EXT = 0x958D;
constexpr GLenum GL_TEXTURE_2D_ = 0x0DE1, GL_TEXTURE_MIN_FILTER_ = 0x2801, GL_TEXTURE_MAG_FILTER_ = 0x2800, GL_NEAREST_ = 0x2600;
constexpr GLenum GL_TEXTURE_WRAP_S_ = 0x2802, GL_TEXTURE_WRAP_T_ = 0x2803, GL_CLAMP_TO_EDGE_ = 0x812F;
constexpr GLenum GL_RGBA8_ = 0x8058, GL_R32F_ = 0x822E, GL_RG16F_ = 0x822F;
constexpr GLenum GL_FRAMEBUFFER_ = 0x8D40, GL_FRAMEBUFFER_COMPLETE_ = 0x8CD5, GL_COLOR_ATTACHMENT0_ = 0x8CE0;

#define GLFN(ret, name, ...) using PFN_##name = ret(GLAPIENTRY *)(__VA_ARGS__); PFN_##name name = nullptr;
struct Gl {
    GLFN(const GLubyte *, glGetString, GLenum)
    GLFN(const GLubyte *, glGetStringi, GLenum, GLuint)
    GLFN(void, glGetIntegerv, GLenum, GLint *)
    GLFN(GLenum, glGetError, void)
    GLFN(void, glFlush, void)
    GLFN(void, glFinish, void)
    GLFN(void, glDeleteTextures, GLsizei, const GLuint *)
    GLFN(void, glGetUnsignedBytei_vEXT, GLenum, GLuint, GLubyte *)
    GLFN(void, glCreateMemoryObjectsEXT, GLsizei, GLuint *)
    GLFN(void, glDeleteMemoryObjectsEXT, GLsizei, const GLuint *)
    GLFN(void, glMemoryObjectParameterivEXT, GLuint, GLenum, const GLint *)
    GLFN(void, glImportMemoryWin32HandleEXT, GLuint, GLuint64, GLenum, void *)
    GLFN(void, glImportMemoryFdEXT, GLuint, GLuint64, GLenum, GLint)
    GLFN(void, glTextureStorageMem2DEXT, GLuint, GLsizei, GLenum, GLsizei, GLsizei, GLuint, GLuint64)
    GLFN(void, glGenSemaphoresEXT, GLsizei, GLuint *)
    GLFN(void, glDeleteSemaphoresEXT, GLsizei, const GLuint *)
    GLFN(void, glImportSemaphoreWin32HandleEXT, GLuint, GLenum, void *)
    GLFN(void, glImportSemaphoreFdEXT, GLuint, GLenum, GLint)
    GLFN(void, glSignalSemaphoreEXT, GLuint, GLuint, const GLuint *, GLuint, const GLuint *, const GLenum *)
    GLFN(void, glWaitSemaphoreEXT, GLuint, GLuint, const GLuint *, GLuint, const GLuint *, const GLenum *)
    GLFN(void, glCreateTextures, GLenum, GLsizei, GLuint *)
    GLFN(void, glTextureParameteri, GLuint, GLenum, GLint)
    GLFN(void, glCreateFramebuffers, GLsizei, GLuint *)
    GLFN(void, glDeleteFramebuffers, GLsizei, const GLuint *)
    GLFN(void, glNamedFramebufferTexture, GLuint, GLenum, GLuint, GLint)
    GLFN(void, glNamedFramebufferDrawBuffers, GLuint, GLsizei, const GLenum *)
    GLFN(GLenum, glCheckNamedFramebufferStatus, GLuint, GLenum)
    GLFN(void, glBlitNamedFramebuffer, GLuint, GLuint, GLint, GLint, GLint, GLint, GLint, GLint, GLint, GLint, GLuint, GLenum)
};
#undef GLFN

#ifdef _WIN32
void *glProc(const char *name) {
    void *p = reinterpret_cast<void *>(wglGetProcAddress(name));
    auto v = reinterpret_cast<intptr_t>(p);
    if (v == 0 || v == 1 || v == 2 || v == 3 || v == -1) {
        static HMODULE gl = LoadLibraryA("opengl32.dll");
        p = reinterpret_cast<void *>(GetProcAddress(gl, name));
    }
    return p;
}
#else
// The game's context is GLX (X11 / XWayland) or EGL (native Wayland). Use whichever one is current.
void *glProc(const char *name) {
    using GetProc = void *(*)(const char *);
    using GetCtx = void *(*)();
    static void *egl = dlopen("libEGL.so.1", RTLD_NOW | RTLD_NOLOAD);
    if (egl) {
        auto cur = reinterpret_cast<GetCtx>(dlsym(egl, "eglGetCurrentContext"));
        auto gp = reinterpret_cast<GetProc>(dlsym(egl, "eglGetProcAddress"));
        if (cur && gp && cur()) return gp(name);
    }
    static void *glx = [] {
        void *h = dlopen("libGLX.so.0", RTLD_NOW | RTLD_NOLOAD);
        if (!h) h = dlopen("libGL.so.1", RTLD_NOW | RTLD_NOLOAD);
        if (!h) h = dlopen("libGL.so.1", RTLD_NOW);
        return h;
    }();
    if (glx) {
        auto gp = reinterpret_cast<GetProc>(dlsym(glx, "glXGetProcAddressARB"));
        if (gp) return gp(name);
    }
    return dlsym(RTLD_DEFAULT, name);
}
#endif

// ------------------------------------------------------------------ shared state

#ifdef _WIN32
constexpr VkExternalMemoryHandleTypeFlagBits MEMORY_HANDLE = VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT;
constexpr VkExternalSemaphoreHandleTypeFlagBits SEMAPHORE_HANDLE = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_WIN32_BIT;
#else
constexpr VkExternalMemoryHandleTypeFlagBits MEMORY_HANDLE = VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT;
constexpr VkExternalSemaphoreHandleTypeFlagBits SEMAPHORE_HANDLE = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_FD_BIT;
#endif
constexpr const char *PROJECT_ID = "2b8e6c41-7d3a-4f95-b0e2-9a1c5d7f3e60"; // self-generated, CUSTOM engine
constexpr int FRAMES = 3;
enum Image { COLOR, DEPTH, MOTION, OUTPUT, IMAGE_COUNT };
constexpr std::array<VkFormat, IMAGE_COUNT> VK_FORMATS = {VK_FORMAT_R8G8B8A8_UNORM, VK_FORMAT_R32_SFLOAT, VK_FORMAT_R16G16_SFLOAT, VK_FORMAT_R8G8B8A8_UNORM};
constexpr std::array<GLenum, IMAGE_COUNT> GL_FORMATS = {GL_RGBA8_, GL_R32F_, GL_RG16F_, GL_RGBA8_};

struct SharedImage {
    VkImage image = VK_NULL_HANDLE;
    VkDeviceMemory memory = VK_NULL_HANDLE;
    VkImageView view = VK_NULL_HANDLE;
    NVSDK_NGX_Resource_VK resource{};
    GLuint glMemory = 0, glTexture = 0;
};

struct Targets {
    std::array<SharedImage, IMAGE_COUNT> images{};
    VkSemaphore vkGlReady = VK_NULL_HANDLE, vkVkReady = VK_NULL_HANDLE;
    GLuint glGlReady = 0, glVkReady = 0;
    GLuint prepareFbo = 0, outputFbo = 0;
    uint32_t renderWidth = 0, renderHeight = 0, outputWidth = 0, outputHeight = 0;
    NVSDK_NGX_Handle *dlss = nullptr;
    // NGX's dynamic render-size range for the tier the feature was created with (0 = unknown, no lower guard).
    uint32_t dlssMinW = 0, dlssMinH = 0, dlssMaxW = 0, dlssMaxH = 0;
    uint64_t subrectClamps = 0;
};

struct Context {
    std::string error, ngxStatus = "not initialised", info;
    Gl gl;
    VkInstance instance = VK_NULL_HANDLE;
    VkPhysicalDevice physicalDevice = VK_NULL_HANDLE;
    VkDevice device = VK_NULL_HANDLE;
    VkQueue queue = VK_NULL_HANDLE;
    uint32_t queueFamily = 0;
    // [0] = queue; [1..4] spare queues for FSR's frame-generation swapchain (legacy present: game=[0], async=[1],
    // present=[2], acquire=[3]; threaded present: game=[1] .. acquire=[4], so the render thread keeps [0] to itself).
    std::array<VkQueue, 6> queues{};
    uint32_t queueCount = 1;
    // A compute-only queue family (true async compute next to the graphics engine), UINT32_MAX if none.
    VkQueue computeQueue = VK_NULL_HANDLE;
    uint32_t computeFamily = UINT32_MAX;
    bool swapchainExt = false, surfaceExt = false;
    struct Presenter *presenter = nullptr;
    VkCommandPool pool = VK_NULL_HANDLE;
    std::array<VkCommandBuffer, FRAMES> commands{};
    std::array<VkFence, FRAMES> fences{};
    uint64_t frame = 0;
    bool ngx = false;
    NVSDK_NGX_Parameter *parameters = nullptr;
    Targets targets;
    std::wstring dataPath;
    uint32_t vendorId = 0, instanceApi = VK_API_VERSION_1_2;
    fsr::State *fsr = nullptr;
    std::string fsrStatus = "not loaded", fsrInfo;
#ifdef _WIN32
    PFN_vkGetMemoryWin32HandleKHR getMemoryHandle = nullptr;
    PFN_vkGetSemaphoreWin32HandleKHR getSemaphoreHandle = nullptr;
#else
    PFN_vkGetMemoryFdKHR getMemoryHandle = nullptr;
    PFN_vkGetSemaphoreFdKHR getSemaphoreHandle = nullptr;
#endif
};

// Set by Java (presentSupport) BEFORE create: enable the Vulkan surface/swapchain extensions, the extra queues and
// features that presentation / FSR frame generation need. False = the instance and device are exactly as before.
static bool g_presentSupport = false;
// Set by Java BEFORE create when the FSR upscaler backend will run: Vulkan 1.3 where available and every optional
// device feature the ML upscaler may use (cooperative matrix, float8, integer dot product, ...). False = the
// device is exactly the one DLSS always used.
static bool g_upscalerSupport = false;

// Threaded presentation: wait until the present thread is idle before the render thread waits for the device idle
// or rebuilds shared images (Vulkan queues are externally synchronised). No-op without a present thread.
void presenterQuiesce(Context *c);

bool fail(Context *c, const std::string &message) {
    c->error = message;
    return false;
}

std::string hex(unsigned v) {
    char b[16];
    std::snprintf(b, sizeof b, "0x%04X", v);
    return b;
}

// OpenGL keeps a sticky error flag that the game may have left set. Drain it before our calls,
// then check after each one so a failure names the exact call.
void glDrain(Context *c) {
    for (int i = 0; i < 64 && c->gl.glGetError() != 0; i++) {}
}

bool glStep(Context *c, const std::string &what) {
    GLenum e = c->gl.glGetError();
    return e == 0 || fail(c, what + " failed, glGetError " + hex(e));
}

bool vkOk(Context *c, VkResult r, const char *what) {
    return r == VK_SUCCESS || fail(c, std::string(what) + " failed with VkResult " + std::to_string(r));
}

template<class F>
void runOnLargeStack(F &&function) {
    // NGX init/shutdown need more than the JVM thread's 1 MB stack.
#ifdef _WIN32
    constexpr SIZE_T STACK = 16 << 20;
    HANDLE thread = CreateThread(nullptr, STACK, [](LPVOID f) -> DWORD { (*static_cast<std::remove_reference_t<F> *>(f))(); return 0; },
        &function, STACK_SIZE_PARAM_IS_A_RESERVATION, nullptr);
    WaitForSingleObject(thread, INFINITE);
    CloseHandle(thread);
#else
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setstacksize(&attr, 16 << 20);
    pthread_t thread;
    pthread_create(&thread, &attr, [](void *f) -> void * { (*static_cast<std::remove_reference_t<F> *>(f))(); return nullptr; }, &function);
    pthread_join(thread, nullptr);
    pthread_attr_destroy(&attr);
#endif
}

bool hasExtension(const std::vector<VkExtensionProperties> &list, const char *name) {
    for (const auto &e : list) {
        if (std::strcmp(e.extensionName, name) == 0) return true;
    }
    return false;
}

// ------------------------------------------------------------------ OpenGL side checks

bool loadGl(Context *c) {
    Gl &g = c->gl;
#define LOAD(name) g.name = reinterpret_cast<Gl::PFN_##name>(glProc(#name)); if (!g.name) return fail(c, "OpenGL function missing: " #name);
    LOAD(glGetString) LOAD(glGetStringi) LOAD(glGetIntegerv) LOAD(glGetError) LOAD(glFlush) LOAD(glFinish) LOAD(glDeleteTextures)
    LOAD(glGetUnsignedBytei_vEXT) LOAD(glCreateMemoryObjectsEXT) LOAD(glDeleteMemoryObjectsEXT) LOAD(glMemoryObjectParameterivEXT)
#ifdef _WIN32
    LOAD(glImportMemoryWin32HandleEXT) LOAD(glImportSemaphoreWin32HandleEXT)
#else
    LOAD(glImportMemoryFdEXT) LOAD(glImportSemaphoreFdEXT)
#endif
    LOAD(glTextureStorageMem2DEXT) LOAD(glGenSemaphoresEXT) LOAD(glDeleteSemaphoresEXT)
    LOAD(glSignalSemaphoreEXT) LOAD(glWaitSemaphoreEXT) LOAD(glCreateTextures)
    LOAD(glTextureParameteri) LOAD(glCreateFramebuffers) LOAD(glDeleteFramebuffers) LOAD(glNamedFramebufferTexture)
    LOAD(glNamedFramebufferDrawBuffers) LOAD(glCheckNamedFramebufferStatus) LOAD(glBlitNamedFramebuffer)
#undef LOAD
    GLint major = 0, minor = 0, count = 0;
    g.glGetIntegerv(GL_MAJOR_VERSION, &major);
    g.glGetIntegerv(GL_MINOR_VERSION, &minor);
    g.glGetIntegerv(GL_NUM_EXTENSIONS, &count);
    bool mem = false, sem = false, dsa = major > 4 || (major == 4 && minor >= 5);
    for (GLint i = 0; i < count; i++) {
        const char *e = reinterpret_cast<const char *>(g.glGetStringi(GL_EXTENSIONS_, i));
        if (!e) continue;
#ifdef _WIN32
        if (std::strcmp(e, "GL_EXT_memory_object_win32") == 0) mem = true;
        if (std::strcmp(e, "GL_EXT_semaphore_win32") == 0) sem = true;
#else
        if (std::strcmp(e, "GL_EXT_memory_object_fd") == 0) mem = true;
        if (std::strcmp(e, "GL_EXT_semaphore_fd") == 0) sem = true;
#endif
        if (std::strcmp(e, "GL_ARB_direct_state_access") == 0) dsa = true;
    }
    c->info = std::string("GL ") + std::to_string(major) + "." + std::to_string(minor) + " "
        + reinterpret_cast<const char *>(g.glGetString(GL_RENDERER_)) + " memory_object=" + (mem ? "yes" : "NO")
        + " semaphore=" + (sem ? "yes" : "NO") + " dsa=" + (dsa ? "yes" : "NO");
    if (!mem || !sem) return fail(c, "The OpenGL driver cannot share memory/semaphores with Vulkan (" + c->info + ")");
    if (!dsa) return fail(c, "OpenGL 4.5 direct state access is required (" + c->info + ")");
    return true;
}

// ------------------------------------------------------------------ Vulkan device

bool createInstance(Context *c) {
    unsigned int ic = 0, dc = 0;
    const char **ie = nullptr, **de = nullptr;
    NVSDK_NGX_VULKAN_RequiredExtensions(&ic, &ie, &dc, &de);
    uint32_t count = 0;
    vkEnumerateInstanceExtensionProperties(nullptr, &count, nullptr);
    std::vector<VkExtensionProperties> available(count);
    vkEnumerateInstanceExtensionProperties(nullptr, &count, available.data());
    std::vector<const char *> enabled;
    for (unsigned int i = 0; i < ic; i++) {
        if (hasExtension(available, ie[i])) enabled.push_back(ie[i]);
    }
#ifdef _WIN32
    // Presentation (Vulkan swapchain on the game window, frame generation).
    if (g_presentSupport && hasExtension(available, VK_KHR_SURFACE_EXTENSION_NAME) && hasExtension(available, VK_KHR_WIN32_SURFACE_EXTENSION_NAME)) {
        auto add = [&](const char *n) { for (const char *e : enabled) if (std::strcmp(e, n) == 0) return; enabled.push_back(n); };
        add(VK_KHR_SURFACE_EXTENSION_NAME);
        add(VK_KHR_WIN32_SURFACE_EXTENSION_NAME);
        c->surfaceExt = true;
    }
#endif
    // FSR upscaler: its runtime names its Vulkan objects through vkSetDebugUtilsObjectNameEXT and logged
    // "asked for an unavailable Vulkan function" on every create without this instance extension (QA 2026-12-01).
    // Enabling it only makes the entry point exist; no messenger is installed, so nothing else changes.
    if (g_upscalerSupport && hasExtension(available, VK_EXT_DEBUG_UTILS_EXTENSION_NAME)) {
        bool dup = false;
        for (const char *e : enabled) dup |= std::strcmp(e, VK_EXT_DEBUG_UTILS_EXTENSION_NAME) == 0;
        if (!dup) enabled.push_back(VK_EXT_DEBUG_UTILS_EXTENSION_NAME);
    }
    VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    app.pApplicationName = "NH Upscale";
    app.pEngineName = "Minecraft 1.7.10";
    app.apiVersion = VK_API_VERSION_1_2;
    if (g_upscalerSupport) {
        uint32_t loader = VK_API_VERSION_1_0;
        auto enumerate = reinterpret_cast<PFN_vkEnumerateInstanceVersion>(vkGetInstanceProcAddr(nullptr, "vkEnumerateInstanceVersion"));
        if (enumerate) enumerate(&loader);
        if (loader >= VK_API_VERSION_1_3) app.apiVersion = VK_API_VERSION_1_3;
    }
    c->instanceApi = app.apiVersion;
    VkInstanceCreateInfo info{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    info.pApplicationInfo = &app;
    info.enabledExtensionCount = static_cast<uint32_t>(enabled.size());
    info.ppEnabledExtensionNames = enabled.data();
    return vkOk(c, vkCreateInstance(&info, nullptr, &c->instance), "vkCreateInstance");
}

bool pickDevice(Context *c, const uint8_t *uuid) {
    uint32_t count = 0;
    vkEnumeratePhysicalDevices(c->instance, &count, nullptr);
    std::vector<VkPhysicalDevice> devices(count);
    vkEnumeratePhysicalDevices(c->instance, &count, devices.data());
    for (VkPhysicalDevice d : devices) {
        VkPhysicalDeviceIDProperties id{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ID_PROPERTIES};
        VkPhysicalDeviceProperties2 p{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2};
        p.pNext = &id;
        vkGetPhysicalDeviceProperties2(d, &p);
        if (std::memcmp(id.deviceUUID, uuid, VK_UUID_SIZE) == 0) {
            c->physicalDevice = d;
            c->vendorId = p.properties.vendorID;
            c->info += std::string(" | Vulkan device ") + p.properties.deviceName + " vendor " + hex(p.properties.vendorID) + " (UUID matches GL)";
            return true;
        }
    }
    return fail(c, "No Vulkan device has the OpenGL device's UUID (" + std::to_string(count) + " devices checked)");
}

bool createDevice(Context *c) {
    uint32_t fc = 0;
    vkGetPhysicalDeviceQueueFamilyProperties(c->physicalDevice, &fc, nullptr);
    std::vector<VkQueueFamilyProperties> families(fc);
    vkGetPhysicalDeviceQueueFamilyProperties(c->physicalDevice, &fc, families.data());
    bool found = false;
    for (uint32_t i = 0; i < fc && !found; i++) {
        if ((families[i].queueFlags & (VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT)) == (VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT)) {
            c->queueFamily = i;
            found = true;
        }
    }
    if (!found) return fail(c, "No graphics+compute queue family");

    unsigned int ic = 0, dc = 0;
    const char **ie = nullptr, **de = nullptr;
    NVSDK_NGX_VULKAN_RequiredExtensions(&ic, &ie, &dc, &de);
    uint32_t count = 0;
    vkEnumerateDeviceExtensionProperties(c->physicalDevice, nullptr, &count, nullptr);
    std::vector<VkExtensionProperties> available(count);
    vkEnumerateDeviceExtensionProperties(c->physicalDevice, nullptr, &count, available.data());
#ifdef _WIN32
    std::vector<const char *> enabled = {VK_KHR_EXTERNAL_MEMORY_WIN32_EXTENSION_NAME, VK_KHR_EXTERNAL_SEMAPHORE_WIN32_EXTENSION_NAME};
#else
    std::vector<const char *> enabled = {VK_KHR_EXTERNAL_MEMORY_FD_EXTENSION_NAME, VK_KHR_EXTERNAL_SEMAPHORE_FD_EXTENSION_NAME};
#endif
    for (const char *n : enabled) {
        if (!hasExtension(available, n)) return fail(c, std::string("Missing Vulkan device extension ") + n);
    }
    for (unsigned int i = 0; i < dc; i++) {
        bool dup = false;
        for (const char *n : enabled) dup |= std::strcmp(n, de[i]) == 0;
        if (!dup && hasExtension(available, de[i])) enabled.push_back(de[i]);
    }

    // Optional extras for presentation / FSR frame generation (used only if present).
    auto addOpt = [&](const char *n) {
        for (const char *e : enabled) if (std::strcmp(e, n) == 0) return true;
        if (!hasExtension(available, n)) return false;
        enabled.push_back(n);
        return true;
    };
    c->swapchainExt = g_presentSupport && c->surfaceExt && addOpt(VK_KHR_SWAPCHAIN_EXTENSION_NAME);
    bool subgroupCtl = g_presentSupport && addOpt(VK_EXT_SUBGROUP_SIZE_CONTROL_EXTENSION_NAME);
    bool sync2 = g_presentSupport && addOpt(VK_KHR_SYNCHRONIZATION_2_EXTENSION_NAME);
    if (g_presentSupport) {
        // FidelityFX's backend loads the KHR-suffixed entry points by name.
        addOpt(VK_KHR_GET_MEMORY_REQUIREMENTS_2_EXTENSION_NAME);
        addOpt(VK_KHR_DEDICATED_ALLOCATION_EXTENSION_NAME);
    }

    c->queueCount = g_presentSupport ? std::min<uint32_t>(5, families[c->queueFamily].queueCount) : 1;
    float priority[6] = {1.0F, 1.0F, 1.0F, 1.0F, 1.0F, 1.0F};
    std::array<VkDeviceQueueCreateInfo, 2> qs{};
    VkDeviceQueueCreateInfo &q = qs[0];
    q.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
    q.queueFamilyIndex = c->queueFamily;
    q.queueCount = c->queueCount;
    q.pQueuePriorities = priority;
    uint32_t queueInfos = 1;
    if (g_presentSupport) {
        for (uint32_t i = 0; i < fc; i++) {
            if ((families[i].queueFlags & VK_QUEUE_COMPUTE_BIT) && !(families[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) && families[i].queueCount > 0) {
                c->computeFamily = i;
                qs[1].sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
                qs[1].queueFamilyIndex = i;
                qs[1].queueCount = 1;
                qs[1].pQueuePriorities = priority;
                queueInfos = 2;
                break;
            }
        }
    }
    VkPhysicalDeviceVulkan12Features s12{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES};
    VkPhysicalDeviceSubgroupSizeControlFeaturesEXT ssc{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_SIZE_CONTROL_FEATURES_EXT};
    VkPhysicalDeviceSynchronization2FeaturesKHR ss2{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SYNCHRONIZATION_2_FEATURES_KHR};
    s12.pNext = &ssc;
    ssc.pNext = &ss2;
    VkPhysicalDeviceFeatures2 sf{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2};
    sf.pNext = &s12;
    vkGetPhysicalDeviceFeatures2(c->physicalDevice, &sf);
    VkPhysicalDeviceVulkan12Features f12{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES};
    // Asked for unconditionally before; now only when the device has it (every NVIDIA/AMD Vulkan 1.2 driver does,
    // so nothing changes there - but enabling an unsupported feature would fail vkCreateDevice elsewhere).
    f12.bufferDeviceAddress = s12.bufferDeviceAddress;
    if (g_presentSupport) {
        f12.timelineSemaphore = s12.timelineSemaphore;
        f12.shaderFloat16 = s12.shaderFloat16;
    }
    VkPhysicalDeviceSubgroupSizeControlFeaturesEXT fsc{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_SIZE_CONTROL_FEATURES_EXT};
    fsc.subgroupSizeControl = ssc.subgroupSizeControl;
    fsc.computeFullSubgroups = ssc.computeFullSubgroups;
    VkPhysicalDeviceSynchronization2FeaturesKHR fs2{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SYNCHRONIZATION_2_FEATURES_KHR};
    fs2.synchronization2 = ss2.synchronization2;
    void **tail = &f12.pNext;
    if (subgroupCtl) { *tail = &fsc; tail = &fsc.pNext; }
    if (sync2) { *tail = &fs2; tail = &fs2.pNext; }
    VkDeviceCreateInfo info{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
    info.pNext = &f12;

    // FSR upscaler: enable every feature the device has in the core 1.1/1.2/1.3 sets plus the optional extensions
    // the ML upscaler may use. The DLSS device above is untouched when this is off.
    VkPhysicalDeviceFeatures2 uf{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2};
    VkPhysicalDeviceVulkan11Features u11{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_FEATURES};
    VkPhysicalDeviceVulkan12Features u12{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES};
    VkPhysicalDeviceVulkan13Features u13{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES};
    VkPhysicalDeviceCooperativeMatrixFeaturesKHR uCoop{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_COOPERATIVE_MATRIX_FEATURES_KHR};
#ifdef VK_EXT_shader_float8
    VkPhysicalDeviceShaderFloat8FeaturesEXT uF8{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_FLOAT8_FEATURES_EXT};
#endif
    VkPhysicalDeviceComputeShaderDerivativesFeaturesKHR uDeriv{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_COMPUTE_SHADER_DERIVATIVES_FEATURES_KHR};
    VkPhysicalDeviceShaderImageAtomicInt64FeaturesEXT uAtom{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_IMAGE_ATOMIC_INT64_FEATURES_EXT};
    VkPhysicalDeviceSubgroupSizeControlFeaturesEXT uSsc{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_SIZE_CONTROL_FEATURES_EXT};
    VkPhysicalDeviceShaderIntegerDotProductFeaturesKHR uDot{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_INTEGER_DOT_PRODUCT_FEATURES_KHR};
    VkPhysicalDeviceMaintenance4FeaturesKHR uM4{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MAINTENANCE_4_FEATURES_KHR};
    VkPhysicalDeviceShaderDemoteToHelperInvocationFeaturesEXT uDemote{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_DEMOTE_TO_HELPER_INVOCATION_FEATURES_EXT};
    VkPhysicalDeviceSynchronization2FeaturesKHR uSync2{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SYNCHRONIZATION_2_FEATURES_KHR};
    if (g_upscalerSupport) {
        VkPhysicalDeviceProperties dp;
        vkGetPhysicalDeviceProperties(c->physicalDevice, &dp);
        bool v13 = c->instanceApi >= VK_API_VERSION_1_3 && dp.apiVersion >= VK_API_VERSION_1_3;
        addOpt(VK_KHR_GET_MEMORY_REQUIREMENTS_2_EXTENSION_NAME);
        addOpt(VK_KHR_DEDICATED_ALLOCATION_EXTENSION_NAME);
        std::string exts;
        void **t = &uf.pNext;
        auto chain = [&](void *s, void **next) { *t = s; t = next; };
        chain(&u11, &u11.pNext);
        chain(&u12, &u12.pNext);
        if (v13) chain(&u13, &u13.pNext);
        auto opt = [&](const char *n, void *s, void **next) {
            if (!addOpt(n)) return;
            exts += std::string(" ") + n;
            if (s) chain(s, next);
        };
        opt(VK_KHR_COOPERATIVE_MATRIX_EXTENSION_NAME, &uCoop, &uCoop.pNext);
#ifdef VK_EXT_shader_float8
        opt(VK_EXT_SHADER_FLOAT8_EXTENSION_NAME, &uF8, &uF8.pNext);
#endif
        opt(VK_KHR_COMPUTE_SHADER_DERIVATIVES_EXTENSION_NAME, &uDeriv, &uDeriv.pNext);
        opt(VK_EXT_SHADER_IMAGE_ATOMIC_INT64_EXTENSION_NAME, &uAtom, &uAtom.pNext);
        if (!v13) {
            // Promoted to core 1.3: as extensions on a 1.2 device.
            opt(VK_EXT_SUBGROUP_SIZE_CONTROL_EXTENSION_NAME, &uSsc, &uSsc.pNext);
            opt(VK_KHR_SHADER_INTEGER_DOT_PRODUCT_EXTENSION_NAME, &uDot, &uDot.pNext);
            opt(VK_KHR_MAINTENANCE_4_EXTENSION_NAME, &uM4, &uM4.pNext);
            opt(VK_EXT_SHADER_DEMOTE_TO_HELPER_INVOCATION_EXTENSION_NAME, &uDemote, &uDemote.pNext);
            opt(VK_KHR_SYNCHRONIZATION_2_EXTENSION_NAME, &uSync2, &uSync2.pNext);
        }
        vkGetPhysicalDeviceFeatures2(c->physicalDevice, &uf); // fills every struct with what is supported
        uf.features.robustBufferAccess = VK_FALSE;            // costs speed, nothing needs it
        u12.bufferDeviceAddressCaptureReplay = VK_FALSE;
        u12.bufferDeviceAddressMultiDevice = VK_FALSE;
        if (v13) u13.robustImageAccess = VK_FALSE;
        info.pNext = &uf;
        c->info += std::string(" | upscaler support: Vulkan ") + (v13 ? "1.3" : "1.2") + " extras:" + (exts.empty() ? " none" : exts)
            + " fp16=" + (u12.shaderFloat16 ? "yes" : "no") + " int8=" + (u12.shaderInt8 ? "yes" : "no")
            + " coopMatrix=" + (uCoop.cooperativeMatrix ? "yes" : "no");
    }
    info.queueCreateInfoCount = queueInfos;
    info.pQueueCreateInfos = qs.data();
    info.enabledExtensionCount = static_cast<uint32_t>(enabled.size());
    info.ppEnabledExtensionNames = enabled.data();
    if (!vkOk(c, vkCreateDevice(c->physicalDevice, &info, nullptr, &c->device), "vkCreateDevice")) return false;

    vkGetDeviceQueue(c->device, c->queueFamily, 0, &c->queue);
    for (uint32_t i = 0; i < c->queueCount; i++) vkGetDeviceQueue(c->device, c->queueFamily, i, &c->queues[i]);
    if (c->computeFamily != UINT32_MAX) vkGetDeviceQueue(c->device, c->computeFamily, 0, &c->computeQueue);
    if (g_presentSupport)
        c->info += " | present support: queues=" + std::to_string(c->queueCount) + " computeFamily="
            + (c->computeFamily == UINT32_MAX ? std::string("none") : std::to_string(c->computeFamily)) + " swapchain=" + (c->swapchainExt ? "yes" : "NO")
            + " sync2=" + (sync2 ? "yes" : "no") + " subgroupCtl=" + (subgroupCtl ? "yes" : "no");
#ifdef _WIN32
    c->getMemoryHandle = reinterpret_cast<PFN_vkGetMemoryWin32HandleKHR>(vkGetDeviceProcAddr(c->device, "vkGetMemoryWin32HandleKHR"));
    c->getSemaphoreHandle = reinterpret_cast<PFN_vkGetSemaphoreWin32HandleKHR>(vkGetDeviceProcAddr(c->device, "vkGetSemaphoreWin32HandleKHR"));
#else
    c->getMemoryHandle = reinterpret_cast<PFN_vkGetMemoryFdKHR>(vkGetDeviceProcAddr(c->device, "vkGetMemoryFdKHR"));
    c->getSemaphoreHandle = reinterpret_cast<PFN_vkGetSemaphoreFdKHR>(vkGetDeviceProcAddr(c->device, "vkGetSemaphoreFdKHR"));
#endif
    if (!c->getMemoryHandle || !c->getSemaphoreHandle) return fail(c, "external handle export functions missing");

    VkCommandPoolCreateInfo pi{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    pi.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    pi.queueFamilyIndex = c->queueFamily;
    if (!vkOk(c, vkCreateCommandPool(c->device, &pi, nullptr, &c->pool), "vkCreateCommandPool")) return false;
    VkCommandBufferAllocateInfo ai{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    ai.commandPool = c->pool;
    ai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    ai.commandBufferCount = FRAMES;
    if (!vkOk(c, vkAllocateCommandBuffers(c->device, &ai, c->commands.data()), "vkAllocateCommandBuffers")) return false;
    VkFenceCreateInfo fi{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    fi.flags = VK_FENCE_CREATE_SIGNALED_BIT;
    for (VkFence &f : c->fences) {
        if (!vkOk(c, vkCreateFence(c->device, &fi, nullptr, &f), "vkCreateFence")) return false;
    }
    return true;
}

void initNgx(Context *c) {
    const wchar_t *paths[] = {c->dataPath.c_str()};
    NVSDK_NGX_FeatureCommonInfo common{};
    common.PathListInfo.Path = paths;
    common.PathListInfo.Length = 1;
    common.LoggingInfo.MinimumLoggingLevel = NVSDK_NGX_LOGGING_LEVEL_OFF;
    NVSDK_NGX_Result r = NVSDK_NGX_VULKAN_Init_with_ProjectID(PROJECT_ID, NVSDK_NGX_ENGINE_TYPE_CUSTOM, "1.7.10", c->dataPath.c_str(),
        c->instance, c->physicalDevice, c->device, vkGetInstanceProcAddr, vkGetDeviceProcAddr, &common);
    if (NVSDK_NGX_FAILED(r)) {
        c->ngxStatus = "NGX init failed, result 0x" + [&] { char b[16]; std::snprintf(b, sizeof b, "%08X", static_cast<unsigned>(r)); return std::string(b); }();
        return;
    }
    c->ngx = true;
    if (NVSDK_NGX_FAILED(NVSDK_NGX_VULKAN_GetCapabilityParameters(&c->parameters))) {
        c->ngxStatus = "NGX capability query failed";
        return;
    }
    int available = 0, needsDriver = 0, initResult = 0;
    unsigned int minMajor = 0, minMinor = 0;
    NVSDK_NGX_Parameter_GetI(c->parameters, NVSDK_NGX_Parameter_SuperSampling_Available, &available);
    NVSDK_NGX_Parameter_GetI(c->parameters, NVSDK_NGX_Parameter_SuperSampling_NeedsUpdatedDriver, &needsDriver);
    NVSDK_NGX_Parameter_GetUI(c->parameters, NVSDK_NGX_Parameter_SuperSampling_MinDriverVersionMajor, &minMajor);
    NVSDK_NGX_Parameter_GetUI(c->parameters, NVSDK_NGX_Parameter_SuperSampling_MinDriverVersionMinor, &minMinor);
    NVSDK_NGX_Parameter_GetI(c->parameters, NVSDK_NGX_Parameter_SuperSampling_FeatureInitResult, &initResult);
    char b[160];
    std::snprintf(b, sizeof b, "DLSS available=%d needsNewerDriver=%d minDriver=%u.%u featureInit=0x%08X", available, needsDriver, minMajor, minMinor,
        static_cast<unsigned>(initResult));
    c->ngxStatus = b;
}

// ------------------------------------------------------------------ shared images

uint32_t hostVisibleType(Context *c, uint32_t bits) {
    VkPhysicalDeviceMemoryProperties p;
    vkGetPhysicalDeviceMemoryProperties(c->physicalDevice, &p);
    const VkMemoryPropertyFlags want = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
    for (uint32_t i = 0; i < p.memoryTypeCount; i++) {
        if ((bits & (1U << i)) && (p.memoryTypes[i].propertyFlags & want) == want) return i;
    }
    return UINT32_MAX;
}

uint32_t deviceLocalType(Context *c, uint32_t bits) {
    VkPhysicalDeviceMemoryProperties p;
    vkGetPhysicalDeviceMemoryProperties(c->physicalDevice, &p);
    for (uint32_t i = 0; i < p.memoryTypeCount; i++) {
        if ((bits & (1U << i)) && (p.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)) return i;
    }
    return UINT32_MAX;
}

bool createShared(Context *c, SharedImage &s, int index, uint32_t w, uint32_t h) {
    VkExternalMemoryImageCreateInfo ext{VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO};
    ext.handleTypes = MEMORY_HANDLE;
    VkImageCreateInfo ii{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    ii.pNext = &ext;
    ii.imageType = VK_IMAGE_TYPE_2D;
    ii.format = VK_FORMATS[index];
    ii.extent = {w, h, 1};
    ii.mipLevels = 1;
    ii.arrayLayers = 1;
    ii.samples = VK_SAMPLE_COUNT_1_BIT;
    ii.tiling = VK_IMAGE_TILING_OPTIMAL;
    ii.usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT
        | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    ii.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    ii.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    if (!vkOk(c, vkCreateImage(c->device, &ii, nullptr, &s.image), "vkCreateImage")) return false;

    VkMemoryRequirements req;
    vkGetImageMemoryRequirements(c->device, s.image, &req);
    VkMemoryDedicatedAllocateInfo ded{VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO};
    ded.image = s.image;
    VkExportMemoryAllocateInfo exp{VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO};
    exp.pNext = &ded;
    exp.handleTypes = MEMORY_HANDLE;
    VkMemoryAllocateInfo ma{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    ma.pNext = &exp;
    ma.allocationSize = req.size;
    ma.memoryTypeIndex = deviceLocalType(c, req.memoryTypeBits);
    if (ma.memoryTypeIndex == UINT32_MAX) return fail(c, "No device-local memory type");
    if (!vkOk(c, vkAllocateMemory(c->device, &ma, nullptr, &s.memory), "vkAllocateMemory")) return false;
    if (!vkOk(c, vkBindImageMemory(c->device, s.image, s.memory, 0), "vkBindImageMemory")) return false;

    VkImageViewCreateInfo vi{VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO};
    vi.image = s.image;
    vi.viewType = VK_IMAGE_VIEW_TYPE_2D;
    vi.format = VK_FORMATS[index];
    vi.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    if (!vkOk(c, vkCreateImageView(c->device, &vi, nullptr, &s.view), "vkCreateImageView")) return false;
    s.resource = NVSDK_NGX_Create_ImageView_Resource_VK(s.view, s.image, vi.subresourceRange, VK_FORMATS[index], w, h, index == OUTPUT);

#ifdef _WIN32
    VkMemoryGetWin32HandleInfoKHR hi{VK_STRUCTURE_TYPE_MEMORY_GET_WIN32_HANDLE_INFO_KHR};
    hi.memory = s.memory;
    hi.handleType = MEMORY_HANDLE;
    HANDLE handle = nullptr;
    if (!vkOk(c, c->getMemoryHandle(c->device, &hi, &handle), "vkGetMemoryWin32HandleKHR")) return false;
#else
    VkMemoryGetFdInfoKHR hi{VK_STRUCTURE_TYPE_MEMORY_GET_FD_INFO_KHR};
    hi.memory = s.memory;
    hi.handleType = MEMORY_HANDLE;
    int handle = -1;
    if (!vkOk(c, c->getMemoryHandle(c->device, &hi, &handle), "vkGetMemoryFdKHR")) return false;
#endif

    // OpenGL import: dedicated flag BEFORE import, then texture storage on the memory (DSA, no binding).
    Gl &g = c->gl;
    const std::string img = "image " + std::to_string(index) + " (" + std::to_string(w) + "x" + std::to_string(h) + ", "
        + std::to_string(req.size) + " bytes): ";
    glDrain(c);
    g.glCreateMemoryObjectsEXT(1, &s.glMemory);
    bool ok = glStep(c, img + "glCreateMemoryObjectsEXT");
    GLint dedicated = 1;
    if (ok) {
        g.glMemoryObjectParameterivEXT(s.glMemory, GL_DEDICATED_MEMORY_OBJECT_EXT, &dedicated);
        ok = glStep(c, img + "glMemoryObjectParameterivEXT(DEDICATED)");
    }
#ifdef _WIN32
    if (ok) {
        g.glImportMemoryWin32HandleEXT(s.glMemory, req.size, GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, handle);
        ok = glStep(c, img + "glImportMemoryWin32HandleEXT");
    }
    CloseHandle(handle); // GL keeps its own reference to the memory after import
#else
    if (ok) {
        g.glImportMemoryFdEXT(s.glMemory, req.size, GL_HANDLE_TYPE_OPAQUE_FD_EXT, handle); // GL takes ownership of the fd
        ok = glStep(c, img + "glImportMemoryFdEXT");
    } else {
        close(handle);
    }
#endif
    if (ok) {
        g.glCreateTextures(GL_TEXTURE_2D_, 1, &s.glTexture);
        ok = glStep(c, img + "glCreateTextures");
    }
    if (ok) {
        g.glTextureStorageMem2DEXT(s.glTexture, 1, GL_FORMATS[index], static_cast<GLsizei>(w), static_cast<GLsizei>(h), s.glMemory, 0);
        ok = glStep(c, img + "glTextureStorageMem2DEXT");
    }
    if (ok) {
        g.glTextureParameteri(s.glTexture, GL_TEXTURE_MIN_FILTER_, GL_NEAREST_);
        g.glTextureParameteri(s.glTexture, GL_TEXTURE_MAG_FILTER_, GL_NEAREST_);
        g.glTextureParameteri(s.glTexture, GL_TEXTURE_WRAP_S_, GL_CLAMP_TO_EDGE_);
        g.glTextureParameteri(s.glTexture, GL_TEXTURE_WRAP_T_, GL_CLAMP_TO_EDGE_);
        ok = glStep(c, img + "glTextureParameteri");
    }
    return ok;
}

bool createSemaphore(Context *c, VkSemaphore &vk, GLuint &gl) {
    VkExportSemaphoreCreateInfo exp{VK_STRUCTURE_TYPE_EXPORT_SEMAPHORE_CREATE_INFO};
    exp.handleTypes = SEMAPHORE_HANDLE;
    VkSemaphoreCreateInfo si{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    si.pNext = &exp;
    if (!vkOk(c, vkCreateSemaphore(c->device, &si, nullptr, &vk), "vkCreateSemaphore")) return false;
#ifdef _WIN32
    VkSemaphoreGetWin32HandleInfoKHR hi{VK_STRUCTURE_TYPE_SEMAPHORE_GET_WIN32_HANDLE_INFO_KHR};
    hi.semaphore = vk;
    hi.handleType = SEMAPHORE_HANDLE;
    HANDLE handle = nullptr;
    if (!vkOk(c, c->getSemaphoreHandle(c->device, &hi, &handle), "vkGetSemaphoreWin32HandleKHR")) return false;
#else
    VkSemaphoreGetFdInfoKHR hi{VK_STRUCTURE_TYPE_SEMAPHORE_GET_FD_INFO_KHR};
    hi.semaphore = vk;
    hi.handleType = SEMAPHORE_HANDLE;
    int handle = -1;
    if (!vkOk(c, c->getSemaphoreHandle(c->device, &hi, &handle), "vkGetSemaphoreFdKHR")) return false;
#endif
    glDrain(c);
    c->gl.glGenSemaphoresEXT(1, &gl);
    bool ok = glStep(c, "glGenSemaphoresEXT");
#ifdef _WIN32
    if (ok) {
        c->gl.glImportSemaphoreWin32HandleEXT(gl, GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, handle);
        ok = glStep(c, "glImportSemaphoreWin32HandleEXT");
    }
    CloseHandle(handle);
#else
    if (ok) {
        c->gl.glImportSemaphoreFdEXT(gl, GL_HANDLE_TYPE_OPAQUE_FD_EXT, handle); // GL takes ownership of the fd
        ok = glStep(c, "glImportSemaphoreFdEXT");
    } else {
        close(handle);
    }
#endif
    return ok;
}

void destroyTargets(Context *c, Targets &t) {
    Gl &g = c->gl;
    if (t.dlss) {
        NVSDK_NGX_VULKAN_ReleaseFeature(t.dlss);
        t.dlss = nullptr;
    }
    if (t.prepareFbo) g.glDeleteFramebuffers(1, &t.prepareFbo);
    if (t.outputFbo) g.glDeleteFramebuffers(1, &t.outputFbo);
    if (t.glGlReady) g.glDeleteSemaphoresEXT(1, &t.glGlReady);
    if (t.glVkReady) g.glDeleteSemaphoresEXT(1, &t.glVkReady);
    for (SharedImage &s : t.images) {
        if (s.glTexture) g.glDeleteTextures(1, &s.glTexture);
        if (s.glMemory) g.glDeleteMemoryObjectsEXT(1, &s.glMemory);
        if (s.view) vkDestroyImageView(c->device, s.view, nullptr);
        if (s.image) vkDestroyImage(c->device, s.image, nullptr);
        if (s.memory) vkFreeMemory(c->device, s.memory, nullptr);
    }
    if (t.vkGlReady) vkDestroySemaphore(c->device, t.vkGlReady, nullptr);
    if (t.vkVkReady) vkDestroySemaphore(c->device, t.vkVkReady, nullptr);
    t = Targets{};
}

// Queue-family ownership transfer between OpenGL (external) and our queue. Layout stays GENERAL,
// which is what OpenGL announces in glSignal/WaitSemaphoreEXT.
void transfer(Context *c, VkCommandBuffer cmd, bool acquire) {
    std::array<VkImageMemoryBarrier, IMAGE_COUNT> b{};
    for (int i = 0; i < IMAGE_COUNT; i++) {
        b[i].sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
        b[i].srcAccessMask = acquire ? 0 : VK_ACCESS_MEMORY_WRITE_BIT;
        b[i].dstAccessMask = acquire ? VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT : 0;
        b[i].oldLayout = VK_IMAGE_LAYOUT_GENERAL;
        b[i].newLayout = VK_IMAGE_LAYOUT_GENERAL;
        b[i].srcQueueFamilyIndex = acquire ? VK_QUEUE_FAMILY_EXTERNAL : c->queueFamily;
        b[i].dstQueueFamilyIndex = acquire ? c->queueFamily : VK_QUEUE_FAMILY_EXTERNAL;
        b[i].image = c->targets.images[i].image;
        b[i].subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    }
    vkCmdPipelineBarrier(cmd, acquire ? VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT : VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
        acquire ? VK_PIPELINE_STAGE_ALL_COMMANDS_BIT : VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0, 0, nullptr, 0, nullptr, IMAGE_COUNT, b.data());
}

void destroyAll(Context *c) {
    if (c->device != VK_NULL_HANDLE) {
        vkDeviceWaitIdle(c->device);
        destroyTargets(c, c->targets);
        if (c->parameters) NVSDK_NGX_VULKAN_DestroyParameters(c->parameters);
        if (c->ngx) NVSDK_NGX_VULKAN_Shutdown1(c->device);
        for (VkFence f : c->fences) if (f) vkDestroyFence(c->device, f, nullptr);
        if (c->pool) vkDestroyCommandPool(c->device, c->pool, nullptr);
        vkDestroyDevice(c->device, nullptr);
    }
    if (c->instance != VK_NULL_HANDLE) vkDestroyInstance(c->instance, nullptr);
}

// ------------------------------------------------------------------ presentation (Windows): Vulkan swapchain on the game window
//
// GL draws the whole frame as before. Instead of SwapBuffers, GL blits the final frame (flipped to top-down)
// into a shared image, Vulkan copies it into a swapchain image and presents. Optionally the swapchain is
// AMD FSR 3.1's frame-generation swapchain, which inserts an interpolated frame between real ones.
#ifdef _WIN32
struct PrivateImage {
    VkImage image = VK_NULL_HANDLE;
    VkDeviceMemory memory = VK_NULL_HANDLE;
    VkImageCreateInfo info{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
};

struct Presenter {
    HWND window = nullptr, child = nullptr;
    HANDLE childThread = nullptr;
    bool useChild = false;
    bool popup = false; // test: owned top-level popup over the client area instead of a child (independent flip?)
    VkSurfaceKHR surface = VK_NULL_HANDLE;
    VkSwapchainKHR swapchain = VK_NULL_HANDLE;
    VkFormat format = VK_FORMAT_B8G8R8A8_UNORM;
    VkPresentModeKHR presentMode = VK_PRESENT_MODE_FIFO_KHR;
    uint32_t width = 0, height = 0;  // swapchain size
    uint32_t imageW = 0, imageH = 0; // shared image size (= game framebuffer)
    bool vsync = false, ffxMode = false, recreate = true;
    std::vector<VkImage> images;
    std::vector<VkSemaphore> renderDone;
    std::array<VkSemaphore, FRAMES> acquired{};
    SharedImage present, hudless;
    GLuint presentFbo = 0, hudlessFbo = 0;
    VkSemaphore vkGlReady = VK_NULL_HANDLE, vkVkDone = VK_NULL_HANDLE;
    GLuint glGlReady = 0, glVkDone = 0;
    VkCommandPool pool = VK_NULL_HANDLE;
    std::array<VkCommandBuffer, FRAMES> commands{};
    std::array<VkFence, FRAMES> fences{};
    uint64_t frame = 0, presents = 0;
    std::string status = "off";
    // FSR 3.1 frame generation
    HMODULE ffxDll = nullptr;
    ffxFunctions ffx{};
    ffxContext swapContext = nullptr, fgContext = nullptr;
    ffxQueryDescSwapchainReplacementFunctionsVK fn{};
    std::array<PrivateImage, FRAMES> fgHudless{}, fgDepth{}, fgMotion{};
    uint32_t fgRenderW = 0, fgRenderH = 0;
    uint32_t fgCreateFlags = 0;
    int modeRequest = 0; // 0 auto, 1 immediate, 2 mailbox, 3 fifo
    uint32_t imagesRequest = 3;
    // Readback (evidence capture): 1 = the image handed to the swapchain/FSR (world + HUD), 2 = + HUD-less image.
    int rbWant = 0;
    bool rbRecorded = false, rbReady = false;
    VkBuffer rbBuf = VK_NULL_HANDLE;
    VkDeviceMemory rbMem = VK_NULL_HANDLE;
    VkDeviceSize rbSize = 0;
    std::vector<uint8_t> rbData;
    uint32_t rbW = 0, rbH = 0;
    int rbImages = 0;
    uint64_t nsFence = 0, nsAcquire = 0, nsSubmit = 0, nsPresent = 0, nsGl = 0, timedFrames = 0;
    uint64_t fgFrameId = 0, generatedFrames = 0;
    std::wstring ffxPath;

    // ---- threaded presentation (flag 65536): the render thread only copies its frame into a ring slot on queue [0]
    // and hands the slot to a present thread, which acquires, records FSR's prepare, submits on FSR's game queue and
    // calls queuePresent. The render thread never waits for interpolation or vsync, only for a free slot.
    bool threadedSwapchain = false; // the swapchain/FSR context was created with the threaded queue mapping
    bool computeAsync = false;      // FSR's async-compute queue is the compute-only family
    VkQueue gameQ = VK_NULL_HANDLE; // the queue our present-side submits and queuePresent use
    struct Slot {
        PrivateImage present, hudless, depth, motion;
        VkCommandBuffer copyCmd = VK_NULL_HANDLE, presentCmd = VK_NULL_HANDLE;
        VkFence copyFence = VK_NULL_HANDLE, presentFence = VK_NULL_HANDLE;
        VkSemaphore acquired = VK_NULL_HANDLE;
    };
    static constexpr int MAX_SLOTS = 6;
    std::array<Slot, MAX_SLOTS> slots{};
    int ringSize = 0;
    uint32_t ringW = 0, ringH = 0, ringRW = 0, ringRH = 0;
    VkFormat ringFormat = VK_FORMAT_UNDEFINED;
    bool ringConcurrent = false;
    VkCommandPool copyPool = VK_NULL_HANDLE, threadPool = VK_NULL_HANDLE;
    VkSemaphore copyTimeline = VK_NULL_HANDLE;
    uint64_t copyValue = 0;
    struct Job {
        uint64_t n = 0, copyValue = 0;
        int slot = 0;
        int flags = 0;
        float cam[20] = {};
        int w = 0, h = 0;
        uint32_t curW = 0, curH = 0;
        bool fg = false;
        int depth = 0;
        uint64_t t0 = 0, t1 = 0, tSubmitted = 0;
    };
    std::thread worker;
    std::mutex mx;
    std::condition_variable cv;
    std::deque<Job> jobs;
    bool stop = false, busy = false;
    uint64_t jobsSubmitted = 0;
    std::atomic<uint64_t> jobsDone{0};
    std::atomic<bool> threadFailed{false};
    std::string threadError;
    std::atomic<bool> threadRecreate{false};
    std::atomic<uint64_t> atomicPresents{0};
    // timings (ns sums since the last presentTimings call)
    std::atomic<uint64_t> tSlotWait{0}, tGlBlit{0}, tCopySubmit{0}, tRenderTotal{0}, renderFrames{0};
    std::atomic<uint64_t> tQueueLag{0}, tAcquireT{0}, tRecordSubmit{0}, tQueuePresent{0}, threadFrames{0}, depthSum{0};
    // per-frame trace (render thread: t0 start, t1 slot free, t2 copy submitted; present thread: t3 dequeued, t4 acquired,
    // t5 submitted, t6 queuePresent returned), all steady_clock ns
    struct Trace {
        uint64_t n, t0, t1, t2, t3, t4, t5, t6, wait;
        int fg, depth;
    };
    static constexpr int TRACE_N = 1024;
    std::array<Trace, TRACE_N> trace{};
    std::atomic<uint64_t> traceCount{0};
    std::atomic<bool> traceOn{false};
    // pacing tuning (FSR swapchain), applied when changed / after creation
    float paceSafetyMs = 0.1F, paceVariance = 0.1F;
    bool paceHybridSpin = false, paceWaitObject = false;
    uint32_t paceSpinTime = 2;
    bool paceDirty = true;
    // Last frame-generation state configured (enabled | async<<1 | debug flags<<2); -1 = none. A change makes FSR
    // wait for the device idle, so threaded mode applies it on the render thread with the present thread idle.
    int fgStateKey = -1;
};

// FSR's swapchain calls this every ~1 ms while it waits on one of its semaphores (with a wait callback set). Counts
// the milliseconds the caller was blocked inside FSR's waits.
std::atomic<uint64_t> g_ffxWaitTicks{0};
int32_t ffxWaitCallback(wchar_t *, uint64_t) {
    g_ffxWaitTicks++;
    return 0;
}

uint64_t steadyNs() {
    return static_cast<uint64_t>(std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now().time_since_epoch()).count());
}

LRESULT CALLBACK childProc(HWND h, UINT m, WPARAM w, LPARAM l) {
    if (GetWindowLongPtrW(h, GWL_STYLE) & WS_POPUP) {
        // Popup mode: never take focus; hand mouse input to the game window (same client coordinates).
        if (m == WM_MOUSEACTIVATE) return MA_NOACTIVATE;
        if (m >= WM_MOUSEFIRST && m <= WM_MOUSELAST) {
            HWND owner = GetWindow(h, GW_OWNER);
            if (owner) {
                if (m == WM_MOUSEWHEEL || m == WM_MOUSEHWHEEL) PostMessageW(owner, m, w, l); // screen coordinates
                else PostMessageW(owner, m, w, l);
            }
            return 0;
        }
    }
    if (m == WM_NCHITTEST) return HTTRANSPARENT; // mouse goes to the game window underneath
    if (m == WM_ERASEBKGND) return 1;
    if (m == WM_DESTROY) {
        PostQuitMessage(0);
        return 0;
    }
    return DefWindowProcW(h, m, w, l);
}

// The child window lives on its OWN thread that does nothing but pump its messages. Created on the render thread
// (which never pumps), it deadlocked the game: the SDL window's thread sends the child activation/focus messages
// synchronously while the render thread waits on that same thread (Angelica's MainThreadPump).
// Shared by the starting thread and the window thread (refs): when CreateWindowEx does not return in time, the
// starting thread gives up and the window thread must neither write into a gone stack frame nor leave a window behind.
// QA2 (fgperf b2): a timed-out wait used to report "CreateWindowEx(child) failed, error 0".
struct ChildStart {
    HWND parent;
    bool popup = false;
    HWND child = nullptr;
    DWORD error = 0;
    HANDLE ready;
    std::atomic<int> refs{2};
    std::atomic<int> state{0}; // 0 pending, 1 handed over to the presenter, 2 abandoned by it
    void release() {
        if (--refs == 0) {
            CloseHandle(ready);
            delete this;
        }
    }
};

DWORD WINAPI childThreadMain(LPVOID arg) {
    auto *cs = static_cast<ChildStart *>(arg);
    WNDCLASSW wc{};
    wc.lpfnWndProc = childProc;
    wc.hInstance = GetModuleHandleW(nullptr);
    wc.lpszClassName = L"NHUpscalePresent";
    RegisterClassW(&wc);
    RECT r;
    GetClientRect(cs->parent, &r);
    if (cs->popup) {
        POINT o{0, 0};
        ClientToScreen(cs->parent, &o);
        // Created hidden, then shown without activation: a visible owned window created from this thread blocks
        // until the owner's thread answers (it may be waiting for the render thread: deadlock, seen 2026-12-01).
        cs->child = CreateWindowExW(WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW, wc.lpszClassName, L"", WS_POPUP, o.x, o.y,
            r.right - r.left, r.bottom - r.top, cs->parent, nullptr, wc.hInstance, nullptr);
        if (cs->child) ShowWindow(cs->child, SW_SHOWNOACTIVATE);
    } else {
        cs->child = CreateWindowExW(WS_EX_NOPARENTNOTIFY, wc.lpszClassName, L"", WS_CHILD | WS_VISIBLE | WS_DISABLED | WS_CLIPSIBLINGS, 0, 0,
            r.right - r.left, r.bottom - r.top, cs->parent, nullptr, wc.hInstance, nullptr);
    }
    if (!cs->child) cs->error = GetLastError();
    HWND made = cs->child;
    int expected = 0;
    bool handed = cs->state.compare_exchange_strong(expected, 1); // fails only if the presenter gave up already
    SetEvent(cs->ready);
    cs->release();
    if (!made) return 1;
    if (!handed) { // the presenter gave up waiting: nobody will use this window
        DestroyWindow(made);
        return 1;
    }
    MSG msg;
    while (GetMessageW(&msg, nullptr, 0, 0) > 0) {
        TranslateMessage(&msg);
        DispatchMessageW(&msg);
    }
    return 0;
}

void destroyChild(Presenter &p) {
    if (p.child) PostMessageW(p.child, WM_CLOSE, 0, 0);
    if (p.childThread) {
        WaitForSingleObject(p.childThread, 5000);
        CloseHandle(p.childThread);
    }
    p.child = nullptr;
    p.childThread = nullptr;
}

bool createPrivate(Context *c, PrivateImage &p, VkFormat format, uint32_t w, uint32_t h, VkImageUsageFlags usage, const uint32_t *families = nullptr,
    uint32_t familyCount = 0) {
    p.info = VkImageCreateInfo{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    if (familyCount > 1) {
        p.info.sharingMode = VK_SHARING_MODE_CONCURRENT;
        p.info.queueFamilyIndexCount = familyCount;
        p.info.pQueueFamilyIndices = families;
    }
    p.info.imageType = VK_IMAGE_TYPE_2D;
    p.info.format = format;
    p.info.extent = {w, h, 1};
    p.info.mipLevels = 1;
    p.info.arrayLayers = 1;
    p.info.samples = VK_SAMPLE_COUNT_1_BIT;
    p.info.tiling = VK_IMAGE_TILING_OPTIMAL;
    p.info.usage = usage;
    p.info.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    if (!vkOk(c, vkCreateImage(c->device, &p.info, nullptr, &p.image), "vkCreateImage(private)")) return false;
    VkMemoryRequirements req;
    vkGetImageMemoryRequirements(c->device, p.image, &req);
    VkMemoryAllocateInfo ma{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    ma.allocationSize = req.size;
    ma.memoryTypeIndex = deviceLocalType(c, req.memoryTypeBits);
    if (!vkOk(c, vkAllocateMemory(c->device, &ma, nullptr, &p.memory), "vkAllocateMemory(private)")) return false;
    return vkOk(c, vkBindImageMemory(c->device, p.image, p.memory, 0), "vkBindImageMemory(private)");
}

void destroyPrivate(Context *c, PrivateImage &p) {
    if (p.image) vkDestroyImage(c->device, p.image, nullptr);
    if (p.memory) vkFreeMemory(c->device, p.memory, nullptr);
    p = PrivateImage{};
}

void destroySharedImage(Context *c, SharedImage &s) {
    if (s.glTexture) c->gl.glDeleteTextures(1, &s.glTexture);
    if (s.glMemory) c->gl.glDeleteMemoryObjectsEXT(1, &s.glMemory);
    if (s.view) vkDestroyImageView(c->device, s.view, nullptr);
    if (s.image) vkDestroyImage(c->device, s.image, nullptr);
    if (s.memory) vkFreeMemory(c->device, s.memory, nullptr);
    s = SharedImage{};
}

void destroyFgInputs(Context *c, Presenter &p) {
    for (auto *arr : {&p.fgDepth, &p.fgMotion})
        for (PrivateImage &i : *arr) destroyPrivate(c, i);
    p.fgRenderW = p.fgRenderH = 0;
}

void destroySwapchain(Context *c, Presenter &p) {
    vkDeviceWaitIdle(c->device);
    if (p.fgContext) {
        p.ffx.DestroyContext(&p.fgContext, nullptr);
        p.fgContext = nullptr;
    }
    if (p.swapContext) {
        // Destroying the swapchain context also destroys its swapchain.
        p.ffx.DestroyContext(&p.swapContext, nullptr);
        p.swapContext = nullptr;
        p.fn = {};
    } else if (p.swapchain) {
        vkDestroySwapchainKHR(c->device, p.swapchain, nullptr);
    }
    p.swapchain = VK_NULL_HANDLE;
    for (VkSemaphore s : p.renderDone) vkDestroySemaphore(c->device, s, nullptr);
    p.renderDone.clear();
    p.images.clear();
    for (PrivateImage &i : p.fgHudless) destroyPrivate(c, i);
    destroyFgInputs(c, p);
}

void stopThread(Presenter &p);
void destroyRing(Context *c, Presenter &p);

void destroyPresenter(Context *c) {
    Presenter *p = c->presenter;
    if (!p) return;
    Gl &g = c->gl;
    stopThread(*p);
    vkDeviceWaitIdle(c->device);
    destroyRing(c, *p);
    if (p->copyPool) vkDestroyCommandPool(c->device, p->copyPool, nullptr);
    if (p->threadPool) vkDestroyCommandPool(c->device, p->threadPool, nullptr);
    if (p->copyTimeline) vkDestroySemaphore(c->device, p->copyTimeline, nullptr);
    destroySwapchain(c, *p);
    if (p->surface) vkDestroySurfaceKHR(c->instance, p->surface, nullptr);
    destroyChild(*p);
    if (p->presentFbo) g.glDeleteFramebuffers(1, &p->presentFbo);
    if (p->hudlessFbo) g.glDeleteFramebuffers(1, &p->hudlessFbo);
    destroySharedImage(c, p->present);
    destroySharedImage(c, p->hudless);
    if (p->glGlReady) g.glDeleteSemaphoresEXT(1, &p->glGlReady);
    if (p->glVkDone) g.glDeleteSemaphoresEXT(1, &p->glVkDone);
    if (p->vkGlReady) vkDestroySemaphore(c->device, p->vkGlReady, nullptr);
    if (p->vkVkDone) vkDestroySemaphore(c->device, p->vkVkDone, nullptr);
    for (VkSemaphore s : p->acquired) if (s) vkDestroySemaphore(c->device, s, nullptr);
    for (VkFence f : p->fences) if (f) vkDestroyFence(c->device, f, nullptr);
    if (p->pool) vkDestroyCommandPool(c->device, p->pool, nullptr);
    if (p->rbBuf) vkDestroyBuffer(c->device, p->rbBuf, nullptr);
    if (p->rbMem) vkFreeMemory(c->device, p->rbMem, nullptr);
    if (p->ffxDll) FreeLibrary(p->ffxDll);
    delete p;
    c->presenter = nullptr;
}

bool initPresenter(Context *c) {
    if (c->presenter) return true;
    if (!c->device) return fail(c, "no Vulkan device");
    if (!c->swapchainExt) return fail(c, "Vulkan swapchain/surface extensions are not available");
    auto *p = new Presenter();
    c->presenter = p;
    HDC dc = wglGetCurrentDC();
    p->window = dc ? WindowFromDC(dc) : nullptr;
    if (!p->window) return fail(c, "no window for the current OpenGL context");
    VkCommandPoolCreateInfo pi{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    pi.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    pi.queueFamilyIndex = c->queueFamily;
    if (!vkOk(c, vkCreateCommandPool(c->device, &pi, nullptr, &p->pool), "vkCreateCommandPool(present)")) return false;
    VkCommandBufferAllocateInfo ai{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    ai.commandPool = p->pool;
    ai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    ai.commandBufferCount = FRAMES;
    if (!vkOk(c, vkAllocateCommandBuffers(c->device, &ai, p->commands.data()), "vkAllocateCommandBuffers(present)")) return false;
    VkFenceCreateInfo fi{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    fi.flags = VK_FENCE_CREATE_SIGNALED_BIT;
    VkSemaphoreCreateInfo si{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    for (int i = 0; i < FRAMES; i++) {
        if (!vkOk(c, vkCreateFence(c->device, &fi, nullptr, &p->fences[i]), "vkCreateFence(present)")) return false;
        if (!vkOk(c, vkCreateSemaphore(c->device, &si, nullptr, &p->acquired[i]), "vkCreateSemaphore(acquire)")) return false;
    }
    return createSemaphore(c, p->vkGlReady, p->glGlReady) && createSemaphore(c, p->vkVkDone, p->glVkDone);
}

bool makeSurface(Context *c, Presenter &p) {
    if (p.surface) return true;
    HWND target = p.window;
    if (p.useChild) {
        if (!p.child) {
            auto *cs = new ChildStart();
            cs->parent = p.window;
            cs->popup = p.popup;
            cs->ready = CreateEventW(nullptr, TRUE, FALSE, nullptr);
            p.childThread = CreateThread(nullptr, 0, childThreadMain, cs, 0, nullptr);
            if (!p.childThread) {
                DWORD e = GetLastError();
                cs->refs = 1;
                cs->release();
                return fail(c, "CreateThread(child window) failed, error " + std::to_string(e));
            }
            WaitForSingleObject(cs->ready, 10000);
            int expected = 0;
            if (cs->state.compare_exchange_strong(expected, 2)) {
                // CreateWindowEx is blocked (it waits for the game window's thread to answer a message): give up
                // without blocking the game; the window thread destroys its window whenever it returns.
                cs->release();
                CloseHandle(p.childThread);
                p.childThread = nullptr;
                return fail(c, std::string("CreateWindowEx(") + (p.popup ? "popup" : "child")
                    + ") did not return within 10 s (the game window's thread did not answer); presenting through OpenGL");
            }
            p.child = cs->child;
            DWORD err = cs->error;
            cs->release();
            if (!p.child) {
                WaitForSingleObject(p.childThread, 1000);
                CloseHandle(p.childThread);
                p.childThread = nullptr;
                return fail(c, std::string("CreateWindowEx(") + (p.popup ? "popup" : "child") + ") failed, error "
                    + std::to_string(err) + (err == 0 ? " (Windows gave no error code)" : ""));
            }
        }
        target = p.child;
    }
    VkWin32SurfaceCreateInfoKHR sci{VK_STRUCTURE_TYPE_WIN32_SURFACE_CREATE_INFO_KHR};
    sci.hinstance = GetModuleHandleW(nullptr);
    sci.hwnd = target;
    if (!vkOk(c, vkCreateWin32SurfaceKHR(c->instance, &sci, nullptr, &p.surface), "vkCreateWin32SurfaceKHR")) return false;
    VkBool32 ok = VK_FALSE;
    vkGetPhysicalDeviceSurfaceSupportKHR(c->physicalDevice, c->queueFamily, p.surface, &ok);
    if (!ok) return fail(c, "queue family cannot present to the window");
    return true;
}

bool loadFfx(Context *c, Presenter &p) {
    if (p.ffxDll) return true;
    p.ffxDll = LoadLibraryW(p.ffxPath.c_str());
    if (!p.ffxDll) return fail(c, "cannot load amd_fidelityfx_vk.dll, error " + std::to_string(GetLastError()));
    ffxLoadFunctions(&p.ffx, p.ffxDll);
    if (!p.ffx.CreateContext || !p.ffx.Configure || !p.ffx.Dispatch || !p.ffx.Query) return fail(c, "amd_fidelityfx_vk.dll has no ffx entry points");
    return true;
}

PFN_vkVoidFunction VKAPI_CALL ffxDeviceProcAddr(VkDevice device, const char *name);

bool createSwapchain(Context *c, Presenter &p, uint32_t w, uint32_t h) {
    destroySwapchain(c, p);
    if (!makeSurface(c, p)) return false;
    if (p.child) {
        RECT r;
        GetClientRect(p.window, &r);
        POINT o{0, 0};
        if (p.popup) ClientToScreen(p.window, &o);
        SetWindowPos(p.child, HWND_TOP, o.x, o.y, r.right - r.left, r.bottom - r.top, SWP_NOACTIVATE | SWP_ASYNCWINDOWPOS);
    }
    VkSurfaceCapabilitiesKHR caps;
    if (!vkOk(c, vkGetPhysicalDeviceSurfaceCapabilitiesKHR(c->physicalDevice, p.surface, &caps), "vkGetPhysicalDeviceSurfaceCapabilitiesKHR")) return false;
    VkExtent2D ext = caps.currentExtent;
    if (ext.width == 0xFFFFFFFF) ext = {w, h};
    if (ext.width == 0 || ext.height == 0) return fail(c, "window has zero size");
    uint32_t n = 0;
    vkGetPhysicalDeviceSurfaceFormatsKHR(c->physicalDevice, p.surface, &n, nullptr);
    std::vector<VkSurfaceFormatKHR> formats(n);
    vkGetPhysicalDeviceSurfaceFormatsKHR(c->physicalDevice, p.surface, &n, formats.data());
    VkSurfaceFormatKHR fmt = formats.empty() ? VkSurfaceFormatKHR{VK_FORMAT_B8G8R8A8_UNORM, VK_COLOR_SPACE_SRGB_NONLINEAR_KHR} : formats[0];
    for (auto &f : formats)
        if ((f.format == VK_FORMAT_B8G8R8A8_UNORM || f.format == VK_FORMAT_R8G8B8A8_UNORM) && f.colorSpace == VK_COLOR_SPACE_SRGB_NONLINEAR_KHR) {
            fmt = f;
            break;
        }
    vkGetPhysicalDeviceSurfacePresentModesKHR(c->physicalDevice, p.surface, &n, nullptr);
    std::vector<VkPresentModeKHR> modes(n);
    vkGetPhysicalDeviceSurfacePresentModesKHR(c->physicalDevice, p.surface, &n, modes.data());
    auto has = [&](VkPresentModeKHR m) { return std::find(modes.begin(), modes.end(), m) != modes.end(); };
    p.presentMode = VK_PRESENT_MODE_FIFO_KHR;
    if (!p.vsync && p.modeRequest == 1 && has(VK_PRESENT_MODE_IMMEDIATE_KHR)) p.presentMode = VK_PRESENT_MODE_IMMEDIATE_KHR;
    else if (!p.vsync && p.modeRequest == 2 && has(VK_PRESENT_MODE_MAILBOX_KHR)) p.presentMode = VK_PRESENT_MODE_MAILBOX_KHR;
    else if (!p.vsync && p.modeRequest == 3) p.presentMode = VK_PRESENT_MODE_FIFO_KHR;
    else if (!p.vsync)
        p.presentMode = has(VK_PRESENT_MODE_IMMEDIATE_KHR) ? VK_PRESENT_MODE_IMMEDIATE_KHR
            : has(VK_PRESENT_MODE_MAILBOX_KHR)             ? VK_PRESENT_MODE_MAILBOX_KHR
                                                           : VK_PRESENT_MODE_FIFO_KHR;

    VkSwapchainCreateInfoKHR ci{VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR};
    ci.surface = p.surface;
    ci.minImageCount = std::max(caps.minImageCount, p.imagesRequest);
    if (caps.maxImageCount) ci.minImageCount = std::min(ci.minImageCount, caps.maxImageCount);
    ci.imageFormat = fmt.format;
    ci.imageColorSpace = fmt.colorSpace;
    ci.imageExtent = ext;
    ci.imageArrayLayers = 1;
    ci.imageUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    ci.imageSharingMode = VK_SHARING_MODE_EXCLUSIVE;
    ci.preTransform = caps.currentTransform;
    ci.compositeAlpha = (caps.supportedCompositeAlpha & VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR)
        ? VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR
        : static_cast<VkCompositeAlphaFlagBitsKHR>(caps.supportedCompositeAlpha & (~caps.supportedCompositeAlpha + 1));
    ci.presentMode = p.presentMode;
    ci.clipped = VK_TRUE;
    p.format = fmt.format;
    p.width = ext.width;
    p.height = ext.height;

    // Threaded presentation keeps queue [0] for the render thread (DLSS, GL->VK copies) and gives FSR [1..4].
    const uint32_t qb = p.threadedSwapchain ? 1 : 0;
    p.gameQ = p.threadedSwapchain && c->queueCount >= 2 ? c->queues[1] : c->queue;
    if (p.ffxMode) {
        if (c->queueCount < 4 + qb)
            return fail(c, "frame generation needs " + std::to_string(4 + qb) + " queues, the device has " + std::to_string(c->queueCount));
        if (!loadFfx(c, p)) return false;
        ffxCreateContextDescFrameGenerationSwapChainVK d{};
        d.header.type = FFX_API_CREATE_CONTEXT_DESC_TYPE_FGSWAPCHAIN_VK;
        d.physicalDevice = c->physicalDevice;
        d.device = c->device;
        d.swapchain = &p.swapchain;
        d.createInfo = ci;
        d.gameQueue = {c->queues[qb], c->queueFamily, nullptr};
        d.asyncComputeQueue = (p.computeAsync && c->computeQueue) ? VkQueueInfoFFXAPI{c->computeQueue, c->computeFamily, nullptr}
                                                                   : VkQueueInfoFFXAPI{c->queues[qb + 1], c->queueFamily, nullptr};
        d.presentQueue = {c->queues[qb + 2], c->queueFamily, nullptr};
        d.imageAcquireQueue = {c->queues[qb + 3], c->queueFamily, nullptr};
        ffxReturnCode_t r = p.ffx.CreateContext(&p.swapContext, &d.header, nullptr);
        if (r != FFX_API_RETURN_OK) {
            p.swapContext = nullptr;
            p.swapchain = VK_NULL_HANDLE;
            return fail(c, "FSR frame-generation swapchain creation failed, ffx code " + std::to_string(r));
        }
        p.fn.header.type = FFX_API_QUERY_DESC_TYPE_FGSWAPCHAIN_FUNCTIONS_VK;
        p.ffx.Query(&p.swapContext, &p.fn.header);
        if (!p.fn.pOutAcquireNextImageKHR || !p.fn.pOutQueuePresentKHR || !p.fn.pOutGetSwapchainImagesKHR)
            return fail(c, "FSR swapchain replacement functions missing");
        // Instrumentation: count the ms spent blocked in FSR's semaphore waits (end of queuePresent: next game buffer).
        ffxConfigureDescFrameGenerationSwapChainKeyValueVK kv{};
        kv.header.type = FFX_API_CONFIGURE_DESC_TYPE_FRAMEGENERATIONSWAPCHAIN_KEYVALUE_VK;
        kv.key = FFX_API_CONFIGURE_FG_SWAPCHAIN_KEY_WAITCALLBACK;
        kv.ptr = reinterpret_cast<void *>(&ffxWaitCallback);
        p.ffx.Configure(&p.swapContext, &kv.header);
        p.paceDirty = true;

        ffxCreateBackendVKDesc be{};
        be.header.type = FFX_API_CREATE_CONTEXT_DESC_TYPE_BACKEND_VK;
        be.vkDevice = c->device;
        be.vkPhysicalDevice = c->physicalDevice;
        be.vkDeviceProcAddr = ffxDeviceProcAddr;
        ffxCreateContextDescFrameGeneration fg{};
        fg.header.type = FFX_API_CREATE_CONTEXT_DESC_TYPE_FRAMEGENERATION;
        fg.header.pNext = &be.header;
        fg.flags = p.fgCreateFlags;
        fg.displaySize = {ext.width, ext.height};
        fg.maxRenderSize = {ext.width, ext.height};
        fg.backBufferFormat = ffxApiGetSurfaceFormatVK(fmt.format);
        r = p.ffx.CreateContext(&p.fgContext, &fg.header, nullptr);
        if (r != FFX_API_RETURN_OK) {
            p.fgContext = nullptr;
            return fail(c, "FSR frame-generation context creation failed, ffx code " + std::to_string(r));
        }
        for (PrivateImage &i : p.fgHudless)
            if (!createPrivate(c, i, fmt.format, ext.width, ext.height, VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT))
                return false;
    } else {
        if (!vkOk(c, vkCreateSwapchainKHR(c->device, &ci, nullptr, &p.swapchain), "vkCreateSwapchainKHR")) return false;
    }
    uint32_t count = 0;
    auto getImages = p.ffxMode ? p.fn.pOutGetSwapchainImagesKHR : vkGetSwapchainImagesKHR;
    getImages(c->device, p.swapchain, &count, nullptr);
    p.images.resize(count);
    getImages(c->device, p.swapchain, &count, p.images.data());
    VkSemaphoreCreateInfo si{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    p.renderDone.resize(count);
    for (VkSemaphore &s : p.renderDone) vkCreateSemaphore(c->device, &si, nullptr, &s);
    const char *mode = p.presentMode == VK_PRESENT_MODE_FIFO_KHR ? "FIFO" : p.presentMode == VK_PRESENT_MODE_IMMEDIATE_KHR ? "IMMEDIATE" : "MAILBOX";
    p.status = std::string(p.ffxMode ? "FSR3 frame-generation swapchain" : "Vulkan swapchain") + " " + std::to_string(ext.width) + "x"
        + std::to_string(ext.height) + " images=" + std::to_string(count) + " mode=" + mode + " format=" + std::to_string(fmt.format)
        + (p.useChild ? (p.popup ? " (popup window)" : " (child window)") : " (game window)") + (p.threadedSwapchain ? " threaded" : "")
        + (p.ffxMode && p.computeAsync && c->computeQueue ? " computeQueue" : "");
    p.fgStateKey = -1;
    p.recreate = false;
    return true;
}

bool ensureSharedImages(Context *c, Presenter &p, uint32_t w, uint32_t h) {
    if (p.imageW == w && p.imageH == h && p.presentFbo) return true;
    c->gl.glFinish();
    vkDeviceWaitIdle(c->device);
    Gl &g = c->gl;
    if (p.presentFbo) g.glDeleteFramebuffers(1, &p.presentFbo);
    if (p.hudlessFbo) g.glDeleteFramebuffers(1, &p.hudlessFbo);
    p.presentFbo = p.hudlessFbo = 0;
    destroySharedImage(c, p.present);
    destroySharedImage(c, p.hudless);
    p.imageW = p.imageH = 0;
    if (!createShared(c, p.present, COLOR, w, h) || !createShared(c, p.hudless, COLOR, w, h)) return false;
    g.glCreateFramebuffers(1, &p.presentFbo);
    g.glNamedFramebufferTexture(p.presentFbo, GL_COLOR_ATTACHMENT0_, p.present.glTexture, 0);
    g.glCreateFramebuffers(1, &p.hudlessFbo);
    g.glNamedFramebufferTexture(p.hudlessFbo, GL_COLOR_ATTACHMENT0_, p.hudless.glTexture, 0);
    if (g.glCheckNamedFramebufferStatus(p.presentFbo, GL_FRAMEBUFFER_) != GL_FRAMEBUFFER_COMPLETE_
        || g.glCheckNamedFramebufferStatus(p.hudlessFbo, GL_FRAMEBUFFER_) != GL_FRAMEBUFFER_COMPLETE_)
        return fail(c, "present framebuffers incomplete");
    p.imageW = w;
    p.imageH = h;
    return true;
}

void ownership(VkCommandBuffer cmd, uint32_t family, const std::vector<VkImage> &imgs, bool acquire) {
    std::vector<VkImageMemoryBarrier> b(imgs.size());
    for (size_t i = 0; i < imgs.size(); i++) {
        b[i] = VkImageMemoryBarrier{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
        b[i].srcAccessMask = acquire ? 0 : VK_ACCESS_MEMORY_WRITE_BIT;
        b[i].dstAccessMask = acquire ? VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT : 0;
        b[i].oldLayout = VK_IMAGE_LAYOUT_GENERAL;
        b[i].newLayout = VK_IMAGE_LAYOUT_GENERAL;
        b[i].srcQueueFamilyIndex = acquire ? VK_QUEUE_FAMILY_EXTERNAL : family;
        b[i].dstQueueFamilyIndex = acquire ? family : VK_QUEUE_FAMILY_EXTERNAL;
        b[i].image = imgs[i];
        b[i].subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    }
    vkCmdPipelineBarrier(cmd, acquire ? VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT : VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
        acquire ? VK_PIPELINE_STAGE_ALL_COMMANDS_BIT : VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0, 0, nullptr, 0, nullptr,
        static_cast<uint32_t>(b.size()), b.data());
}

void layout(VkCommandBuffer cmd, VkImage img, VkImageLayout from, VkImageLayout to) {
    VkImageMemoryBarrier b{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
    b.srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT | VK_ACCESS_MEMORY_READ_BIT;
    b.dstAccessMask = VK_ACCESS_MEMORY_WRITE_BIT | VK_ACCESS_MEMORY_READ_BIT;
    b.oldLayout = from;
    b.newLayout = to;
    b.srcQueueFamilyIndex = b.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
    b.image = img;
    b.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 0, nullptr, 0, nullptr, 1, &b);
}

void fullBarrier(VkCommandBuffer cmd) {
    VkMemoryBarrier mb{VK_STRUCTURE_TYPE_MEMORY_BARRIER};
    mb.srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT;
    mb.dstAccessMask = VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT;
    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 1, &mb, 0, nullptr, 0, nullptr);
}

// Copies src (w x h) to dst (dw x dh); flipY mirrors vertically (GL bottom-up -> top-down).
void blit(VkCommandBuffer cmd, VkImage src, uint32_t w, uint32_t h, VkImage dst, VkImageLayout dstLayout, uint32_t dw, uint32_t dh, bool flipY,
    VkFilter filter) {
    VkImageBlit b{};
    b.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    b.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    b.srcOffsets[0] = {0, flipY ? static_cast<int32_t>(h) : 0, 0};
    b.srcOffsets[1] = {static_cast<int32_t>(w), flipY ? 0 : static_cast<int32_t>(h), 1};
    b.dstOffsets[1] = {static_cast<int32_t>(dw), static_cast<int32_t>(dh), 1};
    vkCmdBlitImage(cmd, src, VK_IMAGE_LAYOUT_GENERAL, dst, dstLayout, 1, &b, filter);
}

FfxApiResource ffxImage(const PrivateImage &i, uint32_t state) {
    return ffxApiGetResourceVK(reinterpret_cast<void *>(i.image), ffxApiGetImageResourceDescriptionVK(i.image, i.info, 0), state);
}

// FidelityFX resolves every Vulkan call through this. Never hand it a null for a function promoted to core
// (e.g. vkGetBufferMemoryRequirements2KHR -> vkGetBufferMemoryRequirements2): it calls them unchecked.
PFN_vkVoidFunction VKAPI_CALL ffxDeviceProcAddr(VkDevice device, const char *name) {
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
    if (FILE *f2 = std::fopen("logs/nhupscale-ffx.txt", "a")) {
        std::fprintf(f2, "FidelityFX asked for unavailable Vulkan function %s\n", name);
        std::fclose(f2);
    }
    std::fflush(stderr);
    return nullptr;
}

ffxReturnCode_t fgDispatchCallback(ffxDispatchDescFrameGeneration *params, void *user) {
    Presenter *p = static_cast<Presenter *>(user);
    return p->ffx.Dispatch(&p->fgContext, &params->header);
}

// ------------------------------------------------------------------ threaded presentation

void applyPacing(Presenter &p) {
    if (!p.paceDirty || !p.swapContext) return;
    FfxApiSwapchainFramePacingTuning t{p.paceSafetyMs, p.paceVariance, p.paceHybridSpin, p.paceSpinTime, p.paceWaitObject};
    ffxConfigureDescFrameGenerationSwapChainKeyValueVK kv{};
    kv.header.type = FFX_API_CONFIGURE_DESC_TYPE_FRAMEGENERATIONSWAPCHAIN_KEYVALUE_VK;
    kv.key = FFX_API_CONFIGURE_FG_SWAPCHAIN_KEY_FRAMEPACINGTUNING;
    kv.ptr = &t;
    p.ffx.Configure(&p.swapContext, &kv.header);
    p.paceDirty = false;
}

/** Waits until the present thread has nothing queued and is idle (it then touches no queue). */
void drainThread(Presenter &p) {
    if (!p.worker.joinable()) return;
    std::unique_lock<std::mutex> lk(p.mx);
    p.cv.wait(lk, [&] { return (p.jobs.empty() && !p.busy) || p.threadFailed.load(); });
}

void stopThread(Presenter &p) {
    if (!p.worker.joinable()) return;
    {
        std::lock_guard<std::mutex> lk(p.mx);
        p.stop = true;
    }
    p.cv.notify_all();
    p.worker.join();
    std::lock_guard<std::mutex> lk(p.mx);
    p.stop = false;
    p.busy = false;
    p.jobs.clear();
}

void destroyRing(Context *c, Presenter &p) {
    for (auto &s : p.slots) {
        destroyPrivate(c, s.present);
        destroyPrivate(c, s.hudless);
        destroyPrivate(c, s.depth);
        destroyPrivate(c, s.motion);
        if (s.copyCmd) vkFreeCommandBuffers(c->device, p.copyPool, 1, &s.copyCmd);
        if (s.presentCmd) vkFreeCommandBuffers(c->device, p.threadPool, 1, &s.presentCmd);
        if (s.copyFence) vkDestroyFence(c->device, s.copyFence, nullptr);
        if (s.presentFence) vkDestroyFence(c->device, s.presentFence, nullptr);
        if (s.acquired) vkDestroySemaphore(c->device, s.acquired, nullptr);
        s = Presenter::Slot{};
    }
    p.ringSize = 0;
    p.ringW = p.ringH = p.ringRW = p.ringRH = 0;
}

/**
 * Ring of K slots: a copy of the finished frame (GL size, RGBA8) and, for frame generation, the HUD-less image
 * (display size, swapchain format), depth and motion vectors (render size). rw = 0: no frame-generation inputs.
 */
bool ensureRing(Context *c, Presenter &p, int k, uint32_t w, uint32_t h, uint32_t rw, uint32_t rh, bool concurrent) {
    if (p.ringSize == k && p.ringW == w && p.ringH == h && p.ringRW == rw && p.ringRH == rh && p.ringFormat == p.format && p.ringConcurrent == concurrent)
        return true;
    drainThread(p);
    vkDeviceWaitIdle(c->device);
    destroyRing(c, p);
    VkCommandPoolCreateInfo pi{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    pi.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    pi.queueFamilyIndex = c->queueFamily;
    if (!p.copyPool && !vkOk(c, vkCreateCommandPool(c->device, &pi, nullptr, &p.copyPool), "vkCreateCommandPool(copy)")) return false;
    if (!p.threadPool && !vkOk(c, vkCreateCommandPool(c->device, &pi, nullptr, &p.threadPool), "vkCreateCommandPool(present thread)")) return false;
    if (!p.copyTimeline) {
        VkSemaphoreTypeCreateInfo ti{VK_STRUCTURE_TYPE_SEMAPHORE_TYPE_CREATE_INFO};
        ti.semaphoreType = VK_SEMAPHORE_TYPE_TIMELINE;
        VkSemaphoreCreateInfo si{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
        si.pNext = &ti;
        if (!vkOk(c, vkCreateSemaphore(c->device, &si, nullptr, &p.copyTimeline), "vkCreateSemaphore(timeline)")) return false;
        p.copyValue = 0;
    }
    uint32_t fams[2] = {c->queueFamily, c->computeFamily};
    uint32_t famCount = concurrent && c->computeFamily != UINT32_MAX ? 2 : 0;
    const VkImageUsageFlags fgUse = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT;
    for (int i = 0; i < k; i++) {
        Presenter::Slot &s = p.slots[i];
        if (!createPrivate(c, s.present, VK_FORMATS[COLOR], w, h, VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT)) return false;
        if (rw > 0) {
            if (!createPrivate(c, s.hudless, p.format, p.width, p.height, fgUse, fams, famCount)
                || !createPrivate(c, s.depth, VK_FORMATS[DEPTH], rw, rh, fgUse, fams, famCount)
                || !createPrivate(c, s.motion, VK_FORMATS[MOTION], rw, rh, fgUse, fams, famCount))
                return false;
        }
        VkCommandBufferAllocateInfo ai{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
        ai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
        ai.commandBufferCount = 1;
        ai.commandPool = p.copyPool;
        if (!vkOk(c, vkAllocateCommandBuffers(c->device, &ai, &s.copyCmd), "vkAllocateCommandBuffers(copy)")) return false;
        ai.commandPool = p.threadPool;
        if (!vkOk(c, vkAllocateCommandBuffers(c->device, &ai, &s.presentCmd), "vkAllocateCommandBuffers(present thread)")) return false;
        VkFenceCreateInfo fi{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
        fi.flags = VK_FENCE_CREATE_SIGNALED_BIT;
        VkSemaphoreCreateInfo si{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
        if (!vkOk(c, vkCreateFence(c->device, &fi, nullptr, &s.copyFence), "vkCreateFence(copy)")
            || !vkOk(c, vkCreateFence(c->device, &fi, nullptr, &s.presentFence), "vkCreateFence(present thread)")
            || !vkOk(c, vkCreateSemaphore(c->device, &si, nullptr, &s.acquired), "vkCreateSemaphore(acquire slot)"))
            return false;
    }
    p.ringSize = k;
    p.ringW = w;
    p.ringH = h;
    p.ringRW = rw;
    p.ringRH = rh;
    p.ringFormat = p.format;
    p.ringConcurrent = concurrent;
    // Jobs restart numbering against the new ring: nothing is in flight (drained + idle).
    {
        std::lock_guard<std::mutex> lk(p.mx);
        p.jobsSubmitted = 0;
        p.jobsDone = 0;
    }
    return true;
}

void threadFail(Presenter &p, const std::string &why) {
    if (p.threadFailed.load()) return;
    p.threadError = why;
    p.threadFailed = true;
}

/** Present thread: one job = acquire, blit into the swapchain image, FSR configure/prepare, submit, queuePresent. */
void runJob(Context *c, Presenter &p, Presenter::Job &j) {
    if (p.threadFailed.load()) return;
    uint64_t t3 = steadyNs();
    Presenter::Slot &s = p.slots[j.slot];
    vkWaitForFences(c->device, 1, &s.presentFence, VK_TRUE, UINT64_MAX);
    vkResetFences(c->device, 1, &s.presentFence);
    uint32_t idx = 0;
    auto acquire = p.ffxMode ? p.fn.pOutAcquireNextImageKHR : vkAcquireNextImageKHR;
    VkResult ar = acquire(c->device, p.swapchain, UINT64_MAX, s.acquired, VK_NULL_HANDLE, &idx);
    uint64_t t4 = steadyNs();
    bool got = ar == VK_SUCCESS || ar == VK_SUBOPTIMAL_KHR;
    if (ar != VK_SUCCESS) p.threadRecreate = true;
    bool fg = j.fg && got && s.depth.image;
    int flags = j.flags;
    const float *cam = j.cam;

    VkCommandBuffer cmd = s.presentCmd;
    VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    vkResetCommandBuffer(cmd, 0);
    vkBeginCommandBuffer(cmd, &bi);
    ffxReturnCode_t prepRes = FFX_API_RETURN_OK, cfgRes = FFX_API_RETURN_OK;
    if (got) {
        VkImage sw = p.images[idx];
        layout(cmd, sw, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        VkFilter filter = (p.width == static_cast<uint32_t>(j.w) && p.height == static_cast<uint32_t>(j.h)) ? VK_FILTER_NEAREST : VK_FILTER_LINEAR;
        blit(cmd, s.present.image, j.w, j.h, sw, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, p.width, p.height, false, filter);
        layout(cmd, sw, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);
        fullBarrier(cmd);
        if (p.ffxMode) {
            applyPacing(p);
            uint32_t dbg = ((flags & 64) ? FFX_FRAMEGENERATION_FLAG_DRAW_DEBUG_VIEW : 0)
                | ((flags & 128) ? (FFX_FRAMEGENERATION_FLAG_DRAW_DEBUG_TEAR_LINES | FFX_FRAMEGENERATION_FLAG_DRAW_DEBUG_PACING_LINES) : 0);
            ffxConfigureDescFrameGeneration cfg{};
            cfg.header.type = FFX_API_CONFIGURE_DESC_TYPE_FRAMEGENERATION;
            cfg.swapChain = p.swapchain;
            cfg.frameGenerationCallback = fgDispatchCallback;
            cfg.frameGenerationCallbackUserContext = &p;
            cfg.frameGenerationEnabled = fg;
            cfg.allowAsyncWorkloads = (flags & 2048) != 0;
            cfg.onlyPresentGenerated = (flags & 4096) != 0 && fg;
            cfg.HUDLessColor = fg ? ffxImage(s.hudless, FFX_API_RESOURCE_STATE_UNORDERED_ACCESS) : FfxApiResource{};
            cfg.flags = dbg;
            cfg.generationRect = {0, 0, static_cast<int32_t>(p.width), static_cast<int32_t>(p.height)};
            if (flags & 16) p.fgFrameId += 2;
            cfg.frameID = p.fgFrameId;
            cfgRes = p.ffx.Configure(&p.fgContext, &cfg.header);
            if (fg) {
                ffxDispatchDescFrameGenerationPrepareCameraInfo ci{};
                ci.header.type = FFX_API_DISPATCH_DESC_TYPE_FRAMEGENERATION_PREPARE_CAMERAINFO;
                std::memcpy(ci.cameraPosition, cam + 6, sizeof(float) * 3);
                std::memcpy(ci.cameraUp, cam + 9, sizeof(float) * 3);
                std::memcpy(ci.cameraRight, cam + 12, sizeof(float) * 3);
                std::memcpy(ci.cameraForward, cam + 15, sizeof(float) * 3);
                ffxDispatchDescFrameGenerationPrepare pr{};
                pr.header.type = FFX_API_DISPATCH_DESC_TYPE_FRAMEGENERATION_PREPARE;
                pr.header.pNext = &ci.header;
                pr.frameID = p.fgFrameId;
                pr.flags = dbg;
                pr.commandList = cmd;
                pr.renderSize = {j.curW, j.curH};
                pr.jitterOffset = {cam[0], -cam[1]};
                pr.motionVectorScale = {1.0F, -1.0F};
                pr.frameTimeDelta = cam[2];
                pr.cameraNear = cam[3];
                pr.cameraFar = cam[4];
                pr.cameraFovAngleVertical = cam[5];
                pr.viewSpaceToMetersFactor = 1.0F;
                pr.depth = ffxImage(s.depth, FFX_API_RESOURCE_STATE_UNORDERED_ACCESS);
                pr.motionVectors = ffxImage(s.motion, FFX_API_RESOURCE_STATE_UNORDERED_ACCESS);
                prepRes = p.ffx.Dispatch(&p.fgContext, &pr.header);
                p.generatedFrames++;
            }
            p.fgFrameId++;
        }
    }
    vkEndCommandBuffer(cmd);

    VkSemaphore waits[2] = {p.copyTimeline, s.acquired};
    uint64_t waitValues[2] = {j.copyValue, 0};
    VkPipelineStageFlags stages[2] = {VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT};
    VkTimelineSemaphoreSubmitInfo tsi{VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO};
    tsi.waitSemaphoreValueCount = got ? 2 : 1;
    tsi.pWaitSemaphoreValues = waitValues;
    VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    si.pNext = &tsi;
    si.waitSemaphoreCount = got ? 2 : 1;
    si.pWaitSemaphores = waits;
    si.pWaitDstStageMask = stages;
    si.commandBufferCount = 1;
    si.pCommandBuffers = &cmd;
    si.signalSemaphoreCount = got ? 1 : 0;
    si.pSignalSemaphores = got ? &p.renderDone[idx] : nullptr;
    VkResult sr = vkQueueSubmit(p.gameQ, 1, &si, s.presentFence);
    uint64_t t5 = steadyNs();
    VkResult pr = VK_SUCCESS;
    uint64_t ticks0 = g_ffxWaitTicks.load();
    if (got && sr == VK_SUCCESS) {
        VkPresentInfoKHR pi{VK_STRUCTURE_TYPE_PRESENT_INFO_KHR};
        pi.waitSemaphoreCount = 1;
        pi.pWaitSemaphores = &p.renderDone[idx];
        pi.swapchainCount = 1;
        pi.pSwapchains = &p.swapchain;
        pi.pImageIndices = &idx;
        pr = (p.ffxMode ? p.fn.pOutQueuePresentKHR : vkQueuePresentKHR)(p.gameQ, &pi);
        if (pr == VK_ERROR_OUT_OF_DATE_KHR || pr == VK_SUBOPTIMAL_KHR) p.threadRecreate = true;
        if (pr == VK_SUCCESS || pr == VK_SUBOPTIMAL_KHR) p.atomicPresents++;
    }
    uint64_t t6 = steadyNs();
    uint64_t waited = g_ffxWaitTicks.load() - ticks0;
    p.tQueueLag += t3 - j.tSubmitted;
    p.tAcquireT += t4 - t3;
    p.tRecordSubmit += t5 - t4;
    p.tQueuePresent += t6 - t5;
    p.threadFrames++;
    if (p.traceOn.load()) {
        uint64_t k = p.traceCount++;
        p.trace[k % Presenter::TRACE_N] = Presenter::Trace{j.n, j.t0, j.t1, j.tSubmitted, t3, t4, t5, t6, waited, fg ? 1 : 0, j.depth};
    }
    if (sr != VK_SUCCESS) threadFail(p, "vkQueueSubmit(present thread) returned " + std::to_string(sr));
    else if (cfgRes != FFX_API_RETURN_OK || prepRes != FFX_API_RETURN_OK)
        threadFail(p, "FSR frame generation: configure=" + std::to_string(cfgRes) + " prepare=" + std::to_string(prepRes));
    else if (!got && ar != VK_ERROR_OUT_OF_DATE_KHR && ar != VK_TIMEOUT && ar != VK_NOT_READY)
        threadFail(p, "acquire returned " + std::to_string(ar));
    else if (got && pr != VK_SUCCESS && pr != VK_SUBOPTIMAL_KHR && pr != VK_ERROR_OUT_OF_DATE_KHR)
        threadFail(p, "queuePresent returned " + std::to_string(pr));
}

void presentThreadMain(Context *c, Presenter *p) {
    SetThreadDescription(GetCurrentThread(), L"NH Upscale present");
    SetThreadPriority(GetCurrentThread(), THREAD_PRIORITY_ABOVE_NORMAL);
    for (;;) {
        Presenter::Job j;
        {
            std::unique_lock<std::mutex> lk(p->mx);
            p->cv.wait(lk, [&] { return p->stop || !p->jobs.empty(); });
            if (p->stop) break;
            j = p->jobs.front();
            p->jobs.pop_front();
            p->busy = true;
        }
        runJob(c, *p, j);
        {
            std::lock_guard<std::mutex> lk(p->mx);
            p->busy = false;
            p->jobsDone++;
        }
        p->cv.notify_all();
    }
}

/**
 * Render-thread half of threaded presentation. GL blits the frame into the shared present image; one submit on
 * queue [0] copies it (and the frame-generation inputs) into ring slot n % K and signals GL; the slot is handed to
 * the present thread. Waits only when the slot is still in use (the present thread is K-1 frames behind).
 */
bool presentRender(Context *c, Presenter &p, int srcFbo, int w, int hh, int flags, const float *cam, bool fg, uint32_t curW, uint32_t curH, int k) {
    Targets &t = c->targets;
    if (p.threadFailed.load()) return fail(c, "present thread: " + p.threadError);
    bool concurrent = (flags & (1 << 20)) != 0;
    bool wantInputs = fg || p.ringRW > 0;
    uint32_t rw = wantInputs ? t.renderWidth : 0, rh = wantInputs ? t.renderHeight : 0;
    if (wantInputs && (rw == 0 || rh == 0)) {
        rw = rh = 0;
        fg = false;
    }
    if (!ensureRing(c, p, k, static_cast<uint32_t>(w), static_cast<uint32_t>(hh), rw, rh, concurrent)) return false;
    if (fg && (!p.slots[0].depth.image || curW > p.ringRW || curH > p.ringRH)) fg = false;
    if (p.ffxMode) {
        uint32_t dbg = ((flags & 64) ? FFX_FRAMEGENERATION_FLAG_DRAW_DEBUG_VIEW : 0)
            | ((flags & 128) ? (FFX_FRAMEGENERATION_FLAG_DRAW_DEBUG_TEAR_LINES | FFX_FRAMEGENERATION_FLAG_DRAW_DEBUG_PACING_LINES) : 0);
        int key = (fg ? 1 : 0) | ((flags & 2048) ? 2 : 0) | static_cast<int>(dbg << 2);
        if (key != p.fgStateKey) {
            // Toggling generation / the interpolation queue / debug flags makes FSR wait for all its presents and
            // the device idle: do it here, with the present thread idle, never concurrently with our submits.
            drainThread(p);
            if (p.threadFailed.load()) return fail(c, "present thread: " + p.threadError);
            ffxConfigureDescFrameGeneration cfg{};
            cfg.header.type = FFX_API_CONFIGURE_DESC_TYPE_FRAMEGENERATION;
            cfg.swapChain = p.swapchain;
            cfg.frameGenerationCallback = fgDispatchCallback;
            cfg.frameGenerationCallbackUserContext = &p;
            cfg.frameGenerationEnabled = fg;
            cfg.allowAsyncWorkloads = (flags & 2048) != 0;
            cfg.flags = dbg;
            cfg.generationRect = {0, 0, static_cast<int32_t>(p.width), static_cast<int32_t>(p.height)};
            cfg.frameID = p.fgFrameId;
            ffxReturnCode_t r = p.ffx.Configure(&p.fgContext, &cfg.header);
            if (r != FFX_API_RETURN_OK) return fail(c, "FSR frame generation: configure=" + std::to_string(r));
            p.fgStateKey = key;
        }
    }
    if (!p.worker.joinable()) p.worker = std::thread(presentThreadMain, c, &p);

    uint64_t t0 = steadyNs();
    uint64_t n = p.jobsSubmitted;
    int slot = static_cast<int>(n % static_cast<uint64_t>(k));
    Presenter::Slot &s = p.slots[slot];
    if (n >= static_cast<uint64_t>(k)) {
        // Slot n-K is free once job n-K+1 has been presented: FSR's queuePresent(n-K+1) waited for the
        // interpolation that read slot n-K's HUD-less image.
        std::unique_lock<std::mutex> lk(p.mx);
        p.cv.wait(lk, [&] { return p.jobsDone.load() >= n - k + 2 || p.threadFailed.load(); });
    }
    if (p.threadFailed.load()) return fail(c, "present thread: " + p.threadError);
    vkWaitForFences(c->device, 1, &s.presentFence, VK_TRUE, UINT64_MAX);
    vkWaitForFences(c->device, 1, &s.copyFence, VK_TRUE, UINT64_MAX);
    vkResetFences(c->device, 1, &s.copyFence);
    uint64_t t1 = steadyNs();

    Gl &g = c->gl;
    glDrain(c);
    g.glBlitNamedFramebuffer(srcFbo, p.presentFbo, 0, 0, w, hh, 0, hh, w, 0, 0x4000, 0x2600);
    if (!glStep(c, "glBlitNamedFramebuffer(present)")) return false;
    std::vector<GLuint> tex = {p.present.glTexture, p.hudless.glTexture};
    std::vector<VkImage> imgs = {p.present.image, p.hudless.image};
    if (fg) {
        tex.push_back(t.images[DEPTH].glTexture);
        tex.push_back(t.images[MOTION].glTexture);
        imgs.push_back(t.images[DEPTH].image);
        imgs.push_back(t.images[MOTION].image);
    }
    std::vector<GLenum> lay(tex.size(), GL_LAYOUT_GENERAL_EXT);
    g.glSignalSemaphoreEXT(p.glGlReady, 0, nullptr, static_cast<GLuint>(tex.size()), tex.data(), lay.data());
    g.glFlush();
    uint64_t tg = steadyNs();

    VkCommandBuffer cmd = s.copyCmd;
    VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    vkResetCommandBuffer(cmd, 0);
    vkBeginCommandBuffer(cmd, &bi);
    ownership(cmd, c->queueFamily, imgs, true);
    layout(cmd, s.present.image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
    VkImageCopy cp{};
    cp.srcSubresource = cp.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    cp.extent = {static_cast<uint32_t>(w), static_cast<uint32_t>(hh), 1};
    vkCmdCopyImage(cmd, p.present.image, VK_IMAGE_LAYOUT_GENERAL, s.present.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &cp);
    layout(cmd, s.present.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL);
    if (fg) {
        VkFilter filter = (p.width == static_cast<uint32_t>(w) && p.height == static_cast<uint32_t>(hh)) ? VK_FILTER_NEAREST : VK_FILTER_LINEAR;
        for (PrivateImage *pi : {&s.hudless, &s.depth, &s.motion}) layout(cmd, pi->image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        blit(cmd, p.hudless.image, w, hh, s.hudless.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, p.width, p.height, false, filter);
        blit(cmd, t.images[DEPTH].image, curW, curH, s.depth.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, curW, curH, true, VK_FILTER_NEAREST);
        blit(cmd, t.images[MOTION].image, curW, curH, s.motion.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, curW, curH, true, VK_FILTER_NEAREST);
        for (PrivateImage *pi : {&s.hudless, &s.depth, &s.motion}) layout(cmd, pi->image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL);
    }
    p.rbRecorded = false;
    if (p.rbWant) {
        int nimg = p.rbWant >= 2 ? 2 : 1;
        VkDeviceSize one = static_cast<VkDeviceSize>(w) * hh * 4, need = one * nimg;
        if (need > p.rbSize) {
            if (p.rbBuf) vkDestroyBuffer(c->device, p.rbBuf, nullptr);
            if (p.rbMem) vkFreeMemory(c->device, p.rbMem, nullptr);
            p.rbBuf = VK_NULL_HANDLE;
            p.rbMem = VK_NULL_HANDLE;
            p.rbSize = 0;
            VkBufferCreateInfo bci{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
            bci.size = need;
            bci.usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT;
            if (vkCreateBuffer(c->device, &bci, nullptr, &p.rbBuf) == VK_SUCCESS) {
                VkMemoryRequirements req;
                vkGetBufferMemoryRequirements(c->device, p.rbBuf, &req);
                VkMemoryAllocateInfo ma{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
                ma.allocationSize = req.size;
                ma.memoryTypeIndex = hostVisibleType(c, req.memoryTypeBits);
                if (ma.memoryTypeIndex != UINT32_MAX && vkAllocateMemory(c->device, &ma, nullptr, &p.rbMem) == VK_SUCCESS
                    && vkBindBufferMemory(c->device, p.rbBuf, p.rbMem, 0) == VK_SUCCESS)
                    p.rbSize = need;
            }
        }
        if (p.rbSize >= need) {
            VkBufferImageCopy r{};
            r.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
            r.imageExtent = {static_cast<uint32_t>(w), static_cast<uint32_t>(hh), 1};
            vkCmdCopyImageToBuffer(cmd, p.present.image, VK_IMAGE_LAYOUT_GENERAL, p.rbBuf, 1, &r);
            if (nimg == 2) {
                r.bufferOffset = one;
                vkCmdCopyImageToBuffer(cmd, p.hudless.image, VK_IMAGE_LAYOUT_GENERAL, p.rbBuf, 1, &r);
            }
            p.rbRecorded = true;
            p.rbW = static_cast<uint32_t>(w);
            p.rbH = static_cast<uint32_t>(hh);
            p.rbImages = nimg;
        }
    }
    ownership(cmd, c->queueFamily, imgs, false);
    vkEndCommandBuffer(cmd);
    uint64_t value = ++p.copyValue;
    VkSemaphore signals[2] = {p.vkVkDone, p.copyTimeline};
    uint64_t signalValues[2] = {0, value};
    VkTimelineSemaphoreSubmitInfo tsi{VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO};
    tsi.signalSemaphoreValueCount = 2;
    tsi.pSignalSemaphoreValues = signalValues;
    VkPipelineStageFlags stage = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
    VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    si.pNext = &tsi;
    si.waitSemaphoreCount = 1;
    si.pWaitSemaphores = &p.vkGlReady;
    si.pWaitDstStageMask = &stage;
    si.commandBufferCount = 1;
    si.pCommandBuffers = &cmd;
    si.signalSemaphoreCount = 2;
    si.pSignalSemaphores = signals;
    VkResult sr = vkQueueSubmit(c->queue, 1, &si, s.copyFence);
    g.glWaitSemaphoreEXT(p.glVkDone, 0, nullptr, static_cast<GLuint>(tex.size()), tex.data(), lay.data());
    uint64_t t2 = steadyNs();
    if (sr != VK_SUCCESS) return vkOk(c, sr, "vkQueueSubmit(copy)");
    if (p.rbRecorded) {
        vkWaitForFences(c->device, 1, &s.copyFence, VK_TRUE, UINT64_MAX);
        void *mapped = nullptr;
        size_t bytes = static_cast<size_t>(p.rbW) * p.rbH * 4 * p.rbImages;
        if (vkMapMemory(c->device, p.rbMem, 0, bytes, 0, &mapped) == VK_SUCCESS) {
            p.rbData.assign(static_cast<uint8_t *>(mapped), static_cast<uint8_t *>(mapped) + bytes);
            vkUnmapMemory(c->device, p.rbMem);
            p.rbReady = true;
        }
        p.rbWant = 0;
        p.rbRecorded = false;
    }
    Presenter::Job j;
    j.n = n;
    j.copyValue = value;
    j.slot = slot;
    j.flags = flags;
    std::memcpy(j.cam, cam, sizeof j.cam);
    j.w = w;
    j.h = hh;
    j.curW = curW;
    j.curH = curH;
    j.fg = fg;
    j.t0 = t0;
    j.t1 = t1;
    j.tSubmitted = t2;
    {
        std::lock_guard<std::mutex> lk(p.mx);
        j.depth = static_cast<int>(p.jobsSubmitted - p.jobsDone.load());
        p.jobs.push_back(j);
        p.jobsSubmitted++;
    }
    p.cv.notify_all();
    p.tSlotWait += t1 - t0;
    p.tGlBlit += tg - t1;
    p.tCopySubmit += t2 - tg;
    p.depthSum += static_cast<uint64_t>(j.depth);
    p.renderFrames++;
    return true;
}

void presenterQuiesce(Context *c) {
    if (c->presenter) drainThread(*c->presenter);
}
#else
void presenterQuiesce(Context *) {}
#endif

/**
 * One upscaler frame, whatever the backend. GL hands the shared images to Vulkan, record(cmd) adds the backend's
 * work between the queue-family acquire and release, GL waits for Vulkan. The batch is ALWAYS submitted (even if
 * the backend failed to record) so the GL wait can never deadlock. Returns the submit result.
 */
template<class F>
VkResult submitShared(Context *c, F &&record) {
    Targets &t = c->targets;
    Gl &g = c->gl;
    std::array<GLuint, IMAGE_COUNT> tex{};
    std::array<GLenum, IMAGE_COUNT> layouts{};
    for (int i = 0; i < IMAGE_COUNT; i++) {
        tex[i] = t.images[i].glTexture;
        layouts[i] = GL_LAYOUT_GENERAL_EXT;
    }
    g.glSignalSemaphoreEXT(t.glGlReady, 0, nullptr, IMAGE_COUNT, tex.data(), layouts.data());
    g.glFlush();

    uint32_t i = static_cast<uint32_t>(c->frame++ % FRAMES);
    VkCommandBuffer cmd = c->commands[i];
    vkWaitForFences(c->device, 1, &c->fences[i], VK_TRUE, UINT64_MAX);
    vkResetFences(c->device, 1, &c->fences[i]);
    VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    vkResetCommandBuffer(cmd, 0);
    vkBeginCommandBuffer(cmd, &bi);
    transfer(c, cmd, true);
    record(cmd);
    transfer(c, cmd, false);
    vkEndCommandBuffer(cmd);
    VkPipelineStageFlags stage = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
    VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    si.waitSemaphoreCount = 1;
    si.pWaitSemaphores = &t.vkGlReady;
    si.pWaitDstStageMask = &stage;
    si.commandBufferCount = 1;
    si.pCommandBuffers = &cmd;
    si.signalSemaphoreCount = 1;
    si.pSignalSemaphores = &t.vkVkReady;
    VkResult res = vkQueueSubmit(c->queue, 1, &si, c->fences[i]);
    g.glWaitSemaphoreEXT(t.glVkReady, 0, nullptr, IMAGE_COUNT, tex.data(), layouts.data());
    return res;
}

Context *ctx(jlong p) {
    return reinterpret_cast<Context *>(p);
}

jstring str(JNIEnv *env, const std::string &s) {
    return env->NewStringUTF(s.c_str());
}

} // namespace

// ------------------------------------------------------------------ JNI entry points

#define JNIFN(ret, name) extern "C" JNIEXPORT ret JNICALL Java_dev_whalestorm_nhupscale_bridge_NativeBridge_##name

/** Creates the context. Never returns 0; check error() afterwards. dataPath: writable folder (NGX logs, DLSS DLL). */
JNIFN(jlong, create)(JNIEnv *env, jclass, jstring dataPath) {
    auto *c = new Context();
    const jchar *chars = env->GetStringChars(dataPath, nullptr);
    jsize len = env->GetStringLength(dataPath);
    c->dataPath.clear();
    for (jsize i = 0; i < len; i++) {
        uint32_t u = chars[i];
        if (u >= 0xD800 && u < 0xDC00 && i + 1 < len) { // surrogate pair (wchar_t is UTF-32 on Linux)
            uint32_t lo = chars[i + 1];
            if (sizeof(wchar_t) == 4 && lo >= 0xDC00 && lo < 0xE000) {
                u = 0x10000 + ((u - 0xD800) << 10) + (lo - 0xDC00);
                i++;
            }
        }
        c->dataPath.push_back(static_cast<wchar_t>(u));
    }
    env->ReleaseStringChars(dataPath, chars);
    if (!loadGl(c)) return reinterpret_cast<jlong>(c);
    uint8_t uuid[VK_UUID_SIZE] = {};
    c->gl.glGetUnsignedBytei_vEXT(GL_DEVICE_UUID_EXT, 0, uuid);
    runOnLargeStack([&] {
        if (createInstance(c) && pickDevice(c, uuid) && createDevice(c)) {
            // NGX only exists in NVIDIA's driver: don't load it on other GPUs (the bridge itself is vendor-neutral).
            if (c->vendorId == 0x10DE) initNgx(c);
            else c->ngxStatus = "NGX skipped: not an NVIDIA GPU (vendor " + hex(c->vendorId) + ")";
        }
    });
    return reinterpret_cast<jlong>(c);
}

JNIFN(jstring, error)(JNIEnv *env, jclass, jlong p) {
    return str(env, ctx(p)->error);
}

JNIFN(jstring, info)(JNIEnv *env, jclass, jlong p) {
    return str(env, ctx(p)->info);
}

JNIFN(jstring, ngxStatus)(JNIEnv *env, jclass, jlong p) {
    return str(env, ctx(p)->ngxStatus);
}

/**
 * (Re)creates the shared images at the given sizes. New objects are made before the old ones are
 * deleted, so recycled GL ids can never alias what GLSM thinks is bound.
 */
JNIFN(jboolean, resize)(JNIEnv *, jclass, jlong p, jint renderW, jint renderH, jint outW, jint outH) {
    Context *c = ctx(p);
    presenterQuiesce(c);
    if (!c->device) return JNI_FALSE;
    c->gl.glFinish();
    vkDeviceWaitIdle(c->device);
    Targets old = c->targets;
    c->targets = Targets{};
    Targets &t = c->targets;
    t.renderWidth = renderW;
    t.renderHeight = renderH;
    t.outputWidth = outW;
    t.outputHeight = outH;
    bool ok = true;
    for (int i = 0; i < IMAGE_COUNT && ok; i++) {
        bool out = i == OUTPUT;
        ok = createShared(c, t.images[i], i, out ? outW : renderW, out ? outH : renderH);
    }
    ok = ok && createSemaphore(c, t.vkGlReady, t.glGlReady) && createSemaphore(c, t.vkVkReady, t.glVkReady);
    if (ok) {
        Gl &g = c->gl;
        g.glCreateFramebuffers(1, &t.prepareFbo);
        for (int i = 0; i < 3; i++) g.glNamedFramebufferTexture(t.prepareFbo, GL_COLOR_ATTACHMENT0_ + i, t.images[i].glTexture, 0);
        GLenum bufs[3] = {GL_COLOR_ATTACHMENT0_, GL_COLOR_ATTACHMENT0_ + 1, GL_COLOR_ATTACHMENT0_ + 2};
        g.glNamedFramebufferDrawBuffers(t.prepareFbo, 3, bufs);
        g.glCreateFramebuffers(1, &t.outputFbo);
        g.glNamedFramebufferTexture(t.outputFbo, GL_COLOR_ATTACHMENT0_, t.images[OUTPUT].glTexture, 0);
        if (g.glCheckNamedFramebufferStatus(t.prepareFbo, GL_FRAMEBUFFER_) != GL_FRAMEBUFFER_COMPLETE_
            || g.glCheckNamedFramebufferStatus(t.outputFbo, GL_FRAMEBUFFER_) != GL_FRAMEBUFFER_COMPLETE_) {
            ok = fail(c, "shared framebuffers incomplete");
        }
    }
    destroyTargets(c, old);
    if (!ok) destroyTargets(c, c->targets);
    return ok ? JNI_TRUE : JNI_FALSE;
}

/** 0..3 = shared textures (color, depth, motion, output), 4 = prepare FBO (color/depth/motion), 5 = output FBO. */
JNIFN(jint, glObject)(JNIEnv *, jclass, jlong p, jint which) {
    Targets &t = ctx(p)->targets;
    if (which >= 0 && which < IMAGE_COUNT) return static_cast<jint>(t.images[which].glTexture);
    if (which == 4) return static_cast<jint>(t.prepareFbo);
    if (which == 5) return static_cast<jint>(t.outputFbo);
    return 0;
}

/**
 * Phase 2 round trip. GL hands all shared images to Vulkan; Vulkan clears OUTPUT to the given color
 * and copies the left half of COLOR into the left half of OUTPUT; GL waits until that is done.
 * Afterwards OUTPUT can be blitted by the caller. The Vulkan batch is ALWAYS submitted, so the GL
 * wait can never deadlock.
 */
JNIFN(jboolean, debugRoundTrip)(JNIEnv *, jclass, jlong p, jfloat r, jfloat g_, jfloat b, jfloat a) {
    Context *c = ctx(p);
    Targets &t = c->targets;
    if (!c->device || !t.prepareFbo) return JNI_FALSE;
    Gl &g = c->gl;
    std::array<GLuint, IMAGE_COUNT> tex{};
    std::array<GLenum, IMAGE_COUNT> layouts{};
    for (int i = 0; i < IMAGE_COUNT; i++) {
        tex[i] = t.images[i].glTexture;
        layouts[i] = GL_LAYOUT_GENERAL_EXT;
    }
    g.glSignalSemaphoreEXT(t.glGlReady, 0, nullptr, IMAGE_COUNT, tex.data(), layouts.data());
    g.glFlush();

    uint32_t i = static_cast<uint32_t>(c->frame++ % FRAMES);
    VkCommandBuffer cmd = c->commands[i];
    vkWaitForFences(c->device, 1, &c->fences[i], VK_TRUE, UINT64_MAX);
    vkResetFences(c->device, 1, &c->fences[i]);
    VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    vkResetCommandBuffer(cmd, 0);
    vkBeginCommandBuffer(cmd, &bi);
    transfer(c, cmd, true);

    VkClearColorValue color{};
    color.float32[0] = r;
    color.float32[1] = g_;
    color.float32[2] = b;
    color.float32[3] = a;
    VkImageSubresourceRange range{VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
    vkCmdClearColorImage(cmd, t.images[OUTPUT].image, VK_IMAGE_LAYOUT_GENERAL, &color, 1, &range);
    VkMemoryBarrier mb{VK_STRUCTURE_TYPE_MEMORY_BARRIER};
    mb.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
    mb.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT | VK_ACCESS_TRANSFER_READ_BIT;
    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 1, &mb, 0, nullptr, 0, nullptr);
    VkImageCopy copy{};
    copy.srcSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    copy.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    copy.extent = {std::min(t.renderWidth, t.outputWidth) / 2, std::min(t.renderHeight, t.outputHeight), 1};
    vkCmdCopyImage(cmd, t.images[COLOR].image, VK_IMAGE_LAYOUT_GENERAL, t.images[OUTPUT].image, VK_IMAGE_LAYOUT_GENERAL, 1, &copy);

    transfer(c, cmd, false);
    vkEndCommandBuffer(cmd);
    VkPipelineStageFlags stage = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
    VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    si.waitSemaphoreCount = 1;
    si.pWaitSemaphores = &t.vkGlReady;
    si.pWaitDstStageMask = &stage;
    si.commandBufferCount = 1;
    si.pCommandBuffers = &cmd;
    si.signalSemaphoreCount = 1;
    si.pSignalSemaphores = &t.vkVkReady;
    VkResult res = vkQueueSubmit(c->queue, 1, &si, c->fences[i]);

    g.glWaitSemaphoreEXT(t.glVkReady, 0, nullptr, IMAGE_COUNT, tex.data(), layouts.data());
    return vkOk(c, res, "vkQueueSubmit") ? JNI_TRUE : JNI_FALSE;
}

/** NGX's recommended render size for an output size and quality (0 MaxPerf .. 3 UltraQuality, 5 DLAA); packed w<<32|h, 0 on failure. */
JNIFN(jlong, optimalRenderSize)(JNIEnv *, jclass, jlong p, jint outW, jint outH, jint quality) {
    Context *c = ctx(p);
    if (!c->parameters) return 0;
    unsigned int w = 0, h = 0, maxW = 0, maxH = 0, minW = 0, minH = 0;
    float sharp = 0;
    NVSDK_NGX_Result r = NGX_DLSS_GET_OPTIMAL_SETTINGS(c->parameters, static_cast<unsigned>(outW), static_cast<unsigned>(outH),
        static_cast<NVSDK_NGX_PerfQuality_Value>(quality), &w, &h, &maxW, &maxH, &minW, &minH, &sharp);
    if (NVSDK_NGX_FAILED(r) || w == 0 || h == 0) {
        fail(c, "NGX has no render size for quality " + std::to_string(quality));
        return 0;
    }
    return (static_cast<jlong>(w) << 32) | h;
}

/**
 * Everything NGX_DLSS_GET_OPTIMAL_SETTINGS answers for one tier: out = {optW, optH, maxW, maxH, minW, minH,
 * sharpness*1000}. The max/min pair is the dynamic render-size range the tier accepts at evaluate time
 * (InRenderSubrectDimensions outside it gives NVSDK_NGX_Result_FAIL_InvalidParameter, 0xBAD00005). Returns the NGX
 * result (0x1 = success); does not set error() because unsupported tiers (UltraQuality) are expected.
 */
JNIFN(jint, dlssRange)(JNIEnv *env, jclass, jlong p, jint outW, jint outH, jint quality, jintArray out) {
    Context *c = ctx(p);
    if (!c->parameters || !out || env->GetArrayLength(out) < 7) return 0;
    unsigned int w = 0, h = 0, maxW = 0, maxH = 0, minW = 0, minH = 0;
    float sharp = 0;
    NVSDK_NGX_Result r = NGX_DLSS_GET_OPTIMAL_SETTINGS(c->parameters, static_cast<unsigned>(outW), static_cast<unsigned>(outH),
        static_cast<NVSDK_NGX_PerfQuality_Value>(quality), &w, &h, &maxW, &maxH, &minW, &minH, &sharp);
    jint v[7] = {static_cast<jint>(w), static_cast<jint>(h), static_cast<jint>(maxW), static_cast<jint>(maxH), static_cast<jint>(minW),
        static_cast<jint>(minH), static_cast<jint>(sharp * 1000.0f)};
    env->SetIntArrayRegion(out, 0, 7, v);
    return static_cast<jint>(r);
}

/** Times evaluate had to move the render subrect into the created tier's range (Java should keep this at 0). */
JNIFN(jlong, dlssSubrectClamps)(JNIEnv *, jclass, jlong p) {
    return static_cast<jlong>(ctx(p)->targets.subrectClamps);
}

/** Creates the DLSS feature for the current shared images. quality: NVSDK_NGX_PerfQuality_Value; preset: render preset (11 = K). */
JNIFN(jboolean, createDlss)(JNIEnv *, jclass, jlong p, jint quality, jint preset) {
    Context *c = ctx(p);
    presenterQuiesce(c);
    Targets &t = c->targets;
    if (!c->device || !c->ngx || !c->parameters || !t.prepareFbo) return fail(c, "createDlss: no NGX or no shared images") ? JNI_TRUE : JNI_FALSE;
    vkDeviceWaitIdle(c->device);
    if (t.dlss) {
        NVSDK_NGX_VULKAN_ReleaseFeature(t.dlss);
        t.dlss = nullptr;
    }
    for (const char *key : {NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_DLAA, NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_Quality,
             NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_Balanced, NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_Performance,
             NVSDK_NGX_Parameter_DLSS_Hint_Render_Preset_UltraPerformance}) {
        NVSDK_NGX_Parameter_SetUI(c->parameters, key, static_cast<unsigned int>(preset));
    }
    NVSDK_NGX_DLSS_Create_Params create{};
    create.Feature.InWidth = t.renderWidth;
    create.Feature.InHeight = t.renderHeight;
    create.Feature.InTargetWidth = t.outputWidth;
    create.Feature.InTargetHeight = t.outputHeight;
    create.Feature.InPerfQualityValue = static_cast<NVSDK_NGX_PerfQuality_Value>(quality);
    {
        // Remember the tier's dynamic range so evaluate can never hand NGX a subrect outside it.
        unsigned int ow = 0, oh = 0, mxW = 0, mxH = 0, mnW = 0, mnH = 0;
        float sh = 0;
        NVSDK_NGX_Result rr = NGX_DLSS_GET_OPTIMAL_SETTINGS(c->parameters, t.outputWidth, t.outputHeight,
            static_cast<NVSDK_NGX_PerfQuality_Value>(quality), &ow, &oh, &mxW, &mxH, &mnW, &mnH, &sh);
        bool ok = !NVSDK_NGX_FAILED(rr) && mnW > 0 && mnH > 0 && mxW >= mnW && mxH >= mnH;
        t.dlssMinW = ok ? mnW : 0;
        t.dlssMinH = ok ? mnH : 0;
        t.dlssMaxW = ok ? mxW : 0;
        t.dlssMaxH = ok ? mxH : 0;
    }
    // Created at the MAX render size. SDK 310.9.16 has no dynamic-resolution create flag for DLSS SR: the feature
    // takes any render size between NVSDK_NGX_Parameter_DLSS_Get_Dynamic_Min/Max_Render_* per frame via
    // InRenderSubrectDimensions (no DLSSG-style DynamicResolution flag exists for SR).
    // Motion vectors at render resolution, without jitter; LDR input after the pack's tonemap; depth not inverted.
    create.InFeatureCreateFlags = NVSDK_NGX_DLSS_Feature_Flags_MVLowRes | NVSDK_NGX_DLSS_Feature_Flags_AutoExposure;
    VkCommandBuffer cmd = c->commands[0];
    vkWaitForFences(c->device, 1, &c->fences[0], VK_TRUE, UINT64_MAX);
    VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    vkResetCommandBuffer(cmd, 0);
    vkBeginCommandBuffer(cmd, &bi);
    NVSDK_NGX_Result r = NGX_VULKAN_CREATE_DLSS_EXT1(c->device, cmd, 1, 1, &t.dlss, c->parameters, &create);
    vkEndCommandBuffer(cmd);
    if (NVSDK_NGX_FAILED(r)) {
        char b[96];
        std::snprintf(b, sizeof b, "DLSS feature creation failed, NGX result 0x%08X", static_cast<unsigned>(r));
        t.dlss = nullptr;
        return fail(c, b) ? JNI_TRUE : JNI_FALSE;
    }
    VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    si.commandBufferCount = 1;
    si.pCommandBuffers = &cmd;
    vkResetFences(c->device, 1, &c->fences[0]);
    VkResult res = vkQueueSubmit(c->queue, 1, &si, c->fences[0]);
    vkWaitForFences(c->device, 1, &c->fences[0], VK_TRUE, UINT64_MAX);
    return vkOk(c, res, "vkQueueSubmit(create DLSS)") ? JNI_TRUE : JNI_FALSE;
}

/**
 * One DLSS frame. GL has written COLOR/DEPTH/MOTION through the prepare FBO; GL hands the images to
 * Vulkan, DLSS writes OUTPUT, GL waits for it. The batch is ALWAYS submitted (even if DLSS fails) so
 * the GL wait can never deadlock. Returns false if DLSS reported an error.
 */
JNIFN(jboolean, evaluate)(JNIEnv *, jclass, jlong p, jfloat jitterX, jfloat jitterY, jfloat frameMs, jboolean reset, jint curW, jint curH) {
    Context *c = ctx(p);
    Targets &t = c->targets;
    // Every refusal names its reason: an empty error made "DLSS disabled: evaluate: " (QA2 DBG-debugBridge).
    if (!c->device) return fail(c, "DLSS evaluate: no Vulkan device") ? JNI_TRUE : JNI_FALSE;
    if (!t.prepareFbo) return fail(c, "DLSS evaluate: no shared images") ? JNI_TRUE : JNI_FALSE;
    if (!t.dlss) {
        return fail(c, "DLSS evaluate: the shared images were re-created without a DLSS feature") ? JNI_TRUE : JNI_FALSE;
    }
    NVSDK_NGX_Result r = NVSDK_NGX_Result_Success;
    VkResult res = submitShared(c, [&](VkCommandBuffer cmd) {
        NVSDK_NGX_VK_DLSS_Eval_Params eval{};
        eval.Feature.pInColor = &t.images[COLOR].resource;
        eval.Feature.pInOutput = &t.images[OUTPUT].resource;
        eval.pInDepth = &t.images[DEPTH].resource;
        eval.pInMotionVectors = &t.images[MOTION].resource;
        eval.InJitterOffsetX = jitterX;
        eval.InJitterOffsetY = jitterY;
        // Dynamic resolution: the feature was created for the MAX render size (t.renderWidth/Height); the
        // current frame is a sub-rectangle at the origin of the input images. No feature recreate when it changes.
        // Motion vectors and jitter are produced in current-size render pixels, so MV scale stays 1.
        uint32_t sw = (curW > 0 && static_cast<uint32_t>(curW) <= t.renderWidth) ? static_cast<uint32_t>(curW) : t.renderWidth;
        uint32_t sh = (curH > 0 && static_cast<uint32_t>(curH) <= t.renderHeight) ? static_cast<uint32_t>(curH) : t.renderHeight;
        // Last line of defence: NGX rejects a subrect outside the created tier's [min, max] range with 0xBAD00005.
        // Java keeps the render size inside it; this only counts (and fixes) a slip.
        uint32_t cw = sw, ch = sh;
        if (t.dlssMinW && sw < t.dlssMinW) sw = std::min(t.dlssMinW, t.renderWidth);
        if (t.dlssMinH && sh < t.dlssMinH) sh = std::min(t.dlssMinH, t.renderHeight);
        if (t.dlssMaxW && sw > t.dlssMaxW) sw = t.dlssMaxW;
        if (t.dlssMaxH && sh > t.dlssMaxH) sh = t.dlssMaxH;
        if (cw != sw || ch != sh) t.subrectClamps++;
        eval.InRenderSubrectDimensions = {sw, sh};
        eval.InReset = reset ? 1 : 0;
        eval.InMVScaleX = 1.0F;
        eval.InMVScaleY = 1.0F;
        eval.InFrameTimeDeltaInMsec = frameMs;
        r = NGX_VULKAN_EVALUATE_DLSS_EXT(cmd, t.dlss, c->parameters, &eval);
    });
    if (NVSDK_NGX_FAILED(r)) {
        char b[96];
        std::snprintf(b, sizeof b, "DLSS evaluate failed, NGX result 0x%08X", static_cast<unsigned>(r));
        fail(c, b);
    }
    return (vkOk(c, res, "vkQueueSubmit(DLSS)") && !NVSDK_NGX_FAILED(r)) ? JNI_TRUE : JNI_FALSE;
}

// ------------------------------------------------------------------ AMD FSR upscaler backend (Windows: SDK 2.4 loader; Linux: FSR 4 provider .so or our FSR 3.1 build)

/** Before create(): give the next context Vulkan 1.3 and the optional features the FSR upscaler can use. */
JNIFN(void, upscalerSupport)(JNIEnv *, jclass, jboolean on) {
    g_upscalerSupport = on == JNI_TRUE;
}

/** PCI vendor id of the Vulkan device (0x10DE NVIDIA, 0x1002 AMD, 0x8086 Intel), 0 if none. */
JNIFN(jint, vendorId)(JNIEnv *, jclass, jlong p) {
    return static_cast<jint>(ctx(p)->vendorId);
}

/**
 * Loads an FSR library exposing the ffx API (full path): AMD's amd_fidelityfx_loader_vk.dll on Windows; on Linux a
 * player-supplied / bundled FSR 4 provider (.so, SDK 2.4 API) or our own FSR 3.1 build (legacy = SDK 1.1.4 API).
 * Returns false with error() set. Status line in fsrStatus().
 */
JNIFN(jboolean, fsrLoad)(JNIEnv *env, jclass, jlong p, jstring libraryPath, jboolean legacy) {
    Context *c = ctx(p);
    if (!c->device) return fail(c, "fsrLoad: no Vulkan device") ? JNI_TRUE : JNI_FALSE;
    if (c->fsr) return JNI_TRUE;
    const jchar *chars = env->GetStringChars(libraryPath, nullptr);
    std::u16string path(reinterpret_cast<const char16_t *>(chars), env->GetStringLength(libraryPath));
    env->ReleaseStringChars(libraryPath, chars);
    std::string err;
    c->fsr = fsr::load(path, legacy == JNI_TRUE, err);
    if (!c->fsr) {
        c->fsrStatus = "load failed: " + err;
        return fail(c, err) ? JNI_TRUE : JNI_FALSE;
    }
    fsr::setInstance(c->fsr, c->instance);
    c->fsrStatus = "loaded; versions offered for this GPU: " + fsr::versions(c->fsr, c->physicalDevice, c->device);
    return JNI_TRUE;
}

/** Unloads the FSR library (and its context) so another one can be tried. */
JNIFN(void, fsrUnload)(JNIEnv *, jclass, jlong p) {
    Context *c = ctx(p);
    if (!c->fsr) return;
    if (c->device) vkDeviceWaitIdle(c->device);
    fsr::unload(c->fsr);
    c->fsr = nullptr;
    c->fsrInfo.clear();
    c->fsrStatus = "not loaded";
}

JNIFN(jstring, fsrStatus)(JNIEnv *env, jclass, jlong p) {
    Context *c = ctx(p);
    return str(env, c->fsrStatus + (c->fsrInfo.empty() ? "" : " | context: " + c->fsrInfo));
}

/** Errors and warnings FSR's runtime reported since the last call. */
JNIFN(jstring, fsrMessages)(JNIEnv *env, jclass, jlong) {
    return str(env, fsr::takeMessages());
}

/**
 * Creates the FSR context for the current shared images (max render size -> output size). flags: fsr::CREATE_*.
 * version: empty = the API's choice, else part of an offered version name (pins it).
 */
JNIFN(jboolean, createFsr)(JNIEnv *env, jclass, jlong p, jint flags, jstring version) {
    Context *c = ctx(p);
    Targets &t = c->targets;
    if (!c->device || !c->fsr || !t.prepareFbo) return fail(c, "createFsr: FSR not loaded or no shared images") ? JNI_TRUE : JNI_FALSE;
    presenterQuiesce(c);
    vkDeviceWaitIdle(c->device);
    std::string want;
    if (version) {
        const char *u = env->GetStringUTFChars(version, nullptr);
        want = u;
        env->ReleaseStringUTFChars(version, u);
    }
    std::string info, err;
    if (!fsr::create(c->fsr, c->physicalDevice, c->device, t.renderWidth, t.renderHeight, t.outputWidth, t.outputHeight,
            static_cast<uint32_t>(flags), want, info, err)) {
        c->fsrInfo.clear();
        return fail(c, err) ? JNI_TRUE : JNI_FALSE;
    }
    c->fsrInfo = info;
    return JNI_TRUE;
}

JNIFN(void, destroyFsr)(JNIEnv *, jclass, jlong p) {
    Context *c = ctx(p);
    if (c->device && c->fsr && fsr::hasContext(c->fsr)) {
        presenterQuiesce(c);
        vkDeviceWaitIdle(c->device);
        fsr::destroyContext(c->fsr);
    }
    c->fsrInfo.clear();
}

/** FSR's render size for an output size and quality (0 NativeAA, 1 Quality, 2 Balanced, 3 Performance, 4 Ultra Perf.); w<<32|h, 0 on failure. */
JNIFN(jlong, fsrRenderSize)(JNIEnv *, jclass, jlong p, jint outW, jint outH, jint quality) {
    Context *c = ctx(p);
    uint32_t w = 0, h = 0;
    if (!c->fsr || !fsr::renderSize(c->fsr, c->physicalDevice, c->device, outW, outH, quality, w, h)) return 0;
    return (static_cast<jlong>(w) << 32) | h;
}

/**
 * One FSR frame (same image hand-over as evaluate). v (12 floats): jitterX, jitterY (render px), frameMs, reset (0/1),
 * current render width, height, near, far, fovY (rad), sharpness (<0 = off, else 0..1), flags (fsr::DISPATCH_*),
 * motion-vector scale.
 */
JNIFN(jboolean, evaluateFsr)(JNIEnv *env, jclass, jlong p, jfloatArray values) {
    Context *c = ctx(p);
    Targets &t = c->targets;
    if (!c->device || !t.prepareFbo) return fail(c, "FSR evaluate: no Vulkan device or shared images") ? JNI_TRUE : JNI_FALSE;
    if (!c->fsr || !fsr::hasContext(c->fsr)) return fail(c, "FSR evaluate: no FSR context") ? JNI_TRUE : JNI_FALSE;
    float v[12] = {};
    env->GetFloatArrayRegion(values, 0, std::min<jsize>(12, env->GetArrayLength(values)), v);
    auto img = [&](int i) {
        fsr::Image m;
        m.image = t.images[i].image;
        m.format = VK_FORMATS[i];
        m.width = i == OUTPUT ? t.outputWidth : t.renderWidth;
        m.height = i == OUTPUT ? t.outputHeight : t.renderHeight;
        m.usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT
            | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        return m;
    };
    fsr::Dispatch d;
    d.color = img(COLOR);
    d.depth = img(DEPTH);
    d.motion = img(MOTION);
    d.output = img(OUTPUT);
    d.jitterX = v[0];
    d.jitterY = v[1];
    d.frameMs = v[2];
    d.reset = v[3] != 0;
    uint32_t cw = static_cast<uint32_t>(v[4]), ch = static_cast<uint32_t>(v[5]);
    d.renderW = (cw > 0 && cw <= t.renderWidth) ? cw : t.renderWidth;
    d.renderH = (ch > 0 && ch <= t.renderHeight) ? ch : t.renderHeight;
    d.outW = t.outputWidth;
    d.outH = t.outputHeight;
    d.cameraNear = v[6];
    d.cameraFar = v[7];
    d.fovY = v[8];
    d.sharpness = v[9];
    d.flags = static_cast<uint32_t>(v[10]);
    d.mvScaleX = d.mvScaleY = v[11] == 0 ? 1.0F : v[11];
    bool ok = true;
    std::string err;
    VkResult res = submitShared(c, [&](VkCommandBuffer cmd) {
        d.cmd = cmd;
        ok = fsr::dispatch(c->fsr, d, err);
    });
    if (!ok) fail(c, err);
    return (vkOk(c, res, "vkQueueSubmit(FSR)") && ok) ? JNI_TRUE : JNI_FALSE;
}

JNIFN(jlong, frames)(JNIEnv *, jclass, jlong p) {
    return static_cast<jlong>(ctx(p)->frame);
}

JNIFN(void, destroy)(JNIEnv *, jclass, jlong p) {
    Context *c = ctx(p);
    if (c->gl.glFinish) c->gl.glFinish();
    // GL objects must be deleted here, on the render thread where the context is current.
    if (c->device) {
#ifdef _WIN32
        destroyPresenter(c);
#endif
        vkDeviceWaitIdle(c->device);
        fsr::unload(c->fsr); // FSR's context holds Vulkan objects of this device
        c->fsr = nullptr;
        destroyTargets(c, c->targets);
    }
    runOnLargeStack([&] { destroyAll(c); });
    delete c;
}

// ------------------------------------------------------------------ presentation JNI (Windows only; other platforms return false)

/** Sets up presentation on the current GL context's window. ffxDll: full path of amd_fidelityfx_vk.dll (may be empty). */
JNIFN(jboolean, presentInit)(JNIEnv *env, jclass, jlong h, jstring ffxDll) {
#ifdef _WIN32
    Context *c = ctx(h);
    bool ok = initPresenter(c);
    if (ok && ffxDll) {
        const jchar *chars = env->GetStringChars(ffxDll, nullptr);
        c->presenter->ffxPath.assign(reinterpret_cast<const wchar_t *>(chars), env->GetStringLength(ffxDll));
        env->ReleaseStringChars(ffxDll, chars);
    }
    if (!ok) destroyPresenter(c);
    return ok ? JNI_TRUE : JNI_FALSE;
#else
    return JNI_FALSE;
#endif
}

/** Copies the world image without HUD (read framebuffer srcFbo, w x h) for frame generation. GL only, no Vulkan work. */
JNIFN(jboolean, captureHudless)(JNIEnv *, jclass, jlong h, jint srcFbo, jint w, jint hh) {
#ifdef _WIN32
    Context *c = ctx(h);
    Presenter *p = c->presenter;
    if (!p || !ensureSharedImages(c, *p, w, hh)) return JNI_FALSE;
    glDrain(c);
    c->gl.glBlitNamedFramebuffer(srcFbo, p->hudlessFbo, 0, 0, w, hh, 0, hh, w, 0, 0x4000, 0x2600);
    return glStep(c, "glBlitNamedFramebuffer(hudless)") ? JNI_TRUE : JNI_FALSE;
#else
    return JNI_FALSE;
#endif
}

/**
 * Presents the finished frame (read framebuffer srcFbo, w x h) through the Vulkan swapchain, replacing SwapBuffers.
 * flags: 1 vsync, 2 FSR frame-generation swapchain, 4 generate a frame (world inputs valid this frame), 8 debug mirror,
 * 16 reset, 32 present on the game window itself (test; NVIDIA refuses it), 64 FSR debug view, 128 FSR debug tear/pacing lines, 256 depth uses an infinite far
 * plane (Distant Horizons encoding).
 * cam (20 floats): jitterX, jitterY (render px, as given to DLSS), frameMs, near, far, fovY (rad), position[3], up[3],
 * right[3], forward[3], current render width, height (dynamic resolution: sub-rectangle at the origin of the inputs).
 * Returns false if nothing was presented (the caller should SwapBuffers instead); error() says why.
 */
JNIFN(jboolean, present)(JNIEnv *env, jclass, jlong h, jint srcFbo, jint w, jint hh, jint flags, jfloatArray camArr) {
#ifdef _WIN32
    Context *c = ctx(h);
    Presenter *p = c->presenter;
    if (!p) return JNI_FALSE;
    float cam[20] = {};
    if (camArr && env->GetArrayLength(camArr) >= 20) env->GetFloatArrayRegion(camArr, 0, 20, cam);
    bool vsync = flags & 1, ffx = (flags & 2) != 0, mirror = (flags & 8) != 0;
    uint32_t imgReq = static_cast<uint32_t>((flags >> 13) & 7);
    if (imgReq < 2) imgReq = 3;
    if (imgReq != p->imagesRequest) {
        p->imagesRequest = imgReq;
        p->recreate = true;
    }
    int modeReq = (flags >> 9) & 3;
    if (modeReq != p->modeRequest) {
        p->modeRequest = modeReq;
        p->recreate = true;
    }
    auto nowNs = [] { return static_cast<uint64_t>(std::chrono::duration_cast<std::chrono::nanoseconds>(std::chrono::steady_clock::now().time_since_epoch()).count()); };
    uint64_t tStart = nowNs();
    bool async = (flags & 2048) != 0;
    uint32_t createFlags = ((flags & 256) ? FFX_FRAMEGENERATION_ENABLE_DEPTH_INFINITE : 0) | (async ? FFX_FRAMEGENERATION_ENABLE_ASYNC_WORKLOAD_SUPPORT : 0);
    if (vsync != p->vsync || ffx != p->ffxMode || (ffx && createFlags != p->fgCreateFlags)) {
        p->fgCreateFlags = createFlags;
        p->vsync = vsync;
        p->ffxMode = ffx;
        p->recreate = true;
    }
    // Threaded presentation (65536): ring depth in bits 17-19 (0 = 3 slots); bit 20 = FSR async work on the
    // compute-only queue family.
    bool threaded = (flags & 65536) != 0;
    bool computeQ = ffx && (flags & (1 << 20)) != 0 && c->computeQueue != VK_NULL_HANDLE;
    int ringK = (flags >> 17) & 7;
    if (ringK < 2) ringK = 3;
    if (p->threadRecreate.exchange(false)) p->recreate = true;
    if (threaded != p->threadedSwapchain || computeQ != p->computeAsync) p->recreate = true;
    bool popup = (flags & (1 << 21)) != 0;
    if (popup != p->popup) p->recreate = true;
    // NVIDIA refuses a swapchain on the GL window itself (VK_ERROR_NATIVE_WINDOW_IN_USE_KHR): present into a
    // borderless child window covering the client area. Flag 32 = try the game window itself (test only).
    if (!p->surface) p->useChild = (flags & 32) == 0;
    if (!p->recreate) {
        RECT r;
        GetClientRect(p->window, &r);
        if (static_cast<uint32_t>(r.right - r.left) != p->width || static_cast<uint32_t>(r.bottom - r.top) != p->height) p->recreate = true;
    }
    // Anything below that waits for the device idle or rebuilds the swapchain needs the present thread idle.
    if (p->worker.joinable() && (!threaded || p->recreate || p->imageW != static_cast<uint32_t>(w) || p->imageH != static_cast<uint32_t>(hh))) {
        drainThread(*p);
        if (!threaded) stopThread(*p);
        if (p->threadFailed.load()) return fail(c, "present thread: " + p->threadError) ? JNI_TRUE : JNI_FALSE;
    }
    if (popup != p->popup) {
        // Different window kind: new window, new surface.
        destroySwapchain(c, *p);
        if (p->surface) vkDestroySurfaceKHR(c->instance, p->surface, nullptr);
        p->surface = VK_NULL_HANDLE;
        destroyChild(*p);
        p->popup = popup;
        p->useChild = true;
    }
    if (!ensureSharedImages(c, *p, w, hh)) return JNI_FALSE;
    if (p->recreate) {
        p->threadedSwapchain = threaded;
        p->computeAsync = computeQ;
    }
    if (p->recreate && !createSwapchain(c, *p, w, hh)) {
        p->recreate = true;
        return JNI_FALSE;
    }
    Targets &t = c->targets;
    // Current render size (dynamic resolution renders into the bottom-left corner of the max-size DLSS inputs).
    uint32_t curW = cam[18] >= 1.0F ? static_cast<uint32_t>(cam[18]) : t.renderWidth;
    uint32_t curH = cam[19] >= 1.0F ? static_cast<uint32_t>(cam[19]) : t.renderHeight;
    curW = std::min(curW, t.renderWidth);
    curH = std::min(curH, t.renderHeight);
    // The upscaler that filled DEPTH/MOTION this frame: DLSS, or the FSR upscaler backend (same shared images and
    // conventions). Requiring t.dlss made FG generate nothing with the FSR backend (QA2 FG-CH-FSRbackend).
    bool upscalerInputs = t.dlss || (c->fsr && fsr::hasContext(c->fsr));
    bool fg = ffx && (flags & 4) && p->fgContext && upscalerInputs && t.images[DEPTH].image && curW > 0 && curH > 0
        && curW <= p->width && curH <= p->height; // FSR FG: render size <= display size (no supersampling)
    if (threaded) return presentRender(c, *p, srcFbo, w, hh, flags, cam, fg, curW, curH, ringK) ? JNI_TRUE : JNI_FALSE;
    uint32_t fi = static_cast<uint32_t>(p->frame++ % FRAMES);
    if (fg && (p->fgRenderW != t.renderWidth || p->fgRenderH != t.renderHeight)) {
        vkDeviceWaitIdle(c->device);
        destroyFgInputs(c, *p);
        bool ok = true;
        for (int i = 0; i < FRAMES && ok; i++) {
            VkImageUsageFlags u = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT;
            ok = createPrivate(c, p->fgDepth[i], VK_FORMATS[DEPTH], t.renderWidth, t.renderHeight, u)
                && createPrivate(c, p->fgMotion[i], VK_FORMATS[MOTION], t.renderWidth, t.renderHeight, u);
        }
        if (!ok) {
            destroyFgInputs(c, *p);
            fg = false;
        } else {
            p->fgRenderW = t.renderWidth;
            p->fgRenderH = t.renderHeight;
        }
    }

    // GL: final frame -> shared image (flipped to top-down), then hand the images to Vulkan.
    Gl &g = c->gl;
    glDrain(c);
    g.glBlitNamedFramebuffer(srcFbo, p->presentFbo, 0, 0, w, hh, 0, hh, w, 0, 0x4000, 0x2600);
    if (!glStep(c, "glBlitNamedFramebuffer(present)")) return JNI_FALSE;
    std::vector<GLuint> tex = {p->present.glTexture, p->hudless.glTexture};
    std::vector<VkImage> imgs = {p->present.image, p->hudless.image};
    if (fg) {
        tex.push_back(t.images[DEPTH].glTexture);
        tex.push_back(t.images[MOTION].glTexture);
        imgs.push_back(t.images[DEPTH].image);
        imgs.push_back(t.images[MOTION].image);
    }
    std::vector<GLenum> lay(tex.size(), GL_LAYOUT_GENERAL_EXT);
    g.glSignalSemaphoreEXT(p->glGlReady, 0, nullptr, static_cast<GLuint>(tex.size()), tex.data(), lay.data());
    g.glFlush();

    VkCommandBuffer cmd = p->commands[fi];
    uint64_t tGl = nowNs();
    vkWaitForFences(c->device, 1, &p->fences[fi], VK_TRUE, UINT64_MAX);
    uint64_t tFence = nowNs();
    vkResetFences(c->device, 1, &p->fences[fi]);
    uint32_t idx = 0;
    auto acquire = p->ffxMode ? p->fn.pOutAcquireNextImageKHR : vkAcquireNextImageKHR;
    VkResult ar = acquire(c->device, p->swapchain, UINT64_MAX, p->acquired[fi], VK_NULL_HANDLE, &idx);
    uint64_t tAcq = nowNs();
    bool got = ar == VK_SUCCESS || ar == VK_SUBOPTIMAL_KHR;
    if (ar != VK_SUCCESS) p->recreate = true;
    if (!got) fg = false;

    VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    vkResetCommandBuffer(cmd, 0);
    vkBeginCommandBuffer(cmd, &bi);
    ownership(cmd, c->queueFamily, imgs, true);
    ffxReturnCode_t prepRes = FFX_API_RETURN_OK, cfgRes = FFX_API_RETURN_OK;
    if (got) {
        VkImage sw = p->images[idx];
        layout(cmd, sw, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        VkFilter filter = (p->width == static_cast<uint32_t>(w) && p->height == static_cast<uint32_t>(hh)) ? VK_FILTER_NEAREST : VK_FILTER_LINEAR;
        if (mirror) { // debug: mirrored left-right, proves the visible image comes from Vulkan
            VkImageBlit b{};
            b.srcSubresource = b.dstSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
            b.srcOffsets[0] = {w, 0, 0};
            b.srcOffsets[1] = {0, hh, 1};
            b.dstOffsets[1] = {static_cast<int32_t>(p->width), static_cast<int32_t>(p->height), 1};
            vkCmdBlitImage(cmd, p->present.image, VK_IMAGE_LAYOUT_GENERAL, sw, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1, &b, filter);
        } else {
            blit(cmd, p->present.image, w, hh, sw, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, p->width, p->height, false, filter);
        }
        layout(cmd, sw, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR);
        p->rbRecorded = false;
        if (p->rbWant) {
            int n = p->rbWant >= 2 ? 2 : 1;
            VkDeviceSize one = static_cast<VkDeviceSize>(w) * hh * 4, need = one * n;
            if (need > p->rbSize) {
                if (p->rbBuf) vkDestroyBuffer(c->device, p->rbBuf, nullptr);
                if (p->rbMem) vkFreeMemory(c->device, p->rbMem, nullptr);
                p->rbBuf = VK_NULL_HANDLE;
                p->rbMem = VK_NULL_HANDLE;
                p->rbSize = 0;
                VkBufferCreateInfo bci{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
                bci.size = need;
                bci.usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT;
                if (vkCreateBuffer(c->device, &bci, nullptr, &p->rbBuf) == VK_SUCCESS) {
                    VkMemoryRequirements req;
                    vkGetBufferMemoryRequirements(c->device, p->rbBuf, &req);
                    VkMemoryAllocateInfo ma{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
                    ma.allocationSize = req.size;
                    ma.memoryTypeIndex = hostVisibleType(c, req.memoryTypeBits);
                    if (ma.memoryTypeIndex != UINT32_MAX && vkAllocateMemory(c->device, &ma, nullptr, &p->rbMem) == VK_SUCCESS
                        && vkBindBufferMemory(c->device, p->rbBuf, p->rbMem, 0) == VK_SUCCESS)
                        p->rbSize = need;
                }
            }
            if (p->rbSize >= need) {
                VkBufferImageCopy r{};
                r.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
                r.imageExtent = {static_cast<uint32_t>(w), static_cast<uint32_t>(hh), 1};
                vkCmdCopyImageToBuffer(cmd, p->present.image, VK_IMAGE_LAYOUT_GENERAL, p->rbBuf, 1, &r);
                if (n == 2) {
                    r.bufferOffset = one;
                    vkCmdCopyImageToBuffer(cmd, p->hudless.image, VK_IMAGE_LAYOUT_GENERAL, p->rbBuf, 1, &r);
                }
                p->rbRecorded = true;
                p->rbW = static_cast<uint32_t>(w);
                p->rbH = static_cast<uint32_t>(hh);
                p->rbImages = n;
            }
        }
        if (fg) {
            PrivateImage &hd = p->fgHudless[fi], &dp = p->fgDepth[fi], &mv = p->fgMotion[fi];
            for (PrivateImage *pi : {&hd, &dp, &mv}) layout(cmd, pi->image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
            blit(cmd, p->hudless.image, w, hh, hd.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, p->width, p->height, false, filter);
            // Only the current render rectangle (rows 0..curH of the GL image = its bottom), flipped to top-down.
            blit(cmd, t.images[DEPTH].image, curW, curH, dp.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, curW, curH, true, VK_FILTER_NEAREST);
            blit(cmd, t.images[MOTION].image, curW, curH, mv.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, curW, curH, true, VK_FILTER_NEAREST);
            for (PrivateImage *pi : {&hd, &dp, &mv}) layout(cmd, pi->image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL);
        }
        fullBarrier(cmd);
        if (p->ffxMode) {
            uint32_t dbg = ((flags & 64) ? FFX_FRAMEGENERATION_FLAG_DRAW_DEBUG_VIEW : 0)
                | ((flags & 128) ? (FFX_FRAMEGENERATION_FLAG_DRAW_DEBUG_TEAR_LINES | FFX_FRAMEGENERATION_FLAG_DRAW_DEBUG_PACING_LINES) : 0);
            ffxConfigureDescFrameGeneration cfg{};
            cfg.header.type = FFX_API_CONFIGURE_DESC_TYPE_FRAMEGENERATION;
            cfg.swapChain = p->swapchain;
            cfg.frameGenerationCallback = fgDispatchCallback;
            cfg.frameGenerationCallbackUserContext = p;
            cfg.frameGenerationEnabled = fg;
            cfg.allowAsyncWorkloads = async;
            cfg.onlyPresentGenerated = (flags & 4096) != 0 && fg; // test: show only generated frames
            cfg.HUDLessColor = fg ? ffxImage(p->fgHudless[fi], FFX_API_RESOURCE_STATE_UNORDERED_ACCESS) : FfxApiResource{};
            cfg.flags = dbg;
            cfg.generationRect = {0, 0, static_cast<int32_t>(p->width), static_cast<int32_t>(p->height)};
            if (flags & 16) p->fgFrameId += 2; // a jump != 1 resets frame generation (teleport, camera cut)
            cfg.frameID = p->fgFrameId;
            cfgRes = p->ffx.Configure(&p->fgContext, &cfg.header);
            if (fg) {
                ffxDispatchDescFrameGenerationPrepareCameraInfo ci{};
                ci.header.type = FFX_API_DISPATCH_DESC_TYPE_FRAMEGENERATION_PREPARE_CAMERAINFO;
                std::memcpy(ci.cameraPosition, cam + 6, sizeof(float) * 3);
                std::memcpy(ci.cameraUp, cam + 9, sizeof(float) * 3);
                std::memcpy(ci.cameraRight, cam + 12, sizeof(float) * 3);
                std::memcpy(ci.cameraForward, cam + 15, sizeof(float) * 3);
                ffxDispatchDescFrameGenerationPrepare pr{};
                pr.header.type = FFX_API_DISPATCH_DESC_TYPE_FRAMEGENERATION_PREPARE;
                pr.header.pNext = &ci.header;
                pr.frameID = p->fgFrameId;
                pr.flags = dbg;
                pr.commandList = cmd;
                pr.renderSize = {curW, curH};
                pr.jitterOffset = {cam[0], -cam[1]};      // image flipped vertically
                pr.motionVectorScale = {1.0F, -1.0F};     // render-pixel motion vectors, flipped vertically
                pr.frameTimeDelta = cam[2];
                pr.cameraNear = cam[3];
                pr.cameraFar = cam[4];
                pr.cameraFovAngleVertical = cam[5];
                pr.viewSpaceToMetersFactor = 1.0F;        // one block = one metre
                pr.depth = ffxImage(p->fgDepth[fi], FFX_API_RESOURCE_STATE_UNORDERED_ACCESS);
                pr.motionVectors = ffxImage(p->fgMotion[fi], FFX_API_RESOURCE_STATE_UNORDERED_ACCESS);
                prepRes = p->ffx.Dispatch(&p->fgContext, &pr.header);
                p->generatedFrames++;
            }
            p->fgFrameId++;
        }
    }
    ownership(cmd, c->queueFamily, imgs, false);
    vkEndCommandBuffer(cmd);

    VkSemaphore waits[2] = {p->vkGlReady, p->acquired[fi]};
    VkPipelineStageFlags stages[2] = {VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT};
    VkSemaphore signals[2] = {p->vkVkDone, got ? p->renderDone[idx] : VK_NULL_HANDLE};
    VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    si.waitSemaphoreCount = got ? 2 : 1;
    si.pWaitSemaphores = waits;
    si.pWaitDstStageMask = stages;
    si.commandBufferCount = 1;
    si.pCommandBuffers = &cmd;
    si.signalSemaphoreCount = got ? 2 : 1;
    si.pSignalSemaphores = signals;
    uint64_t tRec = nowNs();
    VkResult sr = vkQueueSubmit(c->queue, 1, &si, p->fences[fi]);
    uint64_t tSub = nowNs();
    VkResult pr = VK_SUCCESS;
    if (got && sr == VK_SUCCESS) {
        VkPresentInfoKHR pi{VK_STRUCTURE_TYPE_PRESENT_INFO_KHR};
        pi.waitSemaphoreCount = 1;
        pi.pWaitSemaphores = &p->renderDone[idx];
        pi.swapchainCount = 1;
        pi.pSwapchains = &p->swapchain;
        pi.pImageIndices = &idx;
        pr = (p->ffxMode ? p->fn.pOutQueuePresentKHR : vkQueuePresentKHR)(c->queue, &pi);
        p->nsPresent += nowNs() - tSub;
        if (pr == VK_ERROR_OUT_OF_DATE_KHR || pr == VK_SUBOPTIMAL_KHR) p->recreate = true;
        if (pr == VK_SUCCESS || pr == VK_SUBOPTIMAL_KHR) p->presents++;
    }
    p->nsGl += tGl - tStart;
    p->nsFence += tFence - tGl;
    p->nsAcquire += tAcq - tFence;
    p->nsSubmit += tSub - tRec;
    p->timedFrames++;
    g.glWaitSemaphoreEXT(p->glVkDone, 0, nullptr, static_cast<GLuint>(tex.size()), tex.data(), lay.data());
    if (sr != VK_SUCCESS) return vkOk(c, sr, "vkQueueSubmit(present)") ? JNI_TRUE : JNI_FALSE;
    if (p->rbRecorded) {
        // Evidence capture only (on request): wait for this frame's copy and keep the pixels for Java.
        vkWaitForFences(c->device, 1, &p->fences[fi], VK_TRUE, UINT64_MAX);
        void *mapped = nullptr;
        size_t bytes = static_cast<size_t>(p->rbW) * p->rbH * 4 * p->rbImages;
        if (vkMapMemory(c->device, p->rbMem, 0, bytes, 0, &mapped) == VK_SUCCESS) {
            p->rbData.assign(static_cast<uint8_t *>(mapped), static_cast<uint8_t *>(mapped) + bytes);
            vkUnmapMemory(c->device, p->rbMem);
            p->rbReady = true;
        }
        p->rbWant = 0;
        p->rbRecorded = false;
    }
    if (cfgRes != FFX_API_RETURN_OK || prepRes != FFX_API_RETURN_OK)
        fail(c, "FSR frame generation: configure=" + std::to_string(cfgRes) + " prepare=" + std::to_string(prepRes));
    if (!got) {
        // Out of date (resize, alt-tab to fullscreen...): nothing shown this frame, the swapchain is recreated next frame.
        if (ar == VK_ERROR_OUT_OF_DATE_KHR || ar == VK_TIMEOUT || ar == VK_NOT_READY) return JNI_TRUE;
        fail(c, "vkAcquireNextImageKHR returned " + std::to_string(ar));
        return JNI_FALSE;
    }
    if (pr != VK_SUCCESS && pr != VK_SUBOPTIMAL_KHR && pr != VK_ERROR_OUT_OF_DATE_KHR) {
        fail(c, "vkQueuePresentKHR returned " + std::to_string(pr));
        return JNI_FALSE;
    }
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}

/** Request a readback of the next presented frame: 1 = presented image, 2 = presented + HUD-less image. */
JNIFN(void, presentCaptureRequest)(JNIEnv *, jclass, jlong h, jint which) {
#ifdef _WIN32
    Presenter *p = ctx(h)->presenter;
    if (p) {
        p->rbWant = which;
        p->rbReady = false;
    }
#endif
}

/** The captured pixels (RGBA, top row first) prefixed by 12 bytes: width, height, image count (little-endian), or null. */
JNIFN(jbyteArray, presentCaptureFetch)(JNIEnv *env, jclass, jlong h) {
#ifdef _WIN32
    Presenter *p = ctx(h)->presenter;
    if (!p || !p->rbReady) return nullptr;
    jsize n = static_cast<jsize>(p->rbData.size() + 12);
    jbyteArray a = env->NewByteArray(n);
    if (!a) return nullptr;
    int32_t head[3] = {static_cast<int32_t>(p->rbW), static_cast<int32_t>(p->rbH), p->rbImages};
    env->SetByteArrayRegion(a, 0, 12, reinterpret_cast<const jbyte *>(head));
    env->SetByteArrayRegion(a, 12, n - 12, reinterpret_cast<const jbyte *>(p->rbData.data()));
    p->rbReady = false;
    p->rbData.clear();
    p->rbData.shrink_to_fit();
    return a;
#else
    return nullptr;
#endif
}

/** Must be called before create(): true = the next context gets the surface/swapchain extensions and extra queues. */
JNIFN(void, presentSupport)(JNIEnv *, jclass, jboolean on) {
    g_presentSupport = on == JNI_TRUE;
}

/** Average ms per present since the last call: gl blit+signal, fence wait, acquire, submit, present call. */
JNIFN(jstring, presentTimings)(JNIEnv *env, jclass, jlong h) {
#ifdef _WIN32
    Presenter *p = ctx(h)->presenter;
    if (!p) return str(env, "n/a");
    static uint64_t lastTicks = 0;
    uint64_t ticks = g_ffxWaitTicks.load(), dt = ticks - lastTicks;
    lastTicks = ticks;
    char b[400];
    if (p->renderFrames.load() > 0) {
        double rn = static_cast<double>(p->renderFrames.load()) * 1e6, tn = std::max<double>(1.0, static_cast<double>(p->threadFrames.load())) * 1e6;
        std::snprintf(b, sizeof b,
            "threaded: render slotWait=%.2f gl=%.2f copy=%.2f depth=%.2f | present thread lag=%.2f acquire=%.2f submit=%.2f queuePresent=%.2f "
            "ffxWait=%.2f ms/frame (n=%llu/%llu)",
            p->tSlotWait.load() / rn, p->tGlBlit.load() / rn, p->tCopySubmit.load() / rn, static_cast<double>(p->depthSum.load()) / (rn / 1e6),
            p->tQueueLag.load() / tn, p->tAcquireT.load() / tn, p->tRecordSubmit.load() / tn, p->tQueuePresent.load() / tn,
            static_cast<double>(dt) / (tn / 1e6), static_cast<unsigned long long>(p->renderFrames.load()),
            static_cast<unsigned long long>(p->threadFrames.load()));
        p->tSlotWait = 0;
        p->tGlBlit = 0;
        p->tCopySubmit = 0;
        p->depthSum = 0;
        p->renderFrames = 0;
        p->tQueueLag = 0;
        p->tAcquireT = 0;
        p->tRecordSubmit = 0;
        p->tQueuePresent = 0;
        p->threadFrames = 0;
        p->timedFrames = 0;
        return str(env, b);
    }
    if (!p->timedFrames) return str(env, "n/a");
    double n = static_cast<double>(p->timedFrames) * 1e6;
    std::snprintf(b, sizeof b, "gl=%.2f fence=%.2f acquire=%.2f submit=%.2f present=%.2f ffxWait=%.2f ms (n=%llu)", p->nsGl / n, p->nsFence / n,
        p->nsAcquire / n, p->nsSubmit / n, p->nsPresent / n, static_cast<double>(dt) / (n / 1e6), static_cast<unsigned long long>(p->timedFrames));
    p->nsGl = p->nsFence = p->nsAcquire = p->nsSubmit = p->nsPresent = 0;
    p->timedFrames = 0;
    return str(env, b);
#else
    return str(env, "n/a");
#endif
}

/** FSR swapchain pacing tuning (applied on the next present). */
JNIFN(void, presentTuning)(JNIEnv *, jclass, jlong h, jfloat safetyMs, jfloat variance, jboolean hybridSpin, jint spinTime, jboolean waitObject) {
#ifdef _WIN32
    Presenter *p = ctx(h)->presenter;
    if (!p) return;
    if (p->paceSafetyMs != safetyMs || p->paceVariance != variance || p->paceHybridSpin != (hybridSpin == JNI_TRUE)
        || p->paceSpinTime != static_cast<uint32_t>(spinTime) || p->paceWaitObject != (waitObject == JNI_TRUE)) {
        p->paceSafetyMs = safetyMs;
        p->paceVariance = variance;
        p->paceHybridSpin = hybridSpin == JNI_TRUE;
        p->paceSpinTime = static_cast<uint32_t>(spinTime);
        p->paceWaitObject = waitObject == JNI_TRUE;
        p->paceDirty = true;
    }
#endif
}

/**
 * Per-frame trace of threaded presentation. on=true clears and starts recording; on=false stops and returns CSV
 * (frame,us since first: start,slotFree,copySubmitted,dequeued,acquired,submitted,presentReturned, ffxWaitMs, fg, depth).
 */
JNIFN(jstring, presentTrace)(JNIEnv *env, jclass, jlong h, jboolean on) {
#ifdef _WIN32
    Presenter *p = ctx(h)->presenter;
    if (!p) return str(env, "");
    if (on == JNI_TRUE) {
        p->traceCount = 0;
        p->traceOn = true;
        return str(env, "");
    }
    p->traceOn = false;
    uint64_t n = std::min<uint64_t>(p->traceCount.load(), Presenter::TRACE_N);
    uint64_t first = p->traceCount.load() - n;
    std::string out = "frame,t0,slotFree,copySubmitted,dequeued,acquired,submitted,presentReturned,ffxWaitMs,fg,depth\n";
    if (n == 0) return str(env, out);
    uint64_t base = p->trace[first % Presenter::TRACE_N].t0;
    char b[256];
    for (uint64_t i = first; i < first + n; i++) {
        const Presenter::Trace &t = p->trace[i % Presenter::TRACE_N];
        auto us = [&](uint64_t v) { return v >= base ? static_cast<long long>((v - base) / 1000) : -static_cast<long long>((base - v) / 1000); };
        std::snprintf(b, sizeof b, "%llu,%lld,%lld,%lld,%lld,%lld,%lld,%lld,%llu,%d,%d\n", static_cast<unsigned long long>(t.n), us(t.t0), us(t.t1),
            us(t.t2), us(t.t3), us(t.t4), us(t.t5), us(t.t6), static_cast<unsigned long long>(t.wait), t.fg, t.depth);
        out += b;
    }
    return str(env, out);
#else
    return str(env, "");
#endif
}

/** Frames for which frame generation was prepared (FG inputs dispatched). */
JNIFN(jlong, generatedCount)(JNIEnv *, jclass, jlong h) {
#ifdef _WIN32
    Presenter *p = ctx(h)->presenter;
    return p ? static_cast<jlong>(p->generatedFrames) : 0;
#else
    return 0;
#endif
}

/** Frames handed to the display: real presents, or with the FSR swapchain, real + generated. */
JNIFN(jlong, presentCount)(JNIEnv *, jclass, jlong h) {
#ifdef _WIN32
    Presenter *p = ctx(h)->presenter;
    if (!p || !p->swapchain) return 0;
    if (p->ffxMode && p->fn.pOutGetLastPresentCountFFXAPI) return static_cast<jlong>(p->fn.pOutGetLastPresentCountFFXAPI(p->swapchain));
    return static_cast<jlong>(p->presents + p->atomicPresents.load());
#else
    return 0;
#endif
}

JNIFN(jstring, presentStatus)(JNIEnv *env, jclass, jlong h) {
#ifdef _WIN32
    Presenter *p = ctx(h)->presenter;
    return str(env, p ? p->status : std::string("off"));
#else
    return str(env, "unsupported");
#endif
}

JNIFN(void, presentShutdown)(JNIEnv *, jclass, jlong h) {
#ifdef _WIN32
    Context *c = ctx(h);
    if (c->presenter) {
        c->gl.glFinish();
        destroyPresenter(c);
    }
#endif
}
