#include "dataset.h"
#include <fstream>
#include <sstream>
#include <cstdio>

namespace s3d {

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

} // namespace s3d
