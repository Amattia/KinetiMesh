cmake_minimum_required(VERSION 3.22.1)
project(scanner3d_native LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(scanner3d_native SHARED
    math3d.h
    dataset.h
    dataset.cpp
    blur_detector.h
    blur_detector.cpp
    pose_refiner.h
    pose_refiner.cpp
    mvs_reconstructor.h
    mvs_reconstructor.cpp
    vulkan_mvs.h
    vulkan_mvs.cpp
    tsdf_mesher.h
    tsdf_mesher.cpp
    mesh_print_prep.h
    mesh_print_prep.cpp
    icp_aligner.h
    icp_aligner.cpp
    turntable_tracker.h
    turntable_tracker.cpp
    scanner_jni.cpp
)

target_include_directories(scanner3d_native PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})

find_library(log-lib log)
find_library(android-lib android)

# Optional Vulkan linkage for GPU compute path
find_library(vulkan-lib vulkan)

target_link_libraries(scanner3d_native
    ${log-lib}
    ${android-lib}
)

if(vulkan-lib)
    target_compile_definitions(scanner3d_native PRIVATE HAS_VULKAN=1)
    target_link_libraries(scanner3d_native ${vulkan-lib})
endif()
