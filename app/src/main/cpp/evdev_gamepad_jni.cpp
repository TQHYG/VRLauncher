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

// Android KeyEvent constants
constexpr int AKEYCODE_DPAD_UP = 19;
constexpr int AKEYCODE_DPAD_DOWN = 20;
constexpr int AKEYCODE_DPAD_LEFT = 21;
constexpr int AKEYCODE_DPAD_RIGHT = 22;
constexpr int AKEYCODE_BUTTON_A = 96;
constexpr int AKEYCODE_BUTTON_B = 97;
constexpr int AKEYCODE_BUTTON_X = 99;
constexpr int AKEYCODE_BUTTON_Y = 100;
constexpr int AKEYCODE_BUTTON_L1 = 102;
constexpr int AKEYCODE_BUTTON_R1 = 103;
constexpr int AKEYCODE_BUTTON_L2 = 104;
constexpr int AKEYCODE_BUTTON_R2 = 105;
constexpr int AKEYCODE_BUTTON_THUMBL = 106;
constexpr int AKEYCODE_BUTTON_THUMBR = 107;
constexpr int AKEYCODE_BUTTON_START = 108;
constexpr int AKEYCODE_BUTTON_SELECT = 109;
constexpr int AACTION_DOWN = 0;
constexpr int AACTION_UP = 1;

JavaVM* g_vm = nullptr;
std::atomic<bool> g_running{false};
std::thread g_thread;
jobject g_listener_global = nullptr;

inline bool testBit(const uint8_t* bits, int bit) {
    return (bits[bit / 8] & (1u << (bit % 8))) != 0;
}

bool isGamepadDevice(int fd, std::string& outName, bool& outHasRxRy) {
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

    bool hasGamepadButtons = testBit(keyBits, BTN_SOUTH) && testBit(keyBits, BTN_EAST);
    bool hasSticks = testBit(absBits, ABS_X) && testBit(absBits, ABS_Y);
    outHasRxRy = testBit(absBits, ABS_RX) && testBit(absBits, ABS_RY);
    return hasGamepadButtons && hasSticks;
}

int findAndGrabGamepad(std::string& outName, bool& outHasRxRy) {
    DIR* dir = opendir("/dev/input");
    if (!dir) return -1;

    struct dirent* ent = nullptr;
    int grabbedFd = -1;
    while ((ent = readdir(dir)) != nullptr) {
        if (strncmp(ent->d_name, "event", 5) != 0) continue;
        std::string path = std::string("/dev/input/") + ent->d_name;
        int fd = open(path.c_str(), O_RDONLY | O_NONBLOCK);
        if (fd < 0) continue;

        std::string devName;
        bool hasRxRy = false;
        if (isGamepadDevice(fd, devName, hasRxRy)) {
            if (ioctl(fd, EVIOCGRAB, 1) == 0) {
                LOGI("Exclusively grabbed gamepad: %s (%s), hasRxRy=%d",
                     devName.c_str(), path.c_str(), hasRxRy ? 1 : 0);
                outName = devName;
                outHasRxRy = hasRxRy;
                grabbedFd = fd;
                break;
            } else {
                LOGW("Found gamepad %s (%s) but EVIOCGRAB failed: %s",
                     devName.c_str(), path.c_str(), strerror(errno));
            }
        }
        close(fd);
    }
    closedir(dir);
    return grabbedFd;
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

int mapLinuxKeyToAndroid(uint16_t code) {
    switch (code) {
        case BTN_SOUTH: return AKEYCODE_BUTTON_A;
        case BTN_EAST: return AKEYCODE_BUTTON_B;
        case BTN_NORTH: return AKEYCODE_BUTTON_X;
        case BTN_WEST: return AKEYCODE_BUTTON_Y;
        case BTN_TL: return AKEYCODE_BUTTON_L1;
        case BTN_TR: return AKEYCODE_BUTTON_R1;
        case BTN_TL2: return AKEYCODE_BUTTON_L2;
        case BTN_TR2: return AKEYCODE_BUTTON_R2;
        case BTN_THUMBL: return AKEYCODE_BUTTON_THUMBL;
        case BTN_THUMBR: return AKEYCODE_BUTTON_THUMBR;
        case BTN_START: return AKEYCODE_BUTTON_START;
        case BTN_SELECT:
        case KEY_BACK:
        case KEY_COMPOSE: return AKEYCODE_BUTTON_SELECT;
        case BTN_DPAD_UP: return AKEYCODE_DPAD_UP;
        case BTN_DPAD_DOWN: return AKEYCODE_DPAD_DOWN;
        case BTN_DPAD_LEFT: return AKEYCODE_DPAD_LEFT;
        case BTN_DPAD_RIGHT: return AKEYCODE_DPAD_RIGHT;
        default: return -1;
    }
}

void pollLoop() {
    JNIEnv* env = nullptr;
    if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK || !env) {
        LOGE("Failed to attach evdev thread to JVM");
        return;
    }

    jclass listenerClass = env->GetObjectClass(g_listener_global);
    jmethodID midOnKey = env->GetMethodID(listenerClass, "onEvdevKey", "(II)V");
    jmethodID midOnMotion = env->GetMethodID(listenerClass, "onEvdevMotion", "(FFFFFII)V");
    jmethodID midOnState = env->GetMethodID(listenerClass, "onEvdevGrabState", "(ZLjava/lang/String;)V");

    int fd = -1;
    std::string devName;
    bool hasRxRy = false;

    input_absinfo absX{}, absY{}, absZ{}, absRX{}, absRY{}, absRZ{}, absGas{};
    float lx = 0.f, ly = 0.f, rx = 0.f, ry = 0.f, rt = 0.f;
    int hatX = 0, hatY = 0;

    while (g_running.load()) {
        if (fd < 0) {
            fd = findAndGrabGamepad(devName, hasRxRy);
            if (fd >= 0) {
                ioctl(fd, EVIOCGABS(ABS_X), &absX);
                ioctl(fd, EVIOCGABS(ABS_Y), &absY);
                ioctl(fd, EVIOCGABS(ABS_Z), &absZ);
                ioctl(fd, EVIOCGABS(ABS_RX), &absRX);
                ioctl(fd, EVIOCGABS(ABS_RY), &absRY);
                ioctl(fd, EVIOCGABS(ABS_RZ), &absRZ);
                ioctl(fd, EVIOCGABS(ABS_GAS), &absGas);

                jstring jname = env->NewStringUTF(devName.c_str());
                env->CallVoidMethod(g_listener_global, midOnState, JNI_TRUE, jname);
                env->DeleteLocalRef(jname);
            } else {
                // Retry scanning every 1.2s in case user powers on Bluetooth controller later
                for (int i = 0; i < 12 && g_running.load(); ++i) {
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
            jstring jname = env->NewStringUTF("");
            env->CallVoidMethod(g_listener_global, midOnState, JNI_FALSE, jname);
            env->DeleteLocalRef(jname);
            continue;
        }

        struct input_event ev {};
        bool motionDirty = false;
        while (read(fd, &ev, sizeof(ev)) == static_cast<ssize_t>(sizeof(ev))) {
            if (ev.type == EV_KEY) {
                int androidKey = mapLinuxKeyToAndroid(ev.code);
                if (androidKey >= 0 && (ev.value == 0 || ev.value == 1)) {
                    int action = (ev.value == 1) ? AACTION_DOWN : AACTION_UP;
                    env->CallVoidMethod(g_listener_global, midOnKey, androidKey, action);
                }
            } else if (ev.type == EV_ABS) {
                switch (ev.code) {
                    case ABS_X:
                        lx = normalizeCentered(ev.value, absX);
                        motionDirty = true;
                        break;
                    case ABS_Y:
                        ly = normalizeCentered(ev.value, absY);
                        motionDirty = true;
                        break;
                    case ABS_RX:
                        if (hasRxRy) { rx = normalizeCentered(ev.value, absRX); motionDirty = true; }
                        break;
                    case ABS_RY:
                        if (hasRxRy) { ry = normalizeCentered(ev.value, absRY); motionDirty = true; }
                        break;
                    case ABS_Z:
                        if (!hasRxRy) { rx = normalizeCentered(ev.value, absZ); motionDirty = true; }
                        break;
                    case ABS_RZ:
                        if (hasRxRy) {
                            rt = normalizeTrigger(ev.value, absRZ);
                        } else {
                            ry = normalizeCentered(ev.value, absRZ);
                        }
                        motionDirty = true;
                        break;
                    case ABS_GAS:
                        rt = normalizeTrigger(ev.value, absGas);
                        motionDirty = true;
                        break;
                    case ABS_HAT0X:
                        hatX = (ev.value < 0) ? -1 : (ev.value > 0 ? 1 : 0);
                        motionDirty = true;
                        break;
                    case ABS_HAT0Y:
                        hatY = (ev.value < 0) ? -1 : (ev.value > 0 ? 1 : 0);
                        motionDirty = true;
                        break;
                    default:
                        break;
                }
            } else if (ev.type == EV_SYN && ev.code == SYN_REPORT && motionDirty) {
                env->CallVoidMethod(g_listener_global, midOnMotion, lx, ly, rx, ry, rt, hatX, hatY);
                motionDirty = false;
            }
        }
    }

    if (fd >= 0) {
        ioctl(fd, EVIOCGRAB, 0);
        close(fd);
        LOGI("Released EVIOCGRAB for %s", devName.c_str());
    }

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
    g_listener_global = env->NewGlobalRef(listener);
    g_running.store(true);
    g_thread = std::thread(pollLoop);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_tqhyg_vrlauncher_privileged_EvdevGamepadGrabber_nativeStop(
    JNIEnv* /*env*/, jobject /*thiz*/) {
    if (!g_running.load()) return;
    g_running.store(false);
    if (g_thread.joinable()) {
        g_thread.join();
    }
}

} // extern "C"
