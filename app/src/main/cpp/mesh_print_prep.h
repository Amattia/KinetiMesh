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
    float worldOriginX = 0.0f;
    float worldOriginY = 0.0f;
    float worldOriginZ = 0.0f;
    float appliedScaleMm = 1000.0f;
};

/**
 * Ensures triangle winding produces positive signed volume (outward normals).
 */
void ensureOutwardWinding(TriangleMesh& mesh);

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

/**
 * Reads a binary STL file (millimeters, Z-up) and deduplicates shared vertices.
 */
bool readBinaryStl(const std::string& inputPath, TriangleMesh& outMesh);

/**
 * Applies fast voxel-grid vertex clustering decimation (cellSizeMm <= 0 skips).
 */
void decimateMesh(TriangleMesh& mesh, float cellSizeMm);

/**
 * Edits an existing STL in-place or to outputPath: trims bottom Z (mm),
 * scales uniformly, optionally decimates, and re-seals watertightness.
 */
PrintPrepReport editExistingStl(
    const std::string& inputPath,
    const std::string& outputPath,
    float scaleMultiplier,
    float trimBottomMm,
    float decimateCellMm
);

/**
 * Hollows a watertight STL mesh for SLA/MSLA resin printing with the given
 * wall thickness (mm) and a 4 mm bottom drain hole at Z = 0.
 */
PrintPrepReport hollowStlForResin(
    const std::string& inputPath,
    const std::string& outputPath,
    float wallThicknessMm
);

} // namespace s3d
