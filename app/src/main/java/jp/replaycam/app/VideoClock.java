package jp.replaycam.app;

/** Map camera encoder timestamps to BOOTTIME while preserving frame intervals. */
final class VideoClock {
    private boolean initialized;
    private long offsetUs;

    long convert(long ptsUs, long bootUs, long monoUs) {
        if (!initialized) {
            // Camera2's video surfaces normally deliver CLOCK_MONOTONIC.
            // Some devices instead supply BOOTTIME or session-relative PTS.
            if (ptsUs <= monoUs + 10_000 && monoUs - ptsUs < 2_000_000)
                offsetUs = bootUs - monoUs;
            else if (ptsUs <= bootUs + 10_000 && bootUs - ptsUs < 2_000_000)
                offsetUs = 0;
            else offsetUs = bootUs - ptsUs - 50_000;
            initialized = true;
        }
        return ptsUs + offsetUs;
    }
}
