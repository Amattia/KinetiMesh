#pragma once

#include "dataset.h"
#include <functional>

namespace s3d {

struct PoseRefineStats {
    int matchedPairs = 0;
    float initialMeanReprojErrPx = 0.0f;
    float finalMeanReprojErrPx = 0.0f;
};

/**
 * Refines ARCore camera poses using multi-view corner matching and damped
 * Gauss-Newton bundle adjustment (keeping frame 0 anchored to preserve metric scale).
 */
PoseRefineStats refineCameraPoses(
    ScanDataset& dataset,
    const std::function<void(float)>& progressCb = nullptr
);

} // namespace s3d
