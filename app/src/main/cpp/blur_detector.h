#pragma once

#include <cstdint>

namespace s3d {

/**
 * Computes Laplacian variance on a grayscale (Y-plane) image buffer.
 * Higher values indicate sharper focus; values below ~45-80 typically indicate motion blur.
 */
double computeSharpnessScore(const uint8_t* luma, int width, int height, int rowStride);

} // namespace s3d
