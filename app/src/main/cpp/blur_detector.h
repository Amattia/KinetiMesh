#pragma once

#include <cstdint>

namespace s3d {

/**
 * Computes Laplacian variance on a grayscale (Y-plane) image buffer.
 * Higher values indicate sharper focus; values below ~45-80 typically indicate motion blur.
 */
double computeSharpnessScore(const uint8_t* luma, int width, int height, int rowStride);

/**
 * Computes mean brightness (0..255) in the center region of a luma buffer.
 * Values < 42 indicate underexposure; > 220 indicate overexposure.
 */
double computeMeanBrightness(const uint8_t* luma, int width, int height, int rowStride);

} // namespace s3d
