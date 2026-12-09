#pragma once

#include "math3d.h"
#include <string>

namespace s3d {

struct PrintPrepConfig {
    bool clipBasePlane = true;
    float basePlaneY = -0.15f;     // World Y in meters
    int taubinIterations = 3;
    float scaleMultiplier = 1.0f;  // User-adjustable scale (1.0 = real mm)
};

struct PrintPrepReport {
    int vertexCount = 0;
    int triangleCount = 0;
    float sizeXmm = 0.0f;
    float sizeYmm = 0.0f;
    float sizeZmm = 0.0f;
    bool isWatertight = false;
    bool isManifold = false;
    int openBoundaryEdges = 0;
};

/**
 * Prepares a raw reconstructed mesh for 3D printing:
 * 1. Clips below the support plane (table removal)
 * 2. Keeps the largest connected component
 * 3. Seals open boundary loops (bottom & small holes) to make it watertight
 * 4. Applies volume-preserving Taubin smoothing
 * 5. Converts meters -> millimeters with Z-up build-plate alignment (base at Z = 0)
 */
PrintPrepReport prepareMeshFor3DPrinting(TriangleMesh& mesh, const PrintPrepConfig& config);

/**
 * Checks whether every directed edge has a matching opposite edge (watertight & manifold).
 */
void inspectMeshTopology(const TriangleMesh& mesh, PrintPrepReport& report);

/**
 * Writes a standard binary STL file (millimeters, Z-up).
 */
bool writeBinaryStl(const TriangleMesh& mesh, const std::string& outputPath);

} // namespace s3d
