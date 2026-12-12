package com.tqhyg.vrlauncher.privileged;

import android.view.Surface;

interface IVrPrivilegedService {
    /** Returns UID of the privileged process (0 = root, 2000 = shell). */
    int getUid();

    /**
     * Creates a VirtualDisplay bound to the given Surface (zero-copy via Binder).
     * Does NOT set VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL so apps survive exit.
     * Returns the assigned displayId, or -1 on failure.
     */
    int createVirtualDisplay(String name, int width, int height, int dpi, in Surface surface);

    /**
     * Releases a VirtualDisplay.
     * If killPackage is non-null and non-empty, force-stops that package (explicit close in switcher).
     * If killPackage is null/empty, releases the display while keeping tasks alive (moved back to display 0).
     */
    void releaseVirtualDisplay(int displayId, String killPackage);

    /**
     * Releases all tracked VirtualDisplays without killing running apps (for clean VRLauncher exit).
     */
    void releaseAllVirtualDisplaysKeepApps();

    /**
     * Launches an app Activity onto the specified VirtualDisplay using ActivityOptions.setLaunchDisplayId.
     */
    boolean launchAppOnDisplay(String packageName, String activityName, int displayId);

    /** Injects a touchscreen MotionEvent (ACTION_DOWN / MOVE / UP / CANCEL) targeting displayId. */
    boolean injectTouchEvent(int displayId, int action, float x, float y, long downTime);

    /** Injects a KeyEvent (DPAD, BACK, HOME, MENU, ENTER, etc.) targeting displayId. */
    boolean injectKeyEvent(int displayId, int keyCode, int action);

    /** Injects a scroll event (AXIS_VSCROLL / AXIS_HSCROLL) targeting displayId. */
    boolean injectScrollEvent(int displayId, float x, float y, float vScroll, float hScroll);

    /** Quick settings toggles via privileged shell/root. */
    boolean setWifiEnabled(boolean enabled);
    boolean setBluetoothEnabled(boolean enabled);
    boolean setBrightness(int level0To255);
    boolean adjustMediaVolume(int deltaSteps);

    /** Graceful service shutdown. */
    void destroy();
}
