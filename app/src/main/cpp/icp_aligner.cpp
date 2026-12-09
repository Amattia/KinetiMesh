#include "icp_aligner.h"
#include "tsdf_mesher.h"
#include <cmath>
#include <vector>
#include <algorithm>

namespace s3d {

namespace {

std::vector<Vec3> subsampleVertices(const TriangleMesh& m, size_t maxSamples = 800) {
    std::vector<Vec3> out;
    if (m.vertices.empty()) return out;
    size_t step = std::max<size_t>(1, m.vertices.size() / maxSamples);
    out.reserve(std::min(maxSamples, m.vertices.size()));
    for (size_t i = 0; i < m.vertices.size(); i += step) {
        out.push_back(m.vertices[i]);
    }
    return out;
}

// 3x3 SVD via Jacobi on H^T * H / Horn's quaternion power iteration for optimal rotation R minimizing sum ||R*p_i + t - q_i||^2
Mat3 bestFitRotation(const std::vector<Vec3>& src, const std::vector<Vec3>& dst, const Vec3& cSrc, const Vec3& cDst) {
    double M[3][3] = {};
    for (size_t i = 0; i < src.size(); ++i) {
        Vec3 p = src[i] - cSrc;
        Vec3 q = dst[i] - cDst;
        M[0][0] += p.x * q.x; M[0][1] += p.x * q.y; M[0][2] += p.x * q.z;
        M[1][0] += p.y * q.x; M[1][1] += p.y * q.y; M[1][2] += p.y * q.z;
        M[2][0] += p.z * q.x; M[2][1] += p.z * q.y; M[2][2] += p.z * q.z;
    }

    // Davenport K-matrix (4x4 symmetric) -> largest eigenvector is optimal unit quaternion
    double K[4][4] = {
        { M[0][0] + M[1][1] + M[2][2], M[1][2] - M[2][1], M[2][0] - M[0][2], M[0][1] - M[1][0] },
        { M[1][2] - M[2][1], M[0][0] - M[1][1] - M[2][2], M[0][1] + M[1][0], M[2][0] + M[0][2] },
        { M[2][0] - M[0][2], M[0][1] + M[1][0], -M[0][0] + M[1][1] - M[2][2], M[1][2] + M[2][1] },
        { M[0][1] - M[1][0], M[2][0] + M[0][2], M[1][2] + M[2][1], -M[0][0] - M[1][1] + M[2][2] }
    };

    double V[4][4] = {
        {1, 0, 0, 0},
        {0, 1, 0, 0},
        {0, 0, 1, 0},
        {0, 0, 0, 1}
    };

    for (int iter = 0; iter < 35; ++iter) {
        int p = 0, q = 1;
        double maxOff = 0.0;
        for (int i = 0; i < 4; ++i) {
            for (int j = i + 1; j < 4; ++j) {
                if (std::abs(K[i][j]) > maxOff) {
                    maxOff = std::abs(K[i][j]);
                    p = i;
                    q = j;
                }
            }
        }
        if (maxOff < 1e-12) break;
        double tau = (K[q][q] - K[p][p]) / (2.0 * K[p][q]);
        double t = (tau >= 0.0)
            ? 1.0 / (tau + std::sqrt(1.0 + tau * tau))
            : -1.0 / (-tau + std::sqrt(1.0 + tau * tau));
        double c = 1.0 / std::sqrt(1.0 + t * t);
        double s = t * c;

        double kpp = K[p][p], kqq = K[q][q], kpq = K[p][q];
        K[p][p] = kpp - t * kpq;
        K[q][q] = kqq + t * kpq;
        K[p][q] = K[q][p] = 0.0;
        for (int r = 0; r < 4; ++r) {
            if (r == p || r == q) continue;
            double krp = K[r][p], krq = K[r][q];
            K[r][p] = K[p][r] = c * krp - s * krq;
            K[r][q] = K[q][r] = s * krp + c * krq;
        }
        for (int r = 0; r < 4; ++r) {
            double vrp = V[r][p], vrq = V[r][q];
            V[r][p] = c * vrp - s * vrq;
            V[r][q] = s * vrp + c * vrq;
        }
    }

    int bestCol = 0;
    for (int i = 1; i < 4; ++i) {
        if (K[i][i] > K[bestCol][bestCol]) bestCol = i;
    }

    double qw = V[0][bestCol], qx = V[1][bestCol], qy = V[2][bestCol], qz = V[3][bestCol];
    // Convert quaternion to 3x3 rotation matrix (mapping p -> q, note transpose of Horn convention)
    Mat3 R;
    R.m[0] = static_cast<float>(1.0 - 2.0 * (qy * qy + qz * qz));
    R.m[1] = static_cast<float>(2.0 * (qx * qy + qw * qz));
    R.m[2] = static_cast<float>(2.0 * (qx * qz - qw * qy));
    R.m[3] = static_cast<float>(2.0 * (qx * qy - qw * qz));
    R.m[4] = static_cast<float>(1.0 - 2.0 * (qx * qx + qz * qz));
    R.m[5] = static_cast<float>(2.0 * (qy * qz + qw * qx));
    R.m[6] = static_cast<float>(2.0 * (qx * qz + qw * qy));
    R.m[7] = static_cast<float>(2.0 * (qy * qz - qw * qx));
    R.m[8] = static_cast<float>(1.0 - 2.0 * (qx * qx + qy * qy));
    return R;
}

struct IcpResult {
    Mat3 R;
    Vec3 t;
    float meanErr = 1e9f;
};

IcpResult runIcpFromInit(
    const std::vector<Vec3>& srcPts,
    const std::vector<Vec3>& dstPts,
    const Mat3& initR,
    const Vec3& initT,
    int iterations = 15
) {
    Mat3 R = initR;
    Vec3 t = initT;
    float lastErr = 1e9f;

    std::vector<Vec3> matchedSrc;
    std::vector<Vec3> matchedDst;
    matchedSrc.reserve(srcPts.size());
    matchedDst.reserve(srcPts.size());

    for (int it = 0; it < iterations; ++it) {
        matchedSrc.clear();
        matchedDst.clear();
        double sumErr = 0.0;

        for (const auto& sp : srcPts) {
            Vec3 tp = R * sp + t;
            float bestD2 = 1e9f;
            Vec3 bestQ{};
            for (const auto& dp : dstPts) {
                float d2 = (tp - dp).norm2();
                if (d2 < bestD2) {
                    bestD2 = d2;
                    bestQ = dp;
                }
            }
            // Reject outliers beyond 25 mm once converged past first 2 iterations
            if (it < 2 || bestD2 < 625.0f) {
                matchedSrc.push_back(sp);
                matchedDst.push_back(bestQ);
                sumErr += std::sqrt(bestD2);
            }
        }

        if (matchedSrc.size() < 12) break;
        lastErr = static_cast<float>(sumErr / matchedSrc.size());

        Vec3 cS{}, cD{};
        for (size_t i = 0; i < matchedSrc.size(); ++i) {
            cS += matchedSrc[i];
            cD += matchedDst[i];
        }
        cS /= static_cast<float>(matchedSrc.size());
        cD /= static_cast<float>(matchedDst.size());

        R = bestFitRotation(matchedSrc, matchedDst, cS, cD);
        t = cD - R * cS;
    }

    return {R, t, lastErr};
}

} // namespace

PrintPrepReport mergeTwoStlWithIcp(
    const std::string& stlAPath,
    const std::string& stlBPath,
    const std::string& outputStlPath
) {
    PrintPrepReport rep;
    TriangleMesh meshA, meshB;
    if (!readBinaryStl(stlAPath, meshA) || !readBinaryStl(stlBPath, meshB)) {
        return rep;
    }

    auto ptsA = subsampleVertices(meshA, 700);
    auto ptsB = subsampleVertices(meshB, 700);
    if (ptsA.empty() || ptsB.empty()) return rep;

    Vec3 cA{}, cB{};
    for (const auto& p : ptsA) cA += p;
    for (const auto& p : ptsB) cB += p;
    cA /= static_cast<float>(ptsA.size());
    cB /= static_cast<float>(ptsB.size());

    // Try 6 coarse initial orientations (upright + 180° flip around X + 4 yaw angles)
    IcpResult best;
    const float yaws[4] = {0.0f, 1.5707963f, 3.1415926f, 4.7123890f};
    for (int flip = 0; flip < 2; ++flip) {
        Mat3 Rflip;
        if (flip == 1) {
            // 180 deg around X (upside-down second pass)
            Rflip.m[4] = -1.0f;
            Rflip.m[8] = -1.0f;
        }
        for (float yaw : yaws) {
            Mat3 Ryaw;
            float c = std::cos(yaw), s = std::sin(yaw);
            Ryaw.m[0] = c; Ryaw.m[1] = -s;
            Ryaw.m[3] = s; Ryaw.m[4] = c;

            Mat3 Rinit = Ryaw * Rflip;
            Vec3 tInit = cA - Rinit * cB;
            auto cand = runIcpFromInit(ptsB, ptsA, Rinit, tInit, 12);
            if (cand.meanErr < best.meanErr) {
                best = cand;
            }
        }
    }

    // Refine best alignment
    best = runIcpFromInit(ptsB, ptsA, best.R, best.t, 18);

    // Transform meshB into meshA frame and append
    uint32_t vOffset = static_cast<uint32_t>(meshA.vertices.size());
    meshA.vertices.reserve(vOffset + meshB.vertices.size());
    for (const auto& v : meshB.vertices) {
        meshA.vertices.push_back(best.R * v + best.t);
    }
    meshA.faces.reserve(meshA.faces.size() + meshB.faces.size());
    for (const auto& f : meshB.faces) {
        meshA.faces.push_back({f[0] + vOffset, f[1] + vOffset, f[2] + vOffset});
    }

    // Rasterize union of meshA + aligned meshB into a 96^3 voxel grid, flood-fill exterior air,
    // and extract a single watertight manifold outer shell via Marching Cubes (no overlapping shells).
    BoundingBox bb;
    for (const auto& v : meshA.vertices) bb.expand(v);
    Vec3 sz = bb.size();
    float maxSpan = std::max({sz.x, sz.y, sz.z, 10.0f}) * 1.15f;
    const int D = 96;
    float voxelSize = maxSpan / static_cast<float>(D - 4);
    Vec3 c0 = bb.center();
    Vec3 origin{c0.x - 0.5f * D * voxelSize, c0.y - 0.5f * D * voxelSize, c0.z - 0.5f * D * voxelSize};

    const size_t total = static_cast<size_t>(D) * D * D;
    // 0 = unknown, 1 = surface barrier, 2 = exterior air
    std::vector<uint8_t> occ(total, 0);

    auto markPoint = [&](const Vec3& p) {
        int gx = static_cast<int>(std::floor((p.x - origin.x) / voxelSize));
        int gy = static_cast<int>(std::floor((p.y - origin.y) / voxelSize));
        int gz = static_cast<int>(std::floor((p.z - origin.z) / voxelSize));
        for (int dz = -1; dz <= 1; ++dz) {
            for (int dy = -1; dy <= 1; ++dy) {
                for (int dx = -1; dx <= 1; ++dx) {
                    int nx = gx + dx, ny = gy + dy, nz = gz + dz;
                    if (nx > 0 && ny > 0 && nz > 0 && nx < D - 1 && ny < D - 1 && nz < D - 1) {
                        occ[(static_cast<size_t>(nz) * D + ny) * D + nx] = 1;
                    }
                }
            }
        }
    };

    for (const auto& f : meshA.faces) {
        const Vec3& v0 = meshA.vertices[f[0]];
        const Vec3& v1 = meshA.vertices[f[1]];
        const Vec3& v2 = meshA.vertices[f[2]];
        float e01 = (v1 - v0).norm();
        float e12 = (v2 - v1).norm();
        float e20 = (v0 - v2).norm();
        float maxEdge = std::max({e01, e12, e20});
        int steps = std::clamp(static_cast<int>(std::ceil(maxEdge / voxelSize)), 2, 48);
        for (int iu = 0; iu <= steps; ++iu) {
            float u = static_cast<float>(iu) / static_cast<float>(steps);
            for (int iv = 0; iv <= steps - iu; ++iv) {
                float v = static_cast<float>(iv) / static_cast<float>(steps);
                float w = 1.0f - u - v;
                markPoint(v0 * w + v1 * u + v2 * v);
            }
        }
    }

    // Flood-fill exterior air from (0,0,0)
    std::vector<int> stack;
    stack.reserve(65536);
    occ[0] = 2;
    stack.push_back(0);
    while (!stack.empty()) {
        int idx = stack.back();
        stack.pop_back();
        int x = idx % D;
        int y = (idx / D) % D;
        int z = idx / (D * D);
        const int d6[6][3] = {{-1,0,0},{1,0,0},{0,-1,0},{0,1,0},{0,0,-1},{0,0,1}};
        for (int k = 0; k < 6; ++k) {
            int nx = x + d6[k][0], ny = y + d6[k][1], nz = z + d6[k][2];
            if (nx < 0 || ny < 0 || nz < 0 || nx >= D || ny >= D || nz >= D) continue;
            size_t nIdx = (static_cast<size_t>(nz) * D + ny) * D + nx;
            if (occ[nIdx] == 0) {
                occ[nIdx] = 2;
                stack.push_back(static_cast<int>(nIdx));
            }
        }
    }

    // Build signed field (-1 inside, +1 outside) and smooth 1 pass for clean Marching Cubes
    std::vector<float> fieldA(total, -1.0f);
    for (size_t i = 0; i < total; ++i) {
        if (occ[i] == 2) fieldA[i] = 1.0f;
    }
    std::vector<float> fieldB = fieldA;
    for (int z = 1; z < D - 1; ++z) {
        for (int y = 1; y < D - 1; ++y) {
            for (int x = 1; x < D - 1; ++x) {
                size_t i = (static_cast<size_t>(z) * D + y) * D + x;
                float sum = fieldA[i] * 2.0f +
                    fieldA[i - 1] + fieldA[i + 1] +
                    fieldA[i - D] + fieldA[i + D] +
                    fieldA[i - D * D] + fieldA[i + D * D];
                fieldB[i] = sum / 8.0f;
            }
        }
    }

    TriangleMesh remeshed = extractMarchingCubesFromField(fieldB, nullptr, D, origin, voxelSize);
    if (remeshed.faces.empty()) {
        remeshed.vertices.swap(meshA.vertices);
        remeshed.faces.swap(meshA.faces);
    }

    // Re-center XY and put base at Z = 0
    BoundingBox bbOut;
    for (const auto& v : remeshed.vertices) bbOut.expand(v);
    Vec3 center = bbOut.center();
    for (auto& v : remeshed.vertices) {
        v.x -= center.x;
        v.y -= center.y;
        v.z -= bbOut.min.z;
    }

    ensureOutwardWinding(remeshed);
    inspectMeshTopology(remeshed, rep);
    if (!writeBinaryStl(remeshed, outputStlPath)) {
        rep.triangleCount = 0;
    }
    return rep;
}

} // namespace s3d
