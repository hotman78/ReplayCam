package android.media;

import java.util.ArrayList;
import java.util.List;

/** Test double only. This folder is outside the Android app module. */
public final class MediaActionSound {
    public static final int START_VIDEO_RECORDING = 2, SHUTTER_CLICK = 0;
    public static final List<String> events = new ArrayList<>();
    public static boolean fail;
    public void load(int sound) { events.add("load" + sound); }
    public void play(int sound) {
        if (fail) throw new IllegalStateException("audio unavailable");
        events.add("play" + sound);
    }
    public void release() { events.add("release"); }
}
