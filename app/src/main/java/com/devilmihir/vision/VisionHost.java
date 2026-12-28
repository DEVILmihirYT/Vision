package com.devilmihir.vision;

/** Callbacks from command handlers back into the Vision session. */
public interface VisionHost {
    void requestSleep();
    void requestStop();
}
