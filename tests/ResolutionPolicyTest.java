package jp.replaycam.app;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

import jp.replaycam.app.ResolutionPolicy.Mode;

public final class ResolutionPolicyTest {
    private static final Mode FHD = new Mode(1920, 1080);
    private static final Mode HD = new Mode(1280, 720);
    private static final Mode VGA = new Mode(640, 480);
    private static final Mode QVGA = new Mode(320, 240);

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void menus() {
        check(FHD.id().equals("1920x1080"), "stable preference key");
        check(FHD.equals(new Mode(1920, 1080)) && !FHD.equals(HD), "mode identity");
        List<Mode> full = Arrays.asList(
                VGA, QVGA, new Mode(960, 720), new Mode(1280, 960), new Mode(3840, 2160),
                new Mode(1024, 576), new Mode(640, 360), new Mode(1920, 1080),
                new Mode(848, 480), new Mode(854, 480), new Mode(960, 540), FHD, HD,
                new Mode(720, 480), new Mode(1440, 1080));
        List<Mode> expected = Arrays.asList(FHD, HD, new Mode(960, 540), new Mode(854, 480),
                new Mode(640, 360), QVGA);
        check(ResolutionPolicy.choices(full).equals(expected), "common modes and aspect preference");
        List<Mode> reversed = new ArrayList<>(full);
        Collections.reverse(reversed);
        check(ResolutionPolicy.choices(reversed).equals(expected), "enumeration order independence");
        Mode middle = new Mode(1024, 576);
        Mode cif = new Mode(352, 288);
        check(ResolutionPolicy.choices(Arrays.asList(HD, VGA, middle, cif, new Mode(720, 480)))
                .equals(Arrays.asList(HD, middle, VGA, cif)), "sparse list and VGA preference");
        check(ResolutionPolicy.choices(Arrays.asList(new Mode(160, 120), new Mode(2048, 1080),
                new Mode(1600, 1200), new Mode(640, 640), new Mode(1920, 480),
                new Mode(480, 640), new Mode(400, 0))).isEmpty(), "menu dimensions and aspect");
        check(ResolutionPolicy.choices(Collections.singletonList(cif)).equals(
                Collections.singletonList(cif)), "rare mode as only choice");
    }

    private static void retries() {
        Mode rare = new Mode(352, 288);
        List<Mode> input = Arrays.asList(rare, HD, VGA, FHD, new Mode(960, 720),
                new Mode(1280, 720), QVGA, new Mode(480, 480));
        for (boolean low : new boolean[]{false, true}) {
            for (boolean software : new boolean[]{false, true}) {
                Mode target = software ? (low ? QVGA : VGA) : HD;
                for (String key : new String[]{null, "", "auto", "unsupported"}) {
                    List<Mode> modes = ResolutionPolicy.attempts(input, key, software, low);
                    check(modes.get(0).equals(target), "automatic default");
                    check(modes.size() == 7 && new HashSet<>(modes).equals(new HashSet<>(input)),
                            "deduplicated retries include hidden modes");
                }
                List<Mode> requested = ResolutionPolicy.attempts(input, FHD.id(), software, low);
                check(requested.remove(0).equals(FHD) && requested.get(0).equals(target),
                        "user selection then automatic fallback");
                check(ResolutionPolicy.attempts(requested, FHD.id(), software, low).equals(requested),
                        "failed mode cannot reappear");
                check(ResolutionPolicy.attempts(input, rare.id(), software, low).get(0).equals(rare),
                        "unusual but supported request");
            }
        }
        check(input.size() == 8 && input.get(0).equals(rare), "input left intact");
        check(ResolutionPolicy.attempts(Collections.emptyList(), null, false, false).isEmpty(),
                "no compatible streams");
    }

    private static void rates() {
        check(ResolutionPolicy.bitrate(FHD, false) == 4_500_000, "1080p cap");
        check(ResolutionPolicy.bitrate(HD, false) == 3_800_000, "720p cap");
        check(ResolutionPolicy.bitrate(HD, true) == 1_850_000
                && ResolutionPolicy.bitrate(FHD, true) == 1_850_000, "low-memory cap");
        check(ResolutionPolicy.bitrate(VGA, false) == 1_536_000, "VGA rate");
        check(ResolutionPolicy.bitrate(QVGA, false) == 600_000, "floor");
        for (boolean low : new boolean[]{false, true}) {
            long budget = (low ? 96L : 192L) << 20;
            for (Mode m : Arrays.asList(FHD, HD, new Mode(960, 540), VGA, QVGA)) {
                // Include audio, the latency allowance and a boundary GOP.
                long bytes = (ResolutionPolicy.bitrate(m, low) + 96_000L) * 302 / 8;
                check(bytes < budget, "nominal 302s budget for " + m);
            }
        }
    }

    private static void retainFiveMinutes(boolean low) {
        int rate = ResolutionPolicy.bitrate(FHD, low);
        long budget = (low ? 96L : 192L) << 20;
        ReplayBuffer ring = new ReplayBuffer(301, budget, new ReplayBuffer.Allocator() {
            public ByteBuffer allocate(int bytes) { return ByteBuffer.allocateDirect(bytes); }
            public void release(ByteBuffer page) { }
        });
        int bytesPerSecond = rate / 8;
        byte[] key = new byte[bytesPerSecond / 5];
        byte[] delta = new byte[(bytesPerSecond - key.length) / 29];
        byte[] audio = new byte[256]; // 96 kbps AAC, 48 kHz, 1024 samples per packet.
        long packet = 0;
        for (int frame = 0; frame <= 305 * 30; frame++) {
            long pts = frame * 1_000_000L / 30;
            boolean sync = frame % 30 == 0;
            ring.addVideo(sync ? key : delta, pts, sync);
            while (packet * 1024 * 1_000_000 / 48000 <= pts) {
                ring.addAudio(audio, packet++ * 1024 * 1_000_000 / 48000);
            }
        }
        try (ReplayBuffer.Clip clip = ring.snapshot(300, 304_800_000L)) {
            check(clip.startUs == 4_000_000L && clip.endUs == 304_800_000L, "five-minute retention");
            check(clip.audio.size() > 14_000 && clip.video.size() == 9025, "complete A/V packets");
            check(clip.bytes <= budget, "five-minute payload fits");
            System.out.println("1080p target " + rate + " bps: " + clip.bytes + " bytes in replay");
        } finally {
            ring.clear();
        }
    }

    public static void main(String[] args) {
        menus();
        retries();
        rates();
        retainFiveMinutes(false);
        retainFiveMinutes(true);
        System.out.println("Resolution: menus, retries, rates and five-minute retention passed.");
    }
}
