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
    float contrast = 0.0f;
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
    // Integral image (w+1) x (h+1) for illumination-invariant local adaptive thresholding
    std::vector<uint32_t> integ((w + 1) * (h + 1), 0);
    for (int y = 0; y < h; ++y) {
        const uint8_t* row = luma + (y * step) * rowStride;
        uint32_t rowSum = 0;
        for (int x = 0; x < w; ++x) {
            uint8_t v = row[x * step];
            img[y * w + x] = v;
            rowSum += v;
            integ[(y + 1) * (w + 1) + (x + 1)] = integ[y * (w + 1) + (x + 1)] + rowSum;
        }
    }

    const int winR = std::max(10, w / 15);
    auto localBoxMean = [&](int cx, int cy) -> float {
        int x0 = std::max(0, cx - winR);
        int y0 = std::max(0, cy - winR);
        int x1 = std::min(w, cx + winR + 1);
        int y1 = std::min(h, cy + winR + 1);
        uint32_t sum = integ[y1 * (w + 1) + x1] - integ[y0 * (w + 1) + x1]
                     - integ[y1 * (w + 1) + x0] + integ[y0 * (w + 1) + x0];
        return static_cast<float>(sum) / static_cast<float>(std::max(1, (x1 - x0) * (y1 - y0)));
    };

    std::vector<uint8_t> isDark(w * h, 0);
    for (int y = 1; y < h - 1; ++y) {
        for (int x = 1; x < w - 1; ++x) {
            float lMean = localBoxMean(x, y);
            // Printed black marker on white A4 mat: bright surround + strong local darkness
            if (lMean >= 72.0f && static_cast<float>(img[y * w + x]) <= lMean * 0.68f) {
                isDark[y * w + x] = 1;
            }
        }
    }

    // Connected components on dark pixels
    std::vector<uint8_t> visited(w * h, 0);
    std::vector<Blob> blobs;
    std::vector<int> stack;
    stack.reserve(512);

    const int minArea = std::max(5, (w * h) / 11000);
    const int maxArea = (w * h) / 20;

    for (int y = 2; y < h - 2; ++y) {
        for (int x = 2; x < w - 2; ++x) {
            int idx = y * w + x;
            if (visited[idx] || !isDark[idx]) continue;

            visited[idx] = 1;
            stack.clear();
            stack.push_back(idx);

            int area = 0;
            double sx = 0.0, sy = 0.0, sumInside = 0.0;
            int minX = x, maxX = x, minY = y, maxY = y;

            while (!stack.empty()) {
                int cur = stack.back();
                stack.pop_back();
                int cx = cur % w;
                int cy = cur / w;
                ++area;
                sx += cx;
                sy += cy;
                sumInside += img[cur];
                minX = std::min(minX, cx); maxX = std::max(maxX, cx);
                minY = std::min(minY, cy); maxY = std::max(maxY, cy);

                const int dx[4] = {-1, 1, 0, 0};
                const int dy[4] = {0, 0, -1, 1};
                for (int d = 0; d < 4; ++d) {
                    int nx = cx + dx[d];
                    int ny = cy + dy[d];
                    if (nx < 1 || ny < 1 || nx >= w - 1 || ny >= h - 1) continue;
                    int nIdx = ny * w + nx;
                    if (!visited[nIdx] && isDark[nIdx]) {
                        visited[nIdx] = 1;
                        stack.push_back(nIdx);
                    }
                }
            }

            if (area < minArea || area > maxArea) continue;
            int bw = maxX - minX + 1;
            int bh = maxY - minY + 1;
            float aspect = static_cast<float>(std::max(bw, bh)) / static_cast<float>(std::min(bw, bh));
            if (aspect > 3.2f) continue; // Allow oblique camera angles down to ~22 deg

            float fillRatio = static_cast<float>(area) / static_cast<float>(bw * bh);
            if (fillRatio < 0.42f) continue;

            // Verify bright white paper surround just outside the dark marker
            // (tolerant of markers near the 105mm A4 sheet border on a dark desk)
            float bcx = static_cast<float>(sx / area);
            float bcy = static_cast<float>(sy / area);
            float insideMean = static_cast<float>(sumInside / area);
            float radX = bw * 0.62f + 1.5f;
            float radY = bh * 0.62f + 1.5f;
            int brightRingPts = 0;
            float surroundSum = 0.0f;
            int validRingPts = 0;
            for (int k = 0; k < 8; ++k) {
                float ang = (2.0f * 3.14159265f * k) / 8.0f;
                int rx = static_cast<int>(std::round(bcx + radX * std::cos(ang)));
                int ry = static_cast<int>(std::round(bcy + radY * std::sin(ang)));
                if (rx >= 0 && rx < w && ry >= 0 && ry < h) {
                    ++validRingPts;
                    float sv = static_cast<float>(img[ry * w + rx]);
                    if (sv > insideMean + 25.0f && sv > 78.0f) {
                        ++brightRingPts;
                        surroundSum += sv;
                    }
                }
            }
            if (validRingPts < 6 || brightRingPts < (validRingPts + 1) / 2) continue;
            float contrast = (surroundSum / brightRingPts) - insideMean;

            Blob b;
            b.cx = bcx * step;
            b.cy = bcy * step;
            b.area = area;
            b.circularity = fillRatio;
            b.contrast = contrast;
            blobs.push_back(b);
        }
    }

    if (blobs.size() < 6) {
        res.markersFound = static_cast<int>(blobs.size());
        return res;
    }

    // Prioritize crisp high-contrast circular markers on white paper (cap to 10 candidates)
    std::sort(blobs.begin(), blobs.end(), [](const Blob& a, const Blob& b) {
        return (a.contrast * a.circularity) > (b.contrast * b.circularity);
    });
    if (blobs.size() > 10) blobs.resize(10);

    const float twoPi = 2.0f * 3.14159265f;
    const float maxReprojPx = std::max(5.5f, width * 0.009f);

    auto decomposePose = [&](
        const double H[3][3],
        Mat3& outR_wc,
        Vec3& outT_wc,
        Mat3& outR_cw,
        Vec3& outT_cw
    ) -> bool {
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

        float scale = 0.5f * (kh1.norm() + kh2.norm());
        if (scale < 1e-6f) return false;

        Vec3 rx = kh1 / scale;
        Vec3 rz = kh2 / scale;
        Vec3 t_wc = kh3 / scale;
        if (t_wc.z < 0.0f) {
            rx = rx * -1.0f;
            rz = rz * -1.0f;
            t_wc = t_wc * -1.0f;
        }
        rx = rx.normalized();
        Vec3 ry = rz.cross(rx).normalized();
        rz = rx.cross(ry).normalized();

        outR_wc.m[0] = rx.x; outR_wc.m[1] = ry.x; outR_wc.m[2] = rz.x;
        outR_wc.m[3] = rx.y; outR_wc.m[4] = ry.y; outR_wc.m[5] = rz.y;
        outR_wc.m[6] = rx.z; outR_wc.m[7] = ry.z; outR_wc.m[8] = rz.z;
        outT_wc = t_wc;

        outR_cw = outR_wc.transposed();
        outT_cw = (outR_cw * t_wc) * -1.0f;

        float dist = outT_cw.norm();
        // Camera must be above the turntable plane (Y > 3cm) and within 12cm..180cm
        return (outT_cw.y > 0.03f && dist >= 0.12f && dist <= 1.80f);
    };

    double bestErr = 1e9;
    int bestK = 0;
    Mat3 bestR_cw{};
    Vec3 bestT_cw{};

    auto evaluateSubset = [&](const std::vector<Blob>& sub) {
        const int K = static_cast<int>(sub.size());
        float mx = 0.0f, my = 0.0f;
        for (const auto& b : sub) { mx += b.cx; my += b.cy; }
        mx /= K; my /= K;

        float meanR = 0.0f;
        for (const auto& b : sub) meanR += std::hypot(b.cx - mx, b.cy - my);
        meanR /= K;
        if (meanR < 22.0f) return;

        struct AngBlob { Blob b; float ang; };
        std::vector<AngBlob> ord;
        ord.reserve(K);
        for (const auto& b : sub) {
            ord.push_back({b, std::atan2(b.cy - my, b.cx - mx)});
        }
        std::sort(ord.begin(), ord.end(), [](const AngBlob& a, const AngBlob& b) {
            return a.ang < b.ang;
        });

        // For K=8 there is 1 contiguous cyclic pattern; for K=6 or 7 (1-2 back markers occluded
        // behind the object) test each cyclic start position right after the occlusion gap.
        int numStarts = (K == 8) ? 1 : K;
        std::vector<Vec2> tmpXZ(K), imgUV(K);
        for (int s = 0; s < numStarts; ++s) {
            for (int j = 0; j < K; ++j) {
                float theta = (twoPi * j) / 8.0f;
                tmpXZ[j] = {matRadiusMeters * std::cos(theta), matRadiusMeters * std::sin(theta)};
                const Blob& bj = ord[(s + j) % K].b;
                imgUV[j] = {bj.cx, bj.cy};
            }
            double Htmp[3][3];
            if (!computeHomography(tmpXZ, imgUV, Htmp)) continue;

            Mat3 R_wc, R_cw;
            Vec3 t_wc, t_cw;
            if (!decomposePose(Htmp, R_wc, t_wc, R_cw, t_cw)) continue;

            double errSum = 0.0;
            bool depthOk = true;
            std::vector<double> physAreas(K);
            for (int j = 0; j < K; ++j) {
                Vec3 pw{tmpXZ[j].x, 0.0f, tmpXZ[j].y};
                Vec3 pc = R_wc * pw + t_wc;
                if (pc.z <= 0.05f) { depthOk = false; break; }
                Vec2 proj = intr.project(pc);
                errSum += std::hypot(proj.x - imgUV[j].x, proj.y - imgUV[j].y);
                // Perspective-invariant physical area via homography Jacobian (proportional to area * z^3)
                const Blob& bj = ord[(s + j) % K].b;
                physAreas[j] = static_cast<double>(bj.area) * static_cast<double>(pc.z) * pc.z * pc.z;
            }
            if (!depthOk) continue;
            double meanErr = errSum / K;
            if (meanErr > maxReprojPx) continue;

            // For partial rings (6 or 7 markers), occluded markers MUST lie on the far side behind center
            if (K < 8) {
                bool backOccluded = true;
                for (int m = K; m < 8; ++m) {
                    float thetaM = (twoPi * m) / 8.0f;
                    Vec3 pwM{matRadiusMeters * std::cos(thetaM), 0.0f, matRadiusMeters * std::sin(thetaM)};
                    Vec3 pcM = R_wc * pwM + t_wc;
                    if (pcM.z < t_wc.z - 0.005f) { backOccluded = false; break; }
                }
                if (!backOccluded) continue;
            }

            // Identify the 9.5mm anchor marker (#0) from perspective-corrected physical area (~3.0x small 5.5mm markers).
            // Special case for K == 7: if ALL 7 visible markers on the circle have equal small size,
            // then the single occluded marker in the 90-deg back gap behind the object MUST be anchor #0!
            int jAnchor = 0;
            for (int j = 1; j < K; ++j) {
                if (physAreas[j] > physAreas[jAnchor]) jAnchor = j;
            }
            std::vector<double> smalls;
            smalls.reserve(K - 1);
            for (int j = 0; j < K; ++j) {
                if (j != jAnchor) smalls.push_back(physAreas[j]);
            }
            std::sort(smalls.begin(), smalls.end());
            double medSmall = smalls[smalls.size() / 2];
            if (medSmall <= 1e-12) continue;
            double anchorRatio = physAreas[jAnchor] / medSmall;
            double smallSpread = smalls.back() / std::max(1e-12, smalls.front());

            bool anchorIsOccludedSlot7 = false;
            if (anchorRatio >= 1.70 && anchorRatio <= 5.80 && smallSpread <= 2.45) {
                anchorIsOccludedSlot7 = false;
            } else if (K == 7 && anchorRatio < 1.62) {
                double allMin = std::min(smalls.front(), physAreas[jAnchor]);
                double allMax = std::max(smalls.back(), physAreas[jAnchor]);
                if (allMax / std::max(1e-12, allMin) <= 2.35) {
                    anchorIsOccludedSlot7 = true;
                } else {
                    continue;
                }
            } else {
                continue;
            }

            // Re-solve homography in canonical world coordinates with #0 at 0 deg
            std::vector<Vec2> trueXZ(K);
            for (int j = 0; j < K; ++j) {
                int slot = anchorIsOccludedSlot7 ? (j + 1) : ((j - jAnchor + 8) % 8);
                float theta = (twoPi * slot) / 8.0f;
                trueXZ[j] = {matRadiusMeters * std::cos(theta), matRadiusMeters * std::sin(theta)};
            }
            double Htrue[3][3];
            if (!computeHomography(trueXZ, imgUV, Htrue)) continue;
            Mat3 fR_wc, fR_cw;
            Vec3 fT_wc, fT_cw;
            if (!decomposePose(Htrue, fR_wc, fT_wc, fR_cw, fT_cw)) continue;

            double trueErr = 0.0;
            for (int j = 0; j < K; ++j) {
                Vec3 pw{trueXZ[j].x, 0.0f, trueXZ[j].y};
                Vec3 pc = fR_wc * pw + fT_wc;
                Vec2 proj = intr.project(pc);
                trueErr += std::hypot(proj.x - imgUV[j].x, proj.y - imgUV[j].y);
            }
            trueErr /= K;
            if (trueErr <= maxReprojPx && (K > bestK || (K == bestK && trueErr < bestErr))) {
                bestK = K;
                bestErr = trueErr;
                bestR_cw = fR_cw;
                bestT_cw = fT_cw;
            }
        }
    };

    // Test K = 8 first, then fall back to K = 7 or K = 6 if an object occludes 1-2 back markers
    const int nB = static_cast<int>(blobs.size());
    std::vector<Blob> subset;
    for (int targetK : {8, 7, 6}) {
        if (nB < targetK) continue;
        std::vector<int> mask(nB, 0);
        std::fill(mask.begin(), mask.begin() + targetK, 1);
        do {
            subset.clear();
            for (int i = 0; i < nB; ++i) {
                if (mask[i]) subset.push_back(blobs[i]);
            }
            evaluateSubset(subset);
        } while (std::prev_permutation(mask.begin(), mask.end()));
        if (bestK == targetK) break;
    }

    if (bestK == 0) {
        res.markersFound = std::min(7, nB);
        return res;
    }

    res.detected = true;
    res.markersFound = bestK;
    res.pose.R_cw = bestR_cw;
    res.pose.t_cw = bestT_cw;

    float deg = static_cast<float>(std::atan2(bestT_cw.z, bestT_cw.x) * 180.0 / 3.14159265);
    if (deg < 0.0f) deg += 360.0f;
    res.angleDeg = deg;

    return res;
}

} // namespace s3d
