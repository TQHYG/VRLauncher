#include <jni.h>
#include <android/log.h>
#include <GLES3/gl3.h>
#include <time.h>
#include <cstdint>
#include <cstring>
#include <cmath>

#include "cardboard.h"

#define LOG_TAG "VRLauncherCardboard"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr int64_t kPredictionTimeWithoutVsyncNanos = 50000000LL; // 50 ms

JavaVM* g_vm = nullptr;

struct CardboardContext {
    CardboardHeadTracker* head_tracker = nullptr;
    CardboardLensDistortion* lens_distortion = nullptr;
    CardboardDistortionRenderer* distortion_renderer = nullptr;
    int screen_width = 0;
    int screen_height = 0;
    int last_params_changed_count = -1;
    bool distortion_dirty = true;
};

int64_t GetBootTimeNanos() {
    struct timespec ts {};
    clock_gettime(CLOCK_BOOTTIME, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + static_cast<int64_t>(ts.tv_nsec);
}

void UpdateDistortionIfNeeded(CardboardContext* ctx) {
    if (!ctx || ctx->screen_width <= 0 || ctx->screen_height <= 0) {
        return;
    }

    int changed_count = CardboardQrCode_getDeviceParamsChangedCount();
    if (!ctx->distortion_dirty && changed_count == ctx->last_params_changed_count && ctx->lens_distortion != nullptr) {
        return;
    }

    uint8_t* encoded_params = nullptr;
    int size = 0;
    bool should_destroy_params = false;

    CardboardQrCode_getSavedDeviceParams(&encoded_params, &size);
    if (encoded_params != nullptr && size > 0) {
        should_destroy_params = true;
    } else {
        // Fallback to built-in Cardboard V1 device profile so VR renders immediately out of the box.
        CardboardQrCode_getCardboardV1DeviceParams(&encoded_params, &size);
        should_destroy_params = false;
    }

    if (ctx->lens_distortion != nullptr) {
        CardboardLensDistortion_destroy(ctx->lens_distortion);
        ctx->lens_distortion = nullptr;
    }

    if (encoded_params != nullptr && size > 0) {
        ctx->lens_distortion = CardboardLensDistortion_create(
            encoded_params, size, ctx->screen_width, ctx->screen_height);
        if (should_destroy_params) {
            CardboardQrCode_destroy(encoded_params);
        }
    }

    if (ctx->distortion_renderer == nullptr) {
        CardboardOpenGlEsDistortionRendererConfig config {};
        config.texture_type = kGlTexture2D;
        ctx->distortion_renderer = CardboardOpenGlEs3DistortionRenderer_create(&config);
    }

    if (ctx->lens_distortion != nullptr && ctx->distortion_renderer != nullptr) {
        CardboardMesh left_mesh {};
        CardboardMesh right_mesh {};
        CardboardLensDistortion_getDistortionMesh(ctx->lens_distortion, kLeft, &left_mesh);
        CardboardLensDistortion_getDistortionMesh(ctx->lens_distortion, kRight, &right_mesh);
        CardboardDistortionRenderer_setMesh(ctx->distortion_renderer, &left_mesh, kLeft);
        CardboardDistortionRenderer_setMesh(ctx->distortion_renderer, &right_mesh, kRight);
        LOGI("Updated Cardboard distortion meshes for %dx%d (paramsCount=%d)",
             ctx->screen_width, ctx->screen_height, changed_count);
    }

    ctx->last_params_changed_count = changed_count;
    ctx->distortion_dirty = false;
}

} // namespace

extern "C" {

JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    g_vm = vm;
    return JNI_VERSION_1_6;
}

JNIEXPORT jlong JNICALL
Java_com_tqhyg_vrlauncher_vr_CardboardNative_nativeCreate(
    JNIEnv* env, jobject /*thiz*/, jobject activity_context) {
    if (g_vm == nullptr) {
        env->GetJavaVM(&g_vm);
    }
    Cardboard_initializeAndroid(g_vm, activity_context);
    auto* ctx = new CardboardContext();
    ctx->head_tracker = CardboardHeadTracker_create();
    if (ctx->head_tracker != nullptr) {
        CardboardHeadTracker_setLowPassFilter(ctx->head_tracker, 30);
    }
    LOGI("CardboardContext created");
    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT void JNICALL
Java_com_tqhyg_vrlauncher_vr_CardboardNative_nativeDestroy(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    auto* ctx = reinterpret_cast<CardboardContext*>(handle);
    if (!ctx) return;
    if (ctx->distortion_renderer) {
        CardboardDistortionRenderer_destroy(ctx->distortion_renderer);
    }
    if (ctx->lens_distortion) {
        CardboardLensDistortion_destroy(ctx->lens_distortion);
    }
    if (ctx->head_tracker) {
        CardboardHeadTracker_destroy(ctx->head_tracker);
    }
    delete ctx;
    LOGI("CardboardContext destroyed");
}

JNIEXPORT void JNICALL
Java_com_tqhyg_vrlauncher_vr_CardboardNative_nativeOnSurfaceChanged(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle, jint width, jint height) {
    auto* ctx = reinterpret_cast<CardboardContext*>(handle);
    if (!ctx) return;
    ctx->screen_width = width;
    ctx->screen_height = height;
    ctx->distortion_dirty = true;
    UpdateDistortionIfNeeded(ctx);
}

JNIEXPORT void JNICALL
Java_com_tqhyg_vrlauncher_vr_CardboardNative_nativePause(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    auto* ctx = reinterpret_cast<CardboardContext*>(handle);
    if (ctx && ctx->head_tracker) {
        CardboardHeadTracker_pause(ctx->head_tracker);
    }
}

JNIEXPORT void JNICALL
Java_com_tqhyg_vrlauncher_vr_CardboardNative_nativeResume(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    auto* ctx = reinterpret_cast<CardboardContext*>(handle);
    if (ctx && ctx->head_tracker) {
        CardboardHeadTracker_resume(ctx->head_tracker);
        ctx->distortion_dirty = true;
    }
}

JNIEXPORT void JNICALL
Java_com_tqhyg_vrlauncher_vr_CardboardNative_nativeRecenter(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    auto* ctx = reinterpret_cast<CardboardContext*>(handle);
    if (ctx && ctx->head_tracker) {
        CardboardHeadTracker_recenter(ctx->head_tracker);
        LOGI("CardboardHeadTracker recentered");
    }
}

JNIEXPORT void JNICALL
Java_com_tqhyg_vrlauncher_vr_CardboardNative_nativeScanQrCode(
    JNIEnv* /*env*/, jobject /*thiz*/) {
    CardboardQrCode_scanQrCodeAndSaveDeviceParams();
}

JNIEXPORT jboolean JNICALL
Java_com_tqhyg_vrlauncher_vr_CardboardNative_nativeGetHeadPose(
    JNIEnv* env, jobject /*thiz*/, jlong handle, jfloatArray out_position_3, jfloatArray out_quat_4) {
    auto* ctx = reinterpret_cast<CardboardContext*>(handle);
    if (!ctx || !ctx->head_tracker) return JNI_FALSE;

    float pos[3] = {0.f, 0.f, 0.f};
    float quat[4] = {0.f, 0.f, 0.f, 1.f};
    int64_t timestamp = GetBootTimeNanos() + kPredictionTimeWithoutVsyncNanos;
    CardboardHeadTracker_getPose(ctx->head_tracker, timestamp, kLandscapeLeft, pos, quat);

    env->SetFloatArrayRegion(out_position_3, 0, 3, pos);
    env->SetFloatArrayRegion(out_quat_4, 0, 4, quat);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_tqhyg_vrlauncher_vr_CardboardNative_nativeGetEyeMatrices(
    JNIEnv* env, jobject /*thiz*/, jlong handle, jint eye,
    jfloat z_near, jfloat z_far,
    jfloatArray out_eye_from_head_16, jfloatArray out_projection_16) {
    auto* ctx = reinterpret_cast<CardboardContext*>(handle);
    if (!ctx) return JNI_FALSE;
    UpdateDistortionIfNeeded(ctx);
    if (!ctx->lens_distortion) return JNI_FALSE;

    CardboardEye cb_eye = (eye == 0) ? kLeft : kRight;
    float eye_from_head[16];
    float proj[16];
    CardboardLensDistortion_getEyeFromHeadMatrix(ctx->lens_distortion, cb_eye, eye_from_head);
    CardboardLensDistortion_getProjectionMatrix(ctx->lens_distortion, cb_eye, z_near, z_far, proj);

    env->SetFloatArrayRegion(out_eye_from_head_16, 0, 16, eye_from_head);
    env->SetFloatArrayRegion(out_projection_16, 0, 16, proj);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_tqhyg_vrlauncher_vr_CardboardNative_nativeRenderEyeToDisplay(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle, jint left_tex_id, jint right_tex_id) {
    auto* ctx = reinterpret_cast<CardboardContext*>(handle);
    if (!ctx) return;
    UpdateDistortionIfNeeded(ctx);
    if (!ctx->distortion_renderer) return;

    CardboardEyeTextureDescription left_eye {};
    left_eye.texture = static_cast<uint64_t>(left_tex_id);
    left_eye.left_u = 0.0f;
    left_eye.right_u = 1.0f;
    left_eye.top_v = 1.0f;
    left_eye.bottom_v = 0.0f;

    CardboardEyeTextureDescription right_eye {};
    right_eye.texture = static_cast<uint64_t>(right_tex_id);
    right_eye.left_u = 0.0f;
    right_eye.right_u = 1.0f;
    right_eye.top_v = 1.0f;
    right_eye.bottom_v = 0.0f;

    CardboardDistortionRenderer_renderEyeToDisplay(
        ctx->distortion_renderer,
        /*target=*/0,
        /*x=*/0,
        /*y=*/0,
        ctx->screen_width,
        ctx->screen_height,
        &left_eye,
        &right_eye);
}

} // extern "C"

extern "C" JNIEXPORT void JNICALL
Java_com_tqhyg_vrlauncher_vr_CardboardNative_nativeScanQrCodeStatic(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    CardboardQrCode_scanQrCodeAndSaveDeviceParams();
}
