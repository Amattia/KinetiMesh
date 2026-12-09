#include <cassert>
#include <cmath>
#include <cstdio>
#include <vector>

#include "../math3d.h"
#include "../dataset.h"
#include "../mvs_reconstructor.h"
#include "../tsdf_mesher.h"
#include "../mesh_print_prep.h"

// Host-side synthetic test: renders 16 textured views of a 3D sphere,
// runs MVS -> TSDF -> Marching Cubes -> Watertight STL Prep, and verifies
// the resulting STL is watertight, manifold, and has expected millimeter dimensions.
int main() {
    using namespace s3d;

    const int W = 160, H = 120;
    const float fx = 140.0f, fy = 140.0f, cx = W * 0.5f, cy = H * 0.5f;
    const Vec3 sphereCenter{0.0f, 0.0f, 0.0f};
    const float sphereRadius = 0.06f; // 60 mm radius (120 mm diameter)

    ScanDataset dataset;
    dataset.objectCenter = sphereCenter;
    dataset.objectRadius = 0.09f;
    dataset.hasBasePlane = true;
    dataset.basePlaneY = -0.055f;

    const int numViews = 16;
    const float camDist = 0.35f;

    for (int i = 0; i < numViews; ++i) {
        float angle = (2.0f * 3.14159265f * i) / numViews;
        Vec3 camPos{camDist * std::cos(angle), 0.06f, camDist * std::sin(angle)};
        Vec3 forward = (sphereCenter - camPos).normalized(); // +Z in CV cam space
        Vec3 worldUp{0.0f, 1.0f, 0.0f};
        Vec3 right = worldUp.cross(forward).normalized();
        Vec3 down = forward.cross(right).normalized(); // +Y down in CV cam space

        ScanFrame frame;
        frame.index = i;
        frame.intrinsics = {W, H, fx, fy, cx, cy};
        frame.pose.t_cw = camPos;
        frame.pose.R_cw.m[0] = right.x; frame.pose.R_cw.m[1] = down.x; frame.pose.R_cw.m[2] = forward.x;
        frame.pose.R_cw.m[3] = right.y; frame.pose.R_cw.m[4] = down.y; frame.pose.R_cw.m[5] = forward.y;
        frame.pose.R_cw.m[6] = right.z; frame.pose.R_cw.m[7] = down.z; frame.pose.R_cw.m[8] = forward.z;

        // Synthesize textured sphere image
        frame.luma.resize(W * H, 20);
        for (int y = 0; y < H; ++y) {
            for (int x = 0; x < W; ++x) {
                Vec3 rayCam = frame.intrinsics.unproject(static_cast<float>(x), static_cast<float>(y), 1.0f).normalized();
                Vec3 rayW = frame.pose.R_cw * rayCam;
                Vec3 oc = camPos - sphereCenter;
                float b = oc.dot(rayW);
                float c = oc.dot(oc) - sphereRadius * sphereRadius;
                float disc = b * b - c;
                if (disc > 0.0f) {
                    float t = -b - std::sqrt(disc);
                    if (t > 0.0f) {
                        Vec3 hit = camPos + rayW * t;
                        // Procedural 3D surface texture so ZNCC has crisp features
                        float tex = std::sin(hit.x * 220.0f) * std::cos(hit.y * 220.0f) +
                                    std::sin(hit.z * 260.0f);
                        int val = static_cast<int>(128.0f + 90.0f * tex * 0.5f);
                        frame.luma[y * W + x] = static_cast<uint8_t>(std::clamp(val, 10, 245));
                    }
                }
            }
        }
        dataset.frames.push_back(std::move(frame));
    }

    MvsConfig mvsCfg;
    mvsCfg.downsampleFactor = 1;
    mvsCfg.numDepthPlanes = 40;
    mvsCfg.neighborViews = 4;
    mvsCfg.minZncc = 0.60f;

    auto depthMaps = reconstructMvsDepthMaps(dataset, mvsCfg);

    TsdfConfig tsdfCfg;
    tsdfCfg.gridDim = 80;
    tsdfCfg.downsampleFactor = 1;
    auto mesh = fuseAndExtractMesh(dataset, depthMaps, tsdfCfg);
    assert(!mesh.faces.empty());

    PrintPrepConfig prepCfg;
    prepCfg.clipBasePlane = true;
    prepCfg.basePlaneY = dataset.basePlaneY;
    prepCfg.taubinIterations = 2;
    auto report = prepareMeshFor3DPrinting(mesh, prepCfg);

    std::printf("Synthetic Sphere Test: %d tris, %.1fx%.1fx%.1f mm, watertight=%d, openEdges=%d\n",
                report.triangleCount, report.sizeXmm, report.sizeYmm, report.sizeZmm,
                report.isWatertight ? 1 : 0, report.openBoundaryEdges);

    assert(report.triangleCount > 100);
    assert(report.isWatertight);
    assert(report.sizeXmm > 80.0f && report.sizeXmm < 150.0f);
    assert(writeBinaryStl(mesh, "test_sphere_out.stl"));
    return 0;
}
