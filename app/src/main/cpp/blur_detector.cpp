#include "blur_detector.h"
#include <vector>

namespace s3d {

double computeSharpnessScore(const uint8_t* luma, int width, int height, int rowStride) {
    if (!luma || width < 16 || height < 16) return 0.0;

    // Sample center 70% region to focus on the scanned object and run fast in real-time
    int x0 = width / 6;
    int x1 = width - x0;
    int y0 = height / 6;
    int y1 = height - y0;

    // Stride by 2 for real-time speed on high-res camera frames
    double sum = 0.0;
    double sumSq = 0.0;
    long count = 0;

    for (int y = y0 + 1; y < y1 - 1; y += 2) {
        const uint8_t* prev = luma + (y - 1) * rowStride;
        const uint8_t* curr = luma + y * rowStride;
        const uint8_t* next = luma + (y + 1) * rowStride;

        for (int x = x0 + 1; x < x1 - 1; x += 2) {
            int lap = static_cast<int>(prev[x]) +
                      static_cast<int>(next[x]) +
                      static_cast<int>(curr[x - 1]) +
                      static_cast<int>(curr[x + 1]) -
                      4 * static_cast<int>(curr[x]);
            double d = static_cast<double>(lap);
            sum += d;
            sumSq += d * d;
            ++count;
        }
    }

    if (count <= 1) return 0.0;
    double mean = sum / static_cast<double>(count);
    double var = (sumSq / static_cast<double>(count)) - (mean * mean);
    return var;
}

double computeMeanBrightness(const uint8_t* luma, int width, int height, int rowStride) {
    if (!luma || width < 16 || height < 16) return 128.0;
    int x0 = width / 6, x1 = width - x0;
    int y0 = height / 6, y1 = height - y0;
    double sum = 0.0;
    long count = 0;
    for (int y = y0; y < y1; y += 4) {
        const uint8_t* row = luma + y * rowStride;
        for (int x = x0; x < x1; x += 4) {
            sum += static_cast<double>(row[x]);
            ++count;
        }
    }
    return count > 0 ? (sum / static_cast<double>(count)) : 128.0;
}

} // namespace s3d
