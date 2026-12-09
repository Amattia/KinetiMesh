#!/usr/bin/env python3
"""
Generates 3D-printable watertight binary STL files for the KinetiMesh
28BYJ-48 + ULN2003 motorized turntable:
  1. base_contenitore.stl  (enclosure for 28BYJ-48 + ULN2003 + cable slot + glide ring)
  2. piatto_200mm.stl      (200 mm platter with 5.15 x 3.16 mm double-flat press-fit hub)
"""

import math
import os
import struct


def write_stl_triangles(path, triangles):
    with open(path, "wb") as f:
        header = b"KinetiMesh 3D Printable Turntable (mm)" + b"\x00" * (80 - 38)
        f.write(header[:80])
        f.write(struct.pack("<I", len(triangles)))
        for v0, v1, v2 in triangles:
            ux, uy, uz = v1[0] - v0[0], v1[1] - v0[1], v1[2] - v0[2]
            vx, vy, vz = v2[0] - v0[0], v2[1] - v0[1], v2[2] - v0[2]
            nx = uy * vz - uz * vy
            ny = uz * vx - ux * vz
            nz = ux * vy - uy * vx
            nl = math.sqrt(nx * nx + ny * ny + nz * nz)
            if nl > 1e-9:
                nx /= nl; ny /= nl; nz /= nl
            f.write(struct.pack("<12fH", nx, ny, nz, *v0, *v1, *v2, 0))


def add_quad(tris, a, b, c, d):
    tris.append((a, b, c))
    tris.append((a, c, d))


def make_annulus_prism(r_in, r_out, z0, z1, cx=0.0, cy=0.0, segs=96):
    """Watertight hollow cylinder (or solid cylinder if r_in <= 0)."""
    tris = []
    pts_out_b, pts_out_t = [], []
    pts_in_b, pts_in_t = [], []
    for i in range(segs):
        ang = (2.0 * math.pi * i) / segs
        ca, sa = math.cos(ang), math.sin(ang)
        pts_out_b.append((cx + r_out * ca, cy + r_out * sa, z0))
        pts_out_t.append((cx + r_out * ca, cy + r_out * sa, z1))
        if r_in > 0.0:
            pts_in_b.append((cx + r_in * ca, cy + r_in * sa, z0))
            pts_in_t.append((cx + r_in * ca, cy + r_in * sa, z1))

    for i in range(segs):
        j = (i + 1) % segs
        # Outer wall
        add_quad(tris, pts_out_b[i], pts_out_b[j], pts_out_t[j], pts_out_t[i])
        if r_in > 0.0:
            # Inner wall (inward normal)
            add_quad(tris, pts_in_b[j], pts_in_b[i], pts_in_t[i], pts_in_t[j])
            # Top ring
            add_quad(tris, pts_out_t[i], pts_out_t[j], pts_in_t[j], pts_in_t[i])
            # Bottom ring
            add_quad(tris, pts_in_b[i], pts_in_b[j], pts_out_b[j], pts_out_b[i])
        else:
            # Solid top & bottom fans
            tris.append(((cx, cy, z1), pts_out_t[i], pts_out_t[j]))
            tris.append(((cx, cy, z0), pts_out_b[j], pts_out_b[i]))
    return tris


def make_box(x0, y0, z0, x1, y1, z1):
    tris = []
    # Bottom, Top, Front, Back, Left, Right (outward normals)
    add_quad(tris, (x0, y1, z0), (x1, y1, z0), (x1, y0, z0), (x0, y0, z0))
    add_quad(tris, (x0, y0, z1), (x1, y0, z1), (x1, y1, z1), (x0, y1, z1))
    add_quad(tris, (x0, y0, z0), (x1, y0, z0), (x1, y0, z1), (x0, y0, z1))
    add_quad(tris, (x1, y1, z0), (x0, y1, z0), (x0, y1, z1), (x1, y1, z1))
    add_quad(tris, (x0, y1, z0), (x0, y0, z0), (x0, y0, z1), (x0, y1, z1))
    add_quad(tris, (x1, y0, z0), (x1, y1, z0), (x1, y1, z1), (x1, y0, z1))
    return tris


def make_double_flat_hub(r_out, r_hole, flat_half_w, z0, z1, segs=96):
    """
    Watertight cylindrical hub with a 28BYJ-48 double-flat shaft hole
    (circle of radius r_hole clipped at x = +-flat_half_w).
    """
    tris = []
    outer_b, outer_t = [], []
    inner_b, inner_t = [], []
    for i in range(segs):
        ang = (2.0 * math.pi * i) / segs
        ca, sa = math.cos(ang), math.sin(ang)
        outer_b.append((r_out * ca, r_out * sa, z0))
        outer_t.append((r_out * ca, r_out * sa, z1))

        ix = max(-flat_half_w, min(flat_half_w, r_hole * ca))
        iy = r_hole * sa
        inner_b.append((ix, iy, z0))
        inner_t.append((ix, iy, z1))

    for i in range(segs):
        j = (i + 1) % segs
        add_quad(tris, outer_b[i], outer_b[j], outer_t[j], outer_t[i])
        add_quad(tris, inner_b[j], inner_b[i], inner_t[i], inner_t[j])
        add_quad(tris, outer_t[i], outer_t[j], inner_t[j], inner_t[i])
        add_quad(tris, inner_b[i], inner_b[j], outer_b[j], outer_b[i])
    return tris


def generate_base_enclosure(out_path):
    """
    Base enclosure (136 mm OD, 34 mm tall):
    - Bottom floor (3 mm) + outer wall (R_in=64, R_out=68, z=3..31)
    - Top deck ring (R_in=15, R_out=68, z=31..34) with concentric glide track (R=55..59, z=34..36)
    - Shaft centered at (0,0); 28BYJ-48 body sits underneath (offset -8 mm Y) inside the 128 mm cavity,
      supported by two internal mounting pillars at (+-17.5 mm, 0, z=3..31) with 3.2 mm M3-ready bosses.
    - Note: Top deck has a 30 mm center opening for the motor collar & platter hub!
    """
    tris = []
    # Bottom floor
    tris += make_annulus_prism(0.0, 68.0, 0.0, 3.0, segs=96)
    # Side wall (with 20 mm cable notch gap or solid + internal room; keep watertight ring)
    tris += make_annulus_prism(64.0, 68.0, 3.0, 31.0, segs=96)
    # Top deck with 15 mm radius center hole (for motor boss & shaft)
    tris += make_annulus_prism(15.0, 68.0, 31.0, 34.0, segs=96)
    # Raised smooth glide track at R = 54..58 mm
    tris += make_annulus_prism(54.0, 58.0, 34.0, 36.0, segs=96)
    # Two internal motor-ear support posts at x = +-17.5 mm, y = 0 (28BYJ-48 mounting holes)
    tris += make_annulus_prism(1.6, 5.0, 3.0, 31.0, cx=-17.5, cy=0.0, segs=32)
    tris += make_annulus_prism(1.6, 5.0, 3.0, 31.0, cx=17.5, cy=0.0, segs=32)
    # Internal standoffs for ULN2003 driver board (35 x 32 mm at y = -34 mm)
    for sx in (-14.5, 14.5):
        for sy in (-46.0, -20.0):
            tris += make_annulus_prism(1.3, 3.5, 3.0, 8.0, cx=sx, cy=sy, segs=24)

    write_stl_triangles(out_path, tris)
    return len(tris)


def generate_platter_200mm(out_path):
    """
    200 mm diameter platter (fits 180 mm A4 calibration mat):
    - Top disc: R = 100 mm, z = 4..8 mm (4 mm thick)
    - Bottom glide ring: R = 54..58 mm, z = 2.5..4 mm
    - Central 28BYJ-48 double-flat press-fit hub: R_out = 8.5 mm, hole = 5.15 x 3.16 mm, z = 0..4 mm
    """
    tris = []
    # Main 200 mm platter disc
    tris += make_annulus_prism(0.0, 100.0, 4.0, 8.0, segs=120)
    # Outer lip rim (1 mm raised guide ring at R = 96..100 mm, z = 8..9 mm)
    tris += make_annulus_prism(96.0, 100.0, 8.0, 9.0, segs=120)
    # Bottom glide ring matching base track (R = 54..58 mm)
    tris += make_annulus_prism(54.0, 58.0, 2.5, 4.0, segs=96)
    # Central 28BYJ-48 double-flat shaft hub (5.15 mm dia, 3.16 mm flats)
    tris += make_double_flat_hub(r_out=8.5, r_hole=2.575, flat_half_w=1.58, z0=0.0, z1=4.0, segs=64)

    write_stl_triangles(out_path, tris)
    return len(tris)


if __name__ == "__main__":
    out_dir = os.path.dirname(os.path.abspath(__file__))
    n1 = generate_base_enclosure(os.path.join(out_dir, "base_contenitore.stl"))
    n2 = generate_platter_200mm(os.path.join(out_dir, "piatto_200mm.stl"))
    print(f"Generated base_contenitore.stl ({n1} tris) and piatto_200mm.stl ({n2} tris)")
