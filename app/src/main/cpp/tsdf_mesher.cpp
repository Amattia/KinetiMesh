#include "tsdf_mesher.h"
#include <unordered_map>
#include <cmath>
#include <algorithm>
#include <thread>
#include <atomic>

namespace s3d {

namespace {

// Standard Paul Bourke Marching Cubes edge & triangle tables (condensed compactly)
// 12 edges of a cube:
// edge 0: (0,1), 1: (1,2), 2: (2,3), 3: (3,0)
// edge 4: (4,5), 5: (5,6), 6: (6,7), 7: (7,4)
// edge 8: (0,4), 9: (1,5), 10:(2,6), 11:(3,7)
static const int kEdgeCorners[12][2] = {
    {0, 1}, {1, 2}, {2, 3}, {3, 0},
    {4, 5}, {5, 6}, {6, 7}, {7, 4},
    {0, 4}, {1, 5}, {2, 6}, {3, 7}
};

static const int kCornerOffsets[8][3] = {
    {0, 0, 0}, {1, 0, 0}, {1, 1, 0}, {0, 1, 0},
    {0, 0, 1}, {1, 0, 1}, {1, 1, 1}, {0, 1, 1}
};

// Standard 256-entry Marching Cubes edgeTable
static const int kEdgeTable[256] = {
    0x0  , 0x109, 0x203, 0x30a, 0x406, 0x50f, 0x605, 0x70c,
    0x80c, 0x905, 0xa0f, 0xb06, 0xc0a, 0xd03, 0xe09, 0xf00,
    0x190, 0x99 , 0x393, 0x29a, 0x596, 0x49f, 0x795, 0x69c,
    0x99c, 0x895, 0xb9f, 0xa96, 0xd9a, 0xc93, 0xf99, 0xe90,
    0x230, 0x339, 0x33 , 0x13a, 0x636, 0x73f, 0x435, 0x53c,
    0xa3c, 0xb35, 0x83f, 0x936, 0xe3a, 0xf33, 0xc39, 0xd30,
    0x3a0, 0x2a9, 0x1a3, 0xaa , 0x7a6, 0x6af, 0x5a5, 0x4ac,
    0xbac, 0xaa5, 0x9af, 0x8a6, 0xfaa, 0xea3, 0xda9, 0xca0,
    0x460, 0x569, 0x663, 0x76a, 0x66 , 0x16f, 0x265, 0x36c,
    0xc6c, 0xd65, 0xe6f, 0xf66, 0x86a, 0x963, 0xa69, 0xb60,
    0x5f0, 0x4f9, 0x7f3, 0x6fa, 0x1f6, 0xff , 0x3f5, 0x2fc,
    0xdfc, 0xcf5, 0xfff, 0xef6, 0x9fa, 0x8f3, 0xbf9, 0xaf0,
    0x650, 0x759, 0x453, 0x55a, 0x256, 0x35f, 0x55 , 0x15c,
    0xe5c, 0xf55, 0xc5f, 0xd56, 0xa5a, 0xb53, 0x859, 0x950,
    0x7c0, 0x6c9, 0x5c3, 0x4ca, 0x3c6, 0x2cf, 0x1c5, 0xcc ,
    0xfcc, 0xec5, 0xdcf, 0xcc6, 0xbca, 0xac3, 0x9c9, 0x8c0,
    0x8c0, 0x9c9, 0xac3, 0xbca, 0xcc6, 0xdcf, 0xec5, 0xfcc,
    0xcc , 0x1c5, 0x2cf, 0x3c6, 0x4ca, 0x5c3, 0x6c9, 0x7c0,
    0x950, 0x859, 0xb53, 0xa5a, 0xd56, 0xc5f, 0xf55, 0xe5c,
    0x15c, 0x55 , 0x35f, 0x256, 0x55a, 0x453, 0x759, 0x650,
    0xaf0, 0xbf9, 0x8f3, 0x9fa, 0xef6, 0xfff, 0xcf5, 0xdfc,
    0x2fc, 0x3f5, 0xff , 0x1f6, 0x6fa, 0x7f3, 0x4f9, 0x5f0,
    0xb60, 0xa69, 0x963, 0x86a, 0xf66, 0xe6f, 0xd65, 0xc6c,
    0x36c, 0x265, 0x16f, 0x66 , 0x76a, 0x663, 0x569, 0x460,
    0xca0, 0xda9, 0xea3, 0xfaa, 0x8a6, 0x9af, 0xaa5, 0xbac,
    0x4ac, 0x5a5, 0x6af, 0x7a6, 0xaa , 0x1a3, 0x2a9, 0x3a0,
    0xd30, 0xc39, 0xf33, 0xe3a, 0x936, 0x83f, 0xb35, 0xa3c,
    0x53c, 0x435, 0x73f, 0x636, 0x13a, 0x33 , 0x339, 0x230,
    0xe90, 0xf99, 0xc93, 0xd9a, 0xa96, 0xb9f, 0x895, 0x99c,
    0x69c, 0x795, 0x49f, 0x596, 0x29a, 0x393, 0x99 , 0x190,
    0xf00, 0xe09, 0xd03, 0xc0a, 0xb06, 0xa0f, 0x905, 0x80c,
    0x70c, 0x605, 0x50f, 0x406, 0x30a, 0x203, 0x109, 0x0
};

// Standard 256x16 Marching Cubes triTable
static const int8_t kTriTable[256][16] = {
    {-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {0,8,3,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {0,1,9,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {1,8,3,9,8,1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {1,2,10,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {0,8,3,1,2,10,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {9,2,10,0,2,9,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {2,8,3,2,10,8,10,9,8,-1,-1,-1,-1,-1,-1,-1},
    {3,11,2,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {0,11,2,8,11,0,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {1,9,0,2,3,11,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {1,11,2,1,9,11,9,8,11,-1,-1,-1,-1,-1,-1,-1},
    {3,10,1,11,10,3,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {0,10,1,0,8,10,8,11,10,-1,-1,-1,-1,-1,-1,-1},
    {3,9,0,3,11,9,11,10,9,-1,-1,-1,-1,-1,-1,-1},
    {9,8,10,10,8,11,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {4,7,8,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {4,3,0,7,3,4,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {0,1,9,8,4,7,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {4,1,9,4,7,1,7,3,1,-1,-1,-1,-1,-1,-1,-1},
    {1,2,10,8,4,7,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {3,4,7,3,0,4,1,2,10,-1,-1,-1,-1,-1,-1,-1},
    {9,2,10,9,0,2,8,4,7,-1,-1,-1,-1,-1,-1,-1},
    {2,10,9,2,9,7,2,7,3,7,9,4,-1,-1,-1,-1},
    {8,4,7,3,11,2,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {11,4,7,11,2,4,2,0,4,-1,-1,-1,-1,-1,-1,-1},
    {9,0,1,8,4,7,2,3,11,-1,-1,-1,-1,-1,-1,-1},
    {4,7,11,9,4,11,9,11,2,9,2,1,-1,-1,-1,-1},
    {3,10,1,3,11,10,7,8,4,-1,-1,-1,-1,-1,-1,-1},
    {1,11,10,1,4,11,1,0,4,7,11,4,-1,-1,-1,-1},
    {4,7,8,9,0,11,9,11,10,11,0,3,-1,-1,-1,-1},
    {4,7,11,4,11,9,9,11,10,-1,-1,-1,-1,-1,-1,-1},
    {9,5,4,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {9,5,4,0,8,3,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {0,5,4,1,5,0,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {8,5,4,8,3,5,3,1,5,-1,-1,-1,-1,-1,-1,-1},
    {1,2,10,9,5,4,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {3,0,8,1,2,10,4,9,5,-1,-1,-1,-1,-1,-1,-1},
    {5,2,10,5,4,2,4,0,2,-1,-1,-1,-1,-1,-1,-1},
    {2,10,5,3,2,5,3,5,4,3,4,8,-1,-1,-1,-1},
    {9,5,4,2,3,11,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {0,11,2,0,8,11,4,9,5,-1,-1,-1,-1,-1,-1,-1},
    {0,5,4,0,1,5,2,3,11,-1,-1,-1,-1,-1,-1,-1},
    {2,1,5,2,5,8,2,8,11,4,8,5,-1,-1,-1,-1},
    {10,3,11,10,1,3,9,5,4,-1,-1,-1,-1,-1,-1,-1},
    {4,9,5,0,8,1,8,10,1,8,11,10,-1,-1,-1,-1},
    {5,4,0,5,0,11,5,11,10,11,0,3,-1,-1,-1,-1},
    {5,4,8,5,8,10,10,8,11,-1,-1,-1,-1,-1,-1,-1},
    {9,7,8,5,7,9,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {9,3,0,9,5,3,5,7,3,-1,-1,-1,-1,-1,-1,-1},
    {0,7,8,0,1,7,1,5,7,-1,-1,-1,-1,-1,-1,-1},
    {1,5,3,3,5,7,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {9,7,8,9,5,7,10,1,2,-1,-1,-1,-1,-1,-1,-1},
    {10,1,2,9,5,0,5,3,0,5,7,3,-1,-1,-1,-1},
    {8,0,2,8,2,5,8,5,7,10,5,2,-1,-1,-1,-1},
    {2,10,5,2,5,3,3,5,7,-1,-1,-1,-1,-1,-1,-1},
    {7,9,5,7,8,9,3,11,2,-1,-1,-1,-1,-1,-1,-1},
    {9,5,7,9,7,2,9,2,0,2,7,11,-1,-1,-1,-1},
    {2,3,11,0,1,8,1,7,8,1,5,7,-1,-1,-1,-1},
    {11,2,1,11,1,7,7,1,5,-1,-1,-1,-1,-1,-1,-1},
    {9,5,8,8,5,7,10,1,3,10,3,11,-1,-1,-1,-1},
    {5,7,0,5,0,9,7,11,0,1,0,10,11,10,0,-1},
    {11,10,0,11,0,3,10,5,0,8,0,7,5,7,0,-1},
    {11,10,5,7,11,5,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {10,6,5,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {0,8,3,5,10,6,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {9,0,1,5,10,6,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {1,8,3,1,9,8,5,10,6,-1,-1,-1,-1,-1,-1,-1},
    {1,6,5,2,6,1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {1,6,5,1,2,6,3,0,8,-1,-1,-1,-1,-1,-1,-1},
    {9,6,5,9,0,6,0,2,6,-1,-1,-1,-1,-1,-1,-1},
    {5,9,8,5,8,2,5,2,6,3,2,8,-1,-1,-1,-1},
    {2,3,11,10,6,5,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {11,0,8,11,2,0,10,6,5,-1,-1,-1,-1,-1,-1,-1},
    {0,1,9,2,3,11,5,10,6,-1,-1,-1,-1,-1,-1,-1},
    {5,10,6,1,9,2,9,11,2,9,8,11,-1,-1,-1,-1},
    {6,3,11,6,5,3,5,1,3,-1,-1,-1,-1,-1,-1,-1},
    {0,8,11,0,11,5,0,5,1,5,11,6,-1,-1,-1,-1},
    {3,11,6,0,3,6,0,6,5,0,5,9,-1,-1,-1,-1},
    {6,5,9,6,9,11,11,9,8,-1,-1,-1,-1,-1,-1,-1},
    {5,10,6,4,7,8,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {4,3,0,4,7,3,6,5,10,-1,-1,-1,-1,-1,-1,-1},
    {1,9,0,5,10,6,8,4,7,-1,-1,-1,-1,-1,-1,-1},
    {10,6,5,1,9,7,1,7,3,7,9,4,-1,-1,-1,-1},
    {6,1,2,6,5,1,4,7,8,-1,-1,-1,-1,-1,-1,-1},
    {1,2,5,5,2,6,3,0,4,3,4,7,-1,-1,-1,-1},
    {8,4,7,9,0,5,0,6,5,0,2,6,-1,-1,-1,-1},
    {7,3,9,7,9,4,3,2,9,5,9,6,2,6,9,-1},
    {3,11,2,7,8,4,10,6,5,-1,-1,-1,-1,-1,-1,-1},
    {5,10,6,4,7,2,4,2,0,2,7,11,-1,-1,-1,-1},
    {0,1,9,4,7,8,2,3,11,5,10,6,-1,-1,-1,-1},
    {9,2,1,9,11,2,9,4,11,7,11,4,5,10,6,-1},
    {8,4,7,3,11,5,3,5,1,5,11,6,-1,-1,-1,-1},
    {5,1,11,5,11,6,1,0,11,7,11,4,0,4,11,-1},
    {0,5,9,0,6,5,0,3,6,11,6,3,8,4,7,-1},
    {6,5,9,6,9,11,4,7,9,7,11,9,-1,-1,-1,-1},
    {10,4,9,6,4,10,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {4,10,6,4,9,10,0,8,3,-1,-1,-1,-1,-1,-1,-1},
    {10,0,1,10,6,0,6,4,0,-1,-1,-1,-1,-1,-1,-1},
    {8,3,1,8,1,6,8,6,4,6,1,10,-1,-1,-1,-1},
    {1,4,9,1,2,4,2,6,4,-1,-1,-1,-1,-1,-1,-1},
    {3,0,8,1,2,9,2,4,9,2,6,4,-1,-1,-1,-1},
    {0,2,4,4,2,6,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {8,3,2,8,2,4,4,2,6,-1,-1,-1,-1,-1,-1,-1},
    {10,4,9,10,6,4,11,2,3,-1,-1,-1,-1,-1,-1,-1},
    {0,8,2,2,8,11,4,9,10,4,10,6,-1,-1,-1,-1},
    {3,11,2,0,1,6,0,6,4,6,1,10,-1,-1,-1,-1},
    {6,4,1,6,1,10,4,8,1,2,1,11,8,11,1,-1},
    {9,6,4,9,3,6,9,1,3,11,6,3,-1,-1,-1,-1},
    {8,11,1,8,1,0,11,6,1,9,1,4,6,4,1,-1},
    {3,11,6,3,6,0,0,6,4,-1,-1,-1,-1,-1,-1,-1},
    {6,4,8,11,6,8,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {7,10,6,7,8,10,8,9,10,-1,-1,-1,-1,-1,-1,-1},
    {0,7,3,0,10,7,0,9,10,6,7,10,-1,-1,-1,-1},
    {10,6,7,1,10,7,1,7,8,1,8,0,-1,-1,-1,-1},
    {10,6,7,10,7,1,1,7,3,-1,-1,-1,-1,-1,-1,-1},
    {1,2,6,1,6,8,1,8,9,8,6,7,-1,-1,-1,-1},
    {2,6,9,2,9,1,6,7,9,0,9,3,7,3,9,-1},
    {7,8,0,7,0,6,6,0,2,-1,-1,-1,-1,-1,-1,-1},
    {7,3,2,6,7,2,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {2,3,11,10,6,8,10,8,9,8,6,7,-1,-1,-1,-1},
    {2,0,7,2,7,11,0,9,7,6,7,10,9,10,7,-1},
    {1,8,0,1,7,8,1,10,7,6,7,10,2,3,11,-1},
    {11,2,1,11,1,7,10,6,1,6,7,1,-1,-1,-1,-1},
    {8,9,6,8,6,7,9,1,6,11,6,3,1,3,6,-1},
    {0,9,1,11,6,7,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {7,8,0,7,0,6,3,11,0,11,6,0,-1,-1,-1,-1},
    {7,11,6,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {7,6,11,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {3,0,8,11,7,6,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {0,1,9,11,7,6,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {8,1,9,8,3,1,11,7,6,-1,-1,-1,-1,-1,-1,-1},
    {10,1,2,6,11,7,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {1,2,10,3,0,8,6,11,7,-1,-1,-1,-1,-1,-1,-1},
    {2,9,0,2,10,9,6,11,7,-1,-1,-1,-1,-1,-1,-1},
    {6,11,7,2,10,3,10,8,3,10,9,8,-1,-1,-1,-1},
    {7,2,3,6,2,7,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {7,0,8,7,6,0,6,2,0,-1,-1,-1,-1,-1,-1,-1},
    {2,7,6,2,3,7,0,1,9,-1,-1,-1,-1,-1,-1,-1},
    {1,6,2,1,8,6,1,9,8,8,7,6,-1,-1,-1,-1},
    {10,7,6,10,1,7,1,3,7,-1,-1,-1,-1,-1,-1,-1},
    {10,7,6,1,7,10,1,8,7,1,0,8,-1,-1,-1,-1},
    {0,3,7,0,7,10,0,10,9,6,10,7,-1,-1,-1,-1},
    {7,6,10,7,10,8,8,10,9,-1,-1,-1,-1,-1,-1,-1},
    {6,8,4,11,8,6,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {3,6,11,3,0,6,0,4,6,-1,-1,-1,-1,-1,-1,-1},
    {8,6,11,8,4,6,9,0,1,-1,-1,-1,-1,-1,-1,-1},
    {9,4,6,9,6,3,9,3,1,11,3,6,-1,-1,-1,-1},
    {6,8,4,6,11,8,2,10,1,-1,-1,-1,-1,-1,-1,-1},
    {1,2,10,3,0,11,0,6,11,0,4,6,-1,-1,-1,-1},
    {4,11,8,4,6,11,0,2,9,2,10,9,-1,-1,-1,-1},
    {10,9,3,10,3,2,9,4,3,11,3,6,4,6,3,-1},
    {8,2,3,8,4,2,4,6,2,-1,-1,-1,-1,-1,-1,-1},
    {0,4,2,4,6,2,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {1,9,0,2,3,4,2,4,6,4,3,8,-1,-1,-1,-1},
    {1,9,4,1,4,2,2,4,6,-1,-1,-1,-1,-1,-1,-1},
    {8,1,3,8,6,1,8,4,6,6,10,1,-1,-1,-1,-1},
    {10,1,0,10,0,6,6,0,4,-1,-1,-1,-1,-1,-1,-1},
    {4,6,3,4,3,8,6,10,3,0,3,9,10,9,3,-1},
    {10,9,4,6,10,4,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {4,9,5,7,6,11,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {0,8,3,4,9,5,11,7,6,-1,-1,-1,-1,-1,-1,-1},
    {5,0,1,5,4,0,7,6,11,-1,-1,-1,-1,-1,-1,-1},
    {11,7,6,8,3,4,3,5,4,3,1,5,-1,-1,-1,-1},
    {9,5,4,10,1,2,7,6,11,-1,-1,-1,-1,-1,-1,-1},
    {6,11,7,1,2,10,0,8,3,4,9,5,-1,-1,-1,-1},
    {7,6,11,5,4,10,4,2,10,4,0,2,-1,-1,-1,-1},
    {3,4,8,3,5,4,3,2,5,10,5,2,11,7,6,-1},
    {7,2,3,7,6,2,5,4,9,-1,-1,-1,-1,-1,-1,-1},
    {9,5,4,0,8,6,0,6,2,6,8,7,-1,-1,-1,-1},
    {3,6,2,3,7,6,1,5,0,5,4,0,-1,-1,-1,-1},
    {6,2,8,6,8,7,2,1,8,4,8,5,1,5,8,-1},
    {9,5,4,10,1,6,1,7,6,1,3,7,-1,-1,-1,-1},
    {1,6,10,1,7,6,1,0,7,8,7,0,9,5,4,-1},
    {4,0,10,4,10,5,0,3,10,6,10,7,3,7,10,-1},
    {7,6,10,7,10,8,5,4,10,4,8,10,-1,-1,-1,-1},
    {6,9,5,6,11,9,11,8,9,-1,-1,-1,-1,-1,-1,-1},
    {3,6,11,0,6,3,0,5,6,0,9,5,-1,-1,-1,-1},
    {0,11,8,0,5,11,0,1,5,5,6,11,-1,-1,-1,-1},
    {6,11,3,6,3,5,5,3,1,-1,-1,-1,-1,-1,-1,-1},
    {1,2,10,9,5,11,9,11,8,11,5,6,-1,-1,-1,-1},
    {0,11,3,0,6,11,0,9,6,5,6,9,1,2,10,-1},
    {11,8,5,11,5,6,8,0,5,10,5,2,0,2,5,-1},
    {6,11,3,6,3,5,2,10,3,10,5,3,-1,-1,-1,-1},
    {5,8,9,5,2,8,5,6,2,3,8,2,-1,-1,-1,-1},
    {9,5,6,9,6,0,0,6,2,-1,-1,-1,-1,-1,-1,-1},
    {1,5,8,1,8,0,5,6,8,3,8,2,6,2,8,-1},
    {1,5,6,2,1,6,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {1,3,6,1,6,10,3,8,6,5,6,9,8,9,6,-1},
    {10,1,0,10,0,6,9,5,0,5,6,0,-1,-1,-1,-1},
    {0,3,8,5,6,10,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {10,5,6,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {11,5,10,7,5,11,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {11,5,10,11,7,5,8,3,0,-1,-1,-1,-1,-1,-1,-1},
    {5,11,7,5,10,11,1,9,0,-1,-1,-1,-1,-1,-1,-1},
    {10,7,5,10,11,7,9,8,1,8,3,1,-1,-1,-1,-1},
    {11,1,2,11,7,1,7,5,1,-1,-1,-1,-1,-1,-1,-1},
    {0,8,3,1,2,7,1,7,5,7,2,11,-1,-1,-1,-1},
    {9,7,5,9,2,7,9,0,2,2,11,7,-1,-1,-1,-1},
    {7,5,2,7,2,11,5,9,2,3,2,8,9,8,2,-1},
    {2,5,10,2,3,5,3,7,5,-1,-1,-1,-1,-1,-1,-1},
    {8,2,0,8,5,2,8,7,5,10,2,5,-1,-1,-1,-1},
    {9,0,1,5,10,3,5,3,7,3,10,2,-1,-1,-1,-1},
    {9,8,2,9,2,1,8,7,2,10,2,5,7,5,2,-1},
    {1,3,5,3,7,5,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {0,8,7,0,7,1,1,7,5,-1,-1,-1,-1,-1,-1,-1},
    {9,0,3,9,3,5,5,3,7,-1,-1,-1,-1,-1,-1,-1},
    {9,8,7,5,9,7,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {5,8,4,5,10,8,10,11,8,-1,-1,-1,-1,-1,-1,-1},
    {5,0,4,5,11,0,5,10,11,11,3,0,-1,-1,-1,-1},
    {0,1,9,8,4,10,8,10,11,10,4,5,-1,-1,-1,-1},
    {10,11,4,10,4,5,11,3,4,9,4,1,3,1,4,-1},
    {2,5,1,2,8,5,2,11,8,4,5,8,-1,-1,-1,-1},
    {0,4,11,0,11,3,4,5,11,2,11,1,5,1,11,-1},
    {0,2,5,0,5,9,2,11,5,4,5,8,11,8,5,-1},
    {9,4,5,2,11,3,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {2,5,10,3,5,2,3,4,5,3,8,4,-1,-1,-1,-1},
    {5,10,2,5,2,4,4,2,0,-1,-1,-1,-1,-1,-1,-1},
    {3,10,2,3,5,10,3,8,5,4,5,8,0,1,9,-1},
    {5,10,2,5,2,4,1,9,2,9,4,2,-1,-1,-1,-1},
    {8,4,5,8,5,3,3,5,1,-1,-1,-1,-1,-1,-1,-1},
    {0,4,5,1,0,5,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {8,4,5,8,5,3,9,0,5,0,3,5,-1,-1,-1,-1},
    {9,4,5,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {4,11,7,4,9,11,9,10,11,-1,-1,-1,-1,-1,-1,-1},
    {0,8,3,4,9,7,9,11,7,9,10,11,-1,-1,-1,-1},
    {1,10,11,1,11,4,1,4,0,7,4,11,-1,-1,-1,-1},
    {3,1,4,3,4,8,1,10,4,7,4,11,10,11,4,-1},
    {4,11,7,9,11,4,9,2,11,9,1,2,-1,-1,-1,-1},
    {9,7,4,9,11,7,9,1,11,2,11,1,0,8,3,-1},
    {11,7,4,11,4,2,2,4,0,-1,-1,-1,-1,-1,-1,-1},
    {11,7,4,11,4,2,8,3,4,3,2,4,-1,-1,-1,-1},
    {2,9,10,2,7,9,2,3,7,7,4,9,-1,-1,-1,-1},
    {9,10,7,9,7,4,10,2,7,8,7,0,2,0,7,-1},
    {3,7,10,3,10,2,7,4,10,1,10,0,4,0,10,-1},
    {1,10,2,8,7,4,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {4,9,1,4,1,7,7,1,3,-1,-1,-1,-1,-1,-1,-1},
    {4,9,1,4,1,7,0,8,1,8,7,1,-1,-1,-1,-1},
    {4,0,3,7,4,3,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {4,8,7,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {9,10,8,10,11,8,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {3,0,9,3,9,11,11,9,10,-1,-1,-1,-1,-1,-1,-1},
    {0,1,10,0,10,8,8,10,11,-1,-1,-1,-1,-1,-1,-1},
    {3,1,10,11,3,10,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {1,2,11,1,11,9,9,11,8,-1,-1,-1,-1,-1,-1,-1},
    {3,0,9,3,9,11,1,2,9,2,11,9,-1,-1,-1,-1},
    {0,2,11,8,0,11,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {3,2,11,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {2,3,8,2,8,10,10,8,9,-1,-1,-1,-1,-1,-1,-1},
    {9,10,2,0,9,2,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {2,3,8,2,8,10,0,1,8,1,10,8,-1,-1,-1,-1},
    {1,10,2,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {1,3,8,9,1,8,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {0,9,1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {0,3,8,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1},
    {-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1}
};

inline uint64_t edgeHash(int x, int y, int z, int axis) {
    return (static_cast<uint64_t>(x) << 42) |
           (static_cast<uint64_t>(y) << 22) |
           (static_cast<uint64_t>(z) << 2)  |
           static_cast<uint64_t>(axis);
}

struct OrientedPoint {
    Vec3 p;
    Vec3 n;
    float w;
};

void restrictPoissonGrid(const std::vector<float>& fine, int Df, std::vector<float>& coarse, int Dc) {
    coarse.assign(static_cast<size_t>(Dc) * Dc * Dc, 0.0f);
    for (int z = 1; z < Dc - 1; ++z) {
        for (int y = 1; y < Dc - 1; ++y) {
            for (int x = 1; x < Dc - 1; ++x) {
                int fx = x * 2, fy = y * 2, fz = z * 2;
                float sum = 0.0f;
                for (int dz = -1; dz <= 1; ++dz) {
                    float wz = (dz == 0) ? 2.0f : 1.0f;
                    for (int dy = -1; dy <= 1; ++dy) {
                        float wy = (dy == 0) ? 2.0f : 1.0f;
                        for (int dx = -1; dx <= 1; ++dx) {
                            float wx = (dx == 0) ? 2.0f : 1.0f;
                            sum += (wx * wy * wz / 64.0f) *
                                   fine[(static_cast<size_t>(fz + dz) * Df + (fy + dy)) * Df + (fx + dx)];
                        }
                    }
                }
                coarse[(static_cast<size_t>(z) * Dc + y) * Dc + x] = sum * 4.0f;
            }
        }
    }
}

void prolongAddPoissonGrid(std::vector<float>& fine, int Df, const std::vector<float>& coarse, int Dc) {
    for (int z = 1; z < Df - 1; ++z) {
        float gz = z * 0.5f;
        int z0 = static_cast<int>(gz);
        float tz = gz - z0;
        for (int y = 1; y < Df - 1; ++y) {
            float gy = y * 0.5f;
            int y0 = static_cast<int>(gy);
            float ty = gy - y0;
            for (int x = 1; x < Df - 1; ++x) {
                float gx = x * 0.5f;
                int x0 = static_cast<int>(gx);
                float tx = gx - x0;
                auto C = [&](int cx, int cy, int cz) {
                    return coarse[(static_cast<size_t>(cz) * Dc + cy) * Dc + cx];
                };
                float c00 = C(x0, y0, z0) * (1.0f - tx) + C(x0 + 1, y0, z0) * tx;
                float c10 = C(x0, y0 + 1, z0) * (1.0f - tx) + C(x0 + 1, y0 + 1, z0) * tx;
                float c01 = C(x0, y0, z0 + 1) * (1.0f - tx) + C(x0 + 1, y0, z0 + 1) * tx;
                float c11 = C(x0, y0 + 1, z0 + 1) * (1.0f - tx) + C(x0 + 1, y0 + 1, z0 + 1) * tx;
                float c0 = c00 * (1.0f - ty) + c10 * ty;
                float c1 = c01 * (1.0f - ty) + c11 * ty;
                fine[(static_cast<size_t>(z) * Df + y) * Df + x] += c0 * (1.0f - tz) + c1 * tz;
            }
        }
    }
}

void smoothPoissonGS(std::vector<float>& u, const std::vector<float>& rhs, int D, int iters) {
    const size_t sZ = static_cast<size_t>(D) * D;
    for (int it = 0; it < iters; ++it) {
        for (int z = 1; z < D - 1; ++z) {
            for (int y = 1; y < D - 1; ++y) {
                size_t rb = (static_cast<size_t>(z) * D + y) * D;
                for (int x = 1; x < D - 1; ++x) {
                    size_t i = rb + x;
                    u[i] = (u[i - 1] + u[i + 1] + u[i - D] + u[i + D] + u[i - sZ] + u[i + sZ] - rhs[i]) * (1.0f / 6.0f);
                }
            }
        }
    }
}

void solvePoissonVCycle(std::vector<float>& u, const std::vector<float>& rhs, int D) {
    if (D <= 9) {
        smoothPoissonGS(u, rhs, D, 40);
        return;
    }
    smoothPoissonGS(u, rhs, D, 3);
    const size_t sZ = static_cast<size_t>(D) * D;
    std::vector<float> res(static_cast<size_t>(D) * D * D, 0.0f);
    for (int z = 1; z < D - 1; ++z) {
        for (int y = 1; y < D - 1; ++y) {
            size_t rb = (static_cast<size_t>(z) * D + y) * D;
            for (int x = 1; x < D - 1; ++x) {
                size_t i = rb + x;
                float lap = u[i - 1] + u[i + 1] + u[i - D] + u[i + D] + u[i - sZ] + u[i + sZ] - 6.0f * u[i];
                res[i] = rhs[i] - lap;
            }
        }
    }
    int Dc = (D - 1) / 2 + 1;
    std::vector<float> rhsC;
    std::vector<float> eC(static_cast<size_t>(Dc) * Dc * Dc, 0.0f);
    restrictPoissonGrid(res, D, rhsC, Dc);
    solvePoissonVCycle(eC, rhsC, Dc);
    prolongAddPoissonGrid(u, D, eC, Dc);
    smoothPoissonGS(u, rhs, D, 3);
}

// Fast separable 1D Gaussian blur ([1, 4, 6, 4, 1] / 16 per axis) to bridge sparse
// untextured faces smoothly and eliminate high-frequency Poisson dipole pimples
void gaussianSmooth3D(std::vector<float>& f, int D, int passes) {
    if (D < 5 || passes <= 0) return;
    const size_t tot = static_cast<size_t>(D) * D * D;
    std::vector<float> tmp(tot, 0.0f);
    const size_t sZ = static_cast<size_t>(D) * D;
    for (int p = 0; p < passes; ++p) {
        for (int z = 0; z < D; ++z) {
            for (int y = 0; y < D; ++y) {
                size_t rb = (static_cast<size_t>(z) * D + y) * D;
                tmp[rb] = f[rb];
                tmp[rb + 1] = f[rb + 1];
                tmp[rb + D - 2] = f[rb + D - 2];
                tmp[rb + D - 1] = f[rb + D - 1];
                for (int x = 2; x < D - 2; ++x) {
                    tmp[rb + x] = (f[rb + x - 2] + 4.0f * f[rb + x - 1] + 6.0f * f[rb + x] +
                                   4.0f * f[rb + x + 1] + f[rb + x + 2]) * (1.0f / 16.0f);
                }
            }
        }
        for (int z = 0; z < D; ++z) {
            for (int y = 0; y < D; ++y) {
                size_t rb = (static_cast<size_t>(z) * D + y) * D;
                if (y < 2 || y >= D - 2) {
                    for (int x = 0; x < D; ++x) f[rb + x] = tmp[rb + x];
                } else {
                    for (int x = 0; x < D; ++x) {
                        size_t i = rb + x;
                        f[i] = (tmp[i - 2 * D] + 4.0f * tmp[i - D] + 6.0f * tmp[i] +
                                4.0f * tmp[i + D] + tmp[i + 2 * D]) * (1.0f / 16.0f);
                    }
                }
            }
        }
        for (int z = 0; z < D; ++z) {
            for (int y = 0; y < D; ++y) {
                size_t rb = (static_cast<size_t>(z) * D + y) * D;
                if (z < 2 || z >= D - 2) {
                    for (int x = 0; x < D; ++x) tmp[rb + x] = f[rb + x];
                } else {
                    for (int x = 0; x < D; ++x) {
                        size_t i = rb + x;
                        tmp[i] = (f[i - 2 * sZ] + 4.0f * f[i - sZ] + 6.0f * f[i] +
                                  4.0f * f[i + sZ] + f[i + 2 * sZ]) * (1.0f / 16.0f);
                    }
                }
            }
        }
        f.swap(tmp);
    }
}

} // namespace

TriangleMesh fuseAndExtractMesh(
    const ScanDataset& dataset,
    const std::vector<DepthMap>& depthMaps,
    const TsdfConfig& config,
    const std::function<void(float)>& progressCb
) {
    TriangleMesh mesh;
    if (dataset.frames.empty() || depthMaps.size() != dataset.frames.size()) return mesh;

    const int ds = std::max(1, config.downsampleFactor);
    const int N = static_cast<int>(dataset.frames.size());

    // 1. Extract oriented 3D surface points from cross-view verified MVS depth maps
    std::vector<OrientedPoint> pts;
    pts.reserve(65536);
    const float maxRadius = dataset.objectRadius * 1.15f;
    const float maxRadius2 = maxRadius * maxRadius;

    for (int fIdx = 0; fIdx < N; ++fIdx) {
        const auto& dm = depthMaps[fIdx];
        if (dm.depthMeters.empty()) continue;
        const auto& fr = dataset.frames[fIdx];
        Intrinsics intr{
            dm.width, dm.height,
            fr.intrinsics.fx / ds,
            fr.intrinsics.fy / ds,
            fr.intrinsics.cx / ds,
            fr.intrinsics.cy / ds
        };

        for (int y = 1; y < dm.height - 1; ++y) {
            for (int x = 1; x < dm.width - 1; ++x) {
                float d = dm.depthMeters[y * dm.width + x];
                if (d <= 0.0f) continue;

                Vec3 pw = fr.pose.cameraToWorld(intr.unproject(static_cast<float>(x), static_cast<float>(y), d));
                if ((pw - dataset.objectCenter).norm2() > maxRadius2) continue;

                Vec3 viewDir = (fr.pose.t_cw - pw).normalized();
                Vec3 normal = viewDir;

                float dL = dm.depthMeters[y * dm.width + (x - 1)];
                float dR = dm.depthMeters[y * dm.width + (x + 1)];
                float dU = dm.depthMeters[(y - 1) * dm.width + x];
                float dD = dm.depthMeters[(y + 1) * dm.width + x];
                if (dL > 0.0f && dR > 0.0f && dU > 0.0f && dD > 0.0f &&
                    std::abs(dL - d) < 0.03f && std::abs(dR - d) < 0.03f &&
                    std::abs(dU - d) < 0.03f && std::abs(dD - d) < 0.03f) {
                    Vec3 pL = fr.pose.cameraToWorld(intr.unproject(static_cast<float>(x - 1), static_cast<float>(y), dL));
                    Vec3 pR = fr.pose.cameraToWorld(intr.unproject(static_cast<float>(x + 1), static_cast<float>(y), dR));
                    Vec3 pU = fr.pose.cameraToWorld(intr.unproject(static_cast<float>(x), static_cast<float>(y - 1), dU));
                    Vec3 pD = fr.pose.cameraToWorld(intr.unproject(static_cast<float>(x), static_cast<float>(y + 1), dD));
                    Vec3 crossN = (pR - pL).cross(pD - pU);
                    if (crossN.norm() > 1e-6f) {
                        crossN = crossN.normalized();
                        if (crossN.dot(viewDir) < 0.0f) crossN = crossN * -1.0f;
                        normal = (crossN * 0.75f + viewDir * 0.25f).normalized();
                    }
                }
                float c = dm.confidence[y * dm.width + x];
                float w = (c >= 0.50f) ? c : std::max(0.08f, c * 0.25f);
                pts.push_back({pw, normal, w});
            }
        }
    }

    if (pts.size() < 40) return mesh;
    if (progressCb) progressCb(0.18f);

    // 1a. Compute robust median point center & reject strongly inward-facing points
    // (e.g., inner cavity walls of open boxes or opposite faces seen through wire stands)
    // which otherwise cancel out Poisson divergence and turn solids into noisy sponges.
    Vec3 medCenter = dataset.objectCenter;
    {
        std::vector<float> mx, my, mz;
        mx.reserve(pts.size());
        my.reserve(pts.size());
        mz.reserve(pts.size());
        for (const auto& op : pts) {
            mx.push_back(op.p.x);
            my.push_back(op.p.y);
            mz.push_back(op.p.z);
        }
        std::nth_element(mx.begin(), mx.begin() + mx.size() / 2, mx.end());
        std::nth_element(my.begin(), my.begin() + my.size() / 2, my.end());
        std::nth_element(mz.begin(), mz.begin() + mz.size() / 2, mz.end());
        medCenter = {mx[mx.size() / 2], my[my.size() / 2], mz[mz.size() / 2]};

        std::vector<OrientedPoint> outwardPts;
        outwardPts.reserve(pts.size());
        for (const auto& op : pts) {
            Vec3 radial = (op.p - medCenter).normalized();
            if (op.n.dot(radial) > -0.10f) {
                outwardPts.push_back(op);
            }
        }
        if (outwardPts.size() >= 100) {
            pts.swap(outwardPts);
        }
    }

    // 1b. Fast voxel-grid Statistical Outlier Removal (SOR) + normal-consistency + dominant cluster filter
    // Removes isolated stray 3D points, thin stand/stool legs & opposing-normal noise before Poisson
    const float span = dataset.objectRadius * 2.4f;
    const Vec3 origin = medCenter - Vec3{span * 0.5f, span * 0.5f, span * 0.5f};
    const int coarseD = 48;
    const float coarseVox = span / static_cast<float>(coarseD);
    {
        const size_t cTot = static_cast<size_t>(coarseD) * coarseD * coarseD;
        std::vector<int> cCount(cTot, 0);
        std::vector<Vec3> cNorm(cTot, {0.0f, 0.0f, 0.0f});
        for (const auto& op : pts) {
            int cx = std::clamp(static_cast<int>((op.p.x - origin.x) / coarseVox), 0, coarseD - 1);
            int cy = std::clamp(static_cast<int>((op.p.y - origin.y) / coarseVox), 0, coarseD - 1);
            int cz = std::clamp(static_cast<int>((op.p.z - origin.z) / coarseVox), 0, coarseD - 1);
            size_t ci = (static_cast<size_t>(cz) * coarseD + cy) * coarseD + cx;
            cCount[ci]++;
            cNorm[ci] += op.n * op.w;
        }
        std::vector<OrientedPoint> filteredPts;
        filteredPts.reserve(pts.size());
        const int minNeighbors = std::clamp(static_cast<int>(pts.size() / 3500), 5, 180);
        std::vector<uint8_t> occ(cTot, 0);
        for (const auto& op : pts) {
            int cx = std::clamp(static_cast<int>((op.p.x - origin.x) / coarseVox), 0, coarseD - 1);
            int cy = std::clamp(static_cast<int>((op.p.y - origin.y) / coarseVox), 0, coarseD - 1);
            int cz = std::clamp(static_cast<int>((op.p.z - origin.z) / coarseVox), 0, coarseD - 1);
            int nbCnt = 0;
            Vec3 nbNorm{0.0f, 0.0f, 0.0f};
            for (int dz = -1; dz <= 1; ++dz) {
                int nz = cz + dz;
                if (nz < 0 || nz >= coarseD) continue;
                for (int dy = -1; dy <= 1; ++dy) {
                    int ny = cy + dy;
                    if (ny < 0 || ny >= coarseD) continue;
                    for (int dx = -1; dx <= 1; ++dx) {
                        int nx = cx + dx;
                        if (nx < 0 || nx >= coarseD) continue;
                        size_t ni = (static_cast<size_t>(nz) * coarseD + ny) * coarseD + nx;
                        nbCnt += cCount[ni];
                        nbNorm += cNorm[ni];
                    }
                }
            }
            if (nbCnt < minNeighbors) continue;
            Vec3 avgN = nbNorm.normalized();
            if (avgN.norm2() > 0.5f && op.n.dot(avgN) < 0.55f) continue;
            filteredPts.push_back(op);
            occ[(static_cast<size_t>(cz) * coarseD + cy) * coarseD + cx] = 1;
        }
        // Sever thin 1-voxel bridges (e.g. wire stand legs) before keeping dominant cluster
        if (filteredPts.size() >= 60) {
            std::vector<uint8_t> coreOcc(cTot, 0);
            for (int z = 1; z < coarseD - 1; ++z) {
                for (int y = 1; y < coarseD - 1; ++y) {
                    for (int x = 1; x < coarseD - 1; ++x) {
                        size_t ci = (static_cast<size_t>(z) * coarseD + y) * coarseD + x;
                        if (!occ[ci]) continue;
                        int nb6 = occ[ci - 1] + occ[ci + 1] +
                                  occ[ci - coarseD] + occ[ci + coarseD] +
                                  occ[ci - coarseD * coarseD] + occ[ci + coarseD * coarseD];
                        if (nb6 >= 2) coreOcc[ci] = 1;
                    }
                }
            }
            std::vector<int> compId(cTot, -1);
            int bestComp = -1;
            int bestScore = -1;
            std::vector<int> queue;
            for (size_t i = 0; i < cTot; ++i) {
                if (!coreOcc[i] || compId[i] >= 0) continue;
                int cid = static_cast<int>(i);
                queue.clear();
                queue.push_back(static_cast<int>(i));
                compId[i] = cid;
                int score = 0;
                for (size_t head = 0; head < queue.size(); ++head) {
                    int cur = queue[head];
                    score += cCount[cur];
                    int x0 = cur % coarseD;
                    int y0 = (cur / coarseD) % coarseD;
                    int z0 = cur / (coarseD * coarseD);
                    for (int dz = -1; dz <= 1; ++dz) {
                        int nz = z0 + dz;
                        if (nz < 0 || nz >= coarseD) continue;
                        for (int dy = -1; dy <= 1; ++dy) {
                            int ny = y0 + dy;
                            if (ny < 0 || ny >= coarseD) continue;
                            for (int dx = -1; dx <= 1; ++dx) {
                                int nx = x0 + dx;
                                if (nx < 0 || nx >= coarseD) continue;
                                size_t ni = (static_cast<size_t>(nz) * coarseD + ny) * coarseD + nx;
                                if (coreOcc[ni] && compId[ni] < 0) {
                                    compId[ni] = cid;
                                    queue.push_back(static_cast<int>(ni));
                                }
                            }
                        }
                    }
                }
                if (score > bestScore) {
                    bestScore = score;
                    bestComp = cid;
                }
            }
            if (bestComp >= 0) {
                std::vector<OrientedPoint> clusterPts;
                clusterPts.reserve(filteredPts.size());
                for (const auto& op : filteredPts) {
                    int cx = std::clamp(static_cast<int>((op.p.x - origin.x) / coarseVox), 0, coarseD - 1);
                    int cy = std::clamp(static_cast<int>((op.p.y - origin.y) / coarseVox), 0, coarseD - 1);
                    int cz = std::clamp(static_cast<int>((op.p.z - origin.z) / coarseVox), 0, coarseD - 1);
                    size_t ci = (static_cast<size_t>(cz) * coarseD + cy) * coarseD + cx;
                    if (compId[ci] == bestComp) clusterPts.push_back(op);
                }
                if (clusterPts.size() >= 60) filteredPts.swap(clusterPts);
            }
            pts.swap(filteredPts);
        }
    }

    // Compute robust 4th..96th percentile bounding box of the filtered clean points so
    // the Poisson grid fits tightly around the real object regardless of object size!
    std::vector<float> allXs, allYs, allZs;
    allXs.reserve(pts.size());
    allYs.reserve(pts.size());
    allZs.reserve(pts.size());
    for (const auto& op : pts) {
        allXs.push_back(op.p.x);
        allYs.push_back(op.p.y);
        allZs.push_back(op.p.z);
    }
    std::sort(allXs.begin(), allXs.end());
    std::sort(allYs.begin(), allYs.end());
    std::sort(allZs.begin(), allZs.end());
    size_t loIdx = pts.size() * 4 / 100;
    size_t hiIdx = std::min(pts.size() - 1, pts.size() * 96 / 100);
    float p03X = allXs[loIdx], p97X = allXs[hiIdx];
    float p03Y = allYs[loIdx], p97Y = allYs[hiIdx];
    float p03Z = allZs[loIdx], p97Z = allZs[hiIdx];

    float clipBottomY = p03Y;
    if (dataset.hasBasePlane &&
        dataset.basePlaneY >= p03Y - 0.02f &&
        dataset.basePlaneY <= p03Y + 0.40f * (p97Y - p03Y)) {
        clipBottomY = dataset.basePlaneY;
    }

    // Tighten Poisson volume around actual filtered points (gives maximum resolution automatically!)
    Vec3 fitCenter{0.5f * (p03X + p97X), 0.5f * (p03Y + p97Y), 0.5f * (p03Z + p97Z)};
    float maxExtent = std::max({p97X - p03X, p97Y - p03Y, p97Z - p03Z, 0.06f});
    const float fitSpan = std::clamp(maxExtent * 1.40f, dataset.objectRadius * 1.1f, span);
    const Vec3 fitOrigin = fitCenter - Vec3{fitSpan * 0.5f, fitSpan * 0.5f, fitSpan * 0.5f};

    if (progressCb) progressCb(0.24f);

    // 2. Multi-Grid Screened Poisson Surface Reconstruction (naturally bridges flat untextured
    // faces like cardboard boxes & smooth fabrics into a closed watertight manifold solid)
    const int D = (config.gridDim >= 110) ? 129 : 65; // Power-of-2 + 1 for V-cycle multigrid
    const float voxelSize = fitSpan / static_cast<float>(D - 1);
    const size_t totalVoxels = static_cast<size_t>(D) * D * D;

    std::vector<float> vx(totalVoxels, 0.0f);
    std::vector<float> vy(totalVoxels, 0.0f);
    std::vector<float> vz(totalVoxels, 0.0f);
    std::vector<float> vw(totalVoxels, 0.0f);

    for (const auto& op : pts) {
        float gx = (op.p.x - fitOrigin.x) / voxelSize;
        float gy = (op.p.y - fitOrigin.y) / voxelSize;
        float gz = (op.p.z - fitOrigin.z) / voxelSize;
        int ix = static_cast<int>(std::floor(gx));
        int iy = static_cast<int>(std::floor(gy));
        int iz = static_cast<int>(std::floor(gz));
        if (ix < 3 || iy < 3 || iz < 3 || ix >= D - 4 || iy >= D - 4 || iz >= D - 4) continue;

        float fx = gx - ix, fy = gy - iy, fz = gz - iz;
        for (int dz = 0; dz <= 1; ++dz) {
            float wz = dz ? fz : (1.0f - fz);
            for (int dy = 0; dy <= 1; ++dy) {
                float wy = dy ? fy : (1.0f - fy);
                for (int dx = 0; dx <= 1; ++dx) {
                    float wx = dx ? fx : (1.0f - fx);
                    float w = wx * wy * wz * op.w;
                    size_t idx = (static_cast<size_t>(iz + dz) * D + (iy + dy)) * D + (ix + dx);
                    vx[idx] += op.n.x * w;
                    vy[idx] += op.n.y * w;
                    vz[idx] += op.n.z * w;
                    vw[idx] += w;
                }
            }
        }
    }

    // Confidence-damped normalization: well-supported surface voxels get unit normal,
    // while sparse/noisy 1-point outlier voxels are strongly suppressed instead of amplified.
    for (size_t i = 0; i < totalVoxels; ++i) {
        if (vw[i] > 1e-4f) {
            float inv = 1.0f / (vw[i] + 1.5f);
            vx[i] *= inv;
            vy[i] *= inv;
            vz[i] *= inv;
        }
    }
    std::vector<float>().swap(vw);

    // With edge-aware densified MVS depth maps, 2 separable Gaussian passes at 129^3
    // bridge remaining gaps while keeping 90-degree box edges and fine details crisp!
    const int gaussPasses = (D >= 120) ? 2 : 1;
    gaussianSmooth3D(vx, D, gaussPasses);
    gaussianSmooth3D(vy, D, gaussPasses);
    gaussianSmooth3D(vz, D, gaussPasses);

    // Compute divergence rhs = div(V)
    std::vector<float> rhs(totalVoxels, 0.0f);
    const size_t sZ = static_cast<size_t>(D) * D;
    for (int z = 1; z < D - 1; ++z) {
        for (int y = 1; y < D - 1; ++y) {
            size_t rb = (static_cast<size_t>(z) * D + y) * D;
            for (int x = 1; x < D - 1; ++x) {
                size_t i = rb + x;
                rhs[i] = 0.5f * ((vx[i + 1] - vx[i - 1]) +
                                 (vy[i + D] - vy[i - D]) +
                                 (vz[i + sZ] - vz[i - sZ]));
            }
        }
    }
    std::vector<float>().swap(vx);
    std::vector<float>().swap(vy);
    std::vector<float>().swap(vz);

    if (progressCb) progressCb(0.35f);

    // Solve Lap(chi) = div(V) via Multi-Grid V-cycles
    std::vector<float> chi(totalVoxels, 0.0f);
    const int numCycles = (D >= 120) ? 8 : 6;
    for (int c = 0; c < numCycles; ++c) {
        solvePoissonVCycle(chi, rhs, D);
        if (progressCb) progressCb(0.35f + 0.17f * (c + 1) / static_cast<float>(numCycles));
    }
    std::vector<float>().swap(rhs);

    // Compute Kazhdan iso-value = weighted mean of chi at all oriented surface points.
    // For outward normals V with Dirichlet chi=0 on boundary, chi is ALWAYS negative inside!
    double isoSum = 0.0;
    double isoW = 0.0;
    for (const auto& op : pts) {
        int ix = static_cast<int>(std::round((op.p.x - fitOrigin.x) / voxelSize));
        int iy = static_cast<int>(std::round((op.p.y - fitOrigin.y) / voxelSize));
        int iz = static_cast<int>(std::round((op.p.z - fitOrigin.z) / voxelSize));
        if (ix < 1 || iy < 1 || iz < 1 || ix >= D - 1 || iy >= D - 1 || iz >= D - 1) continue;
        isoSum += chi[(static_cast<size_t>(iz) * D + iy) * D + ix] * op.w;
        isoW += op.w;
    }
    float iso = (isoW > 0.0) ? static_cast<float>(isoSum / isoW) : -0.05f;
    if (iso > -1e-4f) iso = -0.02f;

    // 2b. Multi-threaded TSDF + Poisson Hybrid Fusion & Free-Space Carving on the D^3 grid:
    // Where multi-view depth observations exist (anchors + densified faces), TSDF anchors the
    // zero-crossing to the exact triangulated plane and carves free space at full grid resolution.
    // Where observations are missing, Screened Poisson smoothly bridges the gap for a watertight solid.
    const float truncDist = std::max(0.028f, voxelSize * 5.0f);
    const int minFreeViews = std::max(4, std::min(7, N / 4));
    const float rampWidth = voxelSize * 2.5f;

    std::vector<float> tsdfVal(totalVoxels, 0.0f);
    std::vector<float> tsdfW(totalVoxels, 0.0f);
    {
        struct FastFrameView {
            Mat3 R_wc;
            Vec3 t_cw;
            float fx, fy, cx, cy;
            int w, h;
            const float* depth;
            const float* conf;
        };
        std::vector<FastFrameView> views;
        views.reserve(N);
        for (int fIdx = 0; fIdx < N; ++fIdx) {
            const auto& dm = depthMaps[fIdx];
            if (dm.depthMeters.empty() || dm.width <= 0 || dm.height <= 0) continue;
            const auto& fr = dataset.frames[fIdx];
            views.push_back(FastFrameView{
                fr.pose.R_cw.transposed(),
                fr.pose.t_cw,
                fr.intrinsics.fx / ds,
                fr.intrinsics.fy / ds,
                fr.intrinsics.cx / ds,
                fr.intrinsics.cy / ds,
                dm.width,
                dm.height,
                dm.depthMeters.data(),
                dm.confidence.data()
            });
        }

        int numThreads = std::clamp(static_cast<int>(std::thread::hardware_concurrency()), 1, 6);
        std::atomic<int> nextZ{0};
        auto tsdfWorker = [&](int threadId) {
            while (true) {
                int z = nextZ.fetch_add(1);
                if (z >= D) break;
                if (threadId == 0 && progressCb && (z % 4 == 0)) {
                    progressCb(0.52f + 0.23f * static_cast<float>(z) / static_cast<float>(D));
                }
                float wz = fitOrigin.z + (z + 0.5f) * voxelSize;
                for (int y = 0; y < D; ++y) {
                    float wy = fitOrigin.y + (y + 0.5f) * voxelSize;
                    size_t rb = (static_cast<size_t>(z) * D + y) * D;
                    for (int x = 0; x < D; ++x) {
                        float wx = fitOrigin.x + (x + 0.5f) * voxelSize;
                        float sumS = 0.0f;
                        float sumW = 0.0f;
                        int freeCnt = 0;
                        for (const auto& vw : views) {
                            Vec3 dp{wx - vw.t_cw.x, wy - vw.t_cw.y, wz - vw.t_cw.z};
                            float pz = vw.R_wc.m[6] * dp.x + vw.R_wc.m[7] * dp.y + vw.R_wc.m[8] * dp.z;
                            if (pz <= 0.08f) continue;
                            float invZ = 1.0f / pz;
                            float px = vw.R_wc.m[0] * dp.x + vw.R_wc.m[1] * dp.y + vw.R_wc.m[2] * dp.z;
                            int u = static_cast<int>(std::round(vw.fx * (px * invZ) + vw.cx));
                            if (u < 0 || u >= vw.w) continue;
                            float py = vw.R_wc.m[3] * dp.x + vw.R_wc.m[4] * dp.y + vw.R_wc.m[5] * dp.z;
                            int v = static_cast<int>(std::round(vw.fy * (py * invZ) + vw.cy));
                            if (v < 0 || v >= vw.h) continue;
                            size_t pIdx = static_cast<size_t>(v) * vw.w + u;
                            float dSurf = vw.depth[pIdx];
                            float cSurf = vw.conf[pIdx];
                            if (dSurf <= 0.08f || cSurf < 0.30f) continue;

                            float sdf = dSurf - pz; // >0 in front (air), <0 behind (inside)
                            // Carve ONLY using high-confidence raw MVS anchors, never propagated pixels
                            if (cSurf >= 0.58f && sdf > 0.025f) ++freeCnt;
                            if (sdf >= -truncDist) {
                                float sNorm = std::clamp(sdf / truncDist, -1.0f, 1.0f);
                                float w = (cSurf >= 0.55f) ? 1.0f : 0.15f;
                                sumS += sNorm * w;
                                sumW += w;
                            }
                        }
                        size_t idx = rb + x;
                        if (freeCnt >= minFreeViews) {
                            tsdfVal[idx] = 1.0f;
                            tsdfW[idx] = std::max(sumW, 4.0f);
                        } else if (sumW > 0.0f) {
                            tsdfVal[idx] = sumS / sumW;
                            tsdfW[idx] = sumW;
                        }
                    }
                }
            }
        };
        // Run worker 0 on the calling thread (so progressCb stays on the attached JNI thread!)
        // and spawn (numThreads - 1) helper threads.
        std::vector<std::thread> pool;
        for (int t = 1; t < numThreads; ++t) pool.emplace_back(tsdfWorker, t);
        tsdfWorker(0);
        for (auto& th : pool) th.join();
    }
    if (progressCb) progressCb(0.75f);

    for (int z = 0; z < D; ++z) {
        for (int y = 0; y < D; ++y) {
            float wy = fitOrigin.y + (y + 0.5f) * voxelSize;
            size_t rb = (static_cast<size_t>(z) * D + y) * D;
            for (int x = 0; x < D; ++x) {
                size_t idx = rb + x;
                float val = chi[idx] - iso;
                float w = tsdfW[idx];
                if (w > 0.5f) {
                    float tv = tsdfVal[idx];
                    if (tv > 0.35f && w >= 2.0f) {
                        val = std::max(val, tv * 0.25f);
                    } else {
                        float alpha = std::clamp((w - 0.3f) / 2.5f, 0.0f, 0.72f);
                        val = (1.0f - alpha) * val + alpha * (tv * 0.12f);
                    }
                }
                if (wy < clipBottomY) {
                    float below = (clipBottomY - wy) / rampWidth;
                    val = std::max(val, below * 0.25f);
                }
                chi[idx] = val;
            }
        }
    }
    std::vector<float>().swap(tsdfVal);
    std::vector<float>().swap(tsdfW);
    // 2 light Gaussian passes on chi smooth out MVS depth quantization without rounding box corners
    gaussianSmooth3D(chi, D, 2);

    // 3. Marching Cubes extraction of the closed zero-level surface
    return extractMarchingCubesFromField(
        chi, nullptr, D, fitOrigin, voxelSize,
        [&](float p) {
            if (progressCb) progressCb(0.75f + 0.25f * p);
        }
    );
}

TriangleMesh extractMarchingCubesFromField(
    const std::vector<float>& field,
    const std::vector<float>* weights,
    int D,
    const Vec3& origin,
    float voxelSize,
    const std::function<void(float)>& progressCb
) {
    TriangleMesh mesh;
    if (D < 4 || field.size() != static_cast<size_t>(D) * D * D) return mesh;

    std::unordered_map<uint64_t, uint32_t> edgeVertexCache;
    edgeVertexCache.reserve(65536);

    auto getIdx = [D](int x, int y, int z) -> size_t {
        return (static_cast<size_t>(z) * D + y) * D + x;
    };

    auto interpEdgeVertex = [&](int cx, int cy, int cz, int edgeId, const float val[8]) -> uint32_t {
        int cA = kEdgeCorners[edgeId][0];
        int cB = kEdgeCorners[edgeId][1];
        int ax = cx + kCornerOffsets[cA][0];
        int ay = cy + kCornerOffsets[cA][1];
        int az = cz + kCornerOffsets[cA][2];
        int bx = cx + kCornerOffsets[cB][0];
        int by = cy + kCornerOffsets[cB][1];
        int bz = cz + kCornerOffsets[cB][2];

        int kx = std::min(ax, bx);
        int ky = std::min(ay, by);
        int kz = std::min(az, bz);
        int axis = (ax != bx) ? 0 : ((ay != by) ? 1 : 2);
        uint64_t key = edgeHash(kx, ky, kz, axis);

        auto it = edgeVertexCache.find(key);
        if (it != edgeVertexCache.end()) return it->second;

        float vA = val[cA];
        float vB = val[cB];
        float t = (std::abs(vA - vB) > 1e-6f) ? (-vA / (vB - vA)) : 0.5f;
        t = std::clamp(t, 0.0f, 1.0f);

        Vec3 pA{
            origin.x + (ax + 0.5f) * voxelSize,
            origin.y + (ay + 0.5f) * voxelSize,
            origin.z + (az + 0.5f) * voxelSize
        };
        Vec3 pB{
            origin.x + (bx + 0.5f) * voxelSize,
            origin.y + (by + 0.5f) * voxelSize,
            origin.z + (bz + 0.5f) * voxelSize
        };
        Vec3 pos = pA + (pB - pA) * t;

        uint32_t vertId = static_cast<uint32_t>(mesh.vertices.size());
        mesh.vertices.push_back(pos);
        edgeVertexCache[key] = vertId;
        return vertId;
    };

    for (int z = 0; z < D - 1; ++z) {
        for (int y = 0; y < D - 1; ++y) {
            for (int x = 0; x < D - 1; ++x) {
                float val[8];
                bool allObserved = true;
                int cubeIndex = 0;

                for (int c = 0; c < 8; ++c) {
                    size_t idx = getIdx(
                        x + kCornerOffsets[c][0],
                        y + kCornerOffsets[c][1],
                        z + kCornerOffsets[c][2]
                    );
                    if (weights && (*weights)[idx] < 0.25f) {
                        allObserved = false;
                        break;
                    }
                    val[c] = field[idx];
                    if (val[c] < 0.0f) cubeIndex |= (1 << c);
                }

                if (!allObserved || kEdgeTable[cubeIndex] == 0) continue;

                uint32_t edgeVerts[12] = {};
                int edgeMask = kEdgeTable[cubeIndex];
                for (int e = 0; e < 12; ++e) {
                    if (edgeMask & (1 << e)) {
                        edgeVerts[e] = interpEdgeVertex(x, y, z, e, val);
                    }
                }

                for (int t = 0; kTriTable[cubeIndex][t] != -1; t += 3) {
                    uint32_t i0 = edgeVerts[kTriTable[cubeIndex][t]];
                    uint32_t i1 = edgeVerts[kTriTable[cubeIndex][t + 1]];
                    uint32_t i2 = edgeVerts[kTriTable[cubeIndex][t + 2]];
                    if (i0 != i1 && i1 != i2 && i2 != i0) {
                        mesh.faces.push_back({i0, i1, i2});
                    }
                }
            }
        }
        if (progressCb && (z % 8 == 0)) {
            progressCb((z + 1) / static_cast<float>(D - 1));
        }
    }

    if (progressCb) progressCb(1.0f);
    return mesh;
}

} // namespace s3d
