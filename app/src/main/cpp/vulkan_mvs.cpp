#include "vulkan_mvs.h"
#include <cstring>
#include <algorithm>

#ifdef HAS_VULKAN
#include <vulkan/vulkan.h>

namespace {
const uint32_t kMvsPlaneSweepSpv[] =
#include "shaders/mvs_planesweep_spv.h"
;
} // namespace

namespace s3d {

struct VkBuf {
    VkBuffer buffer = VK_NULL_HANDLE;
    VkDeviceMemory memory = VK_NULL_HANDLE;
    VkDeviceSize size = 0;
};

struct alignas(16) GpuSrcViewParam {
    float intr[4];   // fx, fy, cx, cy
    float r0[4];     // R_rel row 0
    float r1[4];     // R_rel row 1
    float r2[4];     // R_rel row 2
    float t_rel[4];  // t_rel
    int32_t dims[4]; // w, h, byteOffset, 0
};

struct alignas(16) GpuParams {
    int32_t refW;
    int32_t refH;
    int32_t numPlanes;
    int32_t patchR;
    float refIntr[4];
    float objCenter[4];   // xyz, radius
    float depthBounds[4]; // dMin, dMax, minZncc, nViews
    float refCamPos[4];
    float refR0[4];
    float refR1[4];
    float refR2[4];
    float priorInfo[4];
    GpuSrcViewParam srcViews[5];
};

struct VulkanMvsRunner::Impl {
    VkInstance instance = VK_NULL_HANDLE;
    VkPhysicalDevice physDevice = VK_NULL_HANDLE;
    VkDevice device = VK_NULL_HANDLE;
    VkQueue queue = VK_NULL_HANDLE;
    uint32_t queueFamily = 0;
    VkCommandPool cmdPool = VK_NULL_HANDLE;
    VkDescriptorSetLayout descLayout = VK_NULL_HANDLE;
    VkPipelineLayout pipeLayout = VK_NULL_HANDLE;
    VkShaderModule shaderModule = VK_NULL_HANDLE;
    VkPipeline pipeline = VK_NULL_HANDLE;
    VkDescriptorPool descPool = VK_NULL_HANDLE;
    VkDescriptorSet descSet = VK_NULL_HANDLE;
    VkFence fence = VK_NULL_HANDLE;

    VkBuf refBuf, srcBuf, paramBuf, outDepthBuf, outConfBuf, priorBuf;

    uint32_t findMemType(uint32_t typeBits, VkMemoryPropertyFlags props) {
        VkPhysicalDeviceMemoryProperties mp;
        vkGetPhysicalDeviceMemoryProperties(physDevice, &mp);
        for (uint32_t i = 0; i < mp.memoryTypeCount; ++i) {
            if ((typeBits & (1u << i)) && (mp.memoryTypes[i].propertyFlags & props) == props) {
                return i;
            }
        }
        return UINT32_MAX;
    }

    void destroyBuffer(VkBuf& b) {
        if (b.buffer != VK_NULL_HANDLE) {
            vkDestroyBuffer(device, b.buffer, nullptr);
            b.buffer = VK_NULL_HANDLE;
        }
        if (b.memory != VK_NULL_HANDLE) {
            vkFreeMemory(device, b.memory, nullptr);
            b.memory = VK_NULL_HANDLE;
        }
        b.size = 0;
    }

    bool ensureBuffer(VkBuf& b, VkDeviceSize needed) {
        if (b.buffer != VK_NULL_HANDLE && b.size >= needed) return true;
        destroyBuffer(b);

        VkDeviceSize allocSize = std::max<VkDeviceSize>(needed, 4096);
        VkBufferCreateInfo bci{};
        bci.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
        bci.size = allocSize;
        bci.usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
        bci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        if (vkCreateBuffer(device, &bci, nullptr, &b.buffer) != VK_SUCCESS) return false;

        VkMemoryRequirements req;
        vkGetBufferMemoryRequirements(device, b.buffer, &req);
        uint32_t memIdx = findMemType(
            req.memoryTypeBits,
            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT
        );
        if (memIdx == UINT32_MAX) return false;

        VkMemoryAllocateInfo mai{};
        mai.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
        mai.allocationSize = req.size;
        mai.memoryTypeIndex = memIdx;
        if (vkAllocateMemory(device, &mai, nullptr, &b.memory) != VK_SUCCESS) return false;
        if (vkBindBufferMemory(device, b.buffer, b.memory, 0) != VK_SUCCESS) return false;
        b.size = allocSize;
        return true;
    }

    bool upload(VkBuf& b, const void* data, size_t bytes) {
        if (!ensureBuffer(b, bytes)) return false;
        void* mapped = nullptr;
        if (vkMapMemory(device, b.memory, 0, bytes, 0, &mapped) != VK_SUCCESS) return false;
        std::memcpy(mapped, data, bytes);
        vkUnmapMemory(device, b.memory);
        return true;
    }

    bool download(VkBuf& b, void* dst, size_t bytes) {
        void* mapped = nullptr;
        if (vkMapMemory(device, b.memory, 0, bytes, 0, &mapped) != VK_SUCCESS) return false;
        std::memcpy(dst, mapped, bytes);
        vkUnmapMemory(device, b.memory);
        return true;
    }
};

VulkanMvsRunner::~VulkanMvsRunner() {
    shutdown();
}

bool VulkanMvsRunner::init() {
    if (impl_) return true;
    auto* im = new Impl();

    VkApplicationInfo appInfo{};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "KinetiMesh";
    appInfo.applicationVersion = VK_MAKE_VERSION(1, 0, 0);
    appInfo.apiVersion = VK_API_VERSION_1_1;

    VkInstanceCreateInfo ici{};
    ici.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    ici.pApplicationInfo = &appInfo;
    if (vkCreateInstance(&ici, nullptr, &im->instance) != VK_SUCCESS) {
        delete im;
        return false;
    }

    uint32_t gpuCount = 0;
    vkEnumeratePhysicalDevices(im->instance, &gpuCount, nullptr);
    if (gpuCount == 0) {
        vkDestroyInstance(im->instance, nullptr);
        delete im;
        return false;
    }
    std::vector<VkPhysicalDevice> gpus(gpuCount);
    vkEnumeratePhysicalDevices(im->instance, &gpuCount, gpus.data());

    bool foundQueue = false;
    for (auto gpu : gpus) {
        uint32_t qCount = 0;
        vkGetPhysicalDeviceQueueFamilyProperties(gpu, &qCount, nullptr);
        std::vector<VkQueueFamilyProperties> qProps(qCount);
        vkGetPhysicalDeviceQueueFamilyProperties(gpu, &qCount, qProps.data());
        for (uint32_t q = 0; q < qCount; ++q) {
            if (qProps[q].queueFlags & VK_QUEUE_COMPUTE_BIT) {
                im->physDevice = gpu;
                im->queueFamily = q;
                foundQueue = true;
                break;
            }
        }
        if (foundQueue) break;
    }
    if (!foundQueue) {
        vkDestroyInstance(im->instance, nullptr);
        delete im;
        return false;
    }

    float prio = 1.0f;
    VkDeviceQueueCreateInfo qci{};
    qci.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
    qci.queueFamilyIndex = im->queueFamily;
    qci.queueCount = 1;
    qci.pQueuePriorities = &prio;

    VkDeviceCreateInfo dci{};
    dci.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
    dci.queueCreateInfoCount = 1;
    dci.pQueueCreateInfos = &qci;
    if (vkCreateDevice(im->physDevice, &dci, nullptr, &im->device) != VK_SUCCESS) {
        vkDestroyInstance(im->instance, nullptr);
        delete im;
        return false;
    }
    vkGetDeviceQueue(im->device, im->queueFamily, 0, &im->queue);

    VkCommandPoolCreateInfo cpci{};
    cpci.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
    cpci.queueFamilyIndex = im->queueFamily;
    cpci.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    vkCreateCommandPool(im->device, &cpci, nullptr, &im->cmdPool);

    VkDescriptorSetLayoutBinding bindings[6] = {};
    for (uint32_t i = 0; i < 6; ++i) {
        bindings[i].binding = i;
        bindings[i].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
        bindings[i].descriptorCount = 1;
        bindings[i].stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;
    }
    VkDescriptorSetLayoutCreateInfo dslci{};
    dslci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
    dslci.bindingCount = 6;
    dslci.pBindings = bindings;
    vkCreateDescriptorSetLayout(im->device, &dslci, nullptr, &im->descLayout);

    VkPipelineLayoutCreateInfo plci{};
    plci.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
    plci.setLayoutCount = 1;
    plci.pSetLayouts = &im->descLayout;
    vkCreatePipelineLayout(im->device, &plci, nullptr, &im->pipeLayout);

    VkShaderModuleCreateInfo smci{};
    smci.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
    smci.codeSize = sizeof(kMvsPlaneSweepSpv);
    smci.pCode = kMvsPlaneSweepSpv;
    if (vkCreateShaderModule(im->device, &smci, nullptr, &im->shaderModule) != VK_SUCCESS) {
        impl_ = im;
        shutdown();
        return false;
    }

    VkComputePipelineCreateInfo pci{};
    pci.sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO;
    pci.stage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
    pci.stage.stage = VK_SHADER_STAGE_COMPUTE_BIT;
    pci.stage.module = im->shaderModule;
    pci.stage.pName = "main";
    pci.layout = im->pipeLayout;
    if (vkCreateComputePipelines(im->device, VK_NULL_HANDLE, 1, &pci, nullptr, &im->pipeline) != VK_SUCCESS) {
        impl_ = im;
        shutdown();
        return false;
    }

    VkDescriptorPoolSize dps{};
    dps.type = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
    dps.descriptorCount = 6;
    VkDescriptorPoolCreateInfo dpci{};
    dpci.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
    dpci.maxSets = 1;
    dpci.poolSizeCount = 1;
    dpci.pPoolSizes = &dps;
    vkCreateDescriptorPool(im->device, &dpci, nullptr, &im->descPool);

    VkDescriptorSetAllocateInfo dsai{};
    dsai.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
    dsai.descriptorPool = im->descPool;
    dsai.descriptorSetCount = 1;
    dsai.pSetLayouts = &im->descLayout;
    vkAllocateDescriptorSets(im->device, &dsai, &im->descSet);

    VkFenceCreateInfo fci{};
    fci.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
    vkCreateFence(im->device, &fci, nullptr, &im->fence);

    impl_ = im;
    return true;
}

void VulkanMvsRunner::shutdown() {
    if (!impl_) return;
    if (impl_->device != VK_NULL_HANDLE) {
        vkDeviceWaitIdle(impl_->device);
        impl_->destroyBuffer(impl_->refBuf);
        impl_->destroyBuffer(impl_->srcBuf);
        impl_->destroyBuffer(impl_->paramBuf);
        impl_->destroyBuffer(impl_->outDepthBuf);
        impl_->destroyBuffer(impl_->outConfBuf);
        impl_->destroyBuffer(impl_->priorBuf);
        if (impl_->fence) vkDestroyFence(impl_->device, impl_->fence, nullptr);
        if (impl_->descPool) vkDestroyDescriptorPool(impl_->device, impl_->descPool, nullptr);
        if (impl_->pipeline) vkDestroyPipeline(impl_->device, impl_->pipeline, nullptr);
        if (impl_->shaderModule) vkDestroyShaderModule(impl_->device, impl_->shaderModule, nullptr);
        if (impl_->pipeLayout) vkDestroyPipelineLayout(impl_->device, impl_->pipeLayout, nullptr);
        if (impl_->descLayout) vkDestroyDescriptorSetLayout(impl_->device, impl_->descLayout, nullptr);
        if (impl_->cmdPool) vkDestroyCommandPool(impl_->device, impl_->cmdPool, nullptr);
        vkDestroyDevice(impl_->device, nullptr);
    }
    if (impl_->instance != VK_NULL_HANDLE) {
        vkDestroyInstance(impl_->instance, nullptr);
    }
    delete impl_;
    impl_ = nullptr;
}

bool VulkanMvsRunner::computeDepthMap(
    int refW, int refH,
    const uint8_t* refLuma,
    const float* priorDepthMeters,
    const Intrinsics& refIntr,
    const Pose3D& refPose,
    const Vec3& objectCenter,
    float objectRadius,
    float dMinGlobal,
    float dMaxGlobal,
    int numPlanes,
    int patchR,
    float minZncc,
    const std::vector<VulkanSrcView>& srcViews,
    std::vector<float>& outDepth,
    std::vector<float>& outConf
) {
    if (!impl_ && !init()) return false;
    if (srcViews.empty() || srcViews.size() > 5) return false;

    size_t refBytes = static_cast<size_t>(refW) * refH;
    size_t refPadded = ((refBytes + 3) / 4) * 4;
    std::vector<uint8_t> refTmp(refPadded, 0);
    std::memcpy(refTmp.data(), refLuma, refBytes);
    if (!impl_->upload(impl_->refBuf, refTmp.data(), refPadded)) return false;

    std::vector<uint8_t> srcConcat;
    GpuParams params{};
    params.refW = refW;
    params.refH = refH;
    params.numPlanes = numPlanes;
    params.patchR = patchR;
    params.refIntr[0] = refIntr.fx;
    params.refIntr[1] = refIntr.fy;
    params.refIntr[2] = refIntr.cx;
    params.refIntr[3] = refIntr.cy;
    params.objCenter[0] = objectCenter.x;
    params.objCenter[1] = objectCenter.y;
    params.objCenter[2] = objectCenter.z;
    params.objCenter[3] = objectRadius;
    params.depthBounds[0] = dMinGlobal;
    params.depthBounds[1] = dMaxGlobal;
    params.depthBounds[2] = minZncc;
    params.depthBounds[3] = static_cast<float>(srcViews.size());
    params.refCamPos[0] = refPose.t_cw.x;
    params.refCamPos[1] = refPose.t_cw.y;
    params.refCamPos[2] = refPose.t_cw.z;
    params.refR0[0] = refPose.R_cw.m[0]; params.refR0[1] = refPose.R_cw.m[1]; params.refR0[2] = refPose.R_cw.m[2];
    params.refR1[0] = refPose.R_cw.m[3]; params.refR1[1] = refPose.R_cw.m[4]; params.refR1[2] = refPose.R_cw.m[5];
    params.refR2[0] = refPose.R_cw.m[6]; params.refR2[1] = refPose.R_cw.m[7]; params.refR2[2] = refPose.R_cw.m[8];
    params.priorInfo[0] = (priorDepthMeters != nullptr) ? 1.0f : 0.0f;

    for (size_t i = 0; i < srcViews.size(); ++i) {
        const auto& sv = srcViews[i];
        size_t curOffset = srcConcat.size();
        size_t svBytes = static_cast<size_t>(sv.width) * sv.height;
        size_t svPadded = ((svBytes + 3) / 4) * 4;
        srcConcat.resize(curOffset + svPadded, 0);
        std::memcpy(srcConcat.data() + curOffset, sv.luma, svBytes);

        auto& gp = params.srcViews[i];
        gp.intr[0] = sv.intr.fx; gp.intr[1] = sv.intr.fy;
        gp.intr[2] = sv.intr.cx; gp.intr[3] = sv.intr.cy;
        gp.r0[0] = sv.R_rel.m[0]; gp.r0[1] = sv.R_rel.m[1]; gp.r0[2] = sv.R_rel.m[2];
        gp.r1[0] = sv.R_rel.m[3]; gp.r1[1] = sv.R_rel.m[4]; gp.r1[2] = sv.R_rel.m[5];
        gp.r2[0] = sv.R_rel.m[6]; gp.r2[1] = sv.R_rel.m[7]; gp.r2[2] = sv.R_rel.m[8];
        gp.t_rel[0] = sv.t_rel.x; gp.t_rel[1] = sv.t_rel.y; gp.t_rel[2] = sv.t_rel.z;
        gp.dims[0] = sv.width;
        gp.dims[1] = sv.height;
        gp.dims[2] = static_cast<int32_t>(curOffset);
    }

    if (!impl_->upload(impl_->srcBuf, srcConcat.data(), srcConcat.size())) return false;
    if (!impl_->upload(impl_->paramBuf, &params, sizeof(GpuParams))) return false;

    size_t outBytes = static_cast<size_t>(refW) * refH * sizeof(float);
    if (!impl_->ensureBuffer(impl_->outDepthBuf, outBytes)) return false;
    if (!impl_->ensureBuffer(impl_->outConfBuf, outBytes)) return false;

    if (priorDepthMeters != nullptr) {
        if (!impl_->upload(impl_->priorBuf, priorDepthMeters, outBytes)) return false;
    } else {
        float dummy = 0.0f;
        if (!impl_->upload(impl_->priorBuf, &dummy, sizeof(float))) return false;
    }

    VkDescriptorBufferInfo dbis[6] = {
        {impl_->refBuf.buffer, 0, impl_->refBuf.size},
        {impl_->srcBuf.buffer, 0, impl_->srcBuf.size},
        {impl_->paramBuf.buffer, 0, sizeof(GpuParams)},
        {impl_->outDepthBuf.buffer, 0, outBytes},
        {impl_->outConfBuf.buffer, 0, outBytes},
        {impl_->priorBuf.buffer, 0, impl_->priorBuf.size}
    };
    VkWriteDescriptorSet writes[6] = {};
    for (uint32_t i = 0; i < 6; ++i) {
        writes[i].sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
        writes[i].dstSet = impl_->descSet;
        writes[i].dstBinding = i;
        writes[i].descriptorCount = 1;
        writes[i].descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
        writes[i].pBufferInfo = &dbis[i];
    }
    vkUpdateDescriptorSets(impl_->device, 6, writes, 0, nullptr);

    VkCommandBuffer cmd = VK_NULL_HANDLE;
    VkCommandBufferAllocateInfo cbai{};
    cbai.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
    cbai.commandPool = impl_->cmdPool;
    cbai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
    cbai.commandBufferCount = 1;
    vkAllocateCommandBuffers(impl_->device, &cbai, &cmd);

    VkCommandBufferBeginInfo cbbi{};
    cbbi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
    cbbi.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    vkBeginCommandBuffer(cmd, &cbbi);
    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, impl_->pipeline);
    vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, impl_->pipeLayout, 0, 1, &impl_->descSet, 0, nullptr);
    uint32_t gx = static_cast<uint32_t>((refW + 15) / 16);
    uint32_t gy = static_cast<uint32_t>((refH + 15) / 16);
    vkCmdDispatch(cmd, gx, gy, 1);
    vkEndCommandBuffer(cmd);

    vkResetFences(impl_->device, 1, &impl_->fence);
    VkSubmitInfo si{};
    si.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
    si.commandBufferCount = 1;
    si.pCommandBuffers = &cmd;
    if (vkQueueSubmit(impl_->queue, 1, &si, impl_->fence) != VK_SUCCESS) {
        vkFreeCommandBuffers(impl_->device, impl_->cmdPool, 1, &cmd);
        return false;
    }
    vkWaitForFences(impl_->device, 1, &impl_->fence, VK_TRUE, UINT64_MAX);
    vkFreeCommandBuffers(impl_->device, impl_->cmdPool, 1, &cmd);

    outDepth.resize(static_cast<size_t>(refW) * refH);
    outConf.resize(static_cast<size_t>(refW) * refH);
    if (!impl_->download(impl_->outDepthBuf, outDepth.data(), outBytes)) return false;
    if (!impl_->download(impl_->outConfBuf, outConf.data(), outBytes)) return false;

    return true;
}

} // namespace s3d

#else

namespace s3d {
VulkanMvsRunner::~VulkanMvsRunner() = default;
bool VulkanMvsRunner::init() { return false; }
void VulkanMvsRunner::shutdown() {}
bool VulkanMvsRunner::computeDepthMap(
    int, int, const uint8_t*, const float*, const Intrinsics&, const Pose3D&,
    const Vec3&, float, float, float, int, int, float,
    const std::vector<VulkanSrcView>&, std::vector<float>&, std::vector<float>&
) { return false; }
} // namespace s3d

#endif
