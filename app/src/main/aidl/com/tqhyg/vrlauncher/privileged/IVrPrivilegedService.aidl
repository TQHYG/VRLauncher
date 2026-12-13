package com.tqhyg.vrlauncher.privileged;

import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import com.tqhyg.vrlauncher.privileged.IGamepadCallback;

interface IVrPrivilegedService {
    int getUid();

    int createVirtualDisplay(String name, int width, int height, int dpi, float refreshRateHz, in Surface surface);
    void releaseVirtualDisplay(int displayId, String killPackage);
    void releaseAllVirtualDisplaysKeepApps();

    /** Removes package tasks from Android Recents and force-stops the package (safe even if VirtualDisplay is already released). */
    void removeAppFromRecentsAndKill(String packageName);

    /** Returns true if at least one Activity is currently alive on the specified VirtualDisplay. */
    boolean hasActiveActivityOnDisplay(int displayId);

    /** Returns Surface.ROTATION_0..3 (0, 1=90, 2=180, 3=270) of a VirtualDisplay. */
    int getDisplayRotation(int displayId);

    /** Sets WindowManager display IME policy (0=LOCAL, 1=FALLBACK_DISPLAY, 2=HIDE). */
    boolean setDisplayImePolicy(int displayId, int policy);

    boolean launchAppOnDisplay(String packageName, String activityName, int displayId);

    boolean injectTouchEvent(int displayId, int action, float x, float y, long downTime);
    boolean injectKeyEvent(int displayId, int keyCode, int action);
    boolean injectKeyEventWithMeta(int displayId, int keyCode, int action, int metaState);
    boolean injectScrollEvent(int displayId, float x, float y, float vScroll, float hScroll);

    /** Forward native Android gamepad KeyEvent / MotionEvent 1:1 to a VirtualDisplay during gamepad handover. */
    boolean injectRawKeyEvent(int displayId, in KeyEvent event);
    boolean injectRawMotionEvent(int displayId, in MotionEvent event);

    /** Exclusively grabs connected Bluetooth Xbox/gamepad /dev/input/event* via EVIOCGRAB (Root). */
    boolean startGamepadGrab(IGamepadCallback callback);
    boolean setGamepadPassthrough(boolean passthrough, int homeLinuxCode, int startLinuxCode);
    void stopGamepadGrab();

    /** Returns true if Android InputMethodManager currently reports an active soft keyboard request. */
    boolean isImeVisible();

    /** Quick settings status & toggles. */
    boolean isWifiEnabled();
    boolean isBluetoothEnabled();
    boolean setWifiEnabled(boolean enabled);
    boolean setBluetoothEnabled(boolean enabled);
    boolean setBrightness(int level0To255);
    boolean adjustMediaVolume(int deltaSteps);

    /** Updates Settings.Global vrlauncher_vr_active_until lease timestamp (0 = inactive, pass-through). */
    boolean setVrToastLeaseUntil(long epochMs);

    void destroy();
}
