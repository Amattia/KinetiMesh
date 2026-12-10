#include "dataset.h"
#include <fstream>
#include <sstream>
#include <cstdio>
#include <cmath>
#include <algorithm>

namespace s3d {

namespace {

bool solve3x3(float A[3][3], float b[3], float x[3]) {
    float M[3][4];
    for (int r = 0; r < 3; ++r) {
        for (int c = 0; c < 3; ++c) M[r][c] = A[r][c];
        M[r][3] = b[r];
    }
    for (int i = 0; i < 3; ++i) {
        int piv = i;
        float best = std::abs(M[i][i]);
        for (int r = i + 1; r < 3; ++r) {
            if (std::abs(M[r][i]) > best) {
                best = std::abs(M[r][i]);
                piv = r;
            }
        }
        if (best < 1e-6f) return false;
        if (piv != i) {
            for (int c = i; c < 4; ++c) std::swap(M[i][c], M[piv][c]);
        }
        for (int r = i + 1; r < 3; ++r) {
            float f = M[r][i] / M[i][i];
            for (int c = i; c < 4; ++c) M[r][c] -= f * M[i][c];
        }
    }
    for (int i = 2; i >= 0; --i) {
        float s = M[i][3];
        for (int c = i + 1; c < 3; ++c) s -= M[i][c] * x[c];
        x[i] = s / M[i][i];
    }
    return true;
}

float meanRayDistToPoint(const std::vector<ScanFrame>& frames, const Vec3& pt) {
    double sum = 0.0;
    int cnt = 0;
    for (const auto& f : frames) {
        Vec3 d{f.pose.R_cw.m[2], f.pose.R_cw.m[5], f.pose.R_cw.m[8]};
        d = d.normalized();
        Vec3 diff = pt - f.pose.t_cw;
        float proj = diff.dot(d);
        if (proj <= 0.05f) {
            sum += diff.norm();
        } else {
            Vec3 perp = diff - d * proj;
            sum += perp.norm();
        }
        ++cnt;
    }
    return cnt > 0 ? static_cast<float>(sum / cnt) : 999.0f;
}

} // namespace

bool ScanFrame::loadLuma() {
    if (!luma.empty()) return true;
    FILE* f = std::fopen(lumaPath.c_str(), "rb");
    if (!f) return false;
    size_t expected = static_cast<size_t>(intrinsics.width) * static_cast<size_t>(intrinsics.height);
    luma.resize(expected);
    size_t readBytes = std::fread(luma.data(), 1, expected, f);
    std::fclose(f);
    if (readBytes != expected) {
        luma.clear();
        return false;
    }
    return true;
}

void ScanFrame::unloadLuma() {
    std::vector<uint8_t>().swap(luma);
}

bool ScanFrame::loadDepth() {
    if (depthPath.empty() || depthWidth <= 0 || depthHeight <= 0) return false;
    if (!depthMm.empty()) return true;
    FILE* f = std::fopen(depthPath.c_str(), "rb");
    if (!f) return false;
    size_t expected = static_cast<size_t>(depthWidth) * static_cast<size_t>(depthHeight);
    depthMm.resize(expected);
    size_t readItems = std::fread(depthMm.data(), sizeof(uint16_t), expected, f);
    std::fclose(f);
    if (readItems != expected) {
        depthMm.clear();
        return false;
    }
    return true;
}

bool ScanDataset::loadFromDirectory(const std::string& dir) {
    directory = dir;
    std::string metaPath = dir + "/scan_meta.txt";
    std::ifstream in(metaPath);
    if (!in.is_open()) return false;

    frames.clear();
    std::string line;
    while (std::getline(in, line)) {
        if (line.empty() || line[0] == '#') continue;
        std::istringstream iss(line);
        std::string tag;
        iss >> tag;
        if (tag == "object_center") {
            iss >> objectCenter.x >> objectCenter.y >> objectCenter.z;
        } else if (tag == "object_radius") {
            iss >> objectRadius;
        } else if (tag == "base_plane_y") {
            iss >> basePlaneY;
            hasBasePlane = true;
        } else if (tag == "base_plane_valid") {
            int v = 1;
            iss >> v;
            hasBasePlane = (v != 0);
        } else if (tag == "auto_bounds") {
            int v = 0;
            iss >> v;
            autoBounds = (v != 0);
        } else if (tag == "frame") {
            ScanFrame f;
            iss >> f.index
                >> f.intrinsics.width >> f.intrinsics.height
                >> f.intrinsics.fx >> f.intrinsics.fy
                >> f.intrinsics.cx >> f.intrinsics.cy;
            for (int k = 0; k < 9; ++k) {
                iss >> f.pose.R_cw.m[k];
            }
            iss >> f.pose.t_cw.x >> f.pose.t_cw.y >> f.pose.t_cw.z;
            iss >> f.depthWidth >> f.depthHeight;

            char buf[64];
            std::snprintf(buf, sizeof(buf), "/frame_%04d.gray", f.index);
            f.lumaPath = dir + buf;
            if (f.depthWidth > 0 && f.depthHeight > 0) {
                std::snprintf(buf, sizeof(buf), "/depth_%04d.u16", f.index);
                f.depthPath = dir + buf;
            }
            frames.push_back(std::move(f));
        }
    }

    return !frames.empty();
}

bool ScanDataset::refineBoundsFromCameraRays() {
    if (frames.size() < 6) return false;
    // Turntable mode: bounds come from the calibrated platter. Users aim at the platter
    // center, so optical axes converge on the base (y~0), not on the object; snapping
    // there drops the base plane and fuses the whole marker sheet into the mesh.
    if (!autoBounds) return false;

    // Solve closest point to all camera optical axes: min sum || (I - d d^T)(x - o) ||^2
    float A[3][3] = {};
    float b[3] = {};
    for (const auto& f : frames) {
        Vec3 d{f.pose.R_cw.m[2], f.pose.R_cw.m[5], f.pose.R_cw.m[8]};
        float dn = d.norm();
        if (dn < 1e-6f) continue;
        d /= dn;
        const float dv[3] = {d.x, d.y, d.z};
        const float ov[3] = {f.pose.t_cw.x, f.pose.t_cw.y, f.pose.t_cw.z};
        for (int r = 0; r < 3; ++r) {
            for (int c = 0; c < 3; ++c) {
                float P = (r == c ? 1.0f : 0.0f) - dv[r] * dv[c];
                A[r][c] += P;
                b[r] += P * ov[c];
            }
        }
    }

    float sol[3] = {};
    if (!solve3x3(A, b, sol)) return false;
    Vec3 rayCenter{sol[0], sol[1], sol[2]};

    // Ensure cameras actually surround / view rayCenter from the front
    int frontCount = 0;
    float minCamDist = 1e9f;
    std::vector<float> camDists;
    camDists.reserve(frames.size());
    for (const auto& f : frames) {
        Vec3 pc = f.pose.worldToCamera(rayCenter);
        if (pc.z > 0.12f && pc.z < 3.0f) {
            ++frontCount;
            float dist = (rayCenter - f.pose.t_cw).norm();
            camDists.push_back(dist);
            minCamDist = std::min(minCamDist, dist);
        }
    }
    if (frontCount < static_cast<int>(frames.size() * 3 / 4) || camDists.empty()) return false;
    std::sort(camDists.begin(), camDists.end());
    float medianCamDist = camDists[camDists.size() / 2];

    float shift = (rayCenter - objectCenter).norm();
    float curErr = meanRayDistToPoint(frames, objectCenter);
    float newErr = meanRayDistToPoint(frames, rayCenter);

    bool updated = false;
    // In Free AR autoBounds mode, always snap to converged optical-axis intersection and auto-size
    // (including recovery if ARCore SLAM relocalized camera poses away from initial objectCenter)
    if (autoBounds && (newErr < 0.22f || (newErr < 0.35f && curErr > 0.35f && newErr < curErr * 0.65f))) {
        if (shift > 0.015f && (newErr <= curErr * 1.05f || curErr > 0.30f)) {
            if (hasBasePlane && shift > 0.25f) {
                hasBasePlane = false;
            }
            objectCenter = rayCenter;
            updated = true;
        }
        float maxSafeR = std::max(0.12f, std::min(0.65f, minCamDist * 0.80f));
        float autoR = std::clamp(medianCamDist * 0.48f, 0.12f, maxSafeR);
        if (std::abs(autoR - objectRadius) > 0.01f) {
            objectRadius = autoR;
            updated = true;
        }
    } else if (shift > 0.05f && newErr < 0.16f && newErr < curErr * 0.75f) {
        objectCenter = rayCenter;
        updated = true;
    }

    // Sanity check: if basePlaneY was set above objectCenter (e.g. bad fallback), disable clipping
    if (hasBasePlane && basePlaneY >= objectCenter.y) {
        hasBasePlane = false;
    }

    // Ensure objectRadius isn't way smaller than distance from center down to valid base plane
    if (hasBasePlane) {
        float distToPlane = objectCenter.y - basePlaneY;
        if (distToPlane > objectRadius * 0.95f && distToPlane < 0.55f) {
            objectRadius = std::min(0.45f, distToPlane * 1.15f);
        }
    }
    // Also ensure objectRadius stays safely inside the closest camera distance
    if (minCamDist > 0.25f && objectRadius > minCamDist * 0.85f) {
        objectRadius = std::max(0.10f, minCamDist * 0.85f);
    }

    return updated;
}

} // namespace s3d
