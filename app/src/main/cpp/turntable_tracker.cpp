#include "turntable_tracker.h"
#include <vector>
#include <queue>
#include <cmath>
#include <algorithm>

namespace s3d {

namespace {

struct Blob {
    float cx = 0.0f;
    float cy = 0.0f;
    int area = 0;
    float circularity = 0.0f;
};

// Jacobi eigensolver for smallest eigenvector of symmetric 9x9 matrix A
void smallestEigenvector9x9(const double A_in[9][9], double outV[9]) {
    double A[9][9];
    double V[9][9] = {};
    for (int i = 0; i < 9; ++i) {
        for (int j = 0; j < 9; ++j) A[i][j] = A_in[i][j];
        V[i][i] = 1.0;
    }

    for (int iter = 0; iter < 60; ++iter) {
        int p = 0, q = 1;
        double maxOff = 0.0;
        for (int i = 0; i < 9; ++i) {
            for (int j = i + 1; j < 9; ++j) {
                double val = std::abs(A[i][j]);
                if (val > maxOff) {
                    maxOff = val;
                    p = i;
                    q = j;
                }
            }
        }
        if (maxOff < 1e-12) break;

        double app = A[p][p], aqq = A[q][q], apq = A[p][q];
        double tau = (aqq - app) / (2.0 * apq);
        double t = (tau >= 0.0)
            ? 1.0 / (tau + std::sqrt(1.0 + tau * tau))
            : -1.0 / (-tau + std::sqrt(1.0 + tau * tau));
        double c = 1.0 / std::sqrt(1.0 + t * t);
        double s = t * c;

        A[p][p] = app - t * apq;
        A[q][q] = aqq + t * apq;
        A[p][q] = A[q][p] = 0.0;

        for (int r = 0; r < 9; ++r) {
            if (r == p || r == q) continue;
            double arp = A[r][p], arq = A[r][q];
            A[r][p] = A[p][r] = c * arp - s * arq;
            A[r][q] = A[q][r] = s * arp + c * arq;
        }
        for (int r = 0; r < 9; ++r) {
            double vrp = V[r][p], vrq = V[r][q];
            V[r][p] = c * vrp - s * vrq;
            V[r][q] = s * vrp + c * vrq;
        }
    }

    int minCol = 0;
    double minVal = A[0][0];
    for (int i = 1; i < 9; ++i) {
        if (A[i][i] < minVal) {
            minVal = A[i][i];
            minCol = i;
        }
    }
    for (int r = 0; r < 9; ++r) outV[r] = V[r][minCol];
}

// Compute planar homography H mapping (X_i, Z_i) -> (u_i, v_i) via normalized DLT
bool computeHomography(
    const std::vector<Vec2>& worldXZ,
    const std::vector<Vec2>& imgUV,
    double H_out[3][3]
) {
    int N = static_cast<int>(worldXZ.size());
    if (N < 4) return false;

    // Normalize points for numerical stability
    double mxW = 0, mzW = 0, mxI = 0, myI = 0;
    for (int i = 0; i < N; ++i) {
        mxW += worldXZ[i].x; mzW += worldXZ[i].y;
        mxI += imgUV[i].x;   myI += imgUV[i].y;
    }
    mxW /= N; mzW /= N; mxI /= N; myI /= N;

    double distW = 0, distI = 0;
    for (int i = 0; i < N; ++i) {
        distW += std::hypot(worldXZ[i].x - mxW, worldXZ[i].y - mzW);
        distI += std::hypot(imgUV[i].x - mxI, imgUV[i].y - myI);
    }
    double sW = (distW > 1e-8) ? (std::sqrt(2.0) * N / distW) : 1.0;
    double sI = (distI > 1e-8) ? (std::sqrt(2.0) * N / distI) : 1.0;

    double ATA[9][9] = {};
    for (int i = 0; i < N; ++i) {
        double x = (worldXZ[i].x - mxW) * sW;
        double y = (worldXZ[i].y - mzW) * sW;
        double u = (imgUV[i].x - mxI) * sI;
        double v = (imgUV[i].y - myI) * sI;

        double row1[9] = {-x, -y, -1.0, 0, 0, 0, u * x, u * y, u};
        double row2[9] = {0, 0, 0, -x, -y, -1.0, v * x, v * y, v};

        for (int r = 0; r < 9; ++r) {
            for (int c = 0; c < 9; ++c) {
                ATA[r][c] += row1[r] * row1[c] + row2[r] * row2[c];
            }
        }
    }

    double hVec[9];
    smallestEigenvector9x9(ATA, hVec);

    double Hn[3][3] = {
        {hVec[0], hVec[1], hVec[2]},
        {hVec[3], hVec[4], hVec[5]},
        {hVec[6], hVec[7], hVec[8]}
    };

    // Denormalize: H = T_I^-1 * Hn * T_W
    double Tw[3][3] = {{sW, 0, -sW * mxW}, {0, sW, -sW * mzW}, {0, 0, 1}};
    double TiInv[3][3] = {{1.0 / sI, 0, mxI}, {0, 1.0 / sI, myI}, {0, 0, 1}};

    double tmp[3][3] = {};
    for (int r = 0; r < 3; ++r)
        for (int c = 0; c < 3; ++c)
            for (int k = 0; k < 3; ++k)
                tmp[r][c] += Hn[r][k] * Tw[k][c];

    for (int r = 0; r < 3; ++r)
        for (int c = 0; c < 3; ++c) {
            H_out[r][c] = 0.0;
            for (int k = 0; k < 3; ++k)
                H_out[r][c] += TiInv[r][k] * tmp[k][c];
        }

    return std::abs(H_out[2][2]) > 1e-9;
}

} // namespace

TurntablePoseResult estimateTurntablePose(
    const uint8_t* luma,
    int width,
    int height,
    int rowStride,
    const Intrinsics& intr,
    float matRadiusMeters
) {
    TurntablePoseResult res;
    if (!luma || width < 64 || height < 64) return res;

    // Work at a fast ~320px analysis width for real-time blob detection
    int step = std::max(1, width / 320);
    int w = width / step;
    int h = height / step;

    std::vector<uint8_t> img(w * h);
    uint64_t sumLuma = 0;
    for (int y = 0; y < h; ++y) {
        const uint8_t* row = luma + (y * step) * rowStride;
        for (int x = 0; x < w; ++x) {
            uint8_t v = row[x * step];
            img[y * w + x] = v;
            sumLuma += v;
        }
    }

    // Dark-blob threshold relative to local/global mean
    uint8_t globalMean = static_cast<uint8_t>(sumLuma / (w * h));
    int thresh = std::clamp(static_cast<int>(globalMean * 0.58f), 30, 115);

    // Connected components on dark pixels (reusing a single stack to avoid heap churn)
    std::vector<uint8_t> visited(w * h, 0);
    std::vector<Blob> blobs;
    std::vector<int> stack;
    stack.reserve(512);

    const int minArea = std::max(12, (w * h) / 4500);
    const int maxArea = (w * h) / 25;

    for (int y = 2; y < h - 2; ++y) {
        for (int x = 2; x < w - 2; ++x) {
            int idx = y * w + x;
            if (visited[idx] || img[idx] > thresh) continue;

            visited[idx] = 1;
            stack.clear();
            stack.push_back(idx);

            int area = 0;
            double sx = 0.0, sy = 0.0;
            int minX = x, maxX = x, minY = y, maxY = y;

            while (!stack.empty()) {
                int cur = stack.back();
                stack.pop_back();
                int cx = cur % w;
                int cy = cur / w;
                ++area;
                sx += cx;
                sy += cy;
                minX = std::min(minX, cx); maxX = std::max(maxX, cx);
                minY = std::min(minY, cy); maxY = std::max(maxY, cy);

                const int dx[4] = {-1, 1, 0, 0};
                const int dy[4] = {0, 0, -1, 1};
                for (int d = 0; d < 4; ++d) {
                    int nx = cx + dx[d];
                    int ny = cy + dy[d];
                    if (nx < 1 || ny < 1 || nx >= w - 1 || ny >= h - 1) continue;
                    int nIdx = ny * w + nx;
                    if (!visited[nIdx] && img[nIdx] <= thresh) {
                        visited[nIdx] = 1;
                        stack.push_back(nIdx);
                    }
                }
            }

            if (area < minArea || area > maxArea) continue;
            int bw = maxX - minX + 1;
            int bh = maxY - minY + 1;
            float aspect = static_cast<float>(std::max(bw, bh)) / static_cast<float>(std::min(bw, bh));
            if (aspect > 2.6f) continue; // Allow foreshortening from oblique camera angle

            float fillRatio = static_cast<float>(area) / static_cast<float>(bw * bh);
            if (fillRatio < 0.45f) continue; // Circular/elliptical blob should fill ~0.78 of bbox

            Blob b;
            b.cx = static_cast<float>(sx / area) * step;
            b.cy = static_cast<float>(sy / area) * step;
            b.area = area;
            b.circularity = fillRatio;
            blobs.push_back(b);
        }
    }

    if (blobs.size() < 8) {
        res.markersFound = static_cast<int>(blobs.size());
        return res;
    }

    // Robustly isolate the 8-marker ring even if dark background objects exist:
    // Keep up to 24 largest compact blobs, then find a 7-blob cluster of similar area
    // plus 1 anchor blob (~1.7x - 4.5x larger) forming a convex ring around a shared center.
    std::sort(blobs.begin(), blobs.end(), [](const Blob& a, const Blob& b) {
        return a.area > b.area;
    });
    if (blobs.size() > 24) blobs.resize(24);

    std::vector<Blob> bestRing;
    Blob bestAnchor{};
    bool foundRing = false;
    float bestScore = 1e9f;

    for (size_t aIdx = 0; aIdx < blobs.size(); ++aIdx) {
        const Blob& candAnchor = blobs[aIdx];
        // Collect small-marker candidates whose area is ~0.22x..0.60x of candAnchor
        std::vector<Blob> smalls;
        for (size_t j = 0; j < blobs.size(); ++j) {
            if (j == aIdx) continue;
            float ratio = static_cast<float>(blobs[j].area) / static_cast<float>(candAnchor.area);
            if (ratio >= 0.18f && ratio <= 0.62f) {
                smalls.push_back(blobs[j]);
            }
        }
        if (smalls.size() < 7) continue;

        // If more than 7 small candidates, pick the 7 with smallest area variance around median
        if (smalls.size() > 7) {
            std::sort(smalls.begin(), smalls.end(), [](const Blob& x, const Blob& y) {
                return x.area < y.area;
            });
            size_t bestStart = 0;
            float bestSpread = 1e9f;
            for (size_t s = 0; s + 7 <= smalls.size(); ++s) {
                float spread = static_cast<float>(smalls[s + 6].area - smalls[s].area) /
                               static_cast<float>(std::max(1, smalls[s].area));
                if (spread < bestSpread) {
                    bestSpread = spread;
                    bestStart = s;
                }
            }
            smalls = std::vector<Blob>(smalls.begin() + bestStart, smalls.begin() + bestStart + 7);
        }

        // Check radial consistency around centroid of the 8 blobs
        float mx = candAnchor.cx, my = candAnchor.cy;
        for (const auto& b : smalls) { mx += b.cx; my += b.cy; }
        mx /= 8.0f; my /= 8.0f;

        float radii[8];
        radii[0] = std::hypot(candAnchor.cx - mx, candAnchor.cy - my);
        float meanR = radii[0];
        for (int k = 0; k < 7; ++k) {
            radii[k + 1] = std::hypot(smalls[k].cx - mx, smalls[k].cy - my);
            meanR += radii[k + 1];
        }
        meanR /= 8.0f;
        if (meanR < 25.0f) continue;

        float maxRelDev = 0.0f;
        for (int k = 0; k < 8; ++k) {
            maxRelDev = std::max(maxRelDev, std::abs(radii[k] - meanR) / meanR);
        }
        // Perspective foreshortening allows up to ~55% radial variation on oblique views
        if (maxRelDev < 0.60f && maxRelDev < bestScore) {
            bestScore = maxRelDev;
            bestAnchor = candAnchor;
            bestRing.clear();
            bestRing.push_back(candAnchor);
            bestRing.insert(bestRing.end(), smalls.begin(), smalls.end());
            foundRing = true;
        }
    }

    if (!foundRing) {
        res.markersFound = std::min(7, static_cast<int>(blobs.size()));
        return res;
    }

    blobs.swap(bestRing);
    res.markersFound = 8;
    Blob anchor = bestAnchor;

    // Compute 2D center of the 8 markers
    float meanX = 0.0f, meanY = 0.0f;
    for (const auto& b : blobs) {
        meanX += b.cx;
        meanY += b.cy;
    }
    meanX /= 8.0f;
    meanY /= 8.0f;

    // Sort all 8 markers in cyclic order around (meanX, meanY), starting from anchor (0 deg)
    float anchorAng = std::atan2(anchor.cy - meanY, anchor.cx - meanX);
    struct AngBlob {
        Blob b;
        float relAng;
    };
    std::vector<AngBlob> ring;
    ring.reserve(8);
    const float twoPi = 2.0f * 3.14159265f;
    for (const auto& b : blobs) {
        float a = std::atan2(b.cy - meanY, b.cx - meanX) - anchorAng;
        while (a < 0.0f) a += twoPi;
        while (a >= twoPi) a -= twoPi;
        ring.push_back({b, a});
    }
    std::sort(ring.begin(), ring.end(), [](const AngBlob& a, const AngBlob& b) {
        return a.relAng < b.relAng;
    });

    // World coordinates on turntable plane (Y = 0):
    // Printed mat has markers counter-clockwise from above -> clockwise in image (Y-down).
    std::vector<Vec2> worldXZ(8);
    std::vector<Vec2> imgUV(8);
    for (int i = 0; i < 8; ++i) {
        float theta = (twoPi * i) / 8.0f;
        worldXZ[i] = {
            matRadiusMeters * std::cos(theta),
            matRadiusMeters * std::sin(theta)
        };
        imgUV[i] = {ring[i].b.cx, ring[i].b.cy};
    }

    double H[3][3];
    if (!computeHomography(worldXZ, imgUV, H)) return res;

    // Decompose H = K * [r_x, r_z, t] (since world points are (X, 0, Z) in Y-up turntable frame)
    auto invK_mul = [&](const Vec3& col) -> Vec3 {
        return {
            (col.x - intr.cx * col.z) / intr.fx,
            (col.y - intr.cy * col.z) / intr.fy,
            col.z
        };
    };

    Vec3 h1{static_cast<float>(H[0][0]), static_cast<float>(H[1][0]), static_cast<float>(H[2][0])};
    Vec3 h2{static_cast<float>(H[0][1]), static_cast<float>(H[1][1]), static_cast<float>(H[2][1])};
    Vec3 h3{static_cast<float>(H[0][2]), static_cast<float>(H[1][2]), static_cast<float>(H[2][2])};

    Vec3 kh1 = invK_mul(h1);
    Vec3 kh2 = invK_mul(h2);
    Vec3 kh3 = invK_mul(h3);

    float s1 = kh1.norm();
    float s2 = kh2.norm();
    float scale = 0.5f * (s1 + s2);
    if (scale < 1e-6f) return res;

    Vec3 rx = kh1 / scale;
    Vec3 rz = kh2 / scale;
    Vec3 t_wc = kh3 / scale; // world origin in camera frame

    // Ensure turntable origin is in front of camera (+Z in CV camera space)
    if (t_wc.z < 0.0f) {
        rx = rx * -1.0f;
        rz = rz * -1.0f;
        t_wc = t_wc * -1.0f;
    }

    // Orthonormalize right-handed frame: ry_up = rz x rx (so X right, Y up, Z forward on table)
    rx = rx.normalized();
    Vec3 ry = rz.cross(rx).normalized();
    rz = rx.cross(ry).normalized();

    // R_wc maps turntable world -> camera: columns are [rx, ry, rz]
    Mat3 R_wc;
    R_wc.m[0] = rx.x; R_wc.m[1] = ry.x; R_wc.m[2] = rz.x;
    R_wc.m[3] = rx.y; R_wc.m[4] = ry.y; R_wc.m[5] = rz.y;
    R_wc.m[6] = rx.z; R_wc.m[7] = ry.z; R_wc.m[8] = rz.z;

    // Camera-to-world pose
    Mat3 R_cw = R_wc.transposed();
    Vec3 t_cw = (R_cw * t_wc) * -1.0f;

    // Sanity check camera distance (0.12m .. 1.8m)
    float dist = t_cw.norm();
    if (dist < 0.12f || dist > 1.80f) return res;

    // Verify reprojection error on the 8 markers
    double totalErr = 0.0;
    for (int i = 0; i < 8; ++i) {
        Vec3 pw{worldXZ[i].x, 0.0f, worldXZ[i].y};
        Vec3 pc = R_wc * pw + t_wc;
        if (pc.z <= 0.05f) return res;
        Vec2 proj = intr.project(pc);
        totalErr += std::hypot(proj.x - imgUV[i].x, proj.y - imgUV[i].y);
    }
    if ((totalErr / 8.0) > 14.0) return res;

    res.detected = true;
    res.pose.R_cw = R_cw;
    res.pose.t_cw = t_cw;

    float deg = static_cast<float>(std::atan2(t_cw.z, t_cw.x) * 180.0 / 3.14159265);
    if (deg < 0.0f) deg += 360.0f;
    res.angleDeg = deg;

    return res;
}

} // namespace s3d
