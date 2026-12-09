# KinetiMesh — Offline 3D Scanner for Android & 3D Printing

**KinetiMesh** (`com.kinetimesh`) is a 100% offline Android 3D scanning application built with **Kotlin / Jetpack Compose**, **ARCore**, **CameraX**, and a **C++17 NDK + Vulkan Compute** reconstruction engine. It turns real-world objects into **watertight `.stl` and `.3mf` models** ready for FDM and SLA/MSLA 3D printing.

## Key Features
- **Two Capture Modes:**
  - **Turntable Mode:** Keep your phone/tablet stationary on a stand and rotate the object on an A4 calibration mat (exportable directly as a 1:1 scale PDF from the app). Includes Camera2 intrinsic scaling, **AE Exposure Lock**, and optional **BLE Motorized Turntable** control.
  - **Free AR Mode:** Walk 360° around larger objects with ARCore 6-DoF tracking, depth prior, and a 36-sector spherical coverage dome.
- **100% Offline C++17 & Vulkan Compute Pipeline:**
  - Real-time Laplacian sharpness & brightness/exposure monitoring.
  - Guided ZNCC corner matching + Gauss-Newton pose refinement.
  - **Vulkan Compute (`mvs_planesweep.comp` SPIR-V)** Plane-Sweep Multi-View Stereo with ARCore `DEPTH16` / `RAW_DEPTH` prior support and multi-threaded CPU fallback.
  - Multi-threaded **TSDF** volumetric fusion + **Marching Cubes** mesh extraction.
  - Automatic support-plane clipping, largest component filtering, watertight boundary hole-filling, and volume-preserving Taubin smoothing.
- **3D Print Preparation & Viewer (`OpenGL ES 3.0`):**
  - 10 mm build-plate grid (`Z = 0`), wireframe mode, and double-tap view reset.
  - **3D Caliper:** Tap any two points on the mesh to measure exact distance in millimeters.
  - **Printer Volume Profiles:** Visual build-volume bounding box (Bambu A1/P1S, Prusa MK4, Ender 3) with fit verification.
  - **Pre-Print Tools:** Uniform scale, base trim (mm), voxel decimation, **SLA Resin Hollowing** (with 4 mm bottom drain hole), and **2-Pass ICP Fusion** to merge upright + upside-down scans.
  - **STL & Colored 3MF Export:** Standard binary `.stl` and `.3mf` (with per-vertex RGB color groups when color frames are captured).
- **Multilingual UI:** English (`en`), Italian (`it`), French (`fr`), Spanish (`es`), and German (`de`).

## Build Requirements
- Android Studio / JDK 17+
- Android SDK 34, NDK `30.0.16248370`, CMake `3.22.1`
- Build debug APK & run unit tests:
  ```powershell
  .\gradlew.bat assembleDebug testDebugUnitTest
  ```

## Optional BLE Motorized Turntable (ESP32 or Raspberry Pi 3 B+)
- **ESP32:** Flash [firmware/esp32_turntable/esp32_turntable.ino](firmware/esp32_turntable/esp32_turntable.ino) to an ESP32 connected to a stepper driver.
- **Raspberry Pi 3 Model B+:** Install [firmware/rpi_turntable/requirements.txt](firmware/rpi_turntable/requirements.txt) (`pip3 install -r requirements.txt`) and run `sudo python3 firmware/rpi_turntable/turntable_ble.py` with a 28BYJ-48 + ULN2003 wired to `GPIO 17, 27, 22, 23`.

KinetiMesh connects over Nordic UART BLE (`6E400001-B5A3-F393-E0A9-E50E24DCCA9E`) and sends `STEP 10\n` after each captured sector.
