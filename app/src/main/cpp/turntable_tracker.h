#pragma once

#include "math3d.h"
#include <cstdint>

namespace s3d {

struct TurntablePoseResult {
    bool detected = false;
    int markersFound = 0;
    float angleDeg = 0.0f;   // Camera azimuth around turntable (0..360)
    Pose3D pose;             // Camera-to-turntable-world pose (Y-up, table at Y=0, meters)
};

/**
 * Detects the 8-marker (+ 1 orientation sub-marker) circular calibration mat
 * on a grayscale image and computes the exact 6-DoF camera pose in turntable
 * coordinates via planar homography decomposition.
 *
 * @param matRadiusMeters Physical radius of the marker ring in meters (default 0.090m = 90mm).
 */
TurntablePoseResult estimateTurntablePose(
    const uint8_t* luma,
    int width,
    int height,
    int rowStride,
    const Intrinsics& intr,
    float matRadiusMeters = 0.090f
);

} // namespace s3d
