#include <jni.h>
#include <android/log.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <linux/uinput.h>
#include <poll.h>
#include <sys/ioctl.h>
#include <time.h>
#include <unistd.h>

#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <string>
#include <thread>
#include <unordered_map>

#define LOG_TAG "VREvdevGamepad"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr const char* kVirtualDevicePrefix = "VRLauncher Virtual ";
constexpr int RECLAIM_TRIGGER_CODE = -100;
constexpr int64_t START_LONG_PRESS_MS = INT64_C(800);

JavaVM* g_vm = nullptr;
std::atomic<bool> g_running{false};
std::atomic<bool> g_want_passthrough{false};
std::atomic<int> g_home_code{BTN_MODE};
std::atomic<int> g_start_code{BTN_START};
std::atomic<int> g_fd{-1};
std::thread g_thread;
jobject g_listener_global = nullptr;

inline int64_t nowMs() {
    struct timespec ts {};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * INT64_C(1000) +
           static_cast<int64_t>(ts.tv_nsec) / INT64_C(1000000);
}

inline bool testBit(const uint8_t* bits, int bit) {
    return (bits[bit / 8] & (1u << (bit % 8))) != 0;
}

inline bool isHomeOrGuideKey(int code, int customHomeCode) {
    return code == BTN_MODE || code == KEY_HOMEPAGE || code == KEY_HOME ||
           (customHomeCode > 0 && code == customHomeCode);
}

inline bool isStartKey(int code, int customStartCode) {
    return code == BTN_START || (customStartCode > 0 && code == customStartCode);
}

bool isGamepadDevice(int fd, std::string& outName) {
    char nameBuf[256] = {0};
    if (ioctl(fd, EVIOCGNAME(sizeof(nameBuf) - 1), nameBuf) >= 0) {
        outName = nameBuf;
    } else {
        outName = "Unknown";
    }

    // Never grab our own virtual uinput proxy device
    if (outName.rfind(kVirtualDevicePrefix, 0) == 0) {
        return false;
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

int findAndOpenGamepad(std::string& outName, bool grabExclusive, bool& outWritable) {
    DIR* dir = opendir("/dev/input");
    if (!dir) return -1;

    struct dirent* ent = nullptr;
    int openedFd = -1;
    outWritable = false;
    while ((ent = readdir(dir)) != nullptr) {
        if (strncmp(ent->d_name, "event", 5) != 0) continue;
        std::string path = std::string("/dev/input/") + ent->d_name;
        // Open O_RDWR first so Force Feedback (EV_FF / rumble) ioctls & writes work
        bool writable = true;
        int fd = open(path.c_str(), O_RDWR | O_NONBLOCK);
        if (fd < 0) {
            writable = false;
            fd = open(path.c_str(), O_RDONLY | O_NONBLOCK);
        }
        if (fd < 0) continue;

        std::string devName;
        if (isGamepadDevice(fd, devName)) {
            if (!grabExclusive || ioctl(fd, EVIOCGRAB, 1) == 0) {
                LOGI("Opened gamepad: %s (%s) exclusive=%d writable=%d",
                     devName.c_str(), path.c_str(), grabExclusive ? 1 : 0, writable ? 1 : 0);
                outName = devName;
                outWritable = writable;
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

int openUinputFd() {
    // O_RDWR is required so pollLoop can read EV_UINPUT (UI_FF_UPLOAD/ERASE) & EV_FF rumble commands
    int ufd = open("/dev/uinput", O_RDWR | O_NONBLOCK);
    if (ufd < 0) {
        ufd = open("/dev/input/uinput", O_RDWR | O_NONBLOCK);
    }
    return ufd;
}

int createFilteredUinputDevice(int physFd, bool physWritable, const std::string& physName,
                               const input_absinfo* absInfo, int customHomeCode) {
    int ufd = openUinputFd();
    if (ufd < 0) {
        LOGW("Failed to open /dev/uinput: %s", strerror(errno));
        return -1;
    }

    uint8_t evBits[(EV_MAX + 7) / 8] = {0};
    uint8_t keyBits[(KEY_MAX + 7) / 8] = {0};
    uint8_t absBits[(ABS_MAX + 7) / 8] = {0};
    uint8_t ffBits[(FF_MAX + 7) / 8] = {0};
    ioctl(physFd, EVIOCGBIT(0, sizeof(evBits)), evBits);
    ioctl(physFd, EVIOCGBIT(EV_KEY, sizeof(keyBits)), keyBits);
    ioctl(physFd, EVIOCGBIT(EV_ABS, sizeof(absBits)), absBits);

    ioctl(ufd, UI_SET_EVBIT, EV_SYN);
    if (testBit(evBits, EV_KEY)) {
        ioctl(ufd, UI_SET_EVBIT, EV_KEY);
        for (int code = 0; code < KEY_MAX; ++code) {
            if (!testBit(keyBits, code)) continue;
            // Strip all Home/Guide keycodes so Android PhoneWindowManager never receives Home
            if (isHomeOrGuideKey(code, customHomeCode)) continue;
            ioctl(ufd, UI_SET_KEYBIT, code);
        }
    }

    struct uinput_user_dev uidev {};
    std::string virtName = std::string(kVirtualDevicePrefix) + physName;
    strncpy(uidev.name, virtName.c_str(), UINPUT_MAX_NAME_SIZE - 1);
    uidev.name[UINPUT_MAX_NAME_SIZE - 1] = '\0';

    struct input_id id {};
    if (ioctl(physFd, EVIOCGID, &id) == 0) {
        uidev.id = id;
    } else {
        uidev.id.bustype = BUS_BLUETOOTH;
        uidev.id.vendor = 0x045e;
        uidev.id.product = 0x02fd;
        uidev.id.version = 1;
    }

    if (testBit(evBits, EV_ABS)) {
        ioctl(ufd, UI_SET_EVBIT, EV_ABS);
        for (int code = 0; code < ABS_CNT && code < ABS_MAX; ++code) {
            if (!testBit(absBits, code)) continue;
            ioctl(ufd, UI_SET_ABSBIT, code);
            uidev.absmin[code] = absInfo[code].minimum;
            uidev.absmax[code] = absInfo[code].maximum;
            uidev.absfuzz[code] = absInfo[code].fuzz;
            uidev.absflat[code] = absInfo[code].flat;
        }
    }

    // Clone Force Feedback (rumble) capabilities if physical gamepad supports EV_FF and is writable
    int physFfEffects = 0;
    if (physWritable && testBit(evBits, EV_FF) &&
        ioctl(physFd, EVIOCGBIT(EV_FF, sizeof(ffBits)), ffBits) >= 0 &&
        ioctl(physFd, EVIOCGEFFECTS, &physFfEffects) >= 0 &&
        physFfEffects > 0) {
        ioctl(ufd, UI_SET_EVBIT, EV_FF);
        for (int code = 0; code < FF_MAX; ++code) {
            if (testBit(ffBits, code)) {
                ioctl(ufd, UI_SET_FFBIT, code);
            }
        }
        uidev.ff_effects_max = static_cast<uint32_t>(physFfEffects);
    }

    if (write(ufd, &uidev, sizeof(uidev)) != static_cast<ssize_t>(sizeof(uidev))) {
        LOGW("Failed to write uinput_user_dev: %s", strerror(errno));
        close(ufd);
        return -1;
    }
    if (ioctl(ufd, UI_DEV_CREATE) < 0) {
        LOGW("UI_DEV_CREATE failed: %s", strerror(errno));
        close(ufd);
        return -1;
    }
    LOGI("Created filtered uinput proxy '%s' (Home blocked=%d, ff_effects=%d)",
         uidev.name, customHomeCode, physFfEffects);
    return ufd;
}

void destroyUinputDevice(int& ufd) {
    if (ufd >= 0) {
        ioctl(ufd, UI_DEV_DESTROY);
        close(ufd);
        ufd = -1;
        LOGI("Destroyed filtered uinput proxy");
    }
}

inline void writeEvent(int fd, uint16_t type, uint16_t code, int32_t value) {
    if (fd < 0) return;
    struct input_event ev {};
    ev.type = type;
    ev.code = code;
    ev.value = value;
    ssize_t ignored = write(fd, &ev, sizeof(ev));
    (void)ignored;
}

void clearPhysicalFfEffects(int physFd, std::unordered_map<int, int>& ffIdMap) {
    if (physFd >= 0) {
        for (const auto& kv : ffIdMap) {
            int physEffectId = kv.second;
            // Stop playback first so rumble never gets stuck on exit
            writeEvent(physFd, EV_FF, static_cast<uint16_t>(physEffectId), 0);
            ioctl(physFd, EVIOCRMFF, physEffectId);
        }
    }
    ffIdMap.clear();
}

void handleUinputFeedbackEvents(int uinputFd, int physFd, std::unordered_map<int, int>& ffIdMap) {
    if (uinputFd < 0 || physFd < 0) return;
    struct input_event uev {};
    while (read(uinputFd, &uev, sizeof(uev)) == static_cast<ssize_t>(sizeof(uev))) {
        if (uev.type == EV_UINPUT) {
            if (uev.code == UI_FF_UPLOAD) {
                struct uinput_ff_upload upload {};
                upload.request_id = static_cast<uint32_t>(uev.value);
                if (ioctl(uinputFd, UI_BEGIN_FF_UPLOAD, &upload) == 0) {
                    int virtId = upload.effect.id;
                    struct ff_effect physEff = upload.effect;
                    auto it = ffIdMap.find(virtId);
                    physEff.id = (it != ffIdMap.end()) ? it->second : -1;
                    if (ioctl(physFd, EVIOCSFF, &physEff) == 0) {
                        ffIdMap[virtId] = physEff.id;
                        upload.retval = 0;
                    } else {
                        upload.retval = -errno;
                        LOGW("EVIOCSFF upload failed (virtId=%d): %s", virtId, strerror(errno));
                    }
                    ioctl(uinputFd, UI_END_FF_UPLOAD, &upload);
                }
            } else if (uev.code == UI_FF_ERASE) {
                struct uinput_ff_erase erase {};
                erase.request_id = static_cast<uint32_t>(uev.value);
                if (ioctl(uinputFd, UI_BEGIN_FF_ERASE, &erase) == 0) {
                    int virtId = static_cast<int>(erase.effect_id);
                    auto it = ffIdMap.find(virtId);
                    if (it != ffIdMap.end()) {
                        writeEvent(physFd, EV_FF, static_cast<uint16_t>(it->second), 0);
                        if (ioctl(physFd, EVIOCRMFF, it->second) == 0) {
                            erase.retval = 0;
                        } else {
                            erase.retval = -errno;
                        }
                        ffIdMap.erase(it);
                    } else {
                        erase.retval = 0;
                    }
                    ioctl(uinputFd, UI_END_FF_ERASE, &erase);
                }
            }
        } else if (uev.type == EV_FF) {
            if (uev.code == FF_GAIN || uev.code == FF_AUTOCENTER) {
                writeEvent(physFd, EV_FF, uev.code, uev.value);
            } else {
                auto it = ffIdMap.find(static_cast<int>(uev.code));
                if (it != ffIdMap.end()) {
                    writeEvent(physFd, EV_FF, static_cast<uint16_t>(it->second), uev.value);
                }
            }
        }
    }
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
    bool physWritable = false;
    int uinputFd = -1;
    bool activePassthrough = false;
    bool fallbackReleasedGrab = false;
    int64_t startDownMs = 0;
    int activeStartCode = -1;
    std::unordered_map<int, int> ffIdMap;

    std::string devName;
    input_absinfo absInfo[ABS_CNT] = {};
    float lastSentNorm[ABS_CNT] = {};
    int lastSentRaw[ABS_CNT] = {};

    auto resetAxisCache = [&]() {
        for (int c = 0; c < ABS_CNT; ++c) {
            lastSentNorm[c] = 999.f;
            lastSentRaw[c] = -999999;
        }
    };

    auto exitPassthroughAndNotify = [&](bool notifyReclaim) {
        if (uinputFd >= 0 && activeStartCode >= 0) {
            // Release synthetic Start key before destroying virtual gamepad
            writeEvent(uinputFd, EV_KEY, static_cast<uint16_t>(activeStartCode), 0);
            writeEvent(uinputFd, EV_SYN, SYN_REPORT, 0);
        }
        clearPhysicalFfEffects(fd, ffIdMap);
        destroyUinputDevice(uinputFd);
        if (fallbackReleasedGrab && fd >= 0) {
            ioctl(fd, EVIOCGRAB, 1);
            fallbackReleasedGrab = false;
        }
        activePassthrough = false;
        g_want_passthrough.store(false);
        startDownMs = 0;
        activeStartCode = -1;
        resetAxisCache();

        if (notifyReclaim) {
            jstring jname = env->NewStringUTF(devName.c_str());
            env->CallVoidMethod(g_listener_global, midOnState, JNI_TRUE, jname);
            env->DeleteLocalRef(jname);
            env->CallVoidMethod(g_listener_global, midOnRawKey,
                                static_cast<jint>(RECLAIM_TRIGGER_CODE),
                                static_cast<jint>(1));
        }
    };

    while (g_running.load()) {
        if (fd < 0) {
            fd = findAndOpenGamepad(devName, true, physWritable);
            g_fd.store(fd);
            if (fd >= 0) {
                memset(absInfo, 0, sizeof(absInfo));
                for (int c = 0; c < ABS_CNT; ++c) {
                    ioctl(fd, EVIOCGABS(c), &absInfo[c]);
                }
                resetAxisCache();
                activePassthrough = false;
                fallbackReleasedGrab = false;
                startDownMs = 0;
                activeStartCode = -1;
                ffIdMap.clear();
                jstring jname = env->NewStringUTF(devName.c_str());
                env->CallVoidMethod(g_listener_global, midOnState, JNI_TRUE, jname);
                env->DeleteLocalRef(jname);
            } else {
                for (int i = 0; i < 10 && g_running.load(); ++i) {
                    usleep(100000);
                }
                continue;
            }
        }

        // Reconcile passthrough state exclusively on the poll thread
        bool wantPass = g_want_passthrough.load();
        if (wantPass && !activePassthrough) {
            startDownMs = 0;
            activeStartCode = -1;
            ffIdMap.clear();
            int homeCode = g_home_code.load();
            uinputFd = createFilteredUinputDevice(fd, physWritable, devName, absInfo, homeCode);
            if (uinputFd >= 0) {
                // Keep EVIOCGRAB = 1 on physical device so Home/Guide NEVER leaks to Android!
                fallbackReleasedGrab = false;
            } else {
                // Graceful fallback if /dev/uinput is unavailable (e.g., non-root Shizuku)
                LOGW("uinput unavailable, falling back to EVIOCGRAB release");
                ioctl(fd, EVIOCGRAB, 0);
                fallbackReleasedGrab = true;
            }
            activePassthrough = true;
        } else if (!wantPass && activePassthrough) {
            exitPassthroughAndNotify(false);
        }

        struct pollfd pfds[2] {};
        pfds[0].fd = fd;
        pfds[0].events = POLLIN;
        nfds_t nfds = 1;
        if (activePassthrough && uinputFd >= 0) {
            pfds[1].fd = uinputFd;
            pfds[1].events = POLLIN;
            nfds = 2;
        }

        int ret = poll(pfds, nfds, 50);
        if (ret < 0) {
            if (errno == EINTR) continue;
            break;
        }

        // Non-blocking Start long-press check even when no new input events arrive
        if (activePassthrough && startDownMs > 0 && (nowMs() - startDownMs) >= START_LONG_PRESS_MS) {
            LOGI("Start long-press (>= %lld ms) detected during handover -> reclaiming exclusive grab",
                 static_cast<long long>(START_LONG_PRESS_MS));
            exitPassthroughAndNotify(true);
            continue;
        }

        if (ret == 0) continue;

        // Forward Force Feedback (rumble) upload/erase/play/stop commands from uinput -> physical gamepad
        if (nfds == 2 && (pfds[1].revents & POLLIN)) {
            handleUinputFeedbackEvents(uinputFd, fd, ffIdMap);
        }

        if (pfds[0].revents & (POLLERR | POLLHUP | POLLNVAL)) {
            LOGW("Gamepad disconnected: %s", devName.c_str());
            ffIdMap.clear();
            destroyUinputDevice(uinputFd);
            activePassthrough = false;
            fallbackReleasedGrab = false;
            startDownMs = 0;
            activeStartCode = -1;
            ioctl(fd, EVIOCGRAB, 0);
            close(fd);
            fd = -1;
            g_fd.store(-1);
            jstring jname = env->NewStringUTF("");
            env->CallVoidMethod(g_listener_global, midOnState, JNI_FALSE, jname);
            env->DeleteLocalRef(jname);
            continue;
        }

        if (!(pfds[0].revents & POLLIN)) continue;

        struct input_event ev {};
        while (read(fd, &ev, sizeof(ev)) == static_cast<ssize_t>(sizeof(ev))) {
            if (activePassthrough) {
                int homeCode = g_home_code.load();
                int startCode = g_start_code.load();

                // 1) Home / Guide key: NEVER forward to uinput; press immediately reclaims exclusive grab
                if (ev.type == EV_KEY && isHomeOrGuideKey(ev.code, homeCode)) {
                    if (ev.value == 1) {
                        LOGI("Home/Guide key (%d) detected during handover -> reclaiming exclusive grab", ev.code);
                        exitPassthroughAndNotify(true);
                    }
                    continue;
                }

                // 2) Start key: forward normal press/release to uinput, while tracking long-press (>= 800ms)
                if (ev.type == EV_KEY && isStartKey(ev.code, startCode)) {
                    if (ev.value == 1) {
                        if (startDownMs == 0) {
                            startDownMs = nowMs();
                            activeStartCode = ev.code;
                        }
                        writeEvent(uinputFd, ev.type, ev.code, ev.value);
                    } else if (ev.value == 0) {
                        startDownMs = 0;
                        activeStartCode = -1;
                        writeEvent(uinputFd, ev.type, ev.code, ev.value);
                    }
                    continue;
                }

                // 3) All other keys, sticks, triggers, D-Pad, and SYN frames pass straight through to uinput
                if (uinputFd >= 0 && (ev.type == EV_KEY || ev.type == EV_ABS || ev.type == EV_SYN)) {
                    writeEvent(uinputFd, ev.type, ev.code, ev.value);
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

    clearPhysicalFfEffects(fd, ffIdMap);
    destroyUinputDevice(uinputFd);
    if (fd >= 0) {
        ioctl(fd, EVIOCGRAB, 0);
        close(fd);
        g_fd.store(-1);
        LOGI("Released EVIOCGRAB for %s", devName.c_str());
    }
    g_want_passthrough.store(false);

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
    g_want_passthrough.store(false);
    g_listener_global = env->NewGlobalRef(listener);
    g_running.store(true);
    g_thread = std::thread(pollLoop);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_tqhyg_vrlauncher_privileged_EvdevGamepadGrabber_nativeSetPassthrough(
    JNIEnv* /*env*/, jobject /*thiz*/, jboolean passthrough, jint homeLinuxCode, jint startLinuxCode) {
    if (homeLinuxCode > 0) g_home_code.store(static_cast<int>(homeLinuxCode));
    if (startLinuxCode > 0) g_start_code.store(static_cast<int>(startLinuxCode));
    bool enablePass = (passthrough == JNI_TRUE);
    g_want_passthrough.store(enablePass);
    LOGI("nativeSetPassthrough(%d, home=%d, start=%d)", enablePass ? 1 : 0,
         g_home_code.load(), g_start_code.load());
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_tqhyg_vrlauncher_privileged_EvdevGamepadGrabber_nativeStop(
    JNIEnv* /*env*/, jobject /*thiz*/) {
    if (!g_running.load()) return;
    g_running.store(false);
    g_want_passthrough.store(false);
    if (g_thread.joinable()) {
        g_thread.join();
    }
}

} // extern "C"
