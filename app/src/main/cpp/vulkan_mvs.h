#pragma once

#include "math3d.h"
#include <cstdint>
#include <vector>

namespace s3d {

struct VulkanSrcView {
    int width = 0;
    int height = 0;
    Intrinsics intr;
    Mat3 R_rel;
    Vec3 t_rel;
    const uint8_t* luma = nullptr;
};

class VulkanMvsRunner {
public:
    VulkanMvsRunner() = default;
    ~VulkanMvsRunner();

    VulkanMvsRunner(const VulkanMvsRunner&) = delete;
    VulkanMvsRunner& operator=(const VulkanMvsRunner&) = delete;

    bool init();
    void shutdown();

    bool computeDepthMap(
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
    );

private:
    struct Impl;
    Impl* impl_ = nullptr;
};

} // namespace s3d
