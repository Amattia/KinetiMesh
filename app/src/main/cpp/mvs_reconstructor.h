#pragma once

#include "dataset.h"
#include <functional>
#include <vector>

namespace s3d {

struct DepthMap {
    int width = 0;
    int height = 0;
    std::vector<float> depthMeters;   // <= 0 means invalid
    std::vector<float> confidence;    // 0..1
};

struct MvsConfig {
    int downsampleFactor = 2;     // Work at 1/2 resolution for MVS speed & memory
    int numDepthPlanes = 56;      // Plane-sweep depth steps across object bounding sphere
    int patchRadius = 2;          // 5x5 ZNCC window
    float minZncc = 0.65f;        // Minimum photometric consistency (with peak uniqueness)
    int neighborViews = 4;        // Number of neighboring views per reference frame
    bool useVulkanIfAvailable = true;
};

/**
 * Checks whether Vulkan compute device is available on this Android device.
 */
bool isVulkanComputeAvailable();

/**
 * Runs Multi-View Stereo Plane-Sweep reconstruction with optional ARCore depth prior
 * and multi-view geometric consistency filtering.
 */
std::vector<DepthMap> reconstructMvsDepthMaps(
    ScanDataset& dataset,
    const MvsConfig& config,
    const std::function<void(float)>& progressCb = nullptr
);

} // namespace s3d
