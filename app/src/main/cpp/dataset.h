#pragma once

#include "math3d.h"
#include <string>
#include <vector>

namespace s3d {

struct ScanFrame {
    int index = 0;
    Intrinsics intrinsics;
    Pose3D pose;
    std::string lumaPath;
    std::string depthPath;
    int depthWidth = 0;
    int depthHeight = 0;

    // Loaded on demand or kept in memory during active window
    std::vector<uint8_t> luma;
    std::vector<uint16_t> depthMm;

    bool loadLuma();
    void unloadLuma();
    bool loadDepth();
};

struct ScanDataset {
    std::string directory;
    Vec3 objectCenter{0.0f, 0.0f, 0.0f};
    float objectRadius = 0.18f; // meters (default 18 cm radius = 36 cm diameter)
    float basePlaneY = -0.15f;  // meters in world coordinates
    bool hasBasePlane = false;
    bool autoBounds = false;    // When true (Free AR), auto-estimate center & radius from orbit
    std::vector<ScanFrame> frames;

    bool loadFromDirectory(const std::string& dir);

    /**
     * Checks whether the camera optical axes converge tightly onto a point that
     * differs significantly from objectCenter (e.g. when ARCore had no plane hit
     * at lock time and used a rough fallback). Updates objectCenter if the ray
     * intersection fits significantly better.
     * Returns true if objectCenter was updated.
     */
    bool refineBoundsFromCameraRays();
};

} // namespace s3d
