package jp.replaycam.app;

import android.media.MediaActionSound;
import android.util.Log;

/** Main-thread owner. Never changes volume, output route or ringer mode. */
final class CaptureSounds {
    private static final String TAG = "ReplayCamSound";
    private MediaActionSound player;

    CaptureSounds() {
        try {
            player = new MediaActionSound();
            player.load(MediaActionSound.START_VIDEO_RECORDING);
            player.load(MediaActionSound.SHUTTER_CLICK);
        } catch (RuntimeException failure) {
            // play() also supports on-demand loading.
            Log.w(TAG, "Cannot preload camera cues", failure);
        }
    }

    void recordingStarted() { play(MediaActionSound.START_VIDEO_RECORDING); }
    void savingClip() { play(MediaActionSound.SHUTTER_CLICK); }

    private void play(int cue) {
        if (player == null) return;
        try {
            player.play(cue);
            Log.i(TAG, cue == MediaActionSound.START_VIDEO_RECORDING ? "start requested" : "save requested");
        } catch (RuntimeException failure) {
            Log.w(TAG, "Camera cue unavailable", failure);
        }
    }

    void release() {
        if (player == null) return;
        try { player.release(); }
        catch (RuntimeException failure) { Log.w(TAG, "Releasing camera cues", failure); }
        finally { player = null; }
    }
}
