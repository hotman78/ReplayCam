package jp.replaycam.app;

import android.animation.ObjectAnimator;
import android.animation.PropertyValuesHolder;
import android.animation.StateListAnimator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.*;
import android.util.*;
import android.view.*;
import android.widget.*;

import java.util.Locale;

import static android.view.Gravity.*;
import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

/** Viewfinder and controls. Layout changes never detach the camera texture. */
final class CameraPanel extends FrameLayout {
    static final int INK = 0xff0a0c0f, LIME = 0xffbdff65, GRAY = 0xffacb1b9,
            WHITE = 0xfff7f8fa, TILE = 0xff202329;
    static final int[] OPTIONS = {10, 15, 30, 60, 120, 300};
    final ImageButton mic, flip, gallery, save, stop;
    final TextView proceed, brand, quality;
    final TextView[] times = new TextView[OPTIONS.length];
    final TextureView camera;
    private final LinearLayout header;
    private final FrameLayout scene, rail;
    private final LinearLayout gate;
    private final View dimmer, shade, light;
    private final ImageView symbol;
    private final TextView status, clock, message, reason, saveTitle, galleryTitle, stopTitle;
    private final Meter meter;
    private int selected = 30, reading = -1;
    private boolean ready, writing;

    CameraPanel(Context c) {
        super(c);
        setBackgroundColor(INK);
        header = new LinearLayout(c);
        header.setGravity(CENTER_VERTICAL);
        header.setPadding(dp(9), 0, 0, 0);
        ImageView logo = image(R.drawable.ic_loop, LIME);
        header.addView(logo, dp(29), dp(29));
        brand = text("ReplayCam", 21, WHITE, true);
        brand.setLetterSpacing(-.035f);
        brand.setGravity(START | CENTER_VERTICAL);
        brand.setPadding(dp(8),0,0,0);
        brand.setCompoundDrawablesRelativeWithIntrinsicBounds(0,0,R.drawable.ic_info,0);
        brand.setCompoundDrawablePadding(dp(6));
        header.addView(brand, new LinearLayout.LayoutParams(WRAP_CONTENT, MATCH_PARENT));
        header.addView(new Space(c), new LinearLayout.LayoutParams(0,1,1));
        mic = button(R.drawable.ic_mute, "マイクをオン", TILE, WHITE, 12);
        flip = button(R.drawable.ic_flip, "前後カメラ切り替え", TILE, WHITE, 11);
        header.addView(mic, dp(46), dp(46));
        header.addView(new Space(c), dp(8), 1);
        header.addView(flip, dp(46), dp(46));
        addView(header);

        scene = new FrameLayout(c);
        scene.setBackground(shape(0xff14171c, 20));
        scene.setClipToOutline(true);
        addView(scene);
        camera = new TextureView(c);
        scene.addView(camera, MATCH_PARENT, MATCH_PARENT);
        dimmer = new View(c);
        dimmer.setBackgroundColor(0xff13161a);
        scene.addView(dimmer, MATCH_PARENT, MATCH_PARENT);
        shade = new View(c);
        shade.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x00000000, 0xbf000000}));
        scene.addView(shade, new LayoutParams(MATCH_PARENT, dp(94), BOTTOM));

        LinearLayout badge = new LinearLayout(c);
        badge.setGravity(CENTER_VERTICAL);
        badge.setBackground(shape(0xbb080a0c, 18));
        badge.setPadding(dp(11),0,dp(12),0);
        light = new View(c);
        light.setBackground(shape(LIME, 4));
        badge.addView(light, dp(7),dp(7));
        status = text("準備中", 12, WHITE, true);
        status.setPadding(dp(7), 0, 0, 0);
        badge.addView(status);
        scene.addView(badge, corner(START | TOP, WRAP_CONTENT, dp(31), 13, 13));
        quality = text("", 13, WHITE, true);
        quality.setCompoundDrawablesRelativeWithIntrinsicBounds(0,0,R.drawable.ic_expand,0);
        quality.setCompoundDrawablePadding(dp(4));
        // 48 dp touch target with a compact visible capsule.
        quality.setBackground(new InsetDrawable(ripple(0xd2080a0c, 18),0,dp(8),0,dp(8)));
        quality.setPadding(dp(12), 0, dp(9), 0);
        quality.setFocusable(true);
        scene.addView(quality, corner(TOP | END, WRAP_CONTENT, dp(48), 13, 5));

        clock = text("", 14, WHITE, true);
        clock.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        clock.setShadowLayer(dp(3),0,dp(1),0xcc000000);
        scene.addView(clock, corner(BOTTOM | END, WRAP_CONTENT, dp(24), 17, 25));
        meter = new Meter(c);
        scene.addView(meter, corner(BOTTOM, MATCH_PARENT, dp(5), 18, 16));

        gate = new LinearLayout(c);
        gate.setOrientation(LinearLayout.VERTICAL);
        gate.setGravity(CENTER);
        symbol = image(R.drawable.ic_loop, LIME);
        gate.addView(symbol, dp(50),dp(50));
        reason = text("", 15, WHITE, false);
        reason.setSingleLine(false);
        reason.setLineSpacing(dp(3), 1);
        reason.setPadding(dp(15),dp(10),dp(15),dp(15));
        gate.addView(reason, MATCH_PARENT, WRAP_CONTENT);
        proceed = text("カメラを許可", 15, INK, true);
        proceed.setBackground(ripple(LIME, 28));
        proceed.setPadding(dp(24),0,dp(24),0);
        gate.addView(proceed, WRAP_CONTENT, dp(48));
        scene.addView(gate, new LayoutParams(MATCH_PARENT, WRAP_CONTENT, CENTER));

        message = text("", 14, WHITE, true);
        message.setSingleLine(false);
        message.setPadding(dp(16),dp(10),dp(16),dp(10));
        message.setBackground(shape(0xed101417,18));
        message.setVisibility(GONE);
        message.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        scene.addView(message, corner(CENTER_HORIZONTAL | BOTTOM, WRAP_CONTENT, WRAP_CONTENT, 12, 56));

        rail = new FrameLayout(c);
        rail.setBackground(shape(0xff191c21, 18));
        for (int i=0; i<times.length; i++) {
            TextView t = text(OPTIONS[i] + "秒", 13, GRAY, true);
            t.setContentDescription("保存時間 " + OPTIONS[i] + "秒");
            times[i] = t;
            rail.addView(t);
        }
        addView(rail);
        gallery = button(R.drawable.ic_gallery, "保存したクリップ", TILE, WHITE, 14);
        stop = button(R.drawable.ic_stop, "一時録画を停止", TILE, WHITE, 13);
        save = button(R.drawable.ic_loop, "直前を保存", LIME, INK, 18);
        save.setBackground(new Shutter());
        galleryTitle = text("クリップ", 12, GRAY, false);
        stopTitle = text("停止", 12, GRAY, false);
        saveTitle = text("直前を保存", 14, WHITE, true);
        for (View v : new View[]{gallery,stop,save,galleryTitle,stopTitle,saveTitle}) addView(v);
        select(30);
        device(false, false, true);
        notice("カメラの準備中…", null);
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int l = getPaddingLeft(), t = getPaddingTop();
        int w = MeasureSpec.getSize(widthSpec) - l - getPaddingRight();
        int h = MeasureSpec.getSize(heightSpec) - t - getPaddingBottom();
        boolean wide = w > h && w >= dp(494);
        int hh = Math.min(dp(68), Math.max(dp(wide ? 52 : 59), h / 11));
        int inset = dp(10);
        place(header, dp(10),0,w-dp(20),hh);
        int panelWidth = wide ? Math.min(dp(330), Math.max(dp(224), w / 3)) : Math.min(w,dp(540));
        int panelX = wide ? w - panelWidth : (w-panelWidth)/2;
        int bottom = Math.min(dp(140), Math.max(dp(108), h / 6));
        int railHeight = wide ? Math.min(dp(104), Math.max(dp(66), (h-hh)*2/5)) : dp(50);
        int rh = wide ? h-hh-railHeight-dp(14) : bottom;
        int y = wide ? hh + Math.max(0,(rh-dp(134))/2) + dp(6) : h-bottom-dp(3);
        int railTop = wide ? hh + rh + dp(6) : y-railHeight-dp(9);
        int viewW = wide ? w-panelWidth-inset : w-2*inset;
        int viewH = wide ? h-hh-inset : railTop-hh-dp(12);
        place(scene,inset,hh,viewW,viewH);
        symbol.setVisibility(viewH < dp(277) ? GONE : VISIBLE);
        int margin = wide ? dp(12) : dp(14);
        int rw = panelWidth-2*margin;
        place(rail, panelX+margin,railTop,rw,railHeight);
        int cols = wide ? 3 : 6;
        int rowH = (railHeight-dp(8))/(wide ? 2 : 1);
        int width = (rw-dp(8))/cols;
        for (int i=0; i<6; i++) {
            place(times[i],dp(4)+i%cols*width,dp(4)+i/cols*rowH,width,rowH);
        }
        int center = panelX + panelWidth/2;
        int buttonSize = Math.min(dp(86), Math.min(rh - dp(29), panelWidth/3));
        int side = Math.min(dp(54), buttonSize - dp(8));
        int cy = y + Math.min(rh,dp(134))/2 - dp(12);
        int space = Math.min(dp(123),panelWidth*33/100);
        int labelTop = cy + buttonSize/2 + dp(1);
        place(save,center-buttonSize/2,cy-buttonSize/2,buttonSize,buttonSize);
        place(gallery,center-space-side/2,cy-side/2,side,side);
        place(stop,center+space-side/2,cy-side/2,side,side);
        place(galleryTitle,center-space-space/2,labelTop,space,dp(23));
        place(saveTitle,center-space/2,labelTop,space,dp(23));
        place(stopTitle,center+space/2,labelTop,space,dp(23));
        super.onMeasure(widthSpec, heightSpec);
    }

    // These are absolute coordinates set after the platform resolves RTL margins.
    @android.annotation.SuppressLint("RtlHardcoded")
    private void place(View v, int x, int y, int w, int h) {
        LayoutParams lp = (LayoutParams) v.getLayoutParams();
        lp.width = Math.max(1,w);
        lp.height = Math.max(1,h);
        lp.leftMargin = x;
        lp.topMargin = y;
        lp.gravity = TOP | LEFT;
    }

    void device(boolean audio, boolean active, boolean canFlip) {
        mic.setImageResource(audio ? R.drawable.ic_mic : R.drawable.ic_mute);
        mic.setColorFilter(audio ? LIME : WHITE);
        mic.setContentDescription(audio ? "マイクをオフ" : "マイクをオン");
        flip.setEnabled(canFlip);
        flip.setAlpha(canFlip ? 1 : .35f);
        stop.setImageResource(active ? R.drawable.ic_stop : R.drawable.ic_resume);
        stop.setContentDescription(active ? "一時録画を停止" : "一時録画を開始");
        stopTitle.setText(active ? "停止" : "開始");
    }

    void select(int seconds) {
        selected = seconds;
        reading = -1;
        for (int i=0; i<times.length; i++) {
            boolean chosen = OPTIONS[i] == seconds;
            times[i].setSelected(chosen);
            times[i].setTextColor(chosen ? INK : GRAY);
            times[i].setBackground(ripple(chosen ? LIME : Color.TRANSPARENT, 14));
        }
    }

    void notice(String text, String action) {
        ready = false;
        dimmer.setVisibility(VISIBLE);
        gate.setVisibility(VISIBLE);
        reason.setText(text);
        proceed.setVisibility(action == null ? GONE : VISIBLE);
        if (action != null) proceed.setText(action);
        quality.setVisibility(GONE);
        light.setBackground(shape(GRAY,4));
        status.setText(action == null ? "準備中" : "停止中");
        meter.setVisibility(GONE);
        clock.setVisibility(GONE);
        shade.setVisibility(GONE);
        message.setVisibility(GONE);
        refreshSave();
    }

    void live(Size resolution) {
        dimmer.setVisibility(GONE);
        gate.setVisibility(GONE);
        quality.setText(getResources().getString(R.string.resolution, resolution.getHeight()));
        quality.setContentDescription("録画の画質を変更、現在 " + resolution.getHeight() + "p");
        light.setBackground(shape(LIME,4));
        quality.setVisibility(VISIBLE);
        meter.setVisibility(VISIBLE);
        clock.setVisibility(VISIBLE);
        shade.setVisibility(VISIBLE);
        reading = -1;
        update(0);
    }

    void update(long micros) {
        ready = micros >= 300_000;
        float fraction = Math.min(1f,micros/(selected*1_000_000f));
        meter.progress(fraction);
        int now = Math.min(selected,(int)(micros/1_000_000));
        if (reading != now) {
            reading = now;
            clock.setText(String.format(Locale.ROOT,"%02d:%02d / %02d:%02d",
                    now/60,now%60,selected/60,selected%60));
            status.setText(now == selected ? "ループ録画中" : "一時録画中");
        }
        refreshSave();
    }

    void saving(boolean value) {
        writing = value;
        save.setImageResource(value ? R.drawable.ic_arrow : R.drawable.ic_loop);
        saveTitle.setText(value ? "保存中…" : "直前を保存");
        refreshSave();
    }

    private void refreshSave() {
        boolean enabled = ready && !writing;
        if (save.isEnabled() == enabled) return;
        save.setEnabled(enabled);
        save.setAlpha(enabled ? 1 : writing ? .75f : .35f);
        saveTitle.setTextColor(enabled ? WHITE : GRAY);
    }

    private final Runnable hide = () -> hideMessage();
    private void hideMessage() { message.setVisibility(GONE); }
    void flash(String info) {
        removeCallbacks(hide);
        message.setText(info);
        message.setVisibility(VISIBLE);
        postDelayed(hide, 2800);
    }

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }

    private LayoutParams corner(int gravity, int width, int height, int dx, int dy) {
        LayoutParams p = new LayoutParams(width,height,gravity);
        p.setMargins(dp(dx),dp(dy),dp(dx),dp(dy));
        return p;
    }

    private TextView text(String label, int size, int color, boolean bold) {
        TextView v = new TextView(getContext());
        v.setGravity(CENTER);
        v.setSingleLine(true);
        v.setText(label);
        v.setTextColor(color);
        v.setIncludeFontPadding(false);
        v.setTextSize(TypedValue.COMPLEX_UNIT_DIP, size);
        if (bold) v.setTypeface(Typeface.DEFAULT_BOLD);
        return v;
    }

    private ImageView image(int icon, int color) {
        ImageView iv = new ImageView(getContext());
        iv.setImageResource(icon);
        iv.setColorFilter(color);
        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        return iv;
    }

    private ImageButton button(int icon, String description, int bg, int color, int gap) {
        ImageButton v = new ImageButton(getContext());
        v.setBackground(ripple(bg,50));
        v.setImageResource(icon);
        v.setScaleType(ImageView.ScaleType.FIT_CENTER);
        v.setContentDescription(description);
        v.setColorFilter(color);
        v.setPadding(dp(gap),dp(gap),dp(gap),dp(gap));
        StateListAnimator press = new StateListAnimator();
        press.addState(new int[]{android.R.attr.state_pressed}, scale(v, .92f));
        press.addState(new int[0], scale(v, 1f));
        v.setStateListAnimator(press);
        return v;
    }

    private ObjectAnimator scale(View v, float to) {
        return ObjectAnimator.ofPropertyValuesHolder(v, PropertyValuesHolder.ofFloat(View.SCALE_X, to),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, to)).setDuration(85);
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radius));
        return d;
    }
    private Drawable ripple(int color, int radius) {
        return new RippleDrawable(ColorStateList.valueOf(0x55ffffff), shape(color,radius), shape(WHITE,radius));
    }

    private final class Shutter extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        @Override public void draw(Canvas canvas) {
            float r = getBounds().width()/2f;
            paint.setColor(LIME);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(2));
            canvas.drawCircle(r,r,r-dp(2),paint);
            paint.setStyle(Paint.Style.FILL);
            canvas.drawCircle(r,r,r-dp(6),paint);
        }
        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    private static final class Meter extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float fraction;
        Meter(Context c) { super(c); }
        void progress(float next) {
            if (fraction != next) { fraction = next; invalidate(); }
        }
        @Override protected void onDraw(Canvas c) {
            int w=getWidth(), h=getHeight();
            p.setColor(0x66ffffff);
            c.drawRoundRect(0,0,w,h,h/2f,h/2f,p);
            p.setColor(LIME);
            c.drawRoundRect(0,0,fraction*w,h,h/2f,h/2f,p);
        }
    }
}
