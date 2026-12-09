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
    float num = 0.0f, denR = 0.0f, denS = 0.0f;
    for (int i = 0; i < count; ++i) {
        float dr = refVals[i] - meanR;
        float ds = srcVals[i] - meanS;
        num += dr * ds;
        denR += dr * dr;
        denS += ds * ds;
    }
    float denom = std::sqrt(denR * denS);
    return (denom > 15.0f) ? (num / denom) : -1.0f; // Reject flat untextured patches
}

std::vector<int> selectNeighborFrames(const ScanDataset& dataset, int refIdx, int maxNeighbors) {
    struct Cand { int idx; float score; };
    std::vector<Cand> cands;
    const Vec3& refPos = dataset.frames[refIdx].pose.t_cw;

    for (int i = 0; i < static_cast<int>(dataset.frames.size()); ++i) {
        if (i == refIdx) continue;
        float dist = (dataset.frames[i].pose.t_cw - refPos).norm();
        // Prefer baselines between 3cm and 35cm for crisp triangulation
        if (dist < 0.02f || dist > 0.50f) continue;
        float ideal = 0.12f;
        float score = std::abs(dist - ideal);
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
            float dMinGlobal = std::max(0.10f, centerDist - dataset.objectRadius * 1.25f);
            float dMaxGlobal = std::max(dMinGlobal + 0.10f, centerDist + dataset.objectRadius * 1.25f);
            int patchR = config.patchRadius;
            int planes = std::max(16, config.numDepthPlanes);

            bool gpuDone = false;
            if (vulkanReady && srcViews.size() <= 5) {
                std::vector<float> priorMeters;
                const float* priorPtr = nullptr;
                if (hasPriorDepth) {
                    priorMeters.assign(static_cast<size_t>(w) * h, 0.0f);
                    for (int py = 0; py < h; ++py) {
                        int dy = (py * refFrame.depthHeight) / h;
                        for (int px = 0; px < w; ++px) {
                            int dx = (px * refFrame.depthWidth) / w;
                            uint16_t rawMm = refFrame.depthMm[dy * refFrame.depthWidth + dx] & 0x1FFFu;
                            priorMeters[py * w + px] = rawMm * 0.001f;
                        }
                    }
                    priorPtr = priorMeters.data();
                }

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
                        float maxR = dataset.objectRadius * 1.35f;
                        if (perp2 > maxR * maxR) continue;

                        float dMin = dMinGlobal;
                        float dMax = dMaxGlobal;

                        // Narrow search range if ARCore raw depth prior is available at this pixel
                        if (hasPriorDepth) {
                            int dx = (x * refFrame.depthWidth) / w;
                            int dy = (y * refFrame.depthHeight) / h;
                            uint16_t rawMm = refFrame.depthMm[dy * refFrame.depthWidth + dx] & 0x1FFFu;
                            if (rawMm > 80 && rawMm < 3000) {
                                float priorM = rawMm * 0.001f;
                                dMin = std::max(dMinGlobal, priorM - 0.08f);
                                dMax = std::min(dMaxGlobal, priorM + 0.08f);
                                if (dMax <= dMin + 0.02f) {
                                    dMin = std::max(0.08f, priorM - 0.05f);
                                    dMax = priorM + 0.05f;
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
                            if (validViews >= 1 && agg > bestScore) {
                                bestScore = agg;
                                bestIdx = p;
                            }
                        }

                        if (bestIdx >= 0 && bestScore >= config.minZncc) {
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

        if (progressCb) progressCb(0.85f * (refIdx + 1) / static_cast<float>(N));
    }

    // Multi-view consistency pass: discard isolated depth outliers
    for (int i = 0; i < N; ++i) {
        auto& dm = depthMaps[i];
        if (dm.depthMeters.empty()) continue;
        std::vector<float> filtered = dm.depthMeters;
        for (int y = 1; y < dm.height - 1; ++y) {
            for (int x = 1; x < dm.width - 1; ++x) {
                float d = dm.depthMeters[y * dm.width + x];
                if (d <= 0.0f) continue;
                int consistent = 0;
                for (int dy = -1; dy <= 1; ++dy) {
                    for (int dx = -1; dx <= 1; ++dx) {
                        if (dx == 0 && dy == 0) continue;
                        float nd = dm.depthMeters[(y + dy) * dm.width + (x + dx)];
                        if (nd > 0.0f && std::abs(nd - d) < 0.015f) ++consistent;
                    }
                }
                if (consistent < 3) filtered[y * dm.width + x] = 0.0f;
            }
        }
        dm.depthMeters.swap(filtered);
    }

    if (progressCb) progressCb(1.0f);
    return depthMaps;
}

} // namespace s3d
