package jp.replaycam.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.hardware.display.DisplayManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Size;
import android.view.*;
import android.widget.Toast;

public final class MainActivity extends Activity implements TextureView.SurfaceTextureListener,
        ReplaySession.Listener, DisplayManager.DisplayListener {
    private static final int CAMERA = 20, MIC = 21;
    private static final String ACCESS = Manifest.permission.CAMERA, AUDIO = Manifest.permission.RECORD_AUDIO;
    private CameraPanel ui;
    private CaptureSounds sounds;
    private SharedPreferences preferences;
    private DisplayManager displays;
    private OrientationEventListener orientation;
    private ReplaySession session;
    private Size resolution;
    private ReplaySession.Quality quality;
    private Dialog qualityDialog;
    private int seconds, sensor, rotation = -1;
    private boolean resumed, paused, front, audio, askingMic, canFlip = true, exporting;
    private String problem;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        preferences = getSharedPreferences("capture", MODE_PRIVATE);
        seconds = preferences.getInt("seconds",30);
        front = preferences.getBoolean("front",false);
        audio = granted(AUDIO) && preferences.getBoolean("mic",false);
        paused = state != null && state.getBoolean("paused");
        sounds = new CaptureSounds();
        ui = new CameraPanel(this);
        ui.select(seconds);
        ui.camera.setSurfaceTextureListener(this);
        ui.save.setOnClickListener(v -> save());
        ui.gallery.setOnClickListener(v -> ClipsDialog.show(this));
        ui.quality.setOnClickListener(v -> chooseQuality());
        ui.mic.setOnClickListener(v -> toggleMic());
        ui.stop.setOnClickListener(v -> {
            if (session == null) { proceed(); return; }
            confirmClear("一時録画を停止しますか？", "停止", () -> {
                paused = true;
                shutdown();
                sync();
            });
        });
        ui.flip.setOnClickListener(v -> confirmClear("カメラを切り替えますか？", "切り替える", () -> {
            front = !front;
            problem = null;
            shutdown();
            sync();
        }));
        ui.proceed.setOnClickListener(v -> proceed());
        ui.brand.setContentDescription("ReplayCam の使い方とプライバシーポリシー");
        ui.brand.setOnClickListener(v -> help());
        for (int i=0; i<CameraPanel.OPTIONS.length; ++i) {
            int duration = CameraPanel.OPTIONS[i];
            ui.times[i].setOnClickListener(v -> {
                seconds = duration;
                ui.select(seconds);
                preferences.edit().putInt("seconds",seconds).apply();
                if (session != null) session.setDuration(seconds);
            });
        }
        configureInsets();
        setContentView(ui);

        displays = getSystemService(DisplayManager.class);
        orientation = new OrientationEventListener(this) {
            @Override public void onOrientationChanged(int angle) {
                if (angle == ORIENTATION_UNKNOWN) return;
                int nearest = ((angle + 45)/90*90)%360;
                if (rotation < 0 || Math.abs((angle-nearest+540)%360-180) < 32) rotation = nearest;
            }
        };
    }

    @SuppressWarnings("deprecation")
    private void configureInsets() {
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        else getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        ui.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets pad;
            if (Build.VERSION.SDK_INT >= 30)
                pad = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            else pad = insets.getSystemWindowInsets();
            v.setPadding(pad.left, pad.top, pad.right, pad.bottom);
            return insets;
        });
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("paused",paused);
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (!granted(AUDIO)) audio = false;
        displays.registerDisplayListener(this,null);
        if (orientation.canDetectOrientation()) orientation.enable();
        sync();
        ui.post(tick);
    }

    @Override protected void onPause() {
        resumed = false;
        displays.unregisterDisplayListener(this);
        orientation.disable();
        ui.removeCallbacks(tick);
        // The system microphone prompt can briefly pause the visible activity.
        if (!askingMic) shutdown();
        super.onPause();
    }

    @Override protected void onStop() {
        askingMic = false;
        shutdown();
        super.onStop();
    }

    @Override protected void onDestroy() {
        sounds.release();
        super.onDestroy();
    }

    private void shutdown() {
        if (qualityDialog != null) qualityDialog.dismiss();
        qualityDialog = null;
        quality = null;
        if (session != null) session.stop();
        session = null;
        resolution = null;
        ui.setKeepScreenOn(false);
        ui.notice("カメラの準備中…", null);
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!resumed) return;
            if (session != null && resolution != null) ui.update(session.durationUs());
            ui.postDelayed(this,150);
        }
    };

    private boolean granted(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean goToSettings(String permission) {
        return preferences.getBoolean(permission,false) && !shouldShowRequestPermissionRationale(permission);
    }

    private void sync() {
        if (!resumed) return;
        if (!granted(ACCESS)) {
            ui.notice("許可後は撮影画面を開くと自動で\n最大5分の映像を端末内に一時録画します。\n保存は中央ボタンか音量キーで行えます。",
                    goToSettings(ACCESS) ? "設定でカメラを許可" : "カメラを許可");
        } else if (paused) {
            ui.notice("一時録画を停止しました", "録画を再開");
        } else if (problem != null) {
            ui.notice(problem, "再試行");
        } else if (session == null && ui.camera.isAvailable()) {
            ui.notice("カメラの準備中…", null);
            ui.setKeepScreenOn(true);
            session = new ReplaySession(this, ui.camera.getSurfaceTexture(), seconds, this);
            session.start(front, audio, preference(false), preference(true));
        }
        ui.device(audio, session != null, canFlip);
    }

    private void proceed() {
        if (!granted(ACCESS)) {
            if (goToSettings(ACCESS)) appSettings();
            else requestPermissions(new String[]{ACCESS}, CAMERA);
            return;
        }
        paused = false;
        problem = null;
        sync();
    }

    private void appSettings() {
        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:" + getPackageName())));
    }

    private void toggleMic() {
        if (audio) { applyMic(false); return; }
        if (granted(AUDIO)) { applyMic(true); return; }
        if (goToSettings(AUDIO)) {
            new AlertDialog.Builder(this).setTitle("マイクを許可してください")
                    .setMessage("設定を開くと未保存の映像は消えます。許可したあとに、もう一度マイクをオンにしてください。")
                    .setNegativeButton("キャンセル",null)
                    .setPositiveButton("設定を開く",(d,i)->appSettings()).show();
        } else {
            new AlertDialog.Builder(this).setTitle("音声も録画しますか？")
                    .setMessage("マイクをオンにした後の音声を一時録画し、保存する動画に含めます。設定は次回も引き継ぎます。オフにすると未保存の音声は消えます。")
                    .setNegativeButton("キャンセル",null)
                    .setPositiveButton("次へ",(d,i) -> {
                        askingMic = true;
                        requestPermissions(new String[]{AUDIO}, MIC);
                    }).show();
        }
    }

    private void applyMic(boolean enabled) {
        audio = enabled;
        preferences.edit().putBoolean("mic",audio).apply();
        ui.device(audio,session != null,canFlip);
        if (session != null) session.setAudio(audio);
        Toast.makeText(this, audio ? "マイクをオンにしました" : "マイクをオフにし、一時音声を消去しました",
                Toast.LENGTH_SHORT).show();
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code,permissions,results);
        if (code == MIC) askingMic = false;
        if (results.length > 0) {
            preferences.edit().putBoolean(permissions[0],true).apply();
            if (code == MIC) {
                if (granted(AUDIO)) applyMic(true);
                else Toast.makeText(this,"マイクはオフのままです",Toast.LENGTH_SHORT).show();
            }
        }
        sync();
    }

    private void confirmClear(String title, String action, Runnable yes) {
        if (session == null || session.durationUs() < 1_000_000L) { yes.run(); return; }
        new AlertDialog.Builder(this).setTitle(title)
                .setMessage("まだ保存していない映像は消えます。")
                .setNegativeButton("キャンセル",null)
                .setPositiveButton(action,(d,i) -> yes.run()).show();
    }

    private String qualityKey(boolean selfie) { return selfie ? "quality.front" : "quality.back"; }

    private String preference(boolean selfie) {
        return preferences.getString(qualityKey(selfie),"");
    }

    private void chooseQuality() {
        if (session == null || quality == null || !resumed) return;
        if (exporting) { ui.flash("保存が終わると画質を変更できます"); return; }
        ReplaySession owner = session;
        qualityDialog = new QualityDialog(this, quality, preference(front), front, seconds, audio, (id,mode,saveFirst) -> {
            if (session != owner || !resumed || exporting) return;
            // Changing only the preference between Auto and the same size
            // doesn't require tearing down the running camera or its history.
            if (mode.equals(quality.current)) {
                preferences.edit().putString(qualityKey(front),id).apply();
                ui.flash(id.isEmpty() ? "画質を自動にしました" : mode.height + "p に固定しました");
                return;
            }
            if (saveFirst) save(id);
            else changeQuality(owner,id);
        });
        qualityDialog.show();
    }

    private void changeQuality(ReplaySession owner, String id) {
        if (session != owner || !resumed) return;
        preferences.edit().putString(qualityKey(front),id).apply();
        shutdown();
        sync();
    }

    private void help() {
        new AlertDialog.Builder(this).setTitle("ReplayCam の使い方")
            .setMessage("保存したい長さを選んでカメラを構えます。残したい瞬間のあとに中央ボタンか音量キーを押すと、直前の映像を保存します。\n\n"
                    + "撮り始めは、バーにたまった分だけ保存できます。保存中も録画は続きます。\n\n"
                    + "プレビュー右上の画質表示をタップすると、カメラごとに解像度を選べます。解像度の変更時は「保存して変更」で直前の映像を残せます。\n\n"
                    + "一時録画の開始時と、保存する範囲が決まった時に音が鳴ります。保存結果は画面で確認してください。アプリ内のメニューを開いても録画は続きます。\n\n"
                    + "音声はマイクをオンにした時点から入ります。オフにすると未保存の音声は消えます。\n\n"
                    + "画面を離れたり録画を停止したりすると、一時録画は消えます。\n\n保存先　Movies/ReplayCam")
            .setNeutralButton("プライバシーポリシー",(d,i) -> privacy())
            .setPositiveButton("閉じる",null).show();
    }

    private void privacy() {
        new AlertDialog.Builder(this).setTitle("プライバシーポリシー")
            .setMessage(getString(R.string.privacy_policy, getString(R.string.privacy_contact)))
            .setPositiveButton("閉じる",null).show();
    }

    private void save() { save(null); }

    // null means a normal save. An empty ID explicitly selects Auto.
    private void save(String afterSave) {
        if (session == null || exporting || !resumed) return;
        if (!ui.save.isEnabled()) {
            ui.flash("映像の準備中です");
            return;
        }
        exporting = true;
        ui.saving(true);
        ui.save.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
        ReplaySession owner = session;
        owner.save(seconds,rotation < 0 ? (360-displayAngle())%360 : rotation,
                () -> runOnUiThread(sounds::savingClip),
                (ok,message) -> runOnUiThread(() -> {
                    exporting = false;
                    if (isDestroyed()) return;
                    ui.saving(false);
                    if (ok && afterSave != null && owner == session && resumed) {
                        Toast.makeText(this,message,Toast.LENGTH_SHORT).show();
                        changeQuality(owner,afterSave);
                    } else if (resumed && session != null) ui.flash(message);
                    else Toast.makeText(getApplicationContext(),message,Toast.LENGTH_SHORT).show();
                }));
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (session != null && (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount()==0) save();
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override public void configured(ReplaySession source, ReplaySession.Quality info, int sensorAngle,
                                     boolean selfie, boolean twoCameras) {
        runOnUiThread(() -> {
            if (session != source) return;
            // Only configured sessions have a successful repeating request.
            // Permission dialogs and duration changes reuse the same session.
            if (quality == null) sounds.recordingStarted();
            front = selfie;
            canFlip = twoCameras;
            preferences.edit().putBoolean("front",front).apply();
            quality = info;
            Size size = new Size(info.current.width,info.current.height);
            resolution = size;
            sensor = sensorAngle;
            transform();
            ui.device(audio,true,canFlip);
            ui.live(size);
            if (!info.requested.isEmpty() && !info.requested.equals(info.current.id())) {
                preferences.edit().remove(qualityKey(front)).apply();
                ui.flash("選んだ画質が使えないため、" + size.getHeight() + "p で録画します");
            }
        });
    }

    @Override public void failure(ReplaySession source, String message) {
        runOnUiThread(() -> {
            if (session != source) return;
            problem = message;
            if (!preference(front).isEmpty() && source.durationUs() == 0) {
                preferences.edit().remove(qualityKey(front)).apply();
                problem += "\n再試行時は画質を自動で選びます。";
            }
            shutdown();
            sync();
        });
    }

    @Override public void micFailure(ReplaySession source, String message) {
        runOnUiThread(() -> {
            if (session != source) return;
            audio = false;
            preferences.edit().putBoolean("mic",false).apply();
            ui.device(false,true,canFlip);
            ui.flash(message);
        });
    }

    private int displayAngle() {
        Display screen = ui.getDisplay();
        return screen == null ? 0 : screen.getRotation() * 90;
    }

    private void transform() {
        if (resolution == null) return;
        float w = ui.camera.getWidth(), h = ui.camera.getHeight();
        if (w == 0 || h == 0) return;
        int turn = displayAngle();
        // TextureView already corrects the sensor mount in natural orientation.
        // Undo its stretch, center-crop in the view and rotate for the display.
        float sw = sensor % 180 == 0 ? resolution.getWidth() : resolution.getHeight();
        float sh = sensor % 180 == 0 ? resolution.getHeight() : resolution.getWidth();
        float scale = turn % 180 == 0 ? Math.max(w/sw, h/sh) : Math.max(w/sh, h/sw);
        Matrix m = new Matrix();
        m.setScale(sw*scale/w,sh*scale/h,w/2,h/2);
        m.postRotate(-turn,w/2,h/2);
        ui.camera.setTransform(m);
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture surface, int w, int h) { sync(); }
    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int w, int h) { transform(); }
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
        shutdown();
        ReplaySession.releaseTexture(surface);
        return false;
    }
    @Override public void onSurfaceTextureUpdated(SurfaceTexture surface) {}
    @Override public void onDisplayAdded(int id) {}
    @Override public void onDisplayRemoved(int id) {}
    @Override public void onDisplayChanged(int id) { transform(); }
}
