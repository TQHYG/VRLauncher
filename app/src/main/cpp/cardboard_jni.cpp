#include <jni.h>
#include <android/log.h>
#include <GLES3/gl3.h>
#include <time.h>
#include <cstdint>
#include <cstring>
#include <cmath>
#include <vector>
#include <algorithm>

#include "cardboard.h"

#define LOG_TAG "VRLauncherCardboard"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

JavaVM* g_vm = nullptr;

struct CustomOpticsConfig {
    bool use_custom = false;
    float ipd_mm = 63.0f;
    float screen_to_lens_mm = 42.0f;
    float k1 = 0.34f;
    float k2 = 0.15f;
    float vertical_offset_mm = 0.0f;
    float viewport_scale = 1.0f;
    float ydpi = 440.0f;
};

struct CardboardContext {
    CardboardHeadTracker* head_tracker = nullptr;
    CardboardLensDistortion* lens_distortion = nullptr;
    CardboardDistortionRenderer* distortion_renderer = nullptr;
    int screen_width = 0;
    int screen_height = 0;
    int last_params_changed_count = -1;
    bool distortion_dirty = true;
    int64_t prediction_time_ns = 16000000LL; // Adapted dynamically to display refresh rate
    int last_lpf_cutoff_hz = 28;
    CustomOpticsConfig optics {};
};

int64_t GetBootTimeNanos() {
    struct timespec ts {};
    clock_gettime(CLOCK_BOOTTIME, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + static_cast<int64_t>(ts.tv_nsec);
}

void AppendVarint(std::vector<uint8_t>& out, uint32_t v) {
    while (v >= 0x80) {
        out.push_back(static_cast<uint8_t>((v & 0x7F) | 0x80));
        v >>= 7;
    }
    out.push_back(static_cast<uint8_t>(v));
}

void AppendFloat32(std::vector<uint8_t>& out, float f) {
    uint8_t bytes[4];
    std::memcpy(bytes, &f, 4);
    out.insert(out.end(), bytes, bytes + 4);
}

void AppendStringField(std::vector<uint8_t>& out, uint32_t field_num, const char* str) {
    uint32_t len = static_cast<uint32_t>(std::strlen(str));
    AppendVarint(out, (field_num << 3) | 2u);
    AppendVarint(out, len);
    out.insert(out.end(), reinterpret_cast<const uint8_t*>(str), reinterpret_cast<const uint8_t*>(str) + len);
}

void AppendFloatField(std::vector<uint8_t>& out, uint32_t field_num, float v) {
    AppendVarint(out, (field_num << 3) | 5u);
    AppendFloat32(out, v);
}

void AppendPackedFloats(std::vector<uint8_t>& out, uint32_t field_num, const float* vals, size_t count) {
    AppendVarint(out, (field_num << 3) | 2u);
    AppendVarint(out, static_cast<uint32_t>(count * 4));
    for (size_t i = 0; i < count; ++i) {
        AppendFloat32(out, vals[i]);
    }
}

void AppendVarintField(std::vector<uint8_t>& out, uint32_t field_num, uint32_t v) {
    AppendVarint(out, (field_num << 3) | 0u);
    AppendVarint(out, v);
}

/**
 * Encodes a standard Google Cardboard DeviceParams protobuf (cardboard_device.proto)
 * from user-calibrated optical parameters.
 */
std::vector<uint8_t> EncodeCustomDeviceParams(const CustomOpticsConfig& opt) {
    std::vector<uint8_t> buf;
    buf.reserve(96);
    AppendStringField(buf, 1, "VRLauncher");
    AppendStringField(buf, 2, "CustomHeadset");
    AppendFloatField(buf, 3, std::clamp(opt.screen_to_lens_mm, 30.0f, 65.0f) * 0.001f);
    AppendFloatField(buf, 4, std::clamp(opt.ipd_mm, 55.0f, 75.0f) * 0.001f);
    const float fov[4] = {50.0f, 50.0f, 50.0f, 50.0f};
    AppendPackedFloats(buf, 5, fov, 4);
    AppendFloatField(buf, 6, 0.035f);
    const float dist[2] = {std::clamp(opt.k1, 0.0f, 0.80f), std::clamp(opt.k2, 0.0f, 0.80f)};
    AppendPackedFloats(buf, 7, dist, 2);
    // Field 11: vertical_alignment = CENTER (1) so vertical_offset_mm shifts cleanly from true center
    AppendVarintField(buf, 11, 1u);
    return buf;
}

void UpdateDistortionIfNeeded(CardboardContext* ctx) {
    if (!ctx || ctx->screen_width <= 0 || ctx->screen_height <= 0) {
        return;
    }

    int changed_count = CardboardQrCode_getDeviceParamsChangedCount();
    if (!ctx->distortion_dirty &&
        (ctx->optics.use_custom || changed_count == ctx->last_params_changed_count) &&
        ctx->lens_distortion != nullptr) {
        return;
    }

    if (ctx->lens_distortion != nullptr) {
        CardboardLensDistortion_destroy(ctx->lens_distortion);
        ctx->lens_distortion = nullptr;
    }

    if (ctx->optics.use_custom) {
        std::vector<uint8_t> custom_proto = EncodeCustomDeviceParams(ctx->optics);
        ctx->lens_distortion = CardboardLensDistortion_create(
            custom_proto.data(),
            static_cast<int>(custom_proto.size()),
            ctx->screen_width,
            ctx->screen_height);
        LOGI("Built custom Cardboard optics: IPD=%.1fmm, S2L=%.1fmm, k1=%.2f, k2=%.2f",
             ctx->optics.ipd_mm, ctx->optics.screen_to_lens_mm, ctx->optics.k1, ctx->optics.k2);
    } else {
        uint8_t* encoded_params = nullptr;
        int size = 0;
        bool should_destroy_params = false;

        CardboardQrCode_getSavedDeviceParams(&encoded_params, &size);
        if (encoded_params != nullptr && size > 0) {
            should_destroy_params = true;
        } else {
            CardboardQrCode_getCardboardV1DeviceParams(&encoded_params, &size);
            should_destroy_params = false;
        }

        if (encoded_params != nullptr && size > 0) {
            ctx->lens_distortion = CardboardLensDistortion_create(
                encoded_params, size, ctx->screen_width, ctx->screen_height);
            if (should_destroy_params) {
                CardboardQrCode_destroy(encoded_params);
            }
        }
        LOGI("Updated Cardboard QR/default distortion meshes for %dx%d (paramsCount=%d)",
             ctx->screen_width, ctx->screen_height, changed_count);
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
        CardboardHeadTracker_setLowPassFilter(ctx->head_tracker, ctx->last_lpf_cutoff_hz);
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
Java_com_tqhyg_vrlauncher_vr_CardboardNative_nativeSetDisplayRefreshRate(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle, jfloat refresh_rate_hz) {
    auto* ctx = reinterpret_cast<CardboardContext*>(handle);
    if (!ctx) return;
    const float hz = std::clamp(refresh_rate_hz, 30.0f, 240.0f);
    // High-refresh prediction window: ~1.55x frame period (e.g. ~12.9ms @120Hz, ~17.2ms @90Hz, ~25.8ms @60Hz)
    // Avoids the old 50ms overshoot that amplified MEMS gyro noise into micro-jitter on 90/120Hz OLEDs.
    const double frame_ns = 1000000000.0 / static_cast<double>(hz);
    ctx->prediction_time_ns = std::clamp<int64_t>(
        static_cast<int64_t>(std::llround(frame_ns * 1.55)),
        INT64_C(11000000),
        INT64_C(32000000));

    // Match low-pass filter cutoff to refresh rate (20Hz @60Hz, 25Hz @90Hz, 34Hz @120Hz, capped at 38Hz)
    const int cutoff_hz = std::clamp(static_cast<int>(std::lround(hz * 0.28f)), 20, 38);
    if (ctx->head_tracker != nullptr && cutoff_hz != ctx->last_lpf_cutoff_hz) {
        ctx->last_lpf_cutoff_hz = cutoff_hz;
        CardboardHeadTracker_setLowPassFilter(ctx->head_tracker, cutoff_hz);
    }
    LOGI("Adapted Cardboard head tracker for %.1fHz: pred=%.1fms, lpf=%dHz",
         hz, ctx->prediction_time_ns / 1000000.0, ctx->last_lpf_cutoff_hz);
}

JNIEXPORT void JNICALL
Java_com_tqhyg_vrlauncher_vr_CardboardNative_nativeSetOpticsParams(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle,
    jboolean use_custom,
    jfloat ipd_mm,
    jfloat screen_to_lens_mm,
    jfloat k1,
    jfloat k2,
    jfloat vertical_offset_mm,
    jfloat viewport_scale,
    jfloat ydpi) {
    auto* ctx = reinterpret_cast<CardboardContext*>(handle);
    if (!ctx) return;

    const bool custom_flag = (use_custom == JNI_TRUE);
    const bool lens_changed =
        (ctx->optics.use_custom != custom_flag) ||
        (std::fabs(ctx->optics.ipd_mm - ipd_mm) > 0.01f) ||
        (std::fabs(ctx->optics.screen_to_lens_mm - screen_to_lens_mm) > 0.01f) ||
        (std::fabs(ctx->optics.k1 - k1) > 0.001f) ||
        (std::fabs(ctx->optics.k2 - k2) > 0.001f);

    ctx->optics.use_custom = custom_flag;
    ctx->optics.ipd_mm = ipd_mm;
    ctx->optics.screen_to_lens_mm = screen_to_lens_mm;
    ctx->optics.k1 = k1;
    ctx->optics.k2 = k2;
    ctx->optics.vertical_offset_mm = vertical_offset_mm;
    ctx->optics.viewport_scale = std::clamp(viewport_scale, 0.75f, 1.0f);
    ctx->optics.ydpi = (ydpi > 100.0f) ? ydpi : 440.0f;

    if (lens_changed) {
        ctx->distortion_dirty = true;
    }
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
    int64_t timestamp = GetBootTimeNanos() + ctx->prediction_time_ns;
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

    // Clear full display to pure black so viewport scale / vertical offset never leave stale border pixels
    glViewport(0, 0, ctx->screen_width, ctx->screen_height);
    glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
    glClear(GL_COLOR_BUFFER_BIT);

    const float scale = std::clamp(ctx->optics.viewport_scale, 0.75f, 1.0f);
    const int vp_w = std::max(64, static_cast<int>(std::lround(ctx->screen_width * scale)));
    const int vp_h = std::max(64, static_cast<int>(std::lround(ctx->screen_height * scale)));
    const int vp_x = (ctx->screen_width - vp_w) / 2;
    const float px_per_mm = ctx->optics.ydpi / 25.4f;
    const int offset_y_px = static_cast<int>(std::lround(ctx->optics.vertical_offset_mm * px_per_mm));
    const int vp_y = (ctx->screen_height - vp_h) / 2 + offset_y_px;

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
        /*x=*/vp_x,
        /*y=*/vp_y,
        /*width=*/vp_w,
        /*height=*/vp_h,
        &left_eye,
        &right_eye);
}

} // extern "C"

extern "C" JNIEXPORT void JNICALL
Java_com_tqhyg_vrlauncher_vr_CardboardNative_nativeScanQrCodeStatic(
    JNIEnv* /*env*/, jclass /*clazz*/) {
    CardboardQrCode_scanQrCodeAndSaveDeviceParams();
}
