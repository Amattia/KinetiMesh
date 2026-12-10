#include "mvs_reconstructor.h"
#include "vulkan_mvs.h"
#include <algorithm>
#include <cmath>
#include <thread>
#include <atomic>

#ifdef HAS_VULKAN
#include <vulkan/vulkan.h>
#endif

namespace s3d {

bool isVulkanComputeAvailable() {
#ifdef HAS_VULKAN
    VkApplicationInfo appInfo{};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "Scanner3D";
    appInfo.applicationVersion = VK_MAKE_VERSION(1, 0, 0);
    appInfo.apiVersion = VK_API_VERSION_1_1;

    VkInstanceCreateInfo instInfo{};
    instInfo.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    instInfo.pApplicationInfo = &appInfo;

    VkInstance instance = VK_NULL_HANDLE;
    if (vkCreateInstance(&instInfo, nullptr, &instance) != VK_SUCCESS) {
        return false;
    }

    uint32_t gpuCount = 0;
    vkEnumeratePhysicalDevices(instance, &gpuCount, nullptr);
    bool hasCompute = false;
    if (gpuCount > 0) {
        std::vector<VkPhysicalDevice> gpus(gpuCount);
        vkEnumeratePhysicalDevices(instance, &gpuCount, gpus.data());
        for (auto gpu : gpus) {
            uint32_t qCount = 0;
            vkGetPhysicalDeviceQueueFamilyProperties(gpu, &qCount, nullptr);
            std::vector<VkQueueFamilyProperties> qProps(qCount);
            vkGetPhysicalDeviceQueueFamilyProperties(gpu, &qCount, qProps.data());
            for (const auto& qp : qProps) {
                if (qp.queueFlags & VK_QUEUE_COMPUTE_BIT) {
                    hasCompute = true;
                    break;
                }
            }
            if (hasCompute) break;
        }
    }
    vkDestroyInstance(instance, nullptr);
    return hasCompute;
#else
    return false;
#endif
}

namespace {

inline float sampleLumaBilinear(const uint8_t* img, int w, int h, float x, float y) {
    int x0 = static_cast<int>(std::floor(x));
    int y0 = static_cast<int>(std::floor(y));
    if (x0 < 0 || y0 < 0 || x0 >= w - 1 || y0 >= h - 1) return -1.0f;
    float fx = x - x0;
    float fy = y - y0;
    float p00 = img[y0 * w + x0];
    float p10 = img[y0 * w + x0 + 1];
    float p01 = img[(y0 + 1) * w + x0];
    float p11 = img[(y0 + 1) * w + x0 + 1];
    return (p00 * (1.0f - fx) + p10 * fx) * (1.0f - fy) +
           (p01 * (1.0f - fx) + p11 * fx) * fy;
}

float computePatchZNCC(
    const uint8_t* refImg, int refW, int /*refH*/, int rx, int ry,
    const uint8_t* srcImg, int srcW, int srcH,
    const Mat3& K_src, const Mat3& R_src_from_ref, const Vec3& t_src_from_ref,
    const Intrinsics& refIntr, float depth, int patchR
) {
    // Project 5x5 patch from ref into src at candidate depth
    const int side = 2 * patchR + 1;
    const int count = side * side;
    float refVals[49];
    float srcVals[49];
    float sumR = 0.0f, sumS = 0.0f;
    int idx = 0;

    for (int dy = -patchR; dy <= patchR; ++dy) {
        for (int dx = -patchR; dx <= patchR; ++dx) {
            int px = rx + dx;
            int py = ry + dy;
            float vr = static_cast<float>(refImg[py * refW + px]);

            Vec3 pRef = refIntr.unproject(static_cast<float>(px), static_cast<float>(py), depth);
            Vec3 pSrc = R_src_from_ref * pRef + t_src_from_ref;
            if (pSrc.z <= 0.05f) return -1.0f;

            float sx = K_src.m[0] * (pSrc.x / pSrc.z) + K_src.m[2];
            float sy = K_src.m[4] * (pSrc.y / pSrc.z) + K_src.m[5];
            float vs = sampleLumaBilinear(srcImg, srcW, srcH, sx, sy);
            if (vs < 0.0f) return -1.0f;

            refVals[idx] = vr;
            srcVals[idx] = vs;
            sumR += vr;
            sumS += vs;
            ++idx;
        }
    }

    float meanR = sumR / count;
    float meanS = sumS / count;
    // Reject extreme black-vs-white mismatch while tolerating realistic room Auto-Exposure swings
    if (std::abs(meanR - meanS) > 85.0f) return -1.0f;

    float num = 0.0f, denR = 0.0f, denS = 0.0f;
    for (int i = 0; i < count; ++i) {
        float dr = refVals[i] - meanR;
        float ds = srcVals[i] - meanS;
        num += dr * ds;
        denR += dr * dr;
        denS += ds * ds;
    }
    // Require real texture variance (std_dev >= ~2.1 gray levels) so subtle cardboard/matte
    // textures match while flat walls/shadows are still rejected (cross-view geo check filters outliers)
    float minVar = static_cast<float>(count) * 4.5f;
    if (denR < minVar || denS < minVar) return -1.0f;
    return num / std::sqrt(denR * denS);
}

std::vector<int> selectNeighborFrames(const ScanDataset& dataset, int refIdx, int maxNeighbors) {
    struct Cand { int idx; float score; };
    std::vector<Cand> cands;
    const Vec3& refPos = dataset.frames[refIdx].pose.t_cw;
    const Mat3& refR = dataset.frames[refIdx].pose.R_cw;
    Vec3 refFwd{refR.m[2], refR.m[5], refR.m[8]};
    refFwd = refFwd.normalized();

    for (int i = 0; i < static_cast<int>(dataset.frames.size()); ++i) {
        if (i == refIdx) continue;
        float dist = (dataset.frames[i].pose.t_cw - refPos).norm();
        // Prefer baselines between 3cm and 65cm for crisp triangulation
        if (dist < 0.025f || dist > 0.65f) continue;
        const Mat3& srcR = dataset.frames[i].pose.R_cw;
        Vec3 srcFwd{srcR.m[2], srcR.m[5], srcR.m[8]};
        float viewCos = refFwd.dot(srcFwd.normalized());
        // Reject views rotated too far apart (> ~55 deg) where foreshortening kills patch ZNCC
        if (viewCos < 0.57f) continue;
        float ideal = 0.16f;
        // Penalize large temporal gaps (|i - refIdx|) so Free AR multi-ring scans strongly prefer
        // temporally adjacent same-orbit views (where local VIO drift is < 2mm) over views 60s apart!
        float timeGapPenalty = 0.025f * static_cast<float>(std::min(12, std::abs(i - refIdx)));
        float score = std::abs(dist - ideal) + (1.0f - viewCos) * 0.40f + timeGapPenalty;
        cands.push_back({i, score});
    }
    std::sort(cands.begin(), cands.end(), [](const Cand& a, const Cand& b) {
        return a.score < b.score;
    });
    std::vector<int> out;
    for (int k = 0; k < std::min(maxNeighbors, static_cast<int>(cands.size())); ++k) {
        out.push_back(cands[k].idx);
    }
    return out;
}

} // namespace

std::vector<DepthMap> reconstructMvsDepthMaps(
    ScanDataset& dataset,
    const MvsConfig& config,
    const std::function<void(float)>& progressCb
) {
    int N = static_cast<int>(dataset.frames.size());
    std::vector<DepthMap> depthMaps(N);
    if (N < 2) return depthMaps;

    VulkanMvsRunner vulkanRunner;
    bool vulkanReady = config.useVulkanIfAvailable && vulkanRunner.init();

    int ds = std::max(1, config.downsampleFactor);
    int numThreads = std::max(1, static_cast<int>(std::thread::hardware_concurrency()));
    numThreads = std::min(numThreads, 6);

    for (int refIdx = 0; refIdx < N; ++refIdx) {
        auto& refFrame = dataset.frames[refIdx];
        if (!refFrame.loadLuma()) continue;
        bool hasPriorDepth = refFrame.loadDepth();

        int fullW = refFrame.intrinsics.width;
        int fullH = refFrame.intrinsics.height;
        int w = fullW / ds;
        int h = fullH / ds;

        // Build downsampled luma & intrinsics
        std::vector<uint8_t> refDown(w * h);
        for (int y = 0; y < h; ++y) {
            for (int x = 0; x < w; ++x) {
                refDown[y * w + x] = refFrame.luma[(y * ds) * fullW + (x * ds)];
            }
        }
        Intrinsics refIntr{
            w, h,
            refFrame.intrinsics.fx / ds,
            refFrame.intrinsics.fy / ds,
            refFrame.intrinsics.cx / ds,
            refFrame.intrinsics.cy / ds
        };

        auto neighbors = selectNeighborFrames(dataset, refIdx, config.neighborViews);
        struct SrcView {
            int w, h;
            Mat3 K;
            Mat3 R_rel;
            Vec3 t_rel;
            std::vector<uint8_t> luma;
        };
        std::vector<SrcView> srcViews;
        for (int sIdx : neighbors) {
            auto& sf = dataset.frames[sIdx];
            if (!sf.loadLuma()) continue;
            SrcView sv;
            sv.w = sf.intrinsics.width / ds;
            sv.h = sf.intrinsics.height / ds;
            sv.luma.resize(sv.w * sv.h);
            for (int y = 0; y < sv.h; ++y) {
                for (int x = 0; x < sv.w; ++x) {
                    sv.luma[y * sv.w + x] = sf.luma[(y * ds) * sf.intrinsics.width + (x * ds)];
                }
            }
            sv.K.m[0] = sf.intrinsics.fx / ds; sv.K.m[1] = 0; sv.K.m[2] = sf.intrinsics.cx / ds;
            sv.K.m[3] = 0; sv.K.m[4] = sf.intrinsics.fy / ds; sv.K.m[5] = sf.intrinsics.cy / ds;
            sv.K.m[6] = 0; sv.K.m[7] = 0; sv.K.m[8] = 1;

            // Relative transform p_src = R_src^T * (R_ref * p_ref + t_ref - t_src)
            Mat3 R_src_T = sf.pose.R_cw.transposed();
            sv.R_rel = R_src_T * refFrame.pose.R_cw;
            sv.t_rel = R_src_T * (refFrame.pose.t_cw - sf.pose.t_cw);
            srcViews.push_back(std::move(sv));
            sf.unloadLuma();
        }

        DepthMap dm;
        dm.width = w;
        dm.height = h;
        dm.depthMeters.assign(w * h, 0.0f);
        dm.confidence.assign(w * h, 0.0f);

        if (!srcViews.empty()) {
            float centerDist = (dataset.objectCenter - refFrame.pose.t_cw).norm();
            float dMinGlobal = std::max(0.10f, centerDist - dataset.objectRadius * 1.40f);
            float dMaxGlobal = std::max(dMinGlobal + 0.12f, centerDist + dataset.objectRadius * 1.40f);
            // Use 7x7 patch (patchR=3) on 320x240+ frames for stronger resistance to smooth surfaces
            int patchR = (w >= 260) ? std::max(config.patchRadius, 3) : config.patchRadius;
            patchR = std::clamp(patchR, 1, 3);
            int planes = std::clamp(config.numDepthPlanes, 16, 72);

            // Note: do NOT trap MVS inside noisy monocular ARCore depth priors (which often
            // fail or have 10+ cm drift on non-LiDAR Android tablets). Always search the full
            // calibrated object bounding sphere freely for unbiased multi-view triangulation.
            const float* priorPtr = nullptr;
            (void)hasPriorDepth;

            bool gpuDone = false;
            if (vulkanReady && srcViews.size() <= 5) {
                std::vector<VulkanSrcView> vkSrcs;
                vkSrcs.reserve(srcViews.size());
                for (const auto& sv : srcViews) {
                    VulkanSrcView vs;
                    vs.width = sv.w;
                    vs.height = sv.h;
                    vs.intr = {sv.w, sv.h, sv.K.m[0], sv.K.m[4], sv.K.m[2], sv.K.m[5]};
                    vs.R_rel = sv.R_rel;
                    vs.t_rel = sv.t_rel;
                    vs.luma = sv.luma.data();
                    vkSrcs.push_back(vs);
                }
                gpuDone = vulkanRunner.computeDepthMap(
                    w, h, refDown.data(), priorPtr, refIntr, refFrame.pose,
                    dataset.objectCenter, dataset.objectRadius,
                    dMinGlobal, dMaxGlobal, planes, patchR, config.minZncc,
                    vkSrcs, dm.depthMeters, dm.confidence
                );
            }

            if (!gpuDone) {
            std::atomic<int> nextRow{patchR + 1};
            auto worker = [&]() {
                std::vector<float> scores(planes);
                while (true) {
                    int y = nextRow.fetch_add(1);
                    if (y >= h - patchR - 1) break;

                    for (int x = patchR + 1; x < w - patchR - 1; ++x) {
                        // Project ray to check if it passes near the object bounding sphere
                        Vec3 rayCam = refIntr.unproject(static_cast<float>(x), static_cast<float>(y), 1.0f).normalized();
                        Vec3 rayWorld = refFrame.pose.R_cw * rayCam;
                        Vec3 oc = dataset.objectCenter - refFrame.pose.t_cw;
                        float proj = oc.dot(rayWorld);
                        if (proj <= 0.0f) continue;
                        float perp2 = oc.norm2() - proj * proj;
                        float maxR = dataset.objectRadius * 1.45f;
                        if (perp2 > maxR * maxR) continue;

                        float dMin = dMinGlobal;
                        float dMax = dMaxGlobal;

                        // Narrow search range if validated, aligned ARCore depth prior exists
                        if (priorPtr != nullptr) {
                            float priorM = priorPtr[y * w + x];
                            if (priorM > 0.08f && priorM < 3.0f) {
                                float lo = std::max(dMinGlobal, priorM - 0.12f);
                                float hi = std::min(dMaxGlobal, priorM + 0.12f);
                                if (hi > lo + 0.03f) {
                                    dMin = lo;
                                    dMax = hi;
                                }
                            }
                        }

                        float bestScore = -1.0f;
                        int bestIdx = -1;
                        for (int p = 0; p < planes; ++p) {
                            float t = static_cast<float>(p) / static_cast<float>(planes - 1);
                            float candDepth = dMin + t * (dMax - dMin);

                            int validViews = 0;
                            float top1 = -1.0f, top2 = -1.0f;

                            for (const auto& sv : srcViews) {
                                float s = computePatchZNCC(
                                    refDown.data(), w, h, x, y,
                                    sv.luma.data(), sv.w, sv.h,
                                    sv.K, sv.R_rel, sv.t_rel,
                                    refIntr, candDepth, patchR
                                );
                                if (s > top1) { top2 = top1; top1 = s; }
                                else if (s > top2) { top2 = s; }
                                if (s > 0.0f) ++validViews;
                            }

                            float agg = (top2 > -0.5f) ? 0.5f * (top1 + top2) : top1;
                            scores[p] = agg;
                            int minValid = (srcViews.size() >= 2) ? 2 : 1;
                            if (validViews >= minValid && agg > bestScore) {
                                bestScore = agg;
                                bestIdx = p;
                            }
                        }

                        if (bestIdx >= 0 && bestScore >= config.minZncc) {
                            // Peak uniqueness check: reject ambiguous flat/repetitive correlation curves
                            float secondBest = -1.0f;
                            for (int p = 0; p < planes; ++p) {
                                if (std::abs(p - bestIdx) > 4 && scores[p] > secondBest) {
                                    secondBest = scores[p];
                                }
                            }
                            if (bestScore - secondBest < 0.06f) continue;

                            // Sub-pixel parabolic depth refinement
                            float refinedIdx = static_cast<float>(bestIdx);
                            if (bestIdx > 0 && bestIdx < planes - 1) {
                                float sL = scores[bestIdx - 1];
                                float sC = scores[bestIdx];
                                float sR = scores[bestIdx + 1];
                                float denom = 2.0f * (sL - 2.0f * sC + sR);
                                if (std::abs(denom) > 1e-5f) {
                                    float delta = (sL - sR) / denom;
                                    refinedIdx += std::clamp(delta, -0.5f, 0.5f);
                                }
                            }
                            float t = refinedIdx / static_cast<float>(planes - 1);
                            float finalDepth = dMin + t * (dMax - dMin);
                            dm.depthMeters[y * w + x] = finalDepth;
                            dm.confidence[y * w + x] = std::clamp(bestScore, 0.0f, 1.0f);
                        }
                    }
                }
            };

            std::vector<std::thread> pool;
            for (int t = 0; t < numThreads; ++t) pool.emplace_back(worker);
            for (auto& th : pool) th.join();
            }
        }

        depthMaps[refIdx] = std::move(dm);
        refFrame.unloadLuma();
        std::vector<uint16_t>().swap(refFrame.depthMm);

        if (progressCb) progressCb(0.80f * (refIdx + 1) / static_cast<float>(N));
    }

    // True cross-view geometric consistency pass: keep a depth sample only if neighboring
    // views reproject to a consistent 3D depth (kills salt-and-pepper MVS noise while keeping edges)
    const int minConsistentViews = (N >= 20) ? 2 : 1;
    std::vector<std::vector<float>> mvFiltered(N);
    for (int i = 0; i < N; ++i) {
        const auto& dm = depthMaps[i];
        mvFiltered[i].assign(dm.depthMeters.size(), 0.0f);
        if (dm.depthMeters.empty()) continue;

        const auto& fRef = dataset.frames[i];
        Intrinsics intrRef{
            dm.width, dm.height,
            fRef.intrinsics.fx / ds, fRef.intrinsics.fy / ds,
            fRef.intrinsics.cx / ds, fRef.intrinsics.cy / ds
        };

        std::vector<std::pair<float, int>> nearViews;
        nearViews.reserve(N);
        for (int j = 0; j < N; ++j) {
            if (j == i || depthMaps[j].depthMeters.empty()) continue;
            float dist = (dataset.frames[j].pose.t_cw - fRef.pose.t_cw).norm();
            // Reject near-duplicate camera positions (< 2.5cm baseline) that agree on any false depth,
            // and penalize large temporal index gaps where VIO drift can shift surfaces across rings
            if (dist < 0.025f) continue;
            float rankScore = dist + 0.025f * static_cast<float>(std::min(12, std::abs(j - i)));
            nearViews.push_back({rankScore, j});
        }
        std::sort(nearViews.begin(), nearViews.end());
        const int checkCount = std::min(8, static_cast<int>(nearViews.size()));

        for (int y = 0; y < dm.height; ++y) {
            for (int x = 0; x < dm.width; ++x) {
                float d = dm.depthMeters[y * dm.width + x];
                if (d <= 0.0f) continue;

                Vec3 pWorld = fRef.pose.cameraToWorld(intrRef.unproject(static_cast<float>(x), static_cast<float>(y), d));
                int consistent = 0;
                for (int k = 0; k < checkCount; ++k) {
                    int j = nearViews[k].second;
                    const auto& fSrc = dataset.frames[j];
                    const auto& dmSrc = depthMaps[j];
                    Vec3 pCam = fSrc.pose.worldToCamera(pWorld);
                    if (pCam.z <= 0.06f) continue;
                    Intrinsics intrSrc{
                        dmSrc.width, dmSrc.height,
                        fSrc.intrinsics.fx / ds, fSrc.intrinsics.fy / ds,
                        fSrc.intrinsics.cx / ds, fSrc.intrinsics.cy / ds
                    };
                    Vec2 uv = intrSrc.project(pCam);
                    int u = static_cast<int>(std::round(uv.x));
                    int v = static_cast<int>(std::round(uv.y));
                    if (u < 1 || v < 1 || u >= dmSrc.width - 1 || v >= dmSrc.height - 1) continue;
                    float tol = std::max(0.010f, 0.025f * pCam.z);
                    bool matched = false;
                    for (int sy = -1; sy <= 1 && !matched; ++sy) {
                        for (int sx = -1; sx <= 1; ++sx) {
                            float dSrc = dmSrc.depthMeters[(v + sy) * dmSrc.width + (u + sx)];
                            if (dSrc > 0.0f && std::abs(dSrc - pCam.z) < tol) {
                                matched = true;
                                break;
                            }
                        }
                    }
                    if (matched) {
                        ++consistent;
                        if (consistent >= minConsistentViews) break;
                    }
                }
                if (consistent >= minConsistentViews) {
                    mvFiltered[i][y * dm.width + x] = d;
                }
            }
        }
    }

    if (progressCb) progressCb(0.92f);

    // Keep cross-view verified depths directly (avoid 3x3 median wiping out crisp sparse edges!)
    for (int i = 0; i < N; ++i) {
        depthMaps[i].depthMeters.swap(mvFiltered[i]);
    }

    // Edge-preserving luma-guided depth densification:
    // Propagates cross-view verified MVS anchors inside the object sphere across uniform-color
    // matte/cardboard faces while stopping sharply at color/silhouette edges.
    // Raw verified MVS anchors retain confidence >= 0.55; propagated pixels get [0.15..0.45].
    const float maxSeedR2 = (dataset.objectRadius * 1.25f) * (dataset.objectRadius * 1.25f);
    const int dx8[8] = {-1, 1, 0, 0, -1, 1, -1, 1};
    const int dy8[8] = {0, 0, -1, 1, -1, -1, 1, 1};
    const float spW[8] = {1.0f, 1.0f, 1.0f, 1.0f, 0.6f, 0.6f, 0.6f, 0.6f};

    for (int i = 0; i < N; ++i) {
        auto& dm = depthMaps[i];
        if (dm.depthMeters.empty() || dm.width < 8 || dm.height < 8) continue;
        auto& fr = dataset.frames[i];
        if (!fr.loadLuma()) continue;

        const int w = dm.width;
        const int h = dm.height;
        const int fullW = fr.intrinsics.width;
        const int fullH = fr.intrinsics.height;
        Intrinsics intr{
            w, h,
            fr.intrinsics.fx / ds, fr.intrinsics.fy / ds,
            fr.intrinsics.cx / ds, fr.intrinsics.cy / ds
        };

        std::vector<float> img(static_cast<size_t>(w) * h, 0.0f);
        for (int y = 0; y < h; ++y) {
            int sy = std::min(fullH - 1, y * ds);
            for (int x = 0; x < w; ++x) {
                int sx = std::min(fullW - 1, x * ds);
                img[static_cast<size_t>(y) * w + x] = static_cast<float>(fr.luma[static_cast<size_t>(sy) * fullW + sx]);
            }
        }
        fr.unloadLuma();

        std::vector<float> grad(static_cast<size_t>(w) * h, 0.0f);
        for (int y = 1; y < h - 1; ++y) {
            for (int x = 1; x < w - 1; ++x) {
                float gx = 0.5f * (img[y * w + x + 1] - img[y * w + x - 1]);
                float gy = 0.5f * (img[(y + 1) * w + x] - img[(y - 1) * w + x]);
                grad[y * w + x] = std::sqrt(gx * gx + gy * gy);
            }
        }

        std::vector<float> curD(static_cast<size_t>(w) * h, 0.0f);
        std::vector<float> curW(static_cast<size_t>(w) * h, 0.0f);
        std::vector<uint8_t> isAnchor(static_cast<size_t>(w) * h, 0);
        for (int y = 1; y < h - 1; ++y) {
            for (int x = 1; x < w - 1; ++x) {
                size_t idx = static_cast<size_t>(y) * w + x;
                float d = dm.depthMeters[idx];
                if (d > 0.05f) {
                    // Reject silhouette/mixed-depth edge anchors where 7x7 ZNCC straddles foreground & background
                    int agree = 0;
                    for (int k = 0; k < 4; ++k) {
                        float dn = dm.depthMeters[static_cast<size_t>(y + dy8[k]) * w + (x + dx8[k])];
                        if (dn > 0.05f && std::abs(dn - d) < 0.025f) ++agree;
                    }
                    if (agree < 2) {
                        dm.depthMeters[idx] = 0.0f;
                        dm.confidence[idx] = 0.0f;
                        continue;
                    }
                    Vec3 pw = fr.pose.cameraToWorld(intr.unproject(static_cast<float>(x), static_cast<float>(y), d));
                    if ((pw - dataset.objectCenter).norm2() <= maxSeedR2) {
                        curD[idx] = d;
                        curW[idx] = 1.0f;
                        isAnchor[idx] = 1;
                    }
                }
            }
        }

        std::vector<float> nxtD = curD;
        std::vector<float> nxtW = curW;
        const int passes = std::clamp(w / 4, 24, 64);
        for (int p = 0; p < passes; ++p) {
            for (int y = 1; y < h - 1; ++y) {
                for (int x = 1; x < w - 1; ++x) {
                    size_t idx = static_cast<size_t>(y) * w + x;
                    if (isAnchor[idx] || grad[idx] > 16.0f) continue;

                    float ic = img[idx];
                    float sumD = (curW[idx] > 0.0f) ? curD[idx] * curW[idx] * 0.5f : 0.0f;
                    float sumW = (curW[idx] > 0.0f) ? curW[idx] * 0.5f : 0.0f;
                    float maxNbW = 0.0f;
                    int validNb = 0;

                    for (int k = 0; k < 8; ++k) {
                        size_t ni = static_cast<size_t>(y + dy8[k]) * w + (x + dx8[k]);
                        if (curW[ni] <= 0.02f) continue;
                        float di = std::abs(ic - img[ni]);
                        if (di > 12.0f) continue;
                        float cw = std::exp(-(di * di) / (2.0f * 5.0f * 5.0f)) * spW[k] * curW[ni];
                        sumD += curD[ni] * cw;
                        sumW += cw;
                        maxNbW = std::max(maxNbW, curW[ni]);
                        ++validNb;
                    }
                    if (sumW > 0.05f && (curW[idx] > 0.0f || validNb >= 2)) {
                        nxtD[idx] = sumD / sumW;
                        nxtW[idx] = std::max(curW[idx], maxNbW * 0.96f);
                    }
                }
            }
            curD.swap(nxtD);
            curW.swap(nxtW);
        }

        for (int y = 0; y < h; ++y) {
            for (int x = 0; x < w; ++x) {
                size_t idx = static_cast<size_t>(y) * w + x;
                if (isAnchor[idx]) {
                    dm.confidence[idx] = std::max(0.55f, dm.confidence[idx]);
                } else if (curW[idx] >= 0.12f && curD[idx] > 0.05f) {
                    Vec3 pw = fr.pose.cameraToWorld(intr.unproject(static_cast<float>(x), static_cast<float>(y), curD[idx]));
                    if ((pw - dataset.objectCenter).norm2() <= maxSeedR2) {
                        dm.depthMeters[idx] = curD[idx];
                        dm.confidence[idx] = 0.15f + 0.30f * curW[idx];
                    }
                }
            }
        }
    }

    if (progressCb) progressCb(1.0f);
    return depthMaps;
}

} // namespace s3d
