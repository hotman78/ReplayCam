package jp.replaycam.app;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Only an explicit save creates a MediaStore entry. Never expose a partial file. */
final class ClipWriter {
    private static final java.util.concurrent.Executor IO = Executors.newSingleThreadExecutor();
    private static final AtomicBoolean busy = new AtomicBoolean();

    interface Result { void done(boolean ok, String message); }

    // Reserve before asking the camera for a snapshot. Limit memory use to one
    // export in flight, even if the Activity is recreated during the write.
    static boolean reserve() { return busy.compareAndSet(false, true); }

    static void submit(ContentResolver resolver, ReplayBuffer.Clip clip, MediaFormat video,
                       MediaFormat audio, int rotation, Runnable onSaving, Result result) {
        if (clip == null || clip.video.size() < 2 || video == null) {
            if (clip != null) clip.close();
            busy.set(false);
            result.done(false, "映像の準備中です。少し待ってから保存してください");
            return;
        }
        // The frozen clip ends before the cue. Success is reported separately.
        onSaving.run();
        IO.execute(() -> {
            boolean success = false;
            String message = "保存に失敗しました。空き容量を確認してください";
            try {
                write(resolver, clip, video, audio, rotation);
                success = true;
                float seconds = (clip.endUs - clip.startUs + 33_333L) / 1_000_000f;
                message = String.format(Locale.JAPAN, "%.1f 秒の動画を保存しました", seconds);
            } catch (IOException | RuntimeException error) {
                Log.e("ReplayCam", "Could not export MP4", error);
            } finally {
                clip.close();
                busy.set(false);
            }
            result.done(success, message);
        });
    }

    private static void write(ContentResolver resolver, ReplayBuffer.Clip clip,
                              MediaFormat video, MediaFormat audio, int rotation) throws IOException {
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date());
        Uri collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        ContentValues meta = new ContentValues();
        meta.put(MediaStore.MediaColumns.DISPLAY_NAME, "Replay_" + stamp + ".mp4");
        meta.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
        meta.put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/ReplayCam/");
        meta.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = resolver.insert(collection, meta);
        if (uri == null) throw new IOException("Cannot create video");
        boolean published = false;
        try {
            try (ParcelFileDescriptor out = resolver.openFileDescriptor(uri, "rw")) {
                if (out == null) throw new IOException("Cannot open output");
                MediaMuxer mux = new MediaMuxer(out.getFileDescriptor(),
                        MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                try {
                    mux.setOrientationHint(rotation);
                    int v = mux.addTrack(video);
                    int a = audio != null && clip.audio.size() >= 2 ? mux.addTrack(audio) : -1;
                    mux.start();
                    interleave(mux, clip, v, a);
                    mux.stop();
                } finally {
                    mux.release();
                }
            }
            meta.clear();
            meta.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(uri, meta, null, null) == 0) throw new IOException("Publish failed");
            published = true;
        } finally {
            if (!published) {
                try { resolver.delete(uri, null, null); }
                catch (RuntimeException error) { Log.e("ReplayCam", "Cleanup failed", error); }
            }
        }
    }

    private static void interleave(MediaMuxer mux, ReplayBuffer.Clip clip, int v, int a) {
        int vi = 0, ai = 0;
        int nv = clip.video.size(), na = a < 0 ? 0 : clip.audio.size();
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (vi < nv || ai < na) {
            boolean useVideo = ai == na || (vi < nv &&
                    clip.video.get(vi).ptsUs <= clip.audio.get(ai).ptsUs);
            ReplayBuffer.Sample s = useVideo ? clip.video.get(vi++) : clip.audio.get(ai++);
            info.set(0, s.size(), s.ptsUs - clip.startUs,
                    s.keyFrame ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
            mux.writeSampleData(useVideo ? v : a, s.data(), info);
        }
        // Without an explicit end PTS the MP4 writer repeats the previous
        // sample duration. A dropped frame can then extend the clip by seconds.
        info.set(0, 0, clip.endUs - clip.startUs + 33_333L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
        mux.writeSampleData(v, ByteBuffer.allocateDirect(1), info);
    }

    private ClipWriter() {}
}
