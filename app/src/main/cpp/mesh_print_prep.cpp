#include "mesh_print_prep.h"
#include "tsdf_mesher.h"
#include <unordered_map>
#include <queue>
#include <cstdio>
#include <cstring>
#include <cmath>

namespace s3d {

namespace {

inline uint64_t edgeKey(uint32_t a, uint32_t b) {
    return (static_cast<uint64_t>(a) << 32) | static_cast<uint64_t>(b);
}

void compactMesh(TriangleMesh& mesh) {
    std::vector<int32_t> remap(mesh.vertices.size(), -1);
    std::vector<Vec3> newVerts;
    newVerts.reserve(mesh.vertices.size());

    for (auto& f : mesh.faces) {
        for (int k = 0; k < 3; ++k) {
            uint32_t v = f[k];
            if (remap[v] < 0) {
                remap[v] = static_cast<int32_t>(newVerts.size());
                newVerts.push_back(mesh.vertices[v]);
            }
            f[k] = static_cast<uint32_t>(remap[v]);
        }
    }
    mesh.vertices.swap(newVerts);
}

void keepLargestComponent(TriangleMesh& mesh) {
    if (mesh.faces.empty()) return;
    size_t nV = mesh.vertices.size();
    std::vector<std::vector<uint32_t>> vertToFaces(nV);
    for (uint32_t fi = 0; fi < mesh.faces.size(); ++fi) {
        for (int k = 0; k < 3; ++k) {
            vertToFaces[mesh.faces[fi][k]].push_back(fi);
        }
    }

    std::vector<bool> visited(mesh.faces.size(), false);
    std::vector<uint32_t> bestComp;
    std::vector<uint32_t> currComp;
    std::queue<uint32_t> q;

    for (uint32_t start = 0; start < mesh.faces.size(); ++start) {
        if (visited[start]) continue;
        currComp.clear();
        visited[start] = true;
        q.push(start);

        while (!q.empty()) {
            uint32_t f = q.front();
            q.pop();
            currComp.push_back(f);
            for (int k = 0; k < 3; ++k) {
                uint32_t v = mesh.faces[f][k];
                for (uint32_t nf : vertToFaces[v]) {
                    if (!visited[nf]) {
                        visited[nf] = true;
                        q.push(nf);
                    }
                }
            }
        }
        if (currComp.size() > bestComp.size()) {
            bestComp.swap(currComp);
        }
    }

    std::vector<std::array<uint32_t, 3>> filtered;
    filtered.reserve(bestComp.size());
    for (uint32_t fi : bestComp) filtered.push_back(mesh.faces[fi]);
    mesh.faces.swap(filtered);
    compactMesh(mesh);
}

void sealBoundaryLoops(TriangleMesh& mesh) {
    if (mesh.faces.empty()) return;

    // Count directed edges
    std::unordered_map<uint64_t, int> directedCount;
    directedCount.reserve(mesh.faces.size() * 3);
    for (const auto& f : mesh.faces) {
        directedCount[edgeKey(f[0], f[1])]++;
        directedCount[edgeKey(f[1], f[2])]++;
        directedCount[edgeKey(f[2], f[0])]++;
    }

    // Boundary half-edge: (u -> v) exists, but (v -> u) does not.
    // To close the hole with consistent outward winding, the cap needs edges (v -> u).
    std::unordered_map<uint32_t, std::vector<uint32_t>> nextBoundary;
    for (const auto& f : mesh.faces) {
        for (int k = 0; k < 3; ++k) {
            uint32_t u = f[k];
            uint32_t v = f[(k + 1) % 3];
            if (directedCount.find(edgeKey(v, u)) == directedCount.end()) {
                nextBoundary[v].push_back(u);
            }
        }
    }

    // Walk boundary loops and cap each loop with a centroid fan
    while (!nextBoundary.empty()) {
        auto it = nextBoundary.begin();
        uint32_t start = it->first;
        if (it->second.empty()) {
            nextBoundary.erase(it);
            continue;
        }

        std::vector<uint32_t> loop;
        uint32_t curr = start;
        bool closed = false;
        const size_t maxSteps = mesh.vertices.size() + 1;

        for (size_t step = 0; step < maxSteps; ++step) {
            auto mapIt = nextBoundary.find(curr);
            if (mapIt == nextBoundary.end() || mapIt->second.empty()) break;
            uint32_t nxt = mapIt->second.back();
            mapIt->second.pop_back();
            if (mapIt->second.empty()) nextBoundary.erase(mapIt);

            loop.push_back(curr);
            curr = nxt;
            if (curr == start) {
                closed = true;
                break;
            }
        }

        if (closed && loop.size() >= 3) {
            Vec3 centroid{0.0f, 0.0f, 0.0f};
            for (uint32_t vid : loop) centroid += mesh.vertices[vid];
            centroid /= static_cast<float>(loop.size());

            uint32_t centerIdx = static_cast<uint32_t>(mesh.vertices.size());
            mesh.vertices.push_back(centroid);

            for (size_t i = 0; i < loop.size(); ++i) {
                uint32_t a = loop[i];
                uint32_t b = loop[(i + 1) % loop.size()];
                mesh.faces.push_back({a, b, centerIdx});
            }
        }
    }
}

void taubinSmooth(TriangleMesh& mesh, int iterations) {
    if (iterations <= 0 || mesh.vertices.empty() || mesh.faces.empty()) return;

    size_t nV = mesh.vertices.size();
    std::vector<std::vector<uint32_t>> adj(nV);
    for (const auto& f : mesh.faces) {
        for (int k = 0; k < 3; ++k) {
            adj[f[k]].push_back(f[(k + 1) % 3]);
            adj[f[k]].push_back(f[(k + 2) % 3]);
        }
    }

    auto applyStep = [&](float factor) {
        std::vector<Vec3> next = mesh.vertices;
        for (size_t i = 0; i < nV; ++i) {
            if (adj[i].empty()) continue;
            Vec3 avg{0.0f, 0.0f, 0.0f};
            for (uint32_t nb : adj[i]) avg += mesh.vertices[nb];
            avg /= static_cast<float>(adj[i].size());
            next[i] = mesh.vertices[i] + (avg - mesh.vertices[i]) * factor;
        }
        mesh.vertices.swap(next);
    };

    const float lambda = 0.50f;
    const float mu = -0.53f;
    for (int it = 0; it < iterations; ++it) {
        applyStep(lambda);
        applyStep(mu);
    }
}

} // namespace

void ensureOutwardWinding(TriangleMesh& mesh) {
    if (mesh.faces.empty()) return;
    double signedVol6 = 0.0;
    for (const auto& f : mesh.faces) {
        const Vec3& v0 = mesh.vertices[f[0]];
        const Vec3& v1 = mesh.vertices[f[1]];
        const Vec3& v2 = mesh.vertices[f[2]];
        Vec3 c = v1.cross(v2);
        signedVol6 += static_cast<double>(v0.x) * c.x +
                      static_cast<double>(v0.y) * c.y +
                      static_cast<double>(v0.z) * c.z;
    }
    if (signedVol6 < 0.0) {
        for (auto& f : mesh.faces) {
            std::swap(f[1], f[2]);
        }
    }
}

void inspectMeshTopology(const TriangleMesh& mesh, PrintPrepReport& report) {
    report.vertexCount = static_cast<int>(mesh.vertices.size());
    report.triangleCount = static_cast<int>(mesh.faces.size());

    if (mesh.vertices.empty() || mesh.faces.empty()) {
        report.isWatertight = false;
        report.isManifold = false;
        report.openBoundaryEdges = 0;
        return;
    }

    BoundingBox bb;
    for (const auto& v : mesh.vertices) bb.expand(v);
    Vec3 sz = bb.size();
    report.sizeXmm = sz.x;
    report.sizeYmm = sz.y;
    report.sizeZmm = sz.z;

    std::unordered_map<uint64_t, int> directed;
    directed.reserve(mesh.faces.size() * 3);
    bool manifold = true;
    for (const auto& f : mesh.faces) {
        for (int k = 0; k < 3; ++k) {
            uint64_t ek = edgeKey(f[k], f[(k + 1) % 3]);
            int cnt = ++directed[ek];
            if (cnt > 1) manifold = false;
        }
    }

    int openEdges = 0;
    for (const auto& kv : directed) {
        uint32_t u = static_cast<uint32_t>(kv.first >> 32);
        uint32_t v = static_cast<uint32_t>(kv.first & 0xFFFFFFFFu);
        if (directed.find(edgeKey(v, u)) == directed.end()) {
            ++openEdges;
        }
    }

    report.openBoundaryEdges = openEdges;
    report.isWatertight = (openEdges == 0) && !mesh.faces.empty();
    report.isManifold = manifold && report.isWatertight;
}

PrintPrepReport prepareMeshFor3DPrinting(TriangleMesh& mesh, const PrintPrepConfig& config) {
    PrintPrepReport report;
    if (mesh.faces.empty()) return report;

    // 1. Clip vertices below base plane (ARCore Y-up) with safety guard against bad plane heights
    if (config.clipBasePlane) {
        BoundingBox rawBb;
        for (const auto& v : mesh.vertices) rawBb.expand(v);
        float meshHeight = rawBb.max.y - rawBb.min.y;
        // Only clip if basePlaneY lies in the lower half of the reconstructed mesh
        if (meshHeight > 1e-4f && config.basePlaneY < rawBb.min.y + 0.45f * meshHeight) {
            std::vector<std::array<uint32_t, 3>> kept;
            kept.reserve(mesh.faces.size());
            for (const auto& f : mesh.faces) {
                if (mesh.vertices[f[0]].y >= config.basePlaneY &&
                    mesh.vertices[f[1]].y >= config.basePlaneY &&
                    mesh.vertices[f[2]].y >= config.basePlaneY) {
                    kept.push_back(f);
                }
            }
            // Never amputate >75% of the mesh due to a miscalibrated base plane
            if (kept.size() >= mesh.faces.size() / 4) {
                mesh.faces.swap(kept);
                compactMesh(mesh);
            }
        }
    }

    // 2. Keep largest connected component
    keepLargestComponent(mesh);

    // 3. Seal open boundary loops (bottom & pinholes)
    sealBoundaryLoops(mesh);

    // 4. Taubin smoothing (volume-preserving)
    taubinSmooth(mesh, config.taubinIterations);

    // 5. Convert meters -> millimeters, Z-up for 3D slicers, center XY at 0, base at Z = 0
    const float scaleMm = 1000.0f * std::max(0.05f, config.scaleMultiplier);
    BoundingBox bb;
    for (auto& v : mesh.vertices) {
        // Right-handed conversion: (x, y_up, z) -> (x, -z, y_up)
        Vec3 p{v.x * scaleMm, -v.z * scaleMm, v.y * scaleMm};
        v = p;
        bb.expand(v);
    }

    Vec3 c = bb.center();
    float minZ = bb.min.z;
    for (auto& v : mesh.vertices) {
        v.x -= c.x;
        v.y -= c.y;
        v.z -= minZ;
    }

    // Record exact inverse mapping: wx = worldOriginX + vx/scaleMm, wy = worldOriginY + vz/scaleMm, wz = worldOriginZ - vy/scaleMm
    report.worldOriginX = c.x / scaleMm;
    report.worldOriginY = minZ / scaleMm;
    report.worldOriginZ = -c.y / scaleMm;
    report.appliedScaleMm = scaleMm;

    // 6. Guarantee outward-facing normals (positive signed volume) for all 3D slicers & viewers
    ensureOutwardWinding(mesh);

    inspectMeshTopology(mesh, report);
    return report;
}

bool writeBinaryStl(const TriangleMesh& mesh, const std::string& outputPath) {
    FILE* f = std::fopen(outputPath.c_str(), "wb");
    if (!f) return false;

    uint8_t header[80] = {};
    const char* title = "Scanner3D Offline Watertight STL (mm)";
    std::memcpy(header, title, std::strlen(title));
    std::fwrite(header, 1, 80, f);

    uint32_t numTris = static_cast<uint32_t>(mesh.faces.size());
    std::fwrite(&numTris, sizeof(uint32_t), 1, f);

    uint16_t attr = 0;
    for (const auto& face : mesh.faces) {
        const Vec3& v0 = mesh.vertices[face[0]];
        const Vec3& v1 = mesh.vertices[face[1]];
        const Vec3& v2 = mesh.vertices[face[2]];
        Vec3 n = (v1 - v0).cross(v2 - v0).normalized();

        float buf[12] = {
            n.x, n.y, n.z,
            v0.x, v0.y, v0.z,
            v1.x, v1.y, v1.z,
            v2.x, v2.y, v2.z
        };
        std::fwrite(buf, sizeof(float), 12, f);
        std::fwrite(&attr, sizeof(uint16_t), 1, f);
    }

    std::fclose(f);
    return true;
}

bool readBinaryStl(const std::string& inputPath, TriangleMesh& outMesh) {
    outMesh.vertices.clear();
    outMesh.faces.clear();
    FILE* f = std::fopen(inputPath.c_str(), "rb");
    if (!f) return false;

    uint8_t header[80];
    if (std::fread(header, 1, 80, f) != 80) {
        std::fclose(f);
        return false;
    }
    uint32_t numTris = 0;
    if (std::fread(&numTris, sizeof(uint32_t), 1, f) != 1 || numTris == 0 || numTris > 3000000) {
        std::fclose(f);
        return false;
    }

    struct VKey {
        int32_t x, y, z;
        bool operator==(const VKey& o) const { return x == o.x && y == o.y && z == o.z; }
    };
    struct VKeyHash {
        size_t operator()(const VKey& k) const {
            return static_cast<size_t>(k.x) * 73856093u ^
                   static_cast<size_t>(k.y) * 19349663u ^
                   static_cast<size_t>(k.z) * 83492791u;
        }
    };

    std::unordered_map<VKey, uint32_t, VKeyHash> vertMap;
    vertMap.reserve(numTris);
    outMesh.faces.reserve(numTris);

    for (uint32_t i = 0; i < numTris; ++i) {
        float buf[12];
        uint16_t attr;
        if (std::fread(buf, sizeof(float), 12, f) != 12 || std::fread(&attr, sizeof(uint16_t), 1, f) != 1) {
            break;
        }
        std::array<uint32_t, 3> tri{};
        for (int k = 0; k < 3; ++k) {
            float vx = buf[3 + k * 3 + 0];
            float vy = buf[3 + k * 3 + 1];
            float vz = buf[3 + k * 3 + 2];
            VKey key{
                static_cast<int32_t>(std::llround(vx * 1000.0)),
                static_cast<int32_t>(std::llround(vy * 1000.0)),
                static_cast<int32_t>(std::llround(vz * 1000.0))
            };
            auto it = vertMap.find(key);
            if (it != vertMap.end()) {
                tri[k] = it->second;
            } else {
                uint32_t idx = static_cast<uint32_t>(outMesh.vertices.size());
                outMesh.vertices.push_back({vx, vy, vz});
                vertMap[key] = idx;
                tri[k] = idx;
            }
        }
        if (tri[0] != tri[1] && tri[1] != tri[2] && tri[2] != tri[0]) {
            outMesh.faces.push_back(tri);
        }
    }

    std::fclose(f);
    return !outMesh.faces.empty();
}

void decimateMesh(TriangleMesh& mesh, float cellSizeMm) {
    if (cellSizeMm <= 0.05f || mesh.faces.empty()) return;

    struct CellKey {
        int32_t x, y, z;
        bool operator==(const CellKey& o) const { return x == o.x && y == o.y && z == o.z; }
    };
    struct CellHash {
        size_t operator()(const CellKey& k) const {
            return static_cast<size_t>(k.x) * 73856093u ^
                   static_cast<size_t>(k.y) * 19349663u ^
                   static_cast<size_t>(k.z) * 83492791u;
        }
    };

    std::unordered_map<CellKey, uint32_t, CellHash> cellMap;
    std::vector<Vec3> accumPos;
    std::vector<int> accumCount;
    std::vector<uint32_t> vertRemap(mesh.vertices.size());

    for (size_t i = 0; i < mesh.vertices.size(); ++i) {
        const Vec3& v = mesh.vertices[i];
        CellKey ck{
            static_cast<int32_t>(std::floor(v.x / cellSizeMm)),
            static_cast<int32_t>(std::floor(v.y / cellSizeMm)),
            static_cast<int32_t>(std::floor(v.z / cellSizeMm))
        };
        auto it = cellMap.find(ck);
        if (it != cellMap.end()) {
            uint32_t cid = it->second;
            accumPos[cid] += v;
            accumCount[cid]++;
            vertRemap[i] = cid;
        } else {
            uint32_t cid = static_cast<uint32_t>(accumPos.size());
            cellMap[ck] = cid;
            accumPos.push_back(v);
            accumCount.push_back(1);
            vertRemap[i] = cid;
        }
    }

    std::vector<Vec3> newVerts(accumPos.size());
    for (size_t i = 0; i < accumPos.size(); ++i) {
        newVerts[i] = accumPos[i] / static_cast<float>(accumCount[i]);
    }

    std::vector<std::array<uint32_t, 3>> newFaces;
    newFaces.reserve(mesh.faces.size());
    for (const auto& f : mesh.faces) {
        uint32_t a = vertRemap[f[0]];
        uint32_t b = vertRemap[f[1]];
        uint32_t c = vertRemap[f[2]];
        if (a != b && b != c && c != a) {
            newFaces.push_back({a, b, c});
        }
    }

    mesh.vertices.swap(newVerts);
    mesh.faces.swap(newFaces);
    compactMesh(mesh);
}

PrintPrepReport editExistingStl(
    const std::string& inputPath,
    const std::string& outputPath,
    float scaleMultiplier,
    float trimBottomMm,
    float decimateCellMm
) {
    PrintPrepReport rep;
    TriangleMesh mesh;
    if (!readBinaryStl(inputPath, mesh)) return rep;

    if (trimBottomMm > 0.05f) {
        std::vector<std::array<uint32_t, 3>> kept;
        kept.reserve(mesh.faces.size());
        for (const auto& f : mesh.faces) {
            if (mesh.vertices[f[0]].z >= trimBottomMm &&
                mesh.vertices[f[1]].z >= trimBottomMm &&
                mesh.vertices[f[2]].z >= trimBottomMm) {
                kept.push_back(f);
            }
        }
        if (!kept.empty()) {
            mesh.faces.swap(kept);
            compactMesh(mesh);
        }
    }

    if (decimateCellMm > 0.05f) {
        decimateMesh(mesh, decimateCellMm);
    }

    keepLargestComponent(mesh);
    sealBoundaryLoops(mesh);

    float s = std::clamp(scaleMultiplier, 0.1f, 5.0f);
    BoundingBox bb;
    for (auto& v : mesh.vertices) {
        v *= s;
        bb.expand(v);
    }
    Vec3 c = bb.center();
    float minZ = bb.min.z;
    for (auto& v : mesh.vertices) {
        v.x -= c.x;
        v.y -= c.y;
        v.z -= minZ;
    }

    ensureOutwardWinding(mesh);
    inspectMeshTopology(mesh, rep);
    if (!writeBinaryStl(mesh, outputPath)) {
        rep.triangleCount = 0;
    }
    return rep;
}

PrintPrepReport hollowStlForResin(
    const std::string& inputPath,
    const std::string& outputPath,
    float wallThicknessMm
) {
    PrintPrepReport rep;
    TriangleMesh mesh;
    if (!readBinaryStl(inputPath, mesh)) return rep;

    float wall = std::clamp(wallThicknessMm, 1.0f, 10.0f);
    BoundingBox bb;
    for (const auto& v : mesh.vertices) bb.expand(v);
    Vec3 sz = bb.size();
    float maxSpan = std::max({sz.x, sz.y, sz.z, 10.0f}) * 1.15f;

    const int D = 96;
    float voxelSize = maxSpan / static_cast<float>(D - 4);
    Vec3 c0 = bb.center();
    Vec3 origin{c0.x - 0.5f * D * voxelSize, c0.y - 0.5f * D * voxelSize, c0.z - 0.5f * D * voxelSize};
    const size_t total = static_cast<size_t>(D) * D * D;

    std::vector<uint8_t> occ(total, 0);
    auto markPoint = [&](const Vec3& p) {
        int gx = static_cast<int>(std::floor((p.x - origin.x) / voxelSize));
        int gy = static_cast<int>(std::floor((p.y - origin.y) / voxelSize));
        int gz = static_cast<int>(std::floor((p.z - origin.z) / voxelSize));
        if (gx > 0 && gy > 0 && gz > 0 && gx < D - 1 && gy < D - 1 && gz < D - 1) {
            occ[(static_cast<size_t>(gz) * D + gy) * D + gx] = 1;
        }
    };

    for (const auto& f : mesh.faces) {
        const Vec3& v0 = mesh.vertices[f[0]];
        const Vec3& v1 = mesh.vertices[f[1]];
        const Vec3& v2 = mesh.vertices[f[2]];
        float maxEdge = std::max({(v1 - v0).norm(), (v2 - v1).norm(), (v0 - v2).norm()});
        int steps = std::clamp(static_cast<int>(std::ceil(maxEdge / voxelSize)), 2, 48);
        for (int iu = 0; iu <= steps; ++iu) {
            float u = static_cast<float>(iu) / static_cast<float>(steps);
            for (int iv = 0; iv <= steps - iu; ++iv) {
                float v = static_cast<float>(iv) / static_cast<float>(steps);
                markPoint(v0 * (1.0f - u - v) + v1 * u + v2 * v);
            }
        }
    }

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

    std::vector<float> distMm(total, 1e6f);
    std::vector<int> bfs;
    bfs.reserve(65536);
    for (size_t i = 0; i < total; ++i) {
        if (occ[i] == 1) {
            distMm[i] = 0.0f;
            bfs.push_back(static_cast<int>(i));
        }
    }
    size_t head = 0;
    while (head < bfs.size()) {
        int idx = bfs[head++];
        float nd = distMm[idx] + voxelSize;
        if (nd > wall + voxelSize * 2.0f) continue;
        int x = idx % D;
        int y = (idx / D) % D;
        int z = idx / (D * D);
        const int d6[6][3] = {{-1,0,0},{1,0,0},{0,-1,0},{0,1,0},{0,0,-1},{0,0,1}};
        for (int k = 0; k < 6; ++k) {
            int nx = x + d6[k][0], ny = y + d6[k][1], nz = z + d6[k][2];
            if (nx < 0 || ny < 0 || nz < 0 || nx >= D || ny >= D || nz >= D) continue;
            size_t nIdx = (static_cast<size_t>(nz) * D + ny) * D + nx;
            if (occ[nIdx] == 0 && nd < distMm[nIdx]) {
                distMm[nIdx] = nd;
                bfs.push_back(static_cast<int>(nIdx));
            }
        }
    }

    std::vector<float> field(total, 1.0f);
    for (int z = 0; z < D; ++z) {
        float wz = origin.z + (z + 0.5f) * voxelSize;
        for (int y = 0; y < D; ++y) {
            float wy = origin.y + (y + 0.5f) * voxelSize;
            for (int x = 0; x < D; ++x) {
                float wx = origin.x + (x + 0.5f) * voxelSize;
                size_t idx = (static_cast<size_t>(z) * D + y) * D + x;
                if (occ[idx] != 2 && distMm[idx] <= wall) {
                    float dxC = wx - c0.x;
                    float dyC = wy - c0.y;
                    bool inDrainHole = (wz <= bb.min.z + wall + 2.0f) && ((dxC * dxC + dyC * dyC) <= 4.0f);
                    if (!inDrainHole) {
                        field[idx] = -1.0f;
                    }
                }
            }
        }
    }

    TriangleMesh hollowed = extractMarchingCubesFromField(field, nullptr, D, origin, voxelSize);
    if (hollowed.faces.empty()) return rep;

    taubinSmooth(hollowed, 2);

    BoundingBox bbOut;
    for (const auto& v : hollowed.vertices) bbOut.expand(v);
    Vec3 cOut = bbOut.center();
    for (auto& v : hollowed.vertices) {
        v.x -= cOut.x;
        v.y -= cOut.y;
        v.z -= bbOut.min.z;
    }

    ensureOutwardWinding(hollowed);
    inspectMeshTopology(hollowed, rep);
    if (!writeBinaryStl(hollowed, outputPath)) {
        rep.triangleCount = 0;
    }
    return rep;
}

} // namespace s3d
