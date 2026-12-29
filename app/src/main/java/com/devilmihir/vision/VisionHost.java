package com.devilmihir.vision;

/** Callbacks from command handlers back into the Vision assistant service. */
public interface VisionHost {
    void requestSleep();
    void requestStop();

    /**
     * Schedules a command to run after delayMs (built-in max 24h) while Vision
     * is running. Returns the absolute wall-clock due time, or -1 if Vision is
     * not running or the delay is out of range.
     */
    long scheduleTask(String command, long delayMs);
}
