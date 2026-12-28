package com.devilmihir.vision;

/** Callbacks from command handlers back into the Vision session. */
public interface VisionHost {
    void requestSleep();
    void requestStop();

    /**
     * Schedules a command to run after delayMs (max 24h) while the session is
     * alive. Returns the absolute wall-clock due time, or -1 if the session is
     * not running or the delay is out of range.
     */
    long scheduleTask(String command, long delayMs);
}
