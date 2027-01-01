package jp.replaycam.app;

import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.content.Context;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.*;
import android.system.ErrnoException;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.Surface;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import jp.replaycam.app.ResolutionPolicy.Mode;
import java.util.List;

/** Camera callbacks, save requests and shutdown are serialized on CONTROL.
 *  File I/O never runs on either producer thread. */
final class ReplaySession {
    interface Listener {
        void configured(ReplaySession source, Quality quality, int sensor, boolean front, boolean canFlip);
        void failure(ReplaySession source, String message);
        void micFailure(ReplaySession source, String message);
    }

    /** A snapshot of recording sizes for one lens and its actual AVC encoder. */
    static final class Quality {
        final List<Mode> options;
        final Mode current, automatic;
        final String requested;
        final boolean lowMemory;

        Quality(List<Mode> available, Mode current, String requested, boolean software, boolean lowMemory) {
            this.current = current;
            this.requested = requested;
            this.lowMemory = lowMemory;
            this.automatic = ResolutionPolicy.attempts(available, "", software, lowMemory).get(0);
            List<Mode> shown = new ArrayList<>(ResolutionPolicy.choices(available));
            // Always include the actual recording size, even if another width
            // would normally be preferred for this height in the picker.
            if (!shown.contains(current)) {
                shown.removeIf(v -> v.height == current.height);
                shown.add(current);
                shown.sort((a,b) -> Integer.compare(b.height,a.height));
            }
            options = Collections.unmodifiableList(shown);
        }
    }

    private static final String TAG = "ReplayCam", AVC = MediaFormat.MIMETYPE_VIDEO_AVC;
    private static final long MB = 1024L * 1024L;
    private static final Handler CONTROL;
    static {
        HandlerThread worker = new HandlerThread("ReplayCam-Camera");
        worker.start();
        CONTROL = new Handler(worker.getLooper());
    }

    // Anonymous mappings allocated on demand. No file in the media library or cache.
    private static final ReplayBuffer.Allocator PAGES = new ReplayBuffer.Allocator() {
        public ByteBuffer allocate(int bytes) {
            try (SharedMemory memory = SharedMemory.create("ReplayCam", bytes)) {
                return memory.mapReadWrite();
            } catch (ErrnoException e) {
                throw new IllegalStateException("Cannot allocate video memory", e);
            }
        }
        public void release(ByteBuffer page) { SharedMemory.unmap(page); }
    };

    private final Context app;
    private final SurfaceTexture texture;
    private final Listener listener;
    private final ReplayBuffer ring;
    private final boolean lowMemory;
    private final List<Mode> candidates = new ArrayList<>();
    private String requestedId = "";
    private List<Size> previews;
    private boolean software, checkedEncoder;
    private final VideoClock clock = new VideoClock();
    private CameraCharacteristics characteristics;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private MediaCodec encoder;
    private Surface preview, input;
    private MediaFormat videoFormat, audioFormat;
    private boolean front, canFlip, started, closed, wantAudio;
    private int sensor, audioGeneration;
    private MicEncoder mic;
    private long lastFrameMs;
    private volatile long availableUs;
    private Runnable pending;

    ReplaySession(Context context, SurfaceTexture texture, int seconds, Listener listener) {
        app = context.getApplicationContext();
        this.texture = texture;
        this.listener = listener;
        ActivityManager manager = app.getSystemService(ActivityManager.class);
        ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
        manager.getMemoryInfo(info);
        lowMemory = manager.isLowRamDevice() || info.totalMem < 3072 * MB || info.lowMemory;
        // Keep an extra second so the requested GOP survives encoder latency.
        ring = new ReplayBuffer(seconds + 1, (lowMemory ? 96 : 192) * MB, PAGES);
    }

    void start(boolean selfie, boolean audio, String backSize, String frontSize) {
        CONTROL.post(() -> {
            wantAudio = audio;
            try { openCamera(selfie, backSize, frontSize); }
            catch (CameraAccessException | RuntimeException e) {
                fail("カメラを開けません。ほかのカメラアプリを閉じてください", e);
            }
        });
    }

    long durationUs() { return availableUs; }

    void setDuration(int seconds) {
        CONTROL.post(() -> {
            if (closed) return;
            flushPending();
            ring.setCapacitySeconds(seconds + 1);
            availableUs = ring.durationUs();
        });
    }

    void setAudio(boolean enabled) {
        CONTROL.post(() -> {
            if (closed) return;
            flushPending();
            wantAudio = enabled;
            updateAudio();
        });
    }

    void save(int seconds, int deviceAngle, Runnable onSaving, ClipWriter.Result callback) {
        final long endUs = SystemClock.elapsedRealtimeNanos() / 1000;
        CONTROL.post(() -> {
            if (!ClipWriter.reserve()) {
                callback.done(false, "前の動画を保存中です");
                return;
            }
            // Include frames still in the codec pipeline, keeping the original tap time.
            pending = () -> {
                pending = null;
                int rotation = (360 + sensor + (front ? -1 : 1) * deviceAngle) % 360;
                ReplayBuffer.Clip clip = ring.snapshot(seconds, endUs);
                ClipWriter.submit(app.getContentResolver(), clip, videoFormat, audioFormat,
                        rotation, onSaving, callback);
            };
            if (closed) flushPending();
            else CONTROL.postDelayed(pending, 220);
        });
    }

    private void flushPending() {
        if (pending != null) {
            CONTROL.removeCallbacks(pending);
            pending.run();
        }
    }

    void stop() { CONTROL.post(this::close); }
    static void releaseTexture(SurfaceTexture texture) { CONTROL.post(texture::release); }

    @SuppressLint("MissingPermission")
    private void openCamera(boolean selfie, String backSize, String frontSize) throws CameraAccessException {
        CameraManager manager = app.getSystemService(CameraManager.class);
        String backId = null, frontId = null;
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics info = manager.getCameraCharacteristics(id);
            Integer facing = info.get(CameraCharacteristics.LENS_FACING);
            if (facing == null || info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) == null) continue;
            if (facing == CameraCharacteristics.LENS_FACING_BACK && backId == null) backId = id;
            if (facing == CameraCharacteristics.LENS_FACING_FRONT && frontId == null) frontId = id;
        }
        canFlip = frontId != null && backId != null;
        front = backId == null || (selfie && canFlip);
        String id = front ? frontId : backId;
        requestedId = front ? frontSize : backSize;
        if (id == null) { fail("利用できるカメラが見つかりません", null); return; }
        characteristics = manager.getCameraCharacteristics(id);
        Integer angle = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
        sensor = angle == null ? 0 : angle;
        StreamConfigurationMap map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] surfaceSizes = map.getOutputSizes(SurfaceTexture.class);
        previews = surfaceSizes == null ? Collections.emptyList() : Arrays.asList(surfaceSizes);
        Size[] inputs = map.getOutputSizes(MediaCodec.class);
        if (inputs == null) inputs = map.getOutputSizes(android.media.MediaRecorder.class);
        if (inputs != null) {
            for (Size v : inputs) {
                Mode mode = new Mode(v.getWidth(), v.getHeight());
                if (mode.width > 1920 || mode.height > 1080 || mode.width < 320) continue;
                if (previewSize(mode) != null && !candidates.contains(mode)) candidates.add(mode);
            }
        }
        if (candidates.isEmpty()) { fail("対応する動画サイズが見つかりません", null); return; }
        manager.openCamera(id, new CameraDevice.StateCallback() {
            @Override public void onOpened(CameraDevice device) {
                if (closed) { device.close(); return; }
                camera = device;
                trySize();
            }
            @Override public void onDisconnected(CameraDevice device) {
                device.close();
                fail("カメラの接続が切れました", null);
            }
            @Override public void onError(CameraDevice device, int code) {
                device.close();
                fail("カメラが使えません。再試行してください (" + code + ")", null);
            }
        }, CONTROL);
    }

    // For 1080p, prefer an identically proportioned smaller preview so
    // the two concurrent surfaces need less bandwidth. No scaling of the MP4.
    private Size previewSize(Mode mode) {
        Size best = null;
        for (Size s : previews) {
            if (s.getWidth() > mode.width || s.getHeight() > mode.height
                    || (long)s.getWidth()*mode.height != (long) mode.width*s.getHeight()) continue;
            int target = Math.min(1280, mode.width);
            if (best == null || Math.abs(s.getWidth()-target) < Math.abs(best.getWidth()-target)) best = s;
        }
        return best;
    }

    private void checkEncoder() {
        MediaCodecInfo info = encoder.getCodecInfo();
        String name = encoder.getName();
        software = info.isSoftwareOnly() || name.startsWith("OMX.google.") || name.startsWith("c2.android.");
        MediaCodecInfo.VideoCapabilities caps = info.getCapabilitiesForType(AVC).getVideoCapabilities();
        List<Mode> compatible = new ArrayList<>();
        for (Mode mode : candidates) {
            if (caps == null || caps.areSizeAndRateSupported(mode.width, mode.height, 30))
                compatible.add(mode);
        }
        // Some devices omit 30 fps from the capability table for every size.
        // Still try the camera's supported sizes when the codec allows them.
        if (compatible.isEmpty() && caps != null) {
            for (Mode mode : candidates) {
                if (caps.isSizeSupported(mode.width,mode.height)) compatible.add(mode);
            }
        }
        candidates.clear();
        candidates.addAll(ResolutionPolicy.attempts(compatible, requestedId, software, lowMemory));
        checkedEncoder = true;
    }

    @SuppressWarnings("deprecation")
    private void trySize() {
        if (closed) return;
        if (candidates.isEmpty()) { fail("この端末で動画の録画を開始できません", null); return; }
        int remaining = candidates.size();
        try {
            encoder = MediaCodec.createEncoderByType(AVC);
            if (!checkedEncoder) checkEncoder();
            if (candidates.isEmpty()) {
                fail("カメラとエンコーダーに共通の解像度がありません", null);
                return;
            }
            Mode mode = candidates.remove(0);
            Size previewBuffer = previewSize(mode);
            encoder.setCallback(new VideoCallback(), CONTROL);
            MediaFormat format = MediaFormat.createVideoFormat(AVC, mode.width, mode.height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            int bitrate = ResolutionPolicy.bitrate(mode, lowMemory);
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            if (encoder.getCodecInfo().getCapabilitiesForType(AVC).getEncoderCapabilities()
                    .isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR))
                format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            input = encoder.createInputSurface();
            encoder.start();
            texture.setDefaultBufferSize(previewBuffer.getWidth(), previewBuffer.getHeight());
            preview = new Surface(texture);
            final MediaCodec attempt = encoder;
            camera.createCaptureSession(Arrays.asList(preview, input),
                    new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession configured) {
                    if (closed || encoder != attempt) { configured.close(); return; }
                    session = configured;
                    try {
                        beginRepeating();
                        started = true;
                        lastFrameMs = SystemClock.elapsedRealtime();
                        CONTROL.postDelayed(watchdog, 5000);
                        CONTROL.postDelayed(requestSync, 950);
                        List<Mode> available = new ArrayList<>(candidates);
                        available.add(mode);
                        Quality quality = new Quality(available, mode, requestedId, software, lowMemory);
                        listener.configured(ReplaySession.this, quality, sensor, front, canFlip);
                        updateAudio();
                    } catch (CameraAccessException | RuntimeException e) {
                        retry(e);
                    }
                }
                @Override public void onConfigureFailed(CameraCaptureSession failed) {
                    failed.close();
                    if (!closed && encoder == attempt) retry(null);
                }
            }, CONTROL);
        } catch (CameraAccessException | IOException | RuntimeException error) {
            if (!checkedEncoder || remaining == candidates.size()) fail("H.264 エンコーダーを開始できません", error);
            else retry(error);
        }
    }

    private void beginRepeating() throws CameraAccessException {
        CaptureRequest.Builder request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
        request.addTarget(preview);
        request.addTarget(input);
        int[] modes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        if (modes != null) for (int mode : modes) {
            if (mode == CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) {
                request.set(CaptureRequest.CONTROL_AF_MODE, mode);
                break;
            }
        }
        Range<Integer>[] fps = characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        Range<Integer> best = null;
        if (fps != null) for (Range<Integer> r : fps) {
            if (r.getUpper() == 30 && (best == null || r.getLower() > best.getLower())) best = r;
        }
        if (best != null) request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, best);
        session.setRepeatingRequest(request.build(), null, CONTROL);
    }

    private void retry(Exception error) {
        if (closed) return;
        if (started) { fail("録画が中断されました。再試行してください", error); return; }
        Log.w(TAG, "Trying another capture size", error);
        releaseVideo();
        CONTROL.post(this::trySize);
    }

    // An encoder may turn a 1-second interval into a fixed count of
    // frames. Enforce a time-based request as well, even if the camera
    // delivers at far less than its advertised frame rate.
    private final Runnable requestSync = new Runnable() {
        @Override public void run() {
            if (closed || encoder == null) return;
            Bundle params = new Bundle();
            params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            try { encoder.setParameters(params); }
            catch (RuntimeException e) { Log.w(TAG, "Sync frame request unavailable", e); return; }
            CONTROL.postDelayed(this, 1000);
        }
    };

    private final Runnable watchdog = new Runnable() {
        @Override public void run() {
            if (closed) return;
            if (SystemClock.elapsedRealtime() - lastFrameMs > 15_000) {
                fail("映像が届いていません。カメラを再起動してください", null);
            } else CONTROL.postDelayed(this, 5000);
        }
    };

    private final class VideoCallback extends MediaCodec.Callback {
        @Override public void onInputBufferAvailable(MediaCodec codec, int index) {}
        @Override public void onOutputFormatChanged(MediaCodec codec, MediaFormat format) {
            if (closed || codec != encoder) return;
            videoFormat = format;
        }
        @Override public void onError(MediaCodec codec, MediaCodec.CodecException error) {
            if (codec == encoder) retry(error);
        }
        @Override public void onOutputBufferAvailable(MediaCodec codec, int index, MediaCodec.BufferInfo info) {
            if (closed || codec != encoder) return;
            try {
                try {
                    if (info.size <= 0 || (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) return;
                    ByteBuffer data = codec.getOutputBuffer(index);
                    if (data == null) throw new IllegalStateException("Missing video output");
                    byte[] sample = new byte[info.size];
                    data.position(info.offset);
                    data.get(sample);
                    long now = SystemClock.elapsedRealtimeNanos() / 1000L;
                    long pts = clock.convert(info.presentationTimeUs, now, System.nanoTime() / 1000L);
                    boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    if (key) {
                        CONTROL.removeCallbacks(requestSync);
                        CONTROL.postDelayed(requestSync, 950);
                    }
                    ring.addVideo(sample, pts, key);
                    availableUs = ring.durationUs();
                    lastFrameMs = now / 1000;
                } finally {
                    codec.releaseOutputBuffer(index, false);
                }
            } catch (RuntimeException error) {
                fail("録画を続けられません。保存時間を短くして再試行してください", error);
            }
        }
    }

    private void updateAudio() {
        if (!started || closed) return;
        if (!wantAudio) { stopMic(); return; }
        if (mic != null) return;
        final int generation = ++audioGeneration;
        mic = new MicEncoder(new MicEncoder.Listener() {
            @Override public void onAudioFormat(MediaFormat format) {
                CONTROL.post(() -> { if (!closed && generation == audioGeneration) audioFormat = format; });
            }
            @Override public void onAudio(byte[] bytes, long ptsUs) {
                CONTROL.post(() -> {
                    if (closed || generation != audioGeneration) return;
                    try { ring.addAudio(bytes, ptsUs); }
                    catch (RuntimeException error) {
                        Log.e(TAG, "Audio memory unavailable", error);
                        disableMic("音声を保持できません。映像のみ記録します");
                    }
                });
            }
            @Override public void onAudioFailure(String message) {
                CONTROL.post(() -> { if (!closed && generation == audioGeneration) disableMic(message); });
            }
        });
        mic.start();
    }

    private void disableMic(String message) {
        wantAudio = false;
        stopMic();
        listener.micFailure(this, message);
    }

    private void stopMic() {
        audioGeneration++;
        if (mic != null) mic.stop();
        mic = null;
        audioFormat = null;
        ring.clearAudio();
    }

    private void fail(String message, Exception error) {
        if (closed) return;
        Log.e(TAG, message, error);
        close();
        listener.failure(this, message);
    }

    private void close() {
        if (closed) return;
        closed = true;
        CONTROL.removeCallbacks(watchdog);
        CONTROL.removeCallbacks(requestSync);
        flushPending();
        if (session != null) session.close();
        session = null;
        if (camera != null) camera.close();
        camera = null;
        releaseVideo();
        stopMic();
        ring.clear();
    }

    private void releaseVideo() {
        if (session != null) session.close();
        session = null;
        MediaCodec old = encoder;
        encoder = null;
        if (old != null) {
            try { old.release(); } catch (RuntimeException e) { Log.w(TAG, "Encoder release", e); }
        }
        if (input != null) input.release();
        if (preview != null) preview.release();
        input = null;
        preview = null;
        videoFormat = null;
    }
}
