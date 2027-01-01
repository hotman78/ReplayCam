package jp.replaycam.app;

import android.media.MediaActionSound;
import java.util.Arrays;

public final class CaptureSoundsTest {
    public static void main(String[] args) {
        CaptureSounds sounds = new CaptureSounds();
        sounds.recordingStarted();
        sounds.savingClip();
        MediaActionSound.fail = true;
        sounds.savingClip();
        MediaActionSound.fail = false;
        sounds.savingClip();
        sounds.recordingStarted();
        sounds.release();
        sounds.release();
        sounds.savingClip();
        if (!MediaActionSound.events.equals(Arrays.asList("load2", "load0", "play2", "play0",
                "play0", "play2", "release")))
            throw new AssertionError(MediaActionSound.events);
        System.out.println("CaptureSounds: preloading, cue types, audio error recovery and release passed.");
    }
}
