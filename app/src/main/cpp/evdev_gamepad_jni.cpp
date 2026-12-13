#include <jni.h>
#include <android/log.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <poll.h>
#include <sys/ioctl.h>
#include <unistd.h>

#include <atomic>
#include <cmath>
#include <cstring>
#include <string>
#include <thread>

#define LOG_TAG "VREvdevGamepad"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

JavaVM* g_vm = nullptr;
std::atomic<bool> g_running{false};
std::atomic<bool> g_passthrough{false};
std::atomic<int> g_fd{-1};
std::thread g_thread;
jobject g_listener_global = nullptr;

inline bool testBit(const uint8_t* bits, int bit) {
    return (bits[bit / 8] & (1u << (bit % 8))) != 0;
}

inline bool isHomeOrGuideKey(int code) {
    return code == BTN_MODE || code == KEY_HOMEPAGE || code == KEY_HOME;
}

bool isGamepadDevice(int fd, std::string& outName) {
    char nameBuf[256] = {0};
    if (ioctl(fd, EVIOCGNAME(sizeof(nameBuf) - 1), nameBuf) >= 0) {
        outName = nameBuf;
    } else {
        outName = "Unknown";
    }

    uint8_t keyBits[(KEY_MAX + 7) / 8] = {0};
    uint8_t absBits[(ABS_MAX + 7) / 8] = {0};
    if (ioctl(fd, EVIOCGBIT(EV_KEY, sizeof(keyBits)), keyBits) < 0) return false;
    if (ioctl(fd, EVIOCGBIT(EV_ABS, sizeof(absBits)), absBits) < 0) return false;

    bool hasGamepadButtons =
        testBit(keyBits, BTN_SOUTH) || testBit(keyBits, BTN_GAMEPAD) || testBit(keyBits, BTN_TRIGGER);
    bool hasSticks = testBit(absBits, ABS_X) && testBit(absBits, ABS_Y);
    return hasGamepadButtons && hasSticks;
}

int findAndOpenGamepad(std::string& outName, bool grabExclusive) {
    DIR* dir = opendir("/dev/input");
    if (!dir) return -1;

    struct dirent* ent = nullptr;
    int openedFd = -1;
    while ((ent = readdir(dir)) != nullptr) {
        if (strncmp(ent->d_name, "event", 5) != 0) continue;
        std::string path = std::string("/dev/input/") + ent->d_name;
        int fd = open(path.c_str(), O_RDONLY | O_NONBLOCK);
        if (fd < 0) continue;

        std::string devName;
        if (isGamepadDevice(fd, devName)) {
            if (!grabExclusive || ioctl(fd, EVIOCGRAB, 1) == 0) {
                LOGI("Opened gamepad: %s (%s) exclusive=%d", devName.c_str(), path.c_str(), grabExclusive ? 1 : 0);
                outName = devName;
                openedFd = fd;
                break;
            } else {
                LOGW("Found gamepad %s (%s) but EVIOCGRAB failed: %s",
                     devName.c_str(), path.c_str(), strerror(errno));
            }
        }
        close(fd);
    }
    closedir(dir);
    return openedFd;
}

float normalizeCentered(int val, const input_absinfo& info) {
    float minV = static_cast<float>(info.minimum);
    float maxV = static_cast<float>(info.maximum);
    if (maxV <= minV) return 0.f;
    float mid = (minV + maxV) * 0.5f;
    float half = (maxV - minV) * 0.5f;
    float norm = (static_cast<float>(val) - mid) / half;
    if (norm < -1.f) norm = -1.f;
    if (norm > 1.f) norm = 1.f;
    return norm;
}

float normalizeTrigger(int val, const input_absinfo& info) {
    float minV = static_cast<float>(info.minimum);
    float maxV = static_cast<float>(info.maximum);
    if (maxV <= minV) return 0.f;
    float norm = (static_cast<float>(val) - minV) / (maxV - minV);
    if (norm < 0.f) norm = 0.f;
    if (norm > 1.f) norm = 1.f;
    return norm;
}

void pollLoop() {
    JNIEnv* env = nullptr;
    if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK || !env) {
        LOGE("Failed to attach evdev thread to JVM");
        return;
    }

    jclass listenerClass = env->GetObjectClass(g_listener_global);
    jmethodID midOnRawKey = env->GetMethodID(listenerClass, "onRawEvdevKey", "(II)V");
    jmethodID midOnRawAxis = env->GetMethodID(listenerClass, "onRawEvdevAxis", "(IFFI)V");
    jmethodID midOnState = env->GetMethodID(listenerClass, "onEvdevGrabState", "(ZLjava/lang/String;)V");

    int fd = -1;
    std::string devName;
    input_absinfo absInfo[ABS_CNT] = {};
    float lastSentNorm[ABS_CNT] = {};
    int lastSentRaw[ABS_CNT] = {};

    while (g_running.load()) {
        if (fd < 0) {
            bool wantGrab = !g_passthrough.load();
            fd = findAndOpenGamepad(devName, wantGrab);
            g_fd.store(fd);
            if (fd >= 0) {
                memset(absInfo, 0, sizeof(absInfo));
                for (int c = 0; c < ABS_CNT; ++c) {
                    ioctl(fd, EVIOCGABS(c), &absInfo[c]);
                    lastSentNorm[c] = 999.f;
                    lastSentRaw[c] = -999999;
                }
                jstring jname = env->NewStringUTF(devName.c_str());
                env->CallVoidMethod(g_listener_global, midOnState, wantGrab ? JNI_TRUE : JNI_FALSE, jname);
                env->DeleteLocalRef(jname);
            } else {
                for (int i = 0; i < 10 && g_running.load(); ++i) {
                    usleep(100000);
                }
                continue;
            }
        }

        struct pollfd pfd {};
        pfd.fd = fd;
        pfd.events = POLLIN;
        int ret = poll(&pfd, 1, 100);
        if (ret < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (ret == 0) continue;

        if (pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) {
            LOGW("Gamepad disconnected: %s", devName.c_str());
            ioctl(fd, EVIOCGRAB, 0);
            close(fd);
            fd = -1;
            g_fd.store(-1);
            jstring jname = env->NewStringUTF("");
            env->CallVoidMethod(g_listener_global, midOnState, JNI_FALSE, jname);
            env->DeleteLocalRef(jname);
            continue;
        }

        struct input_event ev {};
        while (read(fd, &ev, sizeof(ev)) == static_cast<ssize_t>(sizeof(ev))) {
            if (g_passthrough.load()) {
                // In handover/passthrough mode: ignore all normal game inputs,
                // ONLY monitor Xbox Home/Guide button to immediately reclaim exclusive grab.
                if (ev.type == EV_KEY && ev.value == 1 && isHomeOrGuideKey(ev.code)) {
                    LOGI("Home/Guide key (%d) detected during passthrough -> reclaiming exclusive grab", ev.code);
                    ioctl(fd, EVIOCGRAB, 1);
                    g_passthrough.store(false);
                    jstring jname = env->NewStringUTF(devName.c_str());
                    env->CallVoidMethod(g_listener_global, midOnState, JNI_TRUE, jname);
                    env->DeleteLocalRef(jname);
                    env->CallVoidMethod(g_listener_global, midOnRawKey,
                                        static_cast<jint>(ev.code),
                                        static_cast<jint>(1));
                }
                continue;
            }

            if (ev.type == EV_KEY) {
                if (ev.value == 0 || ev.value == 1) {
                    env->CallVoidMethod(g_listener_global, midOnRawKey,
                                        static_cast<jint>(ev.code),
                                        static_cast<jint>(ev.value));
                }
            } else if (ev.type == EV_ABS && ev.code < ABS_CNT) {
                const input_absinfo& info = absInfo[ev.code];
                float centered = normalizeCentered(ev.value, info);
                float trigger = normalizeTrigger(ev.value, info);
                bool isHat = (ev.code == ABS_HAT0X || ev.code == ABS_HAT0Y);
                if (isHat) {
                    if (ev.value != lastSentRaw[ev.code]) {
                        lastSentRaw[ev.code] = ev.value;
                        env->CallVoidMethod(g_listener_global, midOnRawAxis,
                                            static_cast<jint>(ev.code),
                                            centered, trigger, static_cast<jint>(ev.value));
                    }
                } else if (std::fabs(centered - lastSentNorm[ev.code]) >= 0.025f ||
                           (std::fabs(centered) < 0.05f && std::fabs(lastSentNorm[ev.code]) >= 0.05f)) {
                    lastSentNorm[ev.code] = centered;
                    env->CallVoidMethod(g_listener_global, midOnRawAxis,
                                        static_cast<jint>(ev.code),
                                        centered, trigger, static_cast<jint>(ev.value));
                }
            }
        }
    }

    if (fd >= 0) {
        ioctl(fd, EVIOCGRAB, 0);
        close(fd);
        g_fd.store(-1);
        LOGI("Released EVIOCGRAB for %s", devName.c_str());
    }
    g_passthrough.store(false);

    if (g_listener_global) {
        jstring jname = env->NewStringUTF("");
        env->CallVoidMethod(g_listener_global, midOnState, JNI_FALSE, jname);
        env->DeleteLocalRef(jname);
        env->DeleteGlobalRef(g_listener_global);
        g_listener_global = nullptr;
    }

    g_vm->DetachCurrentThread();
}

} // namespace

extern "C" {

JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    g_vm = vm;
    return JNI_VERSION_1_6;
}

JNIEXPORT jboolean JNICALL
Java_com_tqhyg_vrlauncher_privileged_EvdevGamepadGrabber_nativeStart(
    JNIEnv* env, jobject /*thiz*/, jobject listener) {
    if (g_running.load()) return JNI_TRUE;
    if (g_vm == nullptr) {
        env->GetJavaVM(&g_vm);
    }
    g_passthrough.store(false);
    g_listener_global = env->NewGlobalRef(listener);
    g_running.store(true);
    g_thread = std::thread(pollLoop);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_tqhyg_vrlauncher_privileged_EvdevGamepadGrabber_nativeSetPassthrough(
    JNIEnv* /*env*/, jobject /*thiz*/, jboolean passthrough) {
    bool enablePass = (passthrough == JNI_TRUE);
    g_passthrough.store(enablePass);
    int fd = g_fd.load();
    if (fd >= 0) {
        int res = ioctl(fd, EVIOCGRAB, enablePass ? 0 : 1);
        LOGI("nativeSetPassthrough(%d) ioctl(EVIOCGRAB) ret=%d", enablePass ? 1 : 0, res);
        return (res == 0) ? JNI_TRUE : JNI_FALSE;
    }
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_tqhyg_vrlauncher_privileged_EvdevGamepadGrabber_nativeStop(
    JNIEnv* /*env*/, jobject /*thiz*/) {
    if (!g_running.load()) return;
    g_running.store(false);
    g_passthrough.store(false);
    if (g_thread.joinable()) {
        g_thread.join();
    }
}

} // extern "C"
