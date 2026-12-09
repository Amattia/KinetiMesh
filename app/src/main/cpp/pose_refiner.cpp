#include "pose_refiner.h"
#include <cmath>
#include <vector>
#include <algorithm>
#include <thread>
#include <atomic>

namespace s3d {

namespace {

struct Keypoint {
    float x = 0.0f;
    float y = 0.0f;
    float score = 0.0f;
};

struct MatchObs {
    int frameA;
    int frameB;
    Vec2 ptA;
    Vec2 ptB;
    Vec3 point3D;
    bool valid = false;
};

std::vector<Keypoint> detectGridCorners(const uint8_t* img, int w, int h, int gridCols = 10, int gridRows = 8) {
    std::vector<Keypoint> result;
    int cellW = std::max(16, w / gridCols);
    int cellH = std::max(16, h / gridRows);
    const int margin = 8;

    for (int gy = 0; gy < gridRows; ++gy) {
        for (int gx = 0; gx < gridCols; ++gx) {
            int xStart = std::max(margin, gx * cellW);
            int xEnd = std::min(w - margin, (gx + 1) * cellW);
            int yStart = std::max(margin, gy * cellH);
            int yEnd = std::min(h - margin, (gy + 1) * cellH);

            Keypoint best;
            best.score = 0.0f;

            for (int y = yStart; y < yEnd; y += 2) {
                for (int x = xStart; x < xEnd; x += 2) {
                    // Simple gradient-product Harris-like cornerness over 3x3
                    float gxVal = static_cast<float>(img[y * w + (x + 1)]) - static_cast<float>(img[y * w + (x - 1)]);
                    float gyVal = static_cast<float>(img[(y + 1) * w + x]) - static_cast<float>(img[(y - 1) * w + x]);
                    float gx2 = static_cast<float>(img[(y - 1) * w + (x + 1)]) - static_cast<float>(img[(y - 1) * w + (x - 1)]);
                    float gy2 = static_cast<float>(img[(y + 1) * w + (x + 1)]) - static_cast<float>(img[(y - 1) * w + (x + 1)]);
                    float ixx = gxVal * gxVal + gx2 * gx2;
                    float iyy = gyVal * gyVal + gy2 * gy2;
                    float ixy = gxVal * gyVal + gx2 * gy2;
                    float det = ixx * iyy - ixy * ixy;
                    float trace = ixx + iyy + 1e-3f;
                    float score = det / trace;
                    if (score > best.score) {
                        best.x = static_cast<float>(x);
                        best.y = static_cast<float>(y);
                        best.score = score;
                    }
                }
            }
            if (best.score > 120.0f) {
                result.push_back(best);
            }
        }
    }
    return result;
}

float computeZNCC7x7(
    const uint8_t* imgA, int wA, int hA, float ax, float ay,
    const uint8_t* imgB, int wB, int hB, float bx, float by
) {
    int ixA = static_cast<int>(std::round(ax));
    int iyA = static_cast<int>(std::round(ay));
    int ixB = static_cast<int>(std::round(bx));
    int iyB = static_cast<int>(std::round(by));
    if (ixA < 4 || iyA < 4 || ixA >= wA - 4 || iyA >= hA - 4) return -1.0f;
    if (ixB < 4 || iyB < 4 || ixB >= wB - 4 || iyB >= hB - 4) return -1.0f;

    float sumA = 0.0f, sumB = 0.0f;
    float pA[49], pB[49];
    int idx = 0;
    for (int dy = -3; dy <= 3; ++dy) {
        for (int dx = -3; dx <= 3; ++dx) {
            float va = static_cast<float>(imgA[(iyA + dy) * wA + (ixA + dx)]);
            float vb = static_cast<float>(imgB[(iyB + dy) * wB + (ixB + dx)]);
            pA[idx] = va;
            pB[idx] = vb;
            sumA += va;
            sumB += vb;
            ++idx;
        }
    }
    float meanA = sumA / 49.0f;
    float meanB = sumB / 49.0f;
    float num = 0.0f, denA = 0.0f, denB = 0.0f;
    for (int i = 0; i < 49; ++i) {
        float da = pA[i] - meanA;
        float db = pB[i] - meanB;
        num += da * db;
        denA += da * da;
        denB += db * db;
    }
    float denom = std::sqrt(denA * denB);
    return (denom > 1e-4f) ? (num / denom) : -1.0f;
}

// Midpoint ray triangulation
bool triangulateMidpoint(
    const Pose3D& poseA, const Intrinsics& intrA, const Vec2& ptA,
    const Pose3D& poseB, const Intrinsics& intrB, const Vec2& ptB,
    Vec3& outWorld
) {
    Vec3 dA = (poseA.R_cw * intrA.unproject(ptA.x, ptA.y, 1.0f)).normalized();
    Vec3 dB = (poseB.R_cw * intrB.unproject(ptB.x, ptB.y, 1.0f)).normalized();
    Vec3 oA = poseA.t_cw;
    Vec3 oB = poseB.t_cw;

    Vec3 w0 = oA - oB;
    float a = dA.dot(dA);
    float b = dA.dot(dB);
    float c = dB.dot(dB);
    float d = dA.dot(w0);
    float e = dB.dot(w0);
    float denom = a * c - b * b;
    if (std::abs(denom) < 1e-5f) return false;

    float s = (b * e - c * d) / denom;
    float t = (a * e - b * d) / denom;
    if (s <= 0.05f || t <= 0.05f || s > 5.0f || t > 5.0f) return false;

    Vec3 pA = oA + dA * s;
    Vec3 pB = oB + dB * t;
    if ((pA - pB).norm() > 0.015f) return false; // 1.5cm ray gap rejection
    outWorld = (pA + pB) * 0.5f;
    return true;
}

// Solve 6x6 linear system via Gaussian elimination with partial pivoting
bool solve6x6(float A[6][6], float b[6], float x[6]) {
    for (int i = 0; i < 6; ++i) {
        int pivot = i;
        float maxVal = std::abs(A[i][i]);
        for (int r = i + 1; r < 6; ++r) {
            if (std::abs(A[r][i]) > maxVal) {
                maxVal = std::abs(A[r][i]);
                pivot = r;
            }
        }
        if (maxVal < 1e-9f) return false;
        if (pivot != i) {
            for (int c = i; c < 6; ++c) std::swap(A[i][c], A[pivot][c]);
            std::swap(b[i], b[pivot]);
        }
        for (int r = i + 1; r < 6; ++r) {
            float factor = A[r][i] / A[i][i];
            for (int c = i; c < 6; ++c) A[r][c] -= factor * A[i][c];
            b[r] -= factor * b[i];
        }
    }
    for (int i = 5; i >= 0; --i) {
        float sum = b[i];
        for (int c = i + 1; c < 6; ++c) sum -= A[i][c] * x[c];
        x[i] = sum / A[i][i];
    }
    return true;
}

} // namespace

PoseRefineStats refineCameraPoses(
    ScanDataset& dataset,
    const std::function<void(float)>& progressCb
) {
    PoseRefineStats stats;
    int N = static_cast<int>(dataset.frames.size());
    if (N < 2) return stats;

    // 1. Multi-threaded corner detection on all frames (disjoint frame indices)
    std::vector<std::vector<Keypoint>> allCorners(N);
    {
        int numThreads = std::min(4, std::max(1, static_cast<int>(std::thread::hardware_concurrency())));
        std::atomic<int> nextFrame{0};
        auto cornerWorker = [&]() {
            while (true) {
                int i = nextFrame.fetch_add(1);
                if (i >= N) break;
                if (dataset.frames[i].loadLuma()) {
                    allCorners[i] = detectGridCorners(
                        dataset.frames[i].luma.data(),
                        dataset.frames[i].intrinsics.width,
                        dataset.frames[i].intrinsics.height
                    );
                    dataset.frames[i].unloadLuma();
                }
            }
        };
        std::vector<std::thread> pool;
        pool.reserve(numThreads);
        for (int t = 0; t < numThreads; ++t) pool.emplace_back(cornerWorker);
        for (auto& th : pool) th.join();
    }
    if (progressCb) progressCb(0.25f);

    // 2. Match consecutive pairs (i, i+1) and (i, i+2) using epipolar-line guided search
    std::vector<MatchObs> matches;
    for (int i = 0; i < N - 1; ++i) {
        if (!dataset.frames[i].loadLuma()) continue;
        const auto& fA = dataset.frames[i];
        float objDist = std::max(0.18f, (dataset.objectCenter - fA.pose.t_cw).norm());
        float dMin = std::max(0.10f, objDist - dataset.objectRadius * 1.5f);
        float dMax = std::max(dMin + 0.15f, objDist + dataset.objectRadius * 1.5f);
        const int depthSteps = 24;

        for (int step = 1; step <= 2 && (i + step) < N; ++step) {
            int j = i + step;
            if (!dataset.frames[j].loadLuma()) continue;
            const auto& fB = dataset.frames[j];

            // Skip pairs with tiny baseline or excessive viewing angle difference
            float baseline = (fB.pose.t_cw - fA.pose.t_cw).norm();
            Vec3 fwdA{fA.pose.R_cw.m[2], fA.pose.R_cw.m[5], fA.pose.R_cw.m[8]};
            Vec3 fwdB{fB.pose.R_cw.m[2], fB.pose.R_cw.m[5], fB.pose.R_cw.m[8]};
            if (baseline < 0.02f || baseline > 0.45f || fwdA.dot(fwdB) < 0.65f) {
                dataset.frames[j].unloadLuma();
                continue;
            }

            for (const auto& kp : allCorners[i]) {
                Vec3 rayA = fA.intrinsics.unproject(kp.x, kp.y, 1.0f);
                float bestScore = 0.85f;
                Vec2 bestPtB{};
                bool found = false;

                // Sweep along the epipolar line for candidate depths in [dMin, dMax]
                for (int s = 0; s <= depthSteps; ++s) {
                    float dCand = dMin + (dMax - dMin) * (static_cast<float>(s) / depthSteps);
                    Vec3 pWorld = fA.pose.cameraToWorld(rayA * dCand);
                    Vec3 pCamB = fB.pose.worldToCamera(pWorld);
                    if (pCamB.z <= 0.05f) continue;
                    Vec2 epiB = fB.intrinsics.project(pCamB);
                    if (epiB.x < 6.0f || epiB.y < 6.0f ||
                        epiB.x >= fB.intrinsics.width - 6.0f ||
                        epiB.y >= fB.intrinsics.height - 6.0f) continue;

                    // Small +/-2 px neighborhood around epipolar sample
                    for (int dy = -2; dy <= 2; dy += 2) {
                        for (int dx = -2; dx <= 2; dx += 2) {
                            float cx = epiB.x + dx;
                            float cy = epiB.y + dy;
                            float zncc = computeZNCC7x7(
                                fA.luma.data(), fA.intrinsics.width, fA.intrinsics.height, kp.x, kp.y,
                                fB.luma.data(), fB.intrinsics.width, fB.intrinsics.height, cx, cy
                            );
                            if (zncc > bestScore) {
                                bestScore = zncc;
                                bestPtB = {cx, cy};
                                found = true;
                            }
                        }
                    }
                }

                // Local 1-pixel refinement around best epipolar match
                if (found) {
                    Vec2 coarse = bestPtB;
                    for (int dy = -2; dy <= 2; ++dy) {
                        for (int dx = -2; dx <= 2; ++dx) {
                            float cx = coarse.x + dx;
                            float cy = coarse.y + dy;
                            float zncc = computeZNCC7x7(
                                fA.luma.data(), fA.intrinsics.width, fA.intrinsics.height, kp.x, kp.y,
                                fB.luma.data(), fB.intrinsics.width, fB.intrinsics.height, cx, cy
                            );
                            if (zncc > bestScore) {
                                bestScore = zncc;
                                bestPtB = {cx, cy};
                            }
                        }
                    }

                    Vec3 p3d;
                    if (triangulateMidpoint(fA.pose, fA.intrinsics, {kp.x, kp.y},
                                            fB.pose, fB.intrinsics, bestPtB, p3d)) {
                        // Initial reprojection gate: reject gross mismatches immediately
                        Vec3 cA = fA.pose.worldToCamera(p3d);
                        Vec3 cB = fB.pose.worldToCamera(p3d);
                        if (cA.z > 0.08f && cB.z > 0.08f) {
                            Vec2 pA = fA.intrinsics.project(cA);
                            Vec2 pB = fB.intrinsics.project(cB);
                            float eA = std::hypot(pA.x - kp.x, pA.y - kp.y);
                            float eB = std::hypot(pB.x - bestPtB.x, pB.y - bestPtB.y);
                            if (0.5f * (eA + eB) < 4.0f) {
                                matches.push_back({i, j, {kp.x, kp.y}, bestPtB, p3d, true});
                            }
                        }
                    }
                }
            }
            dataset.frames[j].unloadLuma();
        }
        dataset.frames[i].unloadLuma();
        if (progressCb) progressCb(0.25f + 0.45f * (i + 1) / static_cast<float>(N - 1));
    }

    stats.matchedPairs = static_cast<int>(matches.size());
    if (matches.size() < 12) {
        if (progressCb) progressCb(1.0f);
        return stats;
    }

    auto computeMeanErr = [&]() -> float {
        double sum = 0.0;
        int cnt = 0;
        for (const auto& m : matches) {
            if (!m.valid) continue;
            Vec3 cA = dataset.frames[m.frameA].pose.worldToCamera(m.point3D);
            Vec3 cB = dataset.frames[m.frameB].pose.worldToCamera(m.point3D);
            if (cA.z <= 0.05f || cB.z <= 0.05f) continue;
            Vec2 pA = dataset.frames[m.frameA].intrinsics.project(cA);
            Vec2 pB = dataset.frames[m.frameB].intrinsics.project(cB);
            float eA = std::hypot(pA.x - m.ptA.x, pA.y - m.ptA.y);
            float eB = std::hypot(pB.x - m.ptB.x, pB.y - m.ptB.y);
            sum += 0.5 * (eA + eB);
            ++cnt;
        }
        return cnt > 0 ? static_cast<float>(sum / cnt) : 0.0f;
    };

    stats.initialMeanReprojErrPx = computeMeanErr();

    // Backup original poses so we can rollback if refinement does not cleanly improve them
    std::vector<Pose3D> origPoses(N);
    for (int i = 0; i < N; ++i) origPoses[i] = dataset.frames[i].pose;

    // 3. Alternating Gauss-Newton pose refinement (frame 0 fixed for scale/origin)
    const int iterations = 4;
    const float eps = 1e-4f;
    for (int iter = 0; iter < iterations; ++iter) {
        for (int fIdx = 1; fIdx < N; ++fIdx) {
            float H[6][6] = {};
            float g[6] = {};
            int obsCount = 0;

            for (const auto& m : matches) {
                if (!m.valid) continue;
                Vec2 target;
                if (m.frameA == fIdx) target = m.ptA;
                else if (m.frameB == fIdx) target = m.ptB;
                else continue;

                const auto& intr = dataset.frames[fIdx].intrinsics;
                Pose3D& pose = dataset.frames[fIdx].pose;

                Vec3 pc = pose.worldToCamera(m.point3D);
                if (pc.z <= 0.05f) continue;
                Vec2 proj = intr.project(pc);
                Vec2 err = {target.x - proj.x, target.y - proj.y};
                float errNorm = std::hypot(err.x, err.y);
                if (errNorm > 5.0f) continue;

                // Huber weight
                float w = (errNorm > 1.5f) ? (1.5f / errNorm) : 1.0f;

                // Numerical Jacobian of reprojection w.r.t. 6-DoF pose delta
                float J[2][6];
                for (int k = 0; k < 6; ++k) {
                    Pose3D pPlus = pose;
                    Vec3 dRot{}, dTrans{};
                    if (k < 3) {
                        if (k == 0) dRot.x = eps;
                        if (k == 1) dRot.y = eps;
                        if (k == 2) dRot.z = eps;
                    } else {
                        if (k == 3) dTrans.x = eps;
                        if (k == 4) dTrans.y = eps;
                        if (k == 5) dTrans.z = eps;
                    }
                    pPlus.applyDelta(dRot, dTrans);
                    Vec2 projPlus = intr.project(pPlus.worldToCamera(m.point3D));
                    J[0][k] = (projPlus.x - proj.x) / eps;
                    J[1][k] = (projPlus.y - proj.y) / eps;
                }

                for (int r = 0; r < 6; ++r) {
                    g[r] += w * (J[0][r] * err.x + J[1][r] * err.y);
                    for (int c = 0; c < 6; ++c) {
                        H[r][c] += w * (J[0][r] * J[0][c] + J[1][r] * J[1][c]);
                    }
                }
                ++obsCount;
            }

            if (obsCount >= 6) {
                for (int d = 0; d < 6; ++d) H[d][d] += 1e-2f; // LM damping
                float delta[6] = {};
                if (solve6x6(H, g, delta)) {
                    Vec3 dRot{delta[0], delta[1], delta[2]};
                    Vec3 dTrans{delta[3], delta[4], delta[5]};
                    // Guard against large unstable steps
                    if (dRot.norm() < 0.05f && dTrans.norm() < 0.02f) {
                        dataset.frames[fIdx].pose.applyDelta(dRot, dTrans);
                    }
                }
            }
        }

        // Re-triangulate 3D landmarks with updated poses
        for (auto& m : matches) {
            Vec3 updated;
            if (triangulateMidpoint(
                    dataset.frames[m.frameA].pose, dataset.frames[m.frameA].intrinsics, m.ptA,
                    dataset.frames[m.frameB].pose, dataset.frames[m.frameB].intrinsics, m.ptB,
                    updated)) {
                m.point3D = updated;
            } else {
                m.valid = false;
            }
        }
        if (progressCb) progressCb(0.70f + 0.30f * (iter + 1) / static_cast<float>(iterations));
    }

    stats.finalMeanReprojErrPx = computeMeanErr();
    // Safety rollback: never commit noisy refinement over solid ARCore/turntable poses
    if (stats.finalMeanReprojErrPx <= 0.0f ||
        stats.finalMeanReprojErrPx > 3.5f ||
        stats.finalMeanReprojErrPx > stats.initialMeanReprojErrPx) {
        for (int i = 0; i < N; ++i) dataset.frames[i].pose = origPoses[i];
        stats.finalMeanReprojErrPx = stats.initialMeanReprojErrPx;
    }
    if (progressCb) progressCb(1.0f);
    return stats;
}

} // namespace s3d
