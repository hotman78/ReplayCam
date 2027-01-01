package jp.replaycam.app;

import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.View;
import android.view.Window;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import jp.replaycam.app.ResolutionPolicy.Mode;
import static android.view.Gravity.*;
import static android.view.ViewGroup.LayoutParams.*;
import static jp.replaycam.app.CameraPanel.*;

/** Tapping the badge does not interrupt capture, even when the dialog is cancelled. */
final class QualityDialog extends Dialog {
    interface Pick { void selected(String id, Mode mode, boolean saveFirst); }
    private final LinearLayout list;
    private final int seconds;
    private final boolean audio, lowMemory;
    private final Pick pick;
    private final Mode current;

    QualityDialog(Activity host, ReplaySession.Quality info, String selected, boolean front,
                  int seconds, boolean audio, Pick pick) {
        super(host);
        this.seconds = seconds;
        this.audio = audio;
        lowMemory = info.lowMemory;
        this.pick = pick;
        current = info.current;
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        Window window = getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setDimAmount(.65f);
        setCanceledOnTouchOutside(true);
        LinearLayout root = column();
        root.setPadding(dp(12), dp(19), dp(12), dp(8));
        root.setBackground(round(0xff191c21, 24));
        TextView title = label("録画の画質", 21, WHITE, true);
        title.setAccessibilityHeading(true);
        title.setPadding(dp(10),0,0,0);
        root.addView(title);
        String caption = (front ? "前面" : "背面") + "カメラ  ·  " + seconds + "秒保存時の容量目安";
        TextView hint = label(caption, 13, GRAY, false);
        hint.setPadding(dp(10),dp(4),0,dp(12));
        root.addView(hint);
        ScrollView scroll = new ScrollView(getContext());
        list = column();
        scroll.addView(list,MATCH_PARENT,WRAP_CONTENT);
        root.addView(scroll,new LinearLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT,1));
        row("", info.automatic, selected.isEmpty());
        for (Mode mode : info.options) row(mode.id(), mode, mode.id().equals(selected));
        TextView close = label("閉じる", 15, LIME, true);
        close.setGravity(CENTER);
        close.setBackground(touch(Color.TRANSPARENT));
        close.setOnClickListener(v -> dismiss());
        root.addView(close,MATCH_PARENT,dp(48));
        setContentView(root);
        int width = host.getWindow().getDecorView().getWidth();
        window.setLayout(Math.min(dp(408),width-dp(32)),WRAP_CONTENT);
    }

    private void row(String id, Mode mode, boolean checked) {
        LinearLayout row = new LinearLayout(getContext());
        row.setGravity(CENTER_VERTICAL);
        row.setPadding(dp(12),dp(7),dp(12),dp(7));
        row.setMinimumHeight(dp(56));
        row.setSelected(checked);
        row.setBackground(touch(checked ? 0xff303e29 : Color.TRANSPARENT));
        String title = id.isEmpty() ? "自動" : mode.height + "p";
        String details = mode.width + " × " + mode.height;
        long bits = ResolutionPolicy.bitrate(mode,lowMemory) + (audio ? 96_000 : 0);
        String estimate = "約 " + Math.max(1,Math.round(bits * seconds / 8_000_000.0)) + " MB";
        row.setContentDescription(title + "、" + details + "、" + estimate);
        LinearLayout names = column();
        names.addView(label(title, 16, checked ? LIME : WHITE, true));
        names.addView(label(details, 12, GRAY, false));
        row.addView(names,new LinearLayout.LayoutParams(0,WRAP_CONTENT,1));
        row.addView(label(estimate, 13, checked ? LIME : GRAY, false));
        ImageView mark = new ImageView(getContext());
        mark.setImageResource(R.drawable.ic_selected);
        mark.setVisibility(checked ? View.VISIBLE : View.INVISIBLE);
        mark.setPadding(dp(8),0,0,0);
        row.addView(mark,dp(30),dp(22));
        row.setOnClickListener(v -> {
            if (checked) dismiss();
            else if (mode.equals(current)) commit(id,mode,false);
            else confirm(id,mode);
        });
        list.addView(row,MATCH_PARENT,WRAP_CONTENT);
    }

    private void confirm(String id, Mode mode) {
        LinearLayout root = column();
        root.setPadding(dp(20),dp(20),dp(20),dp(8));
        String heading = mode.height + "p に変更しますか？";
        TextView title = label(heading, 20, WHITE, true);
        title.setAccessibilityHeading(true);
        root.addView(title);
        TextView note = label("一時録画は0秒から再開します。保存できるのはボタンを押した時点までの映像です。", 14, GRAY, false);
        note.setLineSpacing(dp(3),1);
        note.setPadding(0,dp(9),0,dp(18));
        root.addView(note);
        TextView save = action("保存して変更", INK, LIME);
        save.setOnClickListener(v -> commit(id,mode,true));
        root.addView(save);
        TextView discard = action("保存せずに変更", WHITE, 0xff30353d);
        discard.setOnClickListener(v -> commit(id,mode,false));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT);
        lp.topMargin = dp(8);
        root.addView(discard,lp);
        TextView cancel = action("キャンセル", GRAY, Color.TRANSPARENT);
        cancel.setOnClickListener(v -> dismiss());
        root.addView(cancel);
        ScrollView page = new ScrollView(getContext());
        page.setBackground(round(0xff191c21,24));
        page.setClipToOutline(true);
        page.setAccessibilityPaneTitle(heading);
        page.addView(root,MATCH_PARENT,WRAP_CONTENT);
        setContentView(page);
    }

    private TextView action(String title, int color, int background) {
        TextView text = label(title,15,color,true);
        text.setMinimumHeight(dp(48));
        text.setGravity(CENTER);
        text.setBackground(touch(background));
        return text;
    }

    private void commit(String id, Mode mode, boolean saveFirst) {
        dismiss();
        pick.selected(id,mode,saveFirst);
    }

    private int dp(int n) { return Math.round(n * getContext().getResources().getDisplayMetrics().density); }
    private LinearLayout column() {
        LinearLayout col = new LinearLayout(getContext());
        col.setOrientation(LinearLayout.VERTICAL);
        return col;
    }
    private TextView label(String text, int size, int color, boolean bold) {
        TextView v = new TextView(getContext());
        v.setText(text);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP,size);
        v.setTextColor(color);
        v.setIncludeFontPadding(false);
        if (bold) v.setTypeface(Typeface.DEFAULT_BOLD);
        return v;
    }
    private GradientDrawable round(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(dp(radius));
        shape.setColor(color);
        return shape;
    }
    private RippleDrawable touch(int color) {
        return new RippleDrawable(ColorStateList.valueOf(0x28ffffff),round(color,15),round(WHITE,15));
    }
}
