package jp.replaycam.app;

import java.nio.ByteBuffer;

/** >5 minutes at production packet sizes with delayed audio and a live export. */
public final class CaptureTest {
    static final long SECOND = 1_000_000L;
    static void check(boolean ok, String hint) { if (!ok) throw new AssertionError(hint); }

    private static void clocks() {
        VideoClock mono = new VideoClock();
        check(mono.convert(5_970_000, 18_000_000, 6_000_000) == 17_970_000, "clock offset");
        check(mono.convert(6_000_000, 18_150_000, 6_150_000) == 18_000_000, "pipeline jitter");
        VideoClock same = new VideoClock();
        check(same.convert(17_900_000, 18_000_000, 6_000_000) == 17_900_000, "realtime");
        VideoClock local = new VideoClock();
        check(local.convert(0, 18_000_000, 6_000_000) == 17_950_000, "stream origin");
        check(local.convert(5*SECOND, 23_025_000, 11_025_000) == 22_950_000, "stable offset");
    }

    static final class Memory implements ReplayBuffer.Allocator {
        long used, peak;
        @Override public ByteBuffer allocate(int n) {
            used += n;
            peak = Math.max(peak,used);
            return ByteBuffer.allocateDirect(n);
        }
        @Override public void release(ByteBuffer b) { used -= b.capacity(); }
    }

    private static void load(int rate, int limit) {
        Memory memory = new Memory();
        ReplayBuffer b = new ReplayBuffer(301, limit * 1024L * 1024L, memory);
        int average = rate / 8 / 30;
        byte[] sync = new byte[average * 6];
        byte[] delta = new byte[average * 24 / 29];
        byte[] audio = new byte[256];
        long audioPts = 0;
        for (int i=0; i<=30*334; ++i) {
            long pts = SECOND*i/30;
            boolean key = i%30 == 0;
            byte[] frame = key ? sync : delta;
            ByteBuffer.wrap(frame).putInt(i);
            b.addVideo(frame,pts,key);
            while (audioPts * 1024L * SECOND / 48000L < pts-70_000) {
                b.addAudio(audio, audioPts++ * 1024L * SECOND / 48000L);
            }
        }
        for (int duration : new int[]{10,15,30,60,120,300}) {
            long tap = 333_780_000L;
            try (ReplayBuffer.Clip c = b.snapshot(duration,tap)) {
                check(c.startUs == (333-duration)*SECOND, "start "+duration);
                check(c.endUs <= tap && c.endUs > tap-34_000, "end "+duration);
                check(c.video.get(0).keyFrame, "missing key frame");
                check(c.audio.size() >= duration*46, "incomplete audio");
                check(c.audio.get(0).ptsUs >= c.startUs, "early audio");
                check(c.audio.get(c.audio.size()-1).ptsUs <= c.endUs, "late audio");
                check(c.video.get(0).data().getInt() == (333-duration)*30, "frame mutation");
                if (duration == 300) {
                    b.clear();
                    check(c.video.get(0).data().getInt() == 990, "lost snapshot on reset");
                    System.out.println(rate+" bps, "+c.bytes+" bytes exported, peak pages "+memory.peak+" bytes");
                }
            }
        }
        check(memory.used==0,"release");
    }

    public static void main(String[] args) {
        clocks();
        load(1_850_000,96);
        load(3_800_000,192);
        System.out.println("Capture: clock and all six windows passed at both bitrates.");
    }
}
