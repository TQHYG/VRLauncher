package com.tqhyg.vrlauncher.privileged;

oneway interface IGamepadCallback {
    /** Raw Linux EV_KEY event (value: 1 = pressed, 0 = released). */
    void onRawEvdevKey(int linuxCode, int value);

    /** Raw Linux EV_ABS axis event with both centered (-1..1) and trigger (0..1) normalized values. */
    void onRawEvdevAxis(int linuxCode, float normCentered, float normTrigger, int rawValue);

    /** Notifies whether EVIOCGRAB is active and the grabbed device name. */
    void onGamepadGrabStateChanged(boolean grabbed, String deviceName);
}
