#pragma once

#include "dataset.h"
#include "mvs_reconstructor.h"
#include <functional>

namespace s3d {

struct TsdfConfig {
    int gridDim = 160;          // 160^3 = 4.096M voxels (~32MB RAM)
    float truncFactor = 5.0f;   // Truncation distance = max(12mm, truncFactor * voxelSize)
    int downsampleFactor = 2;   // Must match MvsConfig::downsampleFactor
};

/**
 * Fuses MVS depth maps into a 3D Truncated Signed Distance Function (TSDF) volume
 * and extracts a triangle mesh via Marching Cubes (with vertex deduplication).
 */
TriangleMesh fuseAndExtractMesh(
    const ScanDataset& dataset,
    const std::vector<DepthMap>& depthMaps,
    const TsdfConfig& config,
    const std::function<void(float)>& progressCb = nullptr
);

/**
 * Extracts a triangle mesh at the zero-crossing of a 3D scalar field
 * (negative inside, positive outside) using Marching Cubes.
 */
TriangleMesh extractMarchingCubesFromField(
    const std::vector<float>& field,
    const std::vector<float>* weights,
    int gridDim,
    const Vec3& origin,
    float voxelSize,
    const std::function<void(float)>& progressCb = nullptr
);

} // namespace s3d
