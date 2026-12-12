package com.tqhyg.vrlauncher.privileged;

oneway interface IGamepadCallback {
    void onGamepadKey(int keyCode, int action);
    void onGamepadMotion(float lx, float ly, float rx, float ry, float rt, int hatX, int hatY);
    void onGamepadGrabStateChanged(boolean grabbed, String deviceName);
}
