// Vulkan-only test of the Linux FSR path (no OpenGL): the SAME fsr_upscaler.cpp the bridge links, on a Vulkan device
// set up like the bridge's FSR device (Vulkan 1.3, every supported 1.1/1.2/1.3 feature), with the bridge's image
// formats and usage, layout GENERAL. Each argument is one FSR library, tried in order like the game's chain:
//   fsr_vulkan_test <path>[:legacy] ...      (legacy = FidelityFX SDK 1.1 API, our FSR 3.1 build)
// Uploads a checkerboard, dispatches 4 frames (reset on the first), reads the output back. Exit 0 = one library ran.
// Why not through the bridge: Mesa's software GL drivers (llvmpipe, zink on lavapipe) have GL_EXT_memory_object_fd but
// no GL_EXT_semaphore_fd, so the GL<->Vulkan bridge refuses to start without a real GPU (headless_host shows that).
#include "../src/fsr_upscaler.h"

#include <cstdio>
#include <cstring>
#include <string>
#include <cstdlib>
#include <vector>

namespace {

VkDevice dev;
VkPhysicalDevice pd;
VkQueue queue;
uint32_t family = 0;
VkCommandPool pool;

#define CHECK(x)                                                                                                       \
    do {                                                                                                               \
        VkResult r_ = (x);                                                                                             \
        if (r_ != VK_SUCCESS) {                                                                                        \
            std::printf("FSRT FAIL %s = %d\n", #x, r_);                                                                \
            std::exit(2);                                                                                              \
        }                                                                                                              \
    } while (0)

uint32_t memType(uint32_t bits, VkMemoryPropertyFlags want) {
    VkPhysicalDeviceMemoryProperties mp;
    vkGetPhysicalDeviceMemoryProperties(pd, &mp);
    for (uint32_t i = 0; i < mp.memoryTypeCount; i++)
        if ((bits & (1u << i)) && (mp.memoryTypes[i].propertyFlags & want) == want) return i;
    return 0;
}

struct Img {
    VkImage image;
    VkDeviceMemory mem;
    fsr::Image desc;
};

Img makeImage(VkFormat f, uint32_t w, uint32_t h) {
    Img i{};
    VkImageCreateInfo ci{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO};
    ci.imageType = VK_IMAGE_TYPE_2D;
    ci.format = f;
    ci.extent = {w, h, 1};
    ci.mipLevels = ci.arrayLayers = 1;
    ci.samples = VK_SAMPLE_COUNT_1_BIT;
    ci.tiling = VK_IMAGE_TILING_OPTIMAL;
    ci.usage = VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT
        | VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT; // = the bridge's shared images
    CHECK(vkCreateImage(dev, &ci, nullptr, &i.image));
    VkMemoryRequirements mr;
    vkGetImageMemoryRequirements(dev, i.image, &mr);
    VkMemoryAllocateInfo ai{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    ai.allocationSize = mr.size;
    ai.memoryTypeIndex = memType(mr.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
    CHECK(vkAllocateMemory(dev, &ai, nullptr, &i.mem));
    CHECK(vkBindImageMemory(dev, i.image, i.mem, 0));
    i.desc = {i.image, f, w, h, ci.usage};
    return i;
}

struct Buf {
    VkBuffer buf;
    VkDeviceMemory mem;
    void *map;
};

Buf makeBuffer(VkDeviceSize size) {
    Buf b{};
    VkBufferCreateInfo bi{VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO};
    bi.size = size;
    bi.usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT;
    CHECK(vkCreateBuffer(dev, &bi, nullptr, &b.buf));
    VkMemoryRequirements mr;
    vkGetBufferMemoryRequirements(dev, b.buf, &mr);
    VkMemoryAllocateInfo ai{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO};
    ai.allocationSize = mr.size;
    ai.memoryTypeIndex = memType(mr.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
    CHECK(vkAllocateMemory(dev, &ai, nullptr, &b.mem));
    CHECK(vkBindBufferMemory(dev, b.buf, b.mem, 0));
    CHECK(vkMapMemory(dev, b.mem, 0, VK_WHOLE_SIZE, 0, &b.map));
    return b;
}

template <typename F> void submit(F &&record) {
    VkCommandBufferAllocateInfo ai{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
    ai.commandPool = pool;
    ai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    ai.commandBufferCount = 1;
    VkCommandBuffer cmd;
    CHECK(vkAllocateCommandBuffers(dev, &ai, &cmd));
    VkCommandBufferBeginInfo bi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    bi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    vkBeginCommandBuffer(cmd, &bi);
    record(cmd);
    vkEndCommandBuffer(cmd);
    VkSubmitInfo si{VK_STRUCTURE_TYPE_SUBMIT_INFO};
    si.commandBufferCount = 1;
    si.pCommandBuffers = &cmd;
    CHECK(vkQueueSubmit(queue, 1, &si, VK_NULL_HANDLE));
    CHECK(vkQueueWaitIdle(queue));
    vkFreeCommandBuffers(dev, pool, 1, &cmd);
}

void barrierAll(VkCommandBuffer cmd, const std::vector<Img *> &imgs, VkImageLayout from) {
    std::vector<VkImageMemoryBarrier> b;
    for (Img *i : imgs) {
        VkImageMemoryBarrier m{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
        m.srcAccessMask = VK_ACCESS_MEMORY_WRITE_BIT;
        m.dstAccessMask = VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT;
        m.oldLayout = from;
        m.newLayout = VK_IMAGE_LAYOUT_GENERAL;
        m.srcQueueFamilyIndex = m.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
        m.image = i->image;
        m.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        b.push_back(m);
    }
    vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 0, nullptr, 0, nullptr,
        static_cast<uint32_t>(b.size()), b.data());
}

} // namespace

int main(int argc, char **argv) {
    VkApplicationInfo app{VK_STRUCTURE_TYPE_APPLICATION_INFO};
    app.apiVersion = VK_API_VERSION_1_3;
    VkInstanceCreateInfo ici{VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO};
    ici.pApplicationInfo = &app;
    VkInstance inst;
    CHECK(vkCreateInstance(&ici, nullptr, &inst));
    uint32_t n = 1;
    vkEnumeratePhysicalDevices(inst, &n, &pd);
    VkPhysicalDeviceProperties props;
    vkGetPhysicalDeviceProperties(pd, &props);
    std::printf("FSRT device %s vendor 0x%x Vulkan %u.%u\n", props.deviceName, props.vendorID, VK_VERSION_MAJOR(props.apiVersion),
        VK_VERSION_MINOR(props.apiVersion));

    // Same feature policy as the bridge's FSR device: everything supported in 1.1/1.2/1.3, minus robustness.
    VkPhysicalDeviceFeatures2 f{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2};
    VkPhysicalDeviceVulkan11Features f11{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_FEATURES};
    VkPhysicalDeviceVulkan12Features f12{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES};
    VkPhysicalDeviceVulkan13Features f13{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES};
    f.pNext = &f11;
    f11.pNext = &f12;
    f12.pNext = &f13;
    vkGetPhysicalDeviceFeatures2(pd, &f);
    f.features.robustBufferAccess = VK_FALSE;
    f12.bufferDeviceAddressCaptureReplay = f12.bufferDeviceAddressMultiDevice = VK_FALSE;
    f13.robustImageAccess = VK_FALSE;
    uint32_t qn = 0;
    vkGetPhysicalDeviceQueueFamilyProperties(pd, &qn, nullptr);
    std::vector<VkQueueFamilyProperties> qf(qn);
    vkGetPhysicalDeviceQueueFamilyProperties(pd, &qn, qf.data());
    for (uint32_t i = 0; i < qn; i++)
        if (qf[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) {
            family = i;
            break;
        }
    float prio = 1;
    VkDeviceQueueCreateInfo q{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO};
    q.queueFamilyIndex = family;
    q.queueCount = 1;
    q.pQueuePriorities = &prio;
    VkDeviceCreateInfo dci{VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO};
    dci.pNext = &f;
    dci.queueCreateInfoCount = 1;
    dci.pQueueCreateInfos = &q;
    CHECK(vkCreateDevice(pd, &dci, nullptr, &dev));
    vkGetDeviceQueue(dev, family, 0, &queue);
    VkCommandPoolCreateInfo pci{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    pci.queueFamilyIndex = family;
    pci.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    CHECK(vkCreateCommandPool(dev, &pci, nullptr, &pool));

    const uint32_t rw = 640, rh = 360, ow = 1280, oh = 720;
    Img color = makeImage(VK_FORMAT_R8G8B8A8_UNORM, rw, rh), depth = makeImage(VK_FORMAT_R32_SFLOAT, rw, rh),
        motion = makeImage(VK_FORMAT_R16G16_SFLOAT, rw, rh), output = makeImage(VK_FORMAT_R8G8B8A8_UNORM, ow, oh);
    Buf up = makeBuffer(rw * rh * 4), down = makeBuffer(ow * oh * 4);
    auto *px = static_cast<uint8_t *>(up.map);
    for (uint32_t y = 0; y < rh; y++)
        for (uint32_t x = 0; x < rw; x++) {
            bool on = ((x / 16) + (y / 16)) % 2 == 0;
            uint8_t *p = px + (y * rw + x) * 4;
            p[0] = on ? 255 : 0;
            p[1] = on ? 128 : 0;
            p[2] = 0;
            p[3] = 255;
        }
    submit([&](VkCommandBuffer cmd) {
        barrierAll(cmd, {&color, &depth, &motion, &output}, VK_IMAGE_LAYOUT_UNDEFINED);
        VkBufferImageCopy c{};
        c.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
        c.imageExtent = {rw, rh, 1};
        vkCmdCopyBufferToImage(cmd, up.buf, color.image, VK_IMAGE_LAYOUT_GENERAL, 1, &c);
        VkImageSubresourceRange all{VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
        VkClearColorValue half{{0.5F, 0, 0, 0}}, zero{{0, 0, 0, 0}};
        vkCmdClearColorImage(cmd, depth.image, VK_IMAGE_LAYOUT_GENERAL, &half, 1, &all);
        vkCmdClearColorImage(cmd, motion.image, VK_IMAGE_LAYOUT_GENERAL, &zero, 1, &all);
        vkCmdClearColorImage(cmd, output.image, VK_IMAGE_LAYOUT_GENERAL, &zero, 1, &all);
        barrierAll(cmd, {&color, &depth, &motion, &output}, VK_IMAGE_LAYOUT_GENERAL);
    });

    for (int a = 1; a < argc; a++) {
        std::string arg = argv[a];
        bool legacy = arg.size() > 7 && arg.compare(arg.size() - 7, 7, ":legacy") == 0;
        std::string path = legacy ? arg.substr(0, arg.size() - 7) : arg;
        std::printf("FSRT try %s (%s API)\n", path.c_str(), legacy ? "SDK 1.1" : "SDK 2.x");
        if (!legacy && !std::getenv("FSRT_NO_GATE")) {
            // Same gate as FsrLibraries.fsr4Blocker: AMD + VK_KHR_cooperative_matrix, else fsr4-vk's probe crashes.
            uint32_t ne = 0;
            vkEnumerateDeviceExtensionProperties(pd, nullptr, &ne, nullptr);
            std::vector<VkExtensionProperties> ex(ne);
            vkEnumerateDeviceExtensionProperties(pd, nullptr, &ne, ex.data());
            bool coop = false;
            for (auto &e : ex) coop |= std::strcmp(e.extensionName, VK_KHR_COOPERATIVE_MATRIX_EXTENSION_NAME) == 0;
            if (props.vendorID != 0x1002 || !coop) {
                std::printf("FSRT skip: FSR 4 gate (vendor 0x%x, cooperative matrix %s)\n", props.vendorID, coop ? "yes" : "no");
                continue;
            }
        }
        std::string err, info;
        fsr::State *s = fsr::load(std::u16string(path.begin(), path.end()), legacy, err);
        if (!s) {
            std::printf("FSRT skip: %s\n", err.c_str());
            continue;
        }
        fsr::setInstance(s, inst);
        std::printf("FSRT versions: %s\n", fsr::versions(s, pd, dev).c_str());
        uint32_t qw = 0, qh = 0;
        bool sized = fsr::renderSize(s, pd, dev, ow, oh, 1, qw, qh);
        std::printf("FSRT renderSize(Quality, %ux%u) ok=%d -> %ux%u\n", ow, oh, sized, qw, qh);
        if (!fsr::create(s, pd, dev, rw, rh, ow, oh, 0, "", info, err)) {
            std::printf("FSRT skip: create failed: %s | messages: %s\n", err.c_str(), fsr::takeMessages().c_str());
            fsr::unload(s);
            continue;
        }
        std::printf("FSRT context: %s\n", info.c_str());
        bool ok = true;
        for (int frame = 0; frame < 4 && ok; frame++) {
            fsr::Dispatch d;
            d.color = color.desc;
            d.depth = depth.desc;
            d.motion = motion.desc;
            d.output = output.desc;
            d.jitterX = frame % 2 ? -0.25F : 0.25F;
            d.jitterY = -0.25F;
            d.renderW = rw;
            d.renderH = rh;
            d.outW = ow;
            d.outH = oh;
            d.reset = frame == 0;
            submit([&](VkCommandBuffer cmd) {
                d.cmd = cmd;
                ok = fsr::dispatch(s, d, err);
            });
        }
        std::string msgs = fsr::takeMessages();
        for (char &c : msgs)
            if (c == '\n') c = '|';
        std::printf("FSRT dispatch x4 ok=%d %s | messages: %s\n", ok, ok ? "" : err.c_str(), msgs.c_str());
        submit([&](VkCommandBuffer cmd) {
            VkBufferImageCopy c{};
            c.imageSubresource = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
            c.imageExtent = {ow, oh, 1};
            vkCmdCopyImageToBuffer(cmd, output.image, VK_IMAGE_LAYOUT_GENERAL, down.buf, 1, &c);
        });
        auto *o = static_cast<uint8_t *>(down.map);
        double r = 0, g = 0, b = 0, bright = 0, dark = 0;
        for (uint32_t i = 0; i < ow * oh; i++) {
            r += o[i * 4];
            g += o[i * 4 + 1];
            b += o[i * 4 + 2];
            bright += o[i * 4] > 128;
            dark += o[i * 4] < 25;
        }
        double npx = static_cast<double>(ow) * oh;
        r /= npx * 255;
        g /= npx * 255;
        b /= npx * 255;
        bool looks = ok && r > 0.3 && r < 0.7 && b < 0.1 && bright / npx > 0.25 && dark / npx > 0.25;
        std::printf("FSRT output mean R=%.3f G=%.3f B=%.3f R>0.5 %.1f%% R<0.1 %.1f%% -> %s\n", r, g, b, 100 * bright / npx,
            100 * dark / npx, looks ? "PASS (upscaled checkerboard)" : "FAIL");
        // Pixel at the centre of input block (0,0) scaled 2x: orange expected; block (1,0): black.
        auto at = [&](uint32_t x, uint32_t y) { return o + (y * ow + x) * 4; };
        std::printf("FSRT sample (16,16)=%u,%u,%u  (48,16)=%u,%u,%u\n", at(16, 16)[0], at(16, 16)[1], at(16, 16)[2], at(48, 16)[0],
            at(48, 16)[1], at(48, 16)[2]);
        fsr::unload(s);
        if (looks) {
            std::printf("FSRT RESULT PASS with %s\n", path.c_str());
            return 0;
        }
    }
    std::printf("FSRT RESULT FAIL: no library produced an upscaled image\n");
    return 1;
}
