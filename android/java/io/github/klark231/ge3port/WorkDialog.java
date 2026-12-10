package io.github.klark231.ge3port;

import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

// A progress bar on top of everything while something long runs in the background (importing a mod: a text mod reads
// the game's archives, minutes the first time), in the shader pack dialog's look. No button: it closes when the work
// ends; Back does nothing meanwhile. at() can be called from any thread; a negative percent shows the bar moving
// without a figure (a step whose length isn't known).
final class WorkDialog implements ModFiles.Progress {
    private final Activity activity;
    private final Dialog dialog;
    private final ProgressBar bar;
    private final TextView status, percent;
    private long lastUpdate;

    WorkDialog(Activity activity, String titleText, String aboutText) {
        this.activity = activity;
        final float density = activity.getResources().getDisplayMetrics().density;
        java.util.function.IntUnaryOperator dp = v -> Math.round(v * density);

        dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCancelable(false);
        dialog.setCanceledOnTouchOutside(false);
        dialog.setOnKeyListener((d, key, event) -> key == KeyEvent.KEYCODE_BACK);

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp.applyAsInt(22), dp.applyAsInt(18), dp.applyAsInt(22), dp.applyAsInt(16));
        GradientDrawable plate = new GradientDrawable();
        plate.setColor(0xF2201010);
        plate.setStroke(dp.applyAsInt(2), SettingsMenu.EDGE);
        plate.setCornerRadius(dp.applyAsInt(6));
        box.setBackground(plate);

        TextView title = new TextView(activity);
        title.setText(titleText);
        title.setTextColor(SettingsMenu.GOLD);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        title.setTypeface(Typeface.create(Typeface.SERIF, Typeface.BOLD));
        box.addView(title);

        TextView about = new TextView(activity);
        about.setText(aboutText);
        about.setTextColor(SettingsMenu.CREAM);
        about.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        about.setPadding(0, dp.applyAsInt(6), 0, dp.applyAsInt(12));
        box.addView(about);

        bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setIndeterminate(true);
        bar.setProgressTintList(ColorStateList.valueOf(SettingsMenu.GOLD));
        bar.setIndeterminateTintList(ColorStateList.valueOf(SettingsMenu.GOLD));
        bar.setProgressBackgroundTintList(ColorStateList.valueOf(0xFF4A2A18));
        box.addView(bar, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp.applyAsInt(14)));

        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp.applyAsInt(6), 0, dp.applyAsInt(4));
        status = new TextView(activity);
        status.setTextColor(0xFFB8A888);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        status.setText("…");
        row.addView(status, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        percent = new TextView(activity);
        percent.setTextColor(SettingsMenu.CREAM);
        percent.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        percent.setTypeface(Typeface.DEFAULT_BOLD);
        row.addView(percent);
        box.addView(row);

        dialog.setContentView(box);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            int width = Math.min(activity.getResources().getDisplayMetrics().widthPixels - dp.applyAsInt(32),
                    dp.applyAsInt(560));
            w.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT);
        }
    }

    void show() {
        activity.runOnUiThread(() -> {
            if (!activity.isFinishing()) dialog.show();
        });
    }

    // what's being done, and how far (0-100, or negative: not known)
    @Override
    public void at(String what, int p) {
        long now = System.nanoTime();
        synchronized (this) {
            if (now - lastUpdate < 150_000_000L && p >= 0 && p < 100) return;  // a few updates a second is plenty
            lastUpdate = now;
        }
        activity.runOnUiThread(() -> {
            status.setText(what);
            if (p < 0) {
                bar.setIndeterminate(true);
                percent.setText("");
            } else {
                bar.setIndeterminate(false);
                bar.setProgress(Math.min(p, 100));
                percent.setText(Math.min(p, 100) + "%");
            }
        });
    }

    void close() {
        activity.runOnUiThread(() -> {
            if (dialog.isShowing()) dialog.dismiss();
        });
    }
}
