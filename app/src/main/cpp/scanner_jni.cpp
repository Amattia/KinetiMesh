#include <jni.h>
#include <string>
#include <sstream>
#include <thread>
#include <android/log.h>

#include "blur_detector.h"
#include "dataset.h"
#include "pose_refiner.h"
#include "mvs_reconstructor.h"
#include "tsdf_mesher.h"
#include "mesh_print_prep.h"
#include "icp_aligner.h"
#include "turntable_tracker.h"

#define LOG_TAG "Scanner3DNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

std::string buildReportJson(
    bool success,
    const s3d::PrintPrepReport& rep,
    const s3d::PoseRefineStats& poseStats,
    const std::string& err
) {
    std::ostringstream oss;
    oss << "{"
        << "\"success\":" << (success ? "true" : "false") << ","
        << "\"vertexCount\":" << rep.vertexCount << ","
        << "\"triangleCount\":" << rep.triangleCount << ","
        << "\"sizeXmm\":" << rep.sizeXmm << ","
        << "\"sizeYmm\":" << rep.sizeYmm << ","
        << "\"sizeZmm\":" << rep.sizeZmm << ","
        << "\"isWatertight\":" << (rep.isWatertight ? "true" : "false") << ","
        << "\"isManifold\":" << (rep.isManifold ? "true" : "false") << ","
        << "\"openBoundaryEdges\":" << rep.openBoundaryEdges << ","
        << "\"matchedPairs\":" << poseStats.matchedPairs << ","
        << "\"finalReprojErrPx\":" << poseStats.finalMeanReprojErrPx << ","
        << "\"errorMessage\":\"" << err << "\""
        << "}";
    return oss.str();
}

} // namespace

extern "C" {

JNIEXPORT jdouble JNICALL
Java_com_kinetimesh_nativebridge_NativeScanner_nativeComputeSharpness(
    JNIEnv* env,
    jobject /*thiz*/,
    jobject lumaBuffer,
    jint width,
    jint height,
    jint rowStride
) {
    auto* ptr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(lumaBuffer));
    if (!ptr) return 0.0;
    return s3d::computeSharpnessScore(ptr, width, height, rowStride);
}

JNIEXPORT jdouble JNICALL
Java_com_kinetimesh_nativebridge_NativeScanner_nativeComputeBrightness(
    JNIEnv* env,
    jobject /*thiz*/,
    jobject lumaBuffer,
    jint width,
    jint height,
    jint rowStride
) {
    auto* ptr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(lumaBuffer));
    if (!ptr) return 128.0;
    return s3d::computeMeanBrightness(ptr, width, height, rowStride);
}

JNIEXPORT jboolean JNICALL
Java_com_kinetimesh_nativebridge_NativeScanner_nativeIsVulkanSupported(
    JNIEnv* /*env*/,
    jobject /*thiz*/
) {
    return s3d::isVulkanComputeAvailable() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jfloatArray JNICALL
Java_com_kinetimesh_nativebridge_NativeScanner_nativeEstimateTurntablePose(
    JNIEnv* env,
    jobject /*thiz*/,
    jobject lumaBuffer,
    jint width,
    jint height,
    jint rowStride,
    jfloat fx,
    jfloat fy,
    jfloat cx,
    jfloat cy,
    jfloat matRadiusMeters
) {
    jfloatArray out = env->NewFloatArray(15);
    float data[15] = {};

    auto* ptr = static_cast<const uint8_t*>(env->GetDirectBufferAddress(lumaBuffer));
    if (ptr) {
        s3d::Intrinsics intr{width, height, fx, fy, cx, cy};
        auto res = s3d::estimateTurntablePose(ptr, width, height, rowStride, intr, matRadiusMeters);
        data[0] = res.detected ? 1.0f : 0.0f;
        data[1] = static_cast<float>(res.markersFound);
        data[2] = res.angleDeg;
        for (int k = 0; k < 9; ++k) data[3 + k] = res.pose.R_cw.m[k];
        data[12] = res.pose.t_cw.x;
        data[13] = res.pose.t_cw.y;
        data[14] = res.pose.t_cw.z;
    }

    env->SetFloatArrayRegion(out, 0, 15, data);
    return out;
}

JNIEXPORT jstring JNICALL
Java_com_kinetimesh_nativebridge_NativeScanner_nativeReconstructToStl(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring jScanDir,
    jstring jOutputStlPath,
    jint qualityMode,
    jfloat scaleMultiplier,
    jboolean clipBasePlane,
    jfloat basePlaneY,
    jobject progressCallback
) {
    const char* cScanDir = env->GetStringUTFChars(jScanDir, nullptr);
    const char* cOutStl = env->GetStringUTFChars(jOutputStlPath, nullptr);
    std::string scanDir(cScanDir ? cScanDir : "");
    std::string outStl(cOutStl ? cOutStl : "");
    if (cScanDir) env->ReleaseStringUTFChars(jScanDir, cScanDir);
    if (cOutStl) env->ReleaseStringUTFChars(jOutputStlPath, cOutStl);

    jclass cbClass = nullptr;
    jmethodID cbMethod = nullptr;
    if (progressCallback != nullptr) {
        cbClass = env->GetObjectClass(progressCallback);
        cbMethod = env->GetMethodID(cbClass, "onProgress", "(IF)V");
    }

    const auto callerTid = std::this_thread::get_id();
    auto notify = [&](int stage, float p) {
        if (progressCallback && cbMethod && std::this_thread::get_id() == callerTid) {
            env->CallVoidMethod(progressCallback, cbMethod, stage, p);
        }
    };

    s3d::PrintPrepReport prepReport;
    s3d::PoseRefineStats poseStats;

    s3d::ScanDataset dataset;
    if (!dataset.loadFromDirectory(scanDir)) {
        LOGE("Failed to load scan dataset from %s", scanDir.c_str());
        return env->NewStringUTF(buildReportJson(false, prepReport, poseStats, "Dataset non trovato o vuoto").c_str());
    }

    LOGI("Loaded %zu frames from %s (center=%.3f,%.3f,%.3f r=%.3f baseY=%.3f hasBase=%d)",
         dataset.frames.size(), scanDir.c_str(),
         dataset.objectCenter.x, dataset.objectCenter.y, dataset.objectCenter.z,
         dataset.objectRadius, dataset.basePlaneY, dataset.hasBasePlane ? 1 : 0);

    if (dataset.refineBoundsFromCameraRays()) {
        LOGI("Auto-refined object bounds from camera rays: center=%.3f,%.3f,%.3f r=%.3f hasBase=%d",
             dataset.objectCenter.x, dataset.objectCenter.y, dataset.objectCenter.z,
             dataset.objectRadius, dataset.hasBasePlane ? 1 : 0);
    }

    // Stage 1: Pose Refinement
    // ARCore VIO poses in Free AR (autoBounds=true) are already tightly fused with IMU/Ceres;
    // pairwise 2D Harris refinement adds jitter and reduces MVS matches, so only run it for Turntable mode.
    notify(1, 0.0f);
    if (!dataset.autoBounds) {
        poseStats = s3d::refineCameraPoses(dataset, [&](float p) { notify(1, p); });
        LOGI("Pose refinement done: %d matches, err=%.2f->%.2f px",
             poseStats.matchedPairs, poseStats.initialMeanReprojErrPx, poseStats.finalMeanReprojErrPx);
    } else {
        notify(1, 1.0f);
        LOGI("Using calibrated ARCore VIO poses directly (Free AR autoBounds mode)");
    }

    // Stage 2: Dense Multi-View Stereo
    notify(2, 0.0f);
    s3d::MvsConfig mvsCfg;
    s3d::TsdfConfig tsdfCfg;
    if (qualityMode == 0) { // Fast
        mvsCfg.downsampleFactor = 2;
        mvsCfg.numDepthPlanes = 40;
        mvsCfg.neighborViews = 3;
        tsdfCfg.gridDim = 65;
    } else if (qualityMode == 2) { // Ultra
        mvsCfg.downsampleFactor = 1;
        mvsCfg.numDepthPlanes = 72;
        mvsCfg.neighborViews = 5;
        tsdfCfg.gridDim = 129;
    } else { // High (default)
        mvsCfg.downsampleFactor = 2;
        mvsCfg.numDepthPlanes = 56;
        mvsCfg.neighborViews = 4;
        tsdfCfg.gridDim = 129;
    }
    tsdfCfg.downsampleFactor = mvsCfg.downsampleFactor;

    auto depthMaps = s3d::reconstructMvsDepthMaps(dataset, mvsCfg, [&](float p) { notify(2, p); });

    // Stage 3: TSDF Fusion & Marching Cubes
    notify(3, 0.0f);
    auto mesh = s3d::fuseAndExtractMesh(dataset, depthMaps, tsdfCfg, [&](float p) { notify(3, p); });
    if (mesh.faces.empty()) {
        LOGE("Marching Cubes produced empty mesh");
        return env->NewStringUTF(buildReportJson(false, prepReport, poseStats, "Superficie 3D insufficiente: riprova con piu luce e dettagli").c_str());
    }

    // Stage 4: Watertight Print Prep & STL Export
    notify(4, 0.2f);
    s3d::PrintPrepConfig prepCfg;
    prepCfg.clipBasePlane = (clipBasePlane == JNI_TRUE) && dataset.hasBasePlane;
    prepCfg.basePlaneY = dataset.hasBasePlane ? dataset.basePlaneY : basePlaneY;
    prepCfg.scaleMultiplier = scaleMultiplier;
    prepCfg.taubinIterations = 4;

    prepReport = s3d::prepareMeshFor3DPrinting(mesh, prepCfg);
    notify(4, 0.8f);

    // Append exact world-space origin & scale to scan_meta.txt so colored .3mf export aligns to 0.00 mm
    {
        FILE* mf = std::fopen((scanDir + "/scan_meta.txt").c_str(), "a");
        if (mf) {
            std::fprintf(mf, "\nmesh_world_origin %.6f %.6f %.6f %.4f\n",
                         prepReport.worldOriginX, prepReport.worldOriginY,
                         prepReport.worldOriginZ, prepReport.appliedScaleMm);
            std::fclose(mf);
        }
    }

    if (!s3d::writeBinaryStl(mesh, outStl)) {
        LOGE("Failed to write STL to %s", outStl.c_str());
        return env->NewStringUTF(buildReportJson(false, prepReport, poseStats, "Impossibile scrivere il file STL").c_str());
    }

    notify(4, 1.0f);
    LOGI("Exported STL (%d tris, %.1fx%.1fx%.1f mm, watertight=%d)",
         prepReport.triangleCount, prepReport.sizeXmm, prepReport.sizeYmm, prepReport.sizeZmm,
         prepReport.isWatertight ? 1 : 0);

    return env->NewStringUTF(buildReportJson(true, prepReport, poseStats, "").c_str());
}

JNIEXPORT jstring JNICALL
Java_com_kinetimesh_nativebridge_NativeScanner_nativeEditStl(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring jInputStlPath,
    jstring jOutputStlPath,
    jfloat scaleMultiplier,
    jfloat trimBottomMm,
    jfloat decimateCellMm
) {
    const char* cIn = env->GetStringUTFChars(jInputStlPath, nullptr);
    const char* cOut = env->GetStringUTFChars(jOutputStlPath, nullptr);
    std::string inPath(cIn ? cIn : "");
    std::string outPath(cOut ? cOut : "");
    if (cIn) env->ReleaseStringUTFChars(jInputStlPath, cIn);
    if (cOut) env->ReleaseStringUTFChars(jOutputStlPath, cOut);

    s3d::PoseRefineStats emptyPose;
    auto rep = s3d::editExistingStl(inPath, outPath, scaleMultiplier, trimBottomMm, decimateCellMm);
    bool ok = rep.triangleCount > 0;
    return env->NewStringUTF(buildReportJson(ok, rep, emptyPose, ok ? "" : "Impossibile modificare STL").c_str());
}

JNIEXPORT jstring JNICALL
Java_com_kinetimesh_nativebridge_NativeScanner_nativeMergeStlsIcp(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring jStlAPath,
    jstring jStlBPath,
    jstring jOutputStlPath
) {
    const char* cA = env->GetStringUTFChars(jStlAPath, nullptr);
    const char* cB = env->GetStringUTFChars(jStlBPath, nullptr);
    const char* cOut = env->GetStringUTFChars(jOutputStlPath, nullptr);
    std::string pathA(cA ? cA : "");
    std::string pathB(cB ? cB : "");
    std::string outPath(cOut ? cOut : "");
    if (cA) env->ReleaseStringUTFChars(jStlAPath, cA);
    if (cB) env->ReleaseStringUTFChars(jStlBPath, cB);
    if (cOut) env->ReleaseStringUTFChars(jOutputStlPath, cOut);

    s3d::PoseRefineStats emptyPose;
    auto rep = s3d::mergeTwoStlWithIcp(pathA, pathB, outPath);
    bool ok = rep.triangleCount > 0;
    return env->NewStringUTF(buildReportJson(ok, rep, emptyPose, ok ? "" : "Fusione ICP fallita").c_str());
}

JNIEXPORT jstring JNICALL
Java_com_kinetimesh_nativebridge_NativeScanner_nativeHollowStl(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring jInputStlPath,
    jstring jOutputStlPath,
    jfloat wallThicknessMm
) {
    const char* cIn = env->GetStringUTFChars(jInputStlPath, nullptr);
    const char* cOut = env->GetStringUTFChars(jOutputStlPath, nullptr);
    std::string inPath(cIn ? cIn : "");
    std::string outPath(cOut ? cOut : "");
    if (cIn) env->ReleaseStringUTFChars(jInputStlPath, cIn);
    if (cOut) env->ReleaseStringUTFChars(jOutputStlPath, cOut);

    s3d::PoseRefineStats emptyPose;
    auto rep = s3d::hollowStlForResin(inPath, outPath, wallThicknessMm);
    bool ok = rep.triangleCount > 0;
    return env->NewStringUTF(buildReportJson(ok, rep, emptyPose, ok ? "" : "Svuotamento SLA fallito").c_str());
}

} // extern "C"
