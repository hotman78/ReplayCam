package jp.replaycam.app;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;

/** Host-side tests. Uses no Android runtime or third-party dependencies. */
public final class ReplayBufferTest {
    private static final long S = 1_000_000L;

    private static void check(boolean ok, String description) {
        if (!ok) throw new AssertionError(description);
    }

    private static void checkClip(ReplayBuffer.Clip clip, long endUs, long budget) {
        check(clip.video.get(0).keyFrame, "must start with a keyframe");
        check(clip.video.get(0).ptsUs == clip.startUs, "video start");
        long bytes = 0;
        long last = -1;
        for (ReplayBuffer.Sample v : clip.video) {
            check(v.ptsUs > last, "video PTS strictly increasing");
            last = v.ptsUs;
            bytes += v.size();
        }
        check(last == clip.endUs && last <= endUs, "video end");
        last = -1;
        for (ReplayBuffer.Sample a : clip.audio) {
            check(a.ptsUs > last, "audio PTS strictly increasing");
            check(a.ptsUs >= clip.startUs && a.ptsUs <= clip.endUs, "audio inside video");
            last = a.ptsUs;
            bytes += a.size();
        }
        check(bytes == clip.bytes && bytes <= budget, "clip payload size");
    }

    private static long clipStart(ReplayBuffer b, int seconds, long endUs) {
        try (ReplayBuffer.Clip c = b.snapshot(seconds, endUs)) {
            return c.startUs;
        }
    }

    private static void startupAndAudio() {
        ReplayBuffer b = new ReplayBuffer(5, 1000);
        b.addVideo(new byte[8], S, false);
        b.addAudio(new byte[4], S);
        b.addAudio(new byte[5], 2*S);
        b.addAudio(new byte[6], 3*S);
        check(b.snapshot(5, 5*S) == null && b.durationUs() == 0, "no sync frame");
        b.addVideo(new byte[12], 2*S, true);
        check(b.snapshot(2, 2*S - 1) == null, "request predates first key");
        b.addVideo(new byte[7], 2*S, false);  // duplicate
        b.addVideo(new byte[7], 2*S - 1, true);  // backwards
        b.addVideo(new byte[9], 3*S, false);
        b.addVideo(new byte[9], 4*S, false);
        b.addAudio(new byte[3], 3*S + S/4);  // behind video
        b.addAudio(new byte[2], 5*S);         // ahead of video
        b.addAudio(new byte[2], 5*S);         // duplicate
        check(b.bytes() == 46, "live byte count");
        ReplayBuffer.Clip c = b.snapshot(5, 3*S + S/2);
        checkClip(c, 3*S + S/2, 1000);
        check(c.video.size() == 2 && c.audio.size() == 2 && c.bytes == 32, "exact range");
        c.close();
        try (ReplayBuffer.Clip late = b.snapshot(5, 4*S);
             ReplayBuffer.Clip first = b.snapshot(5, 2*S)) {
            check(late.audio.size() == 3, "late audio retained");
            check(first.video.size() == 1, "single keyframe");
        }
        b.clear();
    }

    private static void rollingWindow() {
        ReplayBuffer b = new ReplayBuffer(4, 1000);
        for (int i = 0; i <= 15; i++) {
            b.addVideo(new byte[8], i*S/2, i%4 == 0);
            b.addAudio(new byte[3], i*S/2);
        }
        check(b.durationUs() == 11*S/2 && b.bytes() == 132, "one GOP boundary");
        ReplayBuffer.Clip c = b.snapshot(4, Long.MAX_VALUE);
        checkClip(c, Long.MAX_VALUE, 1000);
        check(c.startUs == 2*S && c.endUs == 15*S/2, "future end clamps to last video");
        check(clipStart(b, 1, 7*S) == 6*S, "cut exactly on keyframe");
        check(clipStart(b, 1, 7*S - 1) == 4*S, "cut just before keyframe");
        check(clipStart(b, 1, 15*S/2) == 6*S, "shorter window");
        b.addVideo(new byte[8], 8*S, true);
        check(b.durationUs() == 4*S && b.bytes() == 96, "evict whole GOP and audio");
        b.clear();
        check(b.bytes() == 0 && b.durationUs() == 0 && b.snapshot(1, 9*S) == null, "reset");
        b.addVideo(new byte[42], 0, true);
        check(c.video.size() == 12 && c.audio.size() == 12 && c.bytes == 132, "isolated snapshot");
        try {
            c.video.clear();
            throw new AssertionError("mutable snapshot");
        } catch (UnsupportedOperationException expected) {
            // The writer sees read-only sample lists.
        }
        c.close();
        b.clear();
    }

    private static void resizeAndMute() {
        ReplayBuffer b = new ReplayBuffer(60, 1000);
        for (int i = 0; i <= 45; i++) {
            b.addVideo(new byte[4], i*S, true);
            b.addAudio(new byte[1], i*S);
        }
        b.setCapacitySeconds(15);
        check(b.durationUs() == 15*S && b.bytes() == 80, "shorten immediately");
        b.setCapacitySeconds(30);
        check(b.durationUs() == 15*S && b.bytes() == 80, "preserve existing tail");
        b.addVideo(new byte[4], 46*S, true);
        check(b.durationUs() == 16*S, "extend immediately");
        ReplayBuffer.Clip c = b.snapshot(30, 46*S);
        b.clearAudio();
        try (ReplayBuffer.Clip muted = b.snapshot(30, 46*S)) {
            check(b.bytes() == 68 && muted.audio.isEmpty(), "clear audio only");
        }
        check(c.audio.size() == 16, "saved clip keeps its original audio");
        c.close();
        b.addAudio(new byte[1], 46*S);
        b.setCapacitySeconds(10);
        check(b.bytes() == 45 && b.durationUs() == 10*S, "audio resumes");
        b.clear();
    }

    private static void byteBudget() {
        ReplayBuffer b = new ReplayBuffer(60, 32);
        b.addVideo(new byte[16], 0, true);
        b.addAudio(new byte[8], 0);
        b.addVideo(new byte[8], S, false);
        b.addVideo(new byte[10], 2*S, true);
        check(b.bytes() == 10 && clipStart(b, 60, 2*S) == 2*S, "drop GOP under pressure");
        b.addAudio(new byte[4], 0);
        check(b.bytes() == 10, "reject stale audio");
        b.addVideo(new byte[22], 3*S, false);
        b.addAudio(new byte[1], 3*S);
        check(b.bytes() == 32 && b.durationUs() == S, "prioritize only decodable GOP");
        b.addVideo(new byte[1], 4*S, false);
        b.addVideo(new byte[1], 5*S, false);
        check(b.bytes() == 0 && b.snapshot(60, 5*S) == null, "oversized GOP reset");
        b.addVideo(new byte[40], 6*S, true);
        check(b.bytes() == 0, "oversized sync frame");
        b.addVideo(new byte[8], 7*S, true);
        check(clipStart(b, 60, 7*S) == 7*S, "recover on next sync frame");
        b.clear();
    }

    private static void randomWindows() {
        Random rng = new Random(7357);
        ReplayBuffer b = new ReplayBuffer(60, 200_000);
        long base = 6_000_000_000_000L;
        for (int i = 0; i <= 3600; i++) {
            long now = base + i * 100_000L;
            b.addVideo(new byte[17], now, i % 10 == 0);
            b.addAudio(new byte[5], now - 10_000L);
            int seconds = rng.nextInt(60) + 1;
            long target = now - seconds*S;
            long expected = Math.max(base, target - target%S);
            try (ReplayBuffer.Clip c = b.snapshot(seconds, now)) {
                checkClip(c, now, 200_000);
                check(c.startUs == expected && c.endUs == now, "selected closest preceding sync");
                check(c.video.size() == (now - expected) / 100_000L + 1, "no holes");
            }
        }
        b.clear();
    }

    private static void concurrentAccess() throws InterruptedException {
        ReplayBuffer b = new ReplayBuffer(15, 4096);
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread video = new Thread(() -> {
            for (int i = 0; i < 5000; i++) b.addVideo(new byte[50], i*33333L, i%30 == 0);
        });
        Thread audio = new Thread(() -> {
            for (int i = 0; i < 8000; i++) b.addAudio(new byte[6], i*21000L);
        });
        Thread reader = new Thread(() -> {
            for (int i = 0; i < 1500; i++) {
                try (ReplayBuffer.Clip c = b.snapshot(10, Long.MAX_VALUE)) {
                    if (c != null) checkClip(c, Long.MAX_VALUE, 4096);
                }
                check(b.bytes() <= 4096, "live budget");
            }
        });
        Thread[] all = {video, audio, reader};
        for (Thread t : all) {
            t.setUncaughtExceptionHandler((thread, e) -> error.compareAndSet(null, e));
            t.start();
        }
        for (Thread t : all) t.join();
        if (error.get() != null) throw new AssertionError(error.get());
        b.clear();
    }

    private static final class TrackingAllocator implements ReplayBuffer.Allocator {
        final IdentityHashMap<ByteBuffer, Boolean> pages = new IdentityHashMap<>();
        int allocated;
        int released;
        boolean fail;

        @Override public ByteBuffer allocate(int bytes) {
            if (fail) throw new OutOfMemoryError("simulated allocation failure");
            ByteBuffer page = ByteBuffer.allocateDirect(bytes);
            pages.put(page, Boolean.TRUE);
            allocated++;
            return page;
        }

        @Override public void release(ByteBuffer page) {
            check(pages.remove(page) != null, "no double release or release of slices");
            released++;
            // Poison the memory, exposing accidental reads after unmapping.
            for (int i = 0; i < page.capacity(); i++) page.put(i, (byte) 0xff);
        }

        void assertReleased() {
            check(allocated == released && pages.isEmpty(), "all pages released");
        }
    }

    private static void fill(ReplayBuffer b, int startFrame, int endFrame) {
        byte[] frame = new byte[2048];
        byte[] audio = new byte[180];
        for (int i = startFrame; i <= endFrame; i++) {
            long pts = i*S/30;
            frame[0] = (byte) i;
            frame[frame.length-1] = (byte) (i+1);
            audio[0] = (byte) (i+2);
            b.addVideo(frame, pts, i%30 == 0);
            b.addAudio(audio, pts);
        }
    }

    private static void verifyPackets(ReplayBuffer.Clip clip) {
        for (ReplayBuffer.Sample s : clip.video) {
            int i = (int) Math.round(s.ptsUs * 30.0 / S);
            ByteBuffer view = s.data();
            check(view.isDirect() && view.position() == 0 && view.limit() == s.size()
                    && view.capacity() == s.size(), "exact direct slice");
            check(view.get() == (byte) i && view.get(s.size()-1) == (byte) (i+1), "stable video");
            check(s.data().position() == 0, "slice position is independent");
        }
        for (ReplayBuffer.Sample s : clip.audio) {
            int i = (int) Math.round(s.ptsUs * 30.0 / S);
            check(s.data().get() == (byte) (i+2), "stable audio");
        }
    }

    private static void longReplay() throws InterruptedException {
        TrackingAllocator memory = new TrackingAllocator();
        long budget = 21L << 20;
        ReplayBuffer b = new ReplayBuffer(120, budget, memory);
        fill(b, 0, 3600);
        check(b.durationUs() == 120*S, "two minutes");
        b.setCapacitySeconds(300);
        fill(b, 3601, 9000);
        check(b.durationUs() == 300*S, "five minutes at 30 fps");
        int initialPages = memory.pages.size();
        ReplayBuffer.Clip first = b.snapshot(300, 300*S);
        ReplayBuffer.Clip second = b.snapshot(120, 300*S);
        check(first.video.size() == 9001 && second.video.size() == 3601, "full replay lengths");
        check(initialPages == memory.allocated && initialPages < 26, "packed pages, no export copy");
        checkClip(first, 300*S, budget);
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread camera = new Thread(() -> fill(b, 9001, 18120));
        camera.setUncaughtExceptionHandler((t, e) -> error.set(e));
        camera.start();
        verifyPackets(first);
        verifyPackets(second);
        camera.join();
        if (error.get() != null) throw new AssertionError(error.get());
        b.clear();
        check(memory.pages.size() == initialPages, "only exported pages remain");
        verifyPackets(first);
        first.close();
        first.close();
        check(memory.pages.size() < initialPages, "release unshared pages on first close");
        verifyPackets(second);
        second.close();
        memory.assertReleased();
    }

    private static void pageFailures() {
        TrackingAllocator mem = new TrackingAllocator();
        ReplayBuffer b = new ReplayBuffer(300, 4L << 20, mem);
        b.addVideo(new byte[23], 0, true);
        b.addVideo(new byte[1_500_000], S, true);
        b.addVideo(new byte[16], 2*S, true);
        check(mem.pages.size() == 2, "dedicated oversized frame preserves tail");
        mem.fail = true;
        try {
            b.addAudio(new byte[12], 2*S);
            throw new AssertionError("allocation failure was swallowed");
        } catch (IllegalStateException expected) {
            check(b.bytes() == 1_500_039, "failed allocation keeps existing samples intact");
        }
        mem.fail = false;
        b.clear();
        mem.assertReleased();
        ReplayBuffer limited = new ReplayBuffer(300, 64, mem);
        List<ReplayBuffer.Clip> stalled = new ArrayList<>();
        try {
            for (int i = 0; i < 100; i++) {
                limited.addVideo(new byte[64], i*S, true);
                stalled.add(limited.snapshot(300, i*S));
                limited.clear();
            }
            throw new AssertionError("unbounded outstanding exports");
        } catch (IllegalStateException expected) {
            check(!stalled.isEmpty(), "mapping limit triggered");
        } finally {
            for (ReplayBuffer.Clip c : stalled) c.close();
            limited.clear();
        }
        mem.assertReleased();
    }

    public static void main(String[] args) throws InterruptedException {
        startupAndAudio();
        rollingWindow();
        resizeAndMute();
        byteBudget();
        randomWindows();
        concurrentAccess();
        longReplay();
        pageFailures();
        System.out.println("ReplayBuffer: all 8 test groups passed.");
    }
}
