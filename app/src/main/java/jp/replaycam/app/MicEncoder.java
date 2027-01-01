package jp.replaycam.app;

import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** One microphone session. All callbacks run on its audio thread. */
final class MicEncoder {
    interface Listener {
        void onAudioFormat(MediaFormat format);
        void onAudio(byte[] data, long ptsUs);
        void onAudioFailure(String message);
    }

    private static final int CHANNEL = AudioFormat.CHANNEL_IN_MONO;
    private static final int PCM = AudioFormat.ENCODING_PCM_16BIT;
    private static final int FRAMES = 1024; // one AAC-LC access unit
    private final Listener listener;
    private final Thread worker;
    private volatile boolean closed;

    MicEncoder(Listener listener) {
        this.listener = listener;
        worker = new Thread(this::record, "ReplayCam-Audio");
    }

    void start() {
        if (!closed) worker.start();
    }

    void stop() {
        closed = true;
        if (Thread.currentThread() == worker) return;
        try {
            worker.join(1500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // The caller requests RECORD_AUDIO before starting a session. Permission
    // revocation is handled by the same fail-to-video-only path as device loss.
    @SuppressLint("MissingPermission")
    private static AudioRecord openMic() throws IOException {
        for (int rate : new int[] {48000, 44100}) {
            int min = AudioRecord.getMinBufferSize(rate, CHANNEL, PCM);
            if (min <= 0) continue;
            AudioRecord mic;
            try {
                mic = new AudioRecord(MediaRecorder.AudioSource.MIC, rate, CHANNEL, PCM,
                        Math.max(min, 8 * FRAMES * 2));
            } catch (IllegalArgumentException unsupported) {
                continue;
            }
            if (mic.getState() == AudioRecord.STATE_INITIALIZED) return mic;
            mic.release();
        }
        throw new IOException("No usable mono microphone");
    }

    private void record() {
        AudioRecord mic = null;
        MediaCodec codec = null;
        String failure = null;
        try {
            if (closed) return;
            mic = openMic();
            int rate = mic.getSampleRate();
            MediaFormat format = MediaFormat.createAudioFormat(
                    MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1);
            format.setInteger(MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            format.setInteger(MediaFormat.KEY_BIT_RATE, 96000);
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAMES * 2);
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            if (closed) return;
            mic.startRecording();
            if (mic.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IOException("AudioRecord did not start");
            }
            pump(mic, codec, rate);
        } catch (IOException | RuntimeException error) {
            Log.w("ReplayCam", "Microphone unavailable", error);
            failure = "マイクを使用できないため、映像のみ記録します";
        } finally {
            if (mic != null) {
                try { mic.stop(); } catch (RuntimeException ignored) {}
                try { mic.release(); } catch (RuntimeException ignored) {}
            }
            if (codec != null) {
                // No EOS drain: the caller has stopped keeping new samples.
                try { codec.release(); } catch (RuntimeException ignored) {}
            }
        }
        if (!closed && failure != null) listener.onAudioFailure(failure);
    }

    private void pump(AudioRecord mic, MediaCodec codec, int rate) throws IOException {
        short[] pcm = new short[FRAMES];
        int filled = 0;
        long framesSent = 0;
        long originUs = 0;
        long lastOutputUs = nowUs();
        AudioTimestamp stamp = new AudioTimestamp();
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (!closed) {
            if (drain(codec, info)) lastOutputUs = nowUs();
            if (nowUs() - lastOutputUs > 3_000_000L) {
                throw new IOException("No encoded audio");
            }
            // A blocking read could prevent teardown after a mic route change.
            if (filled < FRAMES) {
                int count = mic.read(pcm, filled, FRAMES - filled, AudioRecord.READ_NON_BLOCKING);
                if (count < 0) throw new IOException("AudioRecord.read: " + count);
                filled += count;
                if (filled < FRAMES) {
                    SystemClock.sleep(Math.max(2, (FRAMES - filled) * 1000 / rate));
                    continue;
                }
            }
            int index = codec.dequeueInputBuffer(10000);
            if (index < 0) continue;
            ByteBuffer input = codec.getInputBuffer(index);
            if (input == null || input.capacity() < FRAMES * 2) {
                throw new IOException("Invalid AAC input buffer");
            }
            input.clear();
            input.order(ByteOrder.nativeOrder()).asShortBuffer().put(pcm);

            // Anchor PCM frame zero to BOOTTIME (the video timeline). Count
            // frames between clock checks to avoid polling/scheduling jitter.
            if (framesSent % (FRAMES * 4) == 0) {
                long fallback = nowUs() - (framesSent + FRAMES) * 1_000_000L / rate;
                long estimate = fallback;
                if (mic.getTimestamp(stamp, AudioTimestamp.TIMEBASE_BOOTTIME)
                        == AudioRecord.SUCCESS && stamp.framePosition > 0) {
                    long measured = stamp.nanoTime / 1000L - stamp.framePosition * 1_000_000L / rate;
                    if (Math.abs(measured - fallback) < 250_000L) estimate = measured;
                }
                // Ease in corrections for clock drift without going backwards.
                // A substantial forward jump indicates lost input after a
                // capture overrun. Resume on the live clock instead of drifting.
                if (framesSent == 0 || estimate > originUs + 250_000L) originUs = estimate;
                else originUs += Math.max(-1000L, Math.min(1000L, estimate - originUs));
            }
            long ptsUs = originUs + framesSent * 1_000_000L / rate;
            codec.queueInputBuffer(index, 0, FRAMES * 2, ptsUs, 0);
            framesSent += FRAMES;
            filled = 0;
        }
    }

    private boolean drain(MediaCodec codec, MediaCodec.BufferInfo info) throws IOException {
        boolean sent = false;
        while (!closed) {
            int index = codec.dequeueOutputBuffer(info, 0);
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                listener.onAudioFormat(codec.getOutputFormat());
            } else if (index < 0) {
                break;
            } else {
                try {
                    if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        ByteBuffer output = codec.getOutputBuffer(index);
                        if (output == null) throw new IOException("Missing AAC buffer");
                        byte[] bytes = new byte[info.size];
                        output.position(info.offset);
                        output.get(bytes);
                        listener.onAudio(bytes, info.presentationTimeUs);
                        sent = true;
                    }
                } finally {
                    codec.releaseOutputBuffer(index, false);
                }
            }
        }
        return sent;
    }

    private static long nowUs() {
        return SystemClock.elapsedRealtimeNanos() / 1000L;
    }
}
