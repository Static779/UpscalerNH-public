// Provider registry for the Linux FSR 3.1 library: replaces the SDK's ffx-api/src/ffx_provider.cpp, which needs
// D3D12 (driver-side providers through amdxc64.dll). Only the FSR 3.1 upscaler provider is offered here.
// Same lookup rules as the SDK file (first provider that can provide; version override by id).
#include "ffx_provider.h"
#include "ffx_provider_fsr3upscale.h"

static const ffxProvider *const providers[] = {&ffxProvider_FSR3Upscale::Instance};
static constexpr size_t providerCount = sizeof(providers) / sizeof(providers[0]);

const ffxProvider *GetffxProvider(ffxStructType_t descType, uint64_t overrideId, void *) {
    for (size_t i = 0; i < providerCount; ++i) {
        if (overrideId && providers[i]->GetId() != overrideId) continue;
        if (providers[i]->CanProvide(descType)) return providers[i];
    }
    return nullptr;
}

const ffxProvider *GetAssociatedProvider(ffxContext *context) {
    return reinterpret_cast<const InternalContextHeader *>(*context)->provider;
}

uint64_t GetProviderCount(ffxStructType_t descType, void *device) {
    return GetProviderVersions(descType, device, UINT64_MAX, nullptr, nullptr);
}

uint64_t GetProviderVersions(ffxStructType_t descType, void *, uint64_t capacity, uint64_t *versionIds, const char **versionNames) {
    uint64_t count = 0;
    for (size_t i = 0; i < providerCount && count < capacity; ++i) {
        if (!providers[i]->CanProvide(descType)) continue;
        if (versionIds) versionIds[count] = providers[i]->GetId();
        if (versionNames) versionNames[count] = providers[i]->GetVersionName();
        count++;
    }
    return count;
}

// The VK backend's interface table points at the frame-generation swapchain (not built here: upscaling only).
#include <FidelityFX/host/backends/vk/ffx_vk.h>
FfxErrorCode ffxSetFrameGenerationConfigToSwapchainVK(FfxFrameGenerationConfig const *) {
    return FFX_ERROR_BACKEND_API_ERROR;
}
