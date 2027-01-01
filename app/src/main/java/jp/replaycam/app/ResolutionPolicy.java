package jp.replaycam.app;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Selection and retry policy for modes supported by both the camera and AVC encoder. */
final class ResolutionPolicy {
    private ResolutionPolicy() {}

    static final class Mode {
        final int width;
        final int height;

        Mode(int width, int height) {
            this.width = width;
            this.height = height;
        }

        String id() { return width + "x" + height; }

        @Override public String toString() { return id(); }
        @Override public int hashCode() { return 31 * width + height; }
        @Override public boolean equals(Object other) {
            if (!(other instanceof Mode)) return false;
            Mode m = (Mode) other;
            return width == m.width && height == m.height;
        }
    }

    private static boolean commonHeight(int h) {
        return h == 1080 || h == 720 || h == 540 || h == 480 || h == 360 || h == 240;
    }

    private static boolean wide(Mode m) {
        // Allow for width rounding, e.g. 848, 852 and 854 at 480p.
        return Math.abs(9 * m.width - 16 * m.height) <= Math.max(72, 16 * m.height / 50);
    }

    // Compare candidates of the same height. Prefer a near-16:9 mode, then
    // the closest to 4:3 (e.g. VGA over anamorphic 720 by 480).
    private static int aspectPenalty(Mode m) {
        if (wide(m)) return Math.abs(9 * m.width - 16 * m.height);
        return 100_000 + Math.abs(3 * m.width - 4 * m.height);
    }

    /** Keep the menu short, with at most one actual mode per displayed height. */
    static List<Mode> choices(List<Mode> input) {
        Map<Integer, Mode> byHeight = new TreeMap<>(Collections.reverseOrder());
        for (Mode m : input) {
            if (m == null || m.width < 320 || m.width > 1920 || m.height <= 0 || m.height > 1080
                    || 5 * m.width < 6 * m.height || m.width > 2 * m.height) continue;
            Mode previous = byHeight.get(m.height);
            if (previous == null || aspectPenalty(m) < aspectPenalty(previous)
                    || (aspectPenalty(m) == aspectPenalty(previous) && m.width > previous.width)) {
                byHeight.put(m.height, m);
            }
        }
        List<Mode> menu = new ArrayList<>();
        for (Mode m : byHeight.values()) {
            if (commonHeight(m.height)) menu.add(m);
        }
        // Some cameras advertise intermediate sizes like 1024x576 instead of
        // 960x540. Preserve those, and useful nonstandard options on sparse lists.
        for (Mode m : byHeight.values()) {
            if (menu.size() >= 6) break;
            if (!commonHeight(m.height) && wide(m)) menu.add(m);
        }
        for (Mode m : byHeight.values()) {
            if (menu.size() >= 4) break;
            if (!menu.contains(m)) menu.add(m);
        }
        menu.sort((a, b) -> Integer.compare(b.height, a.height));
        return menu;
    }

    private static int hardwareScore(Mode m) {
        return Math.abs(m.width - 1280) + Math.abs(m.height - 720)
                + (m.width > 1280 || m.height > 720 ? 3000 : 0);
    }

    /** A failed menu choice must not remove alternate aspect ratios or rare sizes. */
    static List<Mode> attempts(List<Mode> input, String requestedId, boolean software, boolean lowMem) {
        List<Mode> modes = new ArrayList<>(new LinkedHashSet<>(input));
        modes.removeIf(m -> m == null || m.width <= 0 || m.height <= 0);
        final int target = lowMem ? 320 : 640;
        modes.sort((a, b) -> {
            boolean preferredA = a.id().equals(requestedId);
            boolean preferredB = b.id().equals(requestedId);
            if (preferredA != preferredB) return preferredA ? -1 : 1;
            if (software) {
                int widthOrder = Integer.compare(Math.abs(a.width - target), Math.abs(b.width - target));
                if (widthOrder != 0) return widthOrder;
            }
            int score = Integer.compare(hardwareScore(a), hardwareScore(b));
            if (score != 0) return score;
            int heightOrder = Integer.compare(b.height, a.height);
            return heightOrder != 0 ? heightOrder : Integer.compare(b.width, a.width);
        });
        return modes;
    }

    /** Target bits per second. Caps allow a five-minute history including 96 kbps AAC. */
    static int bitrate(Mode mode, boolean lowMem) {
        int ceiling = lowMem ? 1_850_000 : (mode.height <= 720 ? 3_800_000 : 4_500_000);
        long pixels = (long) mode.width * mode.height;
        return (int) Math.min(ceiling, Math.max(600_000L, 5L * pixels));
    }
}
