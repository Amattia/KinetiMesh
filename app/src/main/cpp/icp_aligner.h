#pragma once

#include "mesh_print_prep.h"
#include <string>

namespace s3d {

/**
 * Aligns stlBPath onto stlAPath using multi-orientation coarse search + point-to-point ICP
 * (Iterative Closest Point), merges both meshes, re-aligns base to Z=0, and writes outputStlPath.
 */
PrintPrepReport mergeTwoStlWithIcp(
    const std::string& stlAPath,
    const std::string& stlBPath,
    const std::string& outputStlPath
);

} // namespace s3d
