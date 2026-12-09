#pragma once

#include <cmath>
#include <algorithm>
#include <cstdint>
#include <array>
#include <vector>

namespace s3d {

struct Vec2 {
    float x = 0.0f;
    float y = 0.0f;
};

struct Vec3 {
    float x = 0.0f;
    float y = 0.0f;
    float z = 0.0f;

    Vec3() = default;
    Vec3(float x_, float y_, float z_) : x(x_), y(y_), z(z_) {}

    Vec3 operator+(const Vec3& o) const { return {x + o.x, y + o.y, z + o.z}; }
    Vec3 operator-(const Vec3& o) const { return {x - o.x, y - o.y, z - o.z}; }
    Vec3 operator*(float s) const { return {x * s, y * s, z * s}; }
    Vec3 operator/(float s) const { return {x / s, y / s, z / s}; }
    Vec3& operator+=(const Vec3& o) { x += o.x; y += o.y; z += o.z; return *this; }
    Vec3& operator-=(const Vec3& o) { x -= o.x; y -= o.y; z -= o.z; return *this; }
    Vec3& operator*=(float s) { x *= s; y *= s; z *= s; return *this; }
    Vec3& operator/=(float s) { x /= s; y /= s; z /= s; return *this; }

    float dot(const Vec3& o) const { return x * o.x + y * o.y + z * o.z; }
    Vec3 cross(const Vec3& o) const {
        return {
            y * o.z - z * o.y,
            z * o.x - x * o.z,
            x * o.y - y * o.x
        };
    }
    float norm2() const { return x * x + y * y + z * z; }
    float norm() const { return std::sqrt(norm2()); }
    Vec3 normalized() const {
        float n = norm();
        return (n > 1e-8f) ? (*this / n) : Vec3{0.0f, 0.0f, 0.0f};
    }
};

struct Mat3 {
    // Row-major 3x3
    float m[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};

    Vec3 operator*(const Vec3& v) const {
        return {
            m[0] * v.x + m[1] * v.y + m[2] * v.z,
            m[3] * v.x + m[4] * v.y + m[5] * v.z,
            m[6] * v.x + m[7] * v.y + m[8] * v.z
        };
    }

    Mat3 transposed() const {
        Mat3 r;
        r.m[0] = m[0]; r.m[1] = m[3]; r.m[2] = m[6];
        r.m[3] = m[1]; r.m[4] = m[4]; r.m[5] = m[7];
        r.m[6] = m[2]; r.m[7] = m[5]; r.m[8] = m[8];
        return r;
    }

    Mat3 operator*(const Mat3& o) const {
        Mat3 r;
        for (int row = 0; row < 3; ++row) {
            for (int col = 0; col < 3; ++col) {
                r.m[row * 3 + col] =
                    m[row * 3 + 0] * o.m[0 * 3 + col] +
                    m[row * 3 + 1] * o.m[1 * 3 + col] +
                    m[row * 3 + 2] * o.m[2 * 3 + col];
            }
        }
        return r;
    }
};

struct Pose3D {
    // Camera-to-World rotation R_cw and translation t_cw (camera center in world)
    Mat3 R_cw;
    Vec3 t_cw;

    Vec3 cameraToWorld(const Vec3& p_cam) const {
        return R_cw * p_cam + t_cw;
    }

    Vec3 worldToCamera(const Vec3& p_world) const {
        return R_cw.transposed() * (p_world - t_cw);
    }

    // Rodrigues small-angle rotation update R <- R * exp([w]_x)
    void applyDelta(const Vec3& d_rot, const Vec3& d_trans) {
        float theta = d_rot.norm();
        Mat3 dR;
        if (theta > 1e-8f) {
            Vec3 k = d_rot / theta;
            float c = std::cos(theta);
            float s = std::sin(theta);
            float v = 1.0f - c;
            dR.m[0] = k.x * k.x * v + c;
            dR.m[1] = k.x * k.y * v - k.z * s;
            dR.m[2] = k.x * k.z * v + k.y * s;
            dR.m[3] = k.y * k.x * v + k.z * s;
            dR.m[4] = k.y * k.y * v + c;
            dR.m[5] = k.y * k.z * v - k.x * s;
            dR.m[6] = k.z * k.x * v - k.y * s;
            dR.m[7] = k.z * k.y * v + k.x * s;
            dR.m[8] = k.z * k.z * v + c;
        }
        R_cw = R_cw * dR;
        t_cw += d_trans;
    }
};

struct Intrinsics {
    int width = 0;
    int height = 0;
    float fx = 0.0f;
    float fy = 0.0f;
    float cx = 0.0f;
    float cy = 0.0f;

    Vec2 project(const Vec3& p_cam) const {
        float inv_z = 1.0f / std::max(p_cam.z, 1e-5f);
        return {fx * p_cam.x * inv_z + cx, fy * p_cam.y * inv_z + cy};
    }

    Vec3 unproject(float u, float v, float depth) const {
        return {
            (u - cx) * depth / fx,
            (v - cy) * depth / fy,
            depth
        };
    }
};

struct BoundingBox {
    Vec3 min{1e9f, 1e9f, 1e9f};
    Vec3 max{-1e9f, -1e9f, -1e9f};

    void expand(const Vec3& p) {
        min.x = std::min(min.x, p.x);
        min.y = std::min(min.y, p.y);
        min.z = std::min(min.z, p.z);
        max.x = std::max(max.x, p.x);
        max.y = std::max(max.y, p.y);
        max.z = std::max(max.z, p.z);
    }

    Vec3 size() const { return max - min; }
    Vec3 center() const { return (min + max) * 0.5f; }
};

struct TriangleMesh {
    std::vector<Vec3> vertices;
    std::vector<std::array<uint32_t, 3>> faces;
};

} // namespace s3d
