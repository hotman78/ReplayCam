package jp.replaycam.app;

import android.app.Activity;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentUris;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.CancellationSignal;
import android.provider.MediaStore;
import android.provider.MediaStore.Video.Media;
import android.util.LruCache;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

/** An in-activity browser. Only opening another app takes the camera off screen. */
final class ClipsDialog {
    private static final int ACCENT = 0xFFBDFF65, MUTED = 0xFFACB1B9;
    private static final Uri COLLECTION = Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
    private final Activity host;
    private final Dialog dialog;
    private final ListView list;
    private final TextView message;
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private final CancellationSignal query = new CancellationSignal();
    private final Set<CancellationSignal> pending = new HashSet<>();
    private final LruCache<Uri, Bitmap> cache = new LruCache<Uri, Bitmap>(2 * 1024 * 1024) {
        @Override protected int sizeOf(Uri key, Bitmap b) { return b.getAllocationByteCount(); }
    };

    static void show(Activity host) {
        if (!host.isFinishing() && !host.isDestroyed()) new ClipsDialog(host).open();
    }

    private ClipsDialog(Activity host) {
        this.host = host;
        dialog = new Dialog(host, android.R.style.Theme_Material_Dialog_NoActionBar);
        list = new ListView(host);
        message = text("読み込み中…", 14, MUTED);
    }

    private void open() {
        LinearLayout panel = new LinearLayout(host);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(14), dp(6), dp(14), dp(14));
        panel.setBackground(round(0xFF15181D, 24));

        LinearLayout header = new LinearLayout(host);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text("保存したクリップ", 18, Color.WHITE);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(dp(4), 0, 0, 0);
        header.addView(title, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        TextView close = text("閉じる", 14, ACCENT);
        close.setGravity(Gravity.CENTER);
        close.setBackground(ripple(Color.TRANSPARENT, 18));
        close.setOnClickListener(v -> dialog.dismiss());
        header.addView(close, dp(64), dp(48));
        panel.addView(header, MATCH_PARENT, WRAP_CONTENT);

        TextView note = text("この一覧では一時録画は停止しません。再生・共有でアプリを離れると、未保存の映像は消えます。", 13, MUTED);
        note.setPadding(dp(4), 0, dp(4), dp(12));
        panel.addView(note, MATCH_PARENT, WRAP_CONTENT);
        FrameLayout body = new FrameLayout(host);
        list.setDivider(new ColorDrawable(Color.TRANSPARENT));
        list.setDividerHeight(dp(8));
        list.setSelector(new ColorDrawable(Color.TRANSPARENT));
        list.setRecyclerListener(view -> ((Card) view).cancel());
        body.addView(list, MATCH_PARENT, MATCH_PARENT);
        message.setGravity(Gravity.CENTER);
        body.addView(message, MATCH_PARENT, MATCH_PARENT);
        panel.addView(body, new LinearLayout.LayoutParams(MATCH_PARENT, 0, 1));

        dialog.setContentView(panel);
        dialog.setCanceledOnTouchOutside(true);
        Window window = dialog.getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setDimAmount(.58f);
        View decor = host.getWindow().getDecorView();
        View.OnLayoutChangeListener layout = (v, l, t, r, b, ol, ot, or, ob) -> resize(v);
        View.OnAttachStateChangeListener lifecycle = new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {}
            @Override public void onViewDetachedFromWindow(View v) { dialog.dismiss(); }
        };
        dialog.setOnDismissListener(d -> {
            decor.removeOnLayoutChangeListener(layout);
            decor.removeOnAttachStateChangeListener(lifecycle);
            query.cancel();
            for (CancellationSignal signal : pending) signal.cancel();
            pending.clear();
            loader.shutdownNow();
            cache.evictAll();
        });
        dialog.show();
        decor.addOnLayoutChangeListener(layout);
        decor.addOnAttachStateChangeListener(lifecycle);
        resize(decor);
        loader.execute(this::loadClips);
    }

    private void resize(View decor) {
        dialog.getWindow().setLayout(Math.min(dp(500), decor.getWidth() - dp(28)),
                Math.min(dp(620), decor.getHeight() - dp(72)));
    }

    private void loadClips() {
        ArrayList<Clip> clips = new ArrayList<>();
        String where = Media.RELATIVE_PATH + " = ? AND " + Media.OWNER_PACKAGE_NAME
                + " = ? AND " + Media.IS_PENDING + " = 0";
        String[] args = {"Movies/ReplayCam/", host.getPackageName()};
        String sort = Media.DATE_ADDED + " DESC, " + Media._ID + " DESC";
        String[] columns = {Media._ID, Media.DATE_ADDED, Media.DURATION};
        try (Cursor c = host.getContentResolver().query(COLLECTION, columns, where, args, sort, query)) {
            if (c == null) throw new IOException("MediaStore unavailable");
            SimpleDateFormat day = new SimpleDateFormat("yyyy/MM/dd", Locale.JAPAN);
            SimpleDateFormat time = new SimpleDateFormat("HH:mm:ss", Locale.JAPAN);
            while (c.moveToNext()) {
                if (query.isCanceled()) return;
                Date when = new Date(c.getLong(1) * 1000L);
                long ms = c.getLong(2);
                long secs = Math.max(1, (ms + 500L) / 1000L);
                String duration = ms <= 0 ? "–:––" : String.format(Locale.ROOT,
                        "%d:%02d", secs / 60L, secs % 60L);
                clips.add(new Clip(ContentUris.withAppendedId(COLLECTION, c.getLong(0)),
                        day.format(when), time.format(when), duration));
            }
        } catch (IOException | RuntimeException error) {
            host.runOnUiThread(() -> {
                if (dialog.isShowing()) message.setText("動画を読み込めませんでした。\nもう一度開いてください。");
            });
            return;
        }
        host.runOnUiThread(() -> {
            if (!dialog.isShowing()) return;
            if (clips.isEmpty()) {
                message.setText("保存したクリップはまだありません。\n撮影画面で保存すると、ここに表示されます。");
                return;
            }
            message.setVisibility(View.GONE);
            list.setAdapter(new BaseAdapter() {
                @Override public int getCount() { return clips.size(); }
                @Override public Clip getItem(int i) { return clips.get(i); }
                @Override public long getItemId(int i) { return i; }
                @Override public View getView(int i, View recycled, ViewGroup parent) {
                    Card card = recycled == null ? new Card() : (Card) recycled;
                    card.bind(clips.get(i));
                    return card;
                }
            });
        });
    }

    private static final class Clip {
        final Uri uri;
        final String day, time, duration;

        Clip(Uri uri, String day, String time, String duration) {
            this.uri = uri;
            this.day = day;
            this.time = time;
            this.duration = duration;
        }
    }

    private final class Card extends LinearLayout {
        private final ImageView preview = new ImageView(host);
        private final TextView day = text("", 13, MUTED);
        private final TextView time = text("", 17, Color.WHITE);
        private final TextView badge = text("", 11, Color.WHITE);
        private final TextView share = text("共有", 14, ACCENT);
        private CancellationSignal current;

        Card() {
            super(host);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(dp(8), dp(8), dp(8), dp(8));
            setBackground(ripple(0xFF22262C, 16));
            FrameLayout thumb = new FrameLayout(host);
            thumb.setBackground(round(0xFF0A0C0F, 10));
            thumb.setClipToOutline(true);
            preview.setScaleType(ImageView.ScaleType.CENTER_CROP);
            thumb.addView(preview, MATCH_PARENT, MATCH_PARENT);
            badge.setBackground(round(0xC0000000, 5));
            badge.setPadding(dp(5), dp(1), dp(5), dp(1));
            FrameLayout.LayoutParams label = new FrameLayout.LayoutParams(
                    WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM | Gravity.END);
            label.setMargins(0, 0, dp(4), dp(4));
            thumb.addView(badge, label);
            addView(thumb, dp(84), dp(60));
            LinearLayout info = new LinearLayout(host);
            info.setOrientation(VERTICAL);
            info.setPadding(dp(10), 0, dp(4), 0);
            time.setTypeface(Typeface.DEFAULT_BOLD);
            info.addView(time);
            info.addView(day);
            addView(info, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
            share.setGravity(Gravity.CENTER);
            share.setBackground(ripple(0xFF303A2D, 24));
            addView(share, dp(56), dp(48));
        }

        void cancel() {
            if (current != null) {
                current.cancel();
                pending.remove(current);
                current = null;
            }
        }

        void bind(Clip clip) {
            cancel();
            day.setText(clip.day);
            time.setText(clip.time);
            badge.setText(host.getString(R.string.video_duration, clip.duration));
            setContentDescription(clip.day + " " + clip.time + " の動画を再生、" + clip.duration);
            setOnClickListener(v -> launch(clip.uri, false));
            share.setOnClickListener(v -> launch(clip.uri, true));
            Bitmap existing = cache.get(clip.uri);
            preview.setImageBitmap(existing);
            if (existing != null || loader.isShutdown()) return;
            CancellationSignal signal = new CancellationSignal();
            current = signal;
            pending.add(signal);
            Size size = new Size(dp(84), dp(60));
            loader.execute(() -> {
                if (signal.isCanceled()) return;
                try {
                    Bitmap bitmap = host.getContentResolver().loadThumbnail(clip.uri, size, signal);
                    host.runOnUiThread(() -> {
                        if (signal.isCanceled() || current != signal || !dialog.isShowing()) return;
                        cache.put(clip.uri, bitmap);
                        preview.setImageBitmap(bitmap);
                    });
                } catch (IOException | RuntimeException ignored) {
                    // Playback is still useful when a provider has no thumbnail.
                } finally {
                    host.runOnUiThread(() -> pending.remove(signal));
                }
            });
        }
    }

    private void launch(Uri uri, boolean share) {
        Intent action = new Intent(share ? Intent.ACTION_SEND : Intent.ACTION_VIEW);
        if (share) action.setType("video/mp4").putExtra(Intent.EXTRA_STREAM, uri);
        else action.setDataAndType(uri, "video/mp4");
        action.setClipData(ClipData.newRawUri("ReplayCam", uri));
        action.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            host.startActivity(share ? Intent.createChooser(action, "クリップを共有") : action);
            dialog.dismiss();
        } catch (ActivityNotFoundException | SecurityException unavailable) {
            Toast.makeText(host, share ? "共有できませんでした" : "動画を再生できませんでした",
                    Toast.LENGTH_SHORT).show();
        }
    }

    private int dp(int value) {
        return Math.round(value * host.getResources().getDisplayMetrics().density);
    }

    private TextView text(String content, int sp, int color) {
        TextView view = new TextView(host);
        view.setText(content);
        view.setTextSize(sp);
        view.setTextColor(color);
        view.setIncludeFontPadding(false);
        return view;
    }

    private GradientDrawable round(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    private RippleDrawable ripple(int color, int radius) {
        return new RippleDrawable(ColorStateList.valueOf(0x22FFFFFF), round(color, radius),
                round(Color.WHITE, radius));
    }
}
