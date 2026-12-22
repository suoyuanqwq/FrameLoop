package com.maplecode.steadyrec;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** COUI-inspired searchable list, shared by video-audio selection and audio-only mode. */
final class SearchableAppPicker {
    private SearchableAppPicker() {}

    static void show(Activity activity, int titleId, List<PlaybackTarget.Target> apps,
                     String selectedPackage, Consumer<PlaybackTarget.Target> selected) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        Dialog dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        int surface = activity.getColor(R.color.steady_surface);
        int text = activity.getColor(R.color.steady_text);
        int muted = activity.getColor(R.color.steady_muted);
        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(activity, 18), dp(activity, 18), dp(activity, 18), dp(activity, 12));
        panel.setBackground(round(surface, dp(activity, 24)));
        TextView title = new TextView(activity);
        title.setText(titleId);
        title.setTextSize(19);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setTextColor(text);
        title.setAccessibilityHeading(true);
        panel.addView(title);
        TextView hint = new TextView(activity);
        hint.setText(R.string.app_picker_hint);
        hint.setTextSize(13);
        hint.setTextColor(muted);
        hint.setPadding(0, dp(activity, 4), 0, dp(activity, 12));
        panel.addView(hint);

        EditText search = new EditText(activity);
        search.setSingleLine(true);
        search.setTextSize(15);
        search.setTextColor(text);
        search.setHintTextColor(muted);
        search.setHint(R.string.app_picker_search);
        search.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
        search.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        search.setCompoundDrawablePadding(dp(activity, 7));
        search.setPadding(dp(activity, 14), dp(activity, 7), dp(activity, 14), dp(activity, 7));
        search.setMinHeight(dp(activity, 48));
        search.setBackground(round(activity.getColor(R.color.steady_control), dp(activity, 14)));
        panel.addView(search);

        TextView count = new TextView(activity);
        count.setTextColor(muted);
        count.setTextSize(12);
        count.setPadding(dp(activity, 4), dp(activity, 12), 0, dp(activity, 7));
        panel.addView(count);
        ListView list = new ListView(activity);
        list.setDivider(null);
        list.setDividerHeight(dp(activity, 5));
        list.setVerticalScrollBarEnabled(false);
        list.setChoiceMode(ListView.CHOICE_MODE_NONE);
        AppAdapter adapter = new AppAdapter(activity, selectedPackage);
        list.setAdapter(adapter);
        panel.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        TextView cancel = new TextView(activity);
        cancel.setText(R.string.app_picker_cancel);
        cancel.setGravity(Gravity.CENTER);
        cancel.setTextSize(15);
        cancel.setTypeface(null, android.graphics.Typeface.BOLD);
        cancel.setTextColor(activity.getColor(R.color.steady_accent));
        cancel.setMinHeight(dp(activity, 48));
        cancel.setBackground(new RippleDrawable(ColorStateList.valueOf(activity.getColor(R.color.steady_ripple)),
                round(activity.getColor(R.color.steady_control), dp(activity, 14)), null));
        cancel.setOnClickListener(v -> dialog.dismiss());
        panel.addView(cancel);
        dialog.setContentView(panel);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawableResource(android.R.color.transparent);
            window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            WindowManager.LayoutParams params = window.getAttributes();
            params.width = ViewGroup.LayoutParams.MATCH_PARENT;
            params.height = ViewGroup.LayoutParams.MATCH_PARENT;
            params.gravity = Gravity.CENTER;
            params.dimAmount = 0.42f;
            window.setAttributes(params);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        }
        List<PlaybackTarget.Target> visible = new ArrayList<>();
        Runnable refresh = () -> {
            visible.clear();
            visible.addAll(AppPickerFilter.filter(apps, entry -> entry.label, entry -> entry.name,
                    search.getText().toString()));
            adapter.clear();
            adapter.addAll(visible);
            count.setText(activity.getString(R.string.app_picker_results, visible.size()));
            list.setVisibility(visible.isEmpty() ? View.GONE : View.VISIBLE);
        };
        list.setOnItemClickListener((parent, view, position, id) -> {
            PlaybackTarget.Target chosen = adapter.getItem(position);
            if (chosen == null || PlaybackTarget.verifiedUid(activity, chosen.name) < 0) return;
            dialog.dismiss();
            selected.accept(chosen);
        });
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { refresh.run(); }
            @Override public void afterTextChanged(Editable s) {}
        });
        refresh.run();
        dialog.show();
        if (window != null) {
            android.util.DisplayMetrics metrics = activity.getResources().getDisplayMetrics();
            window.setLayout(Math.max(dp(activity, 240), Math.min(metrics.widthPixels - dp(activity, 28), dp(activity, 520))),
                    Math.max(dp(activity, 260), Math.min(metrics.heightPixels - dp(activity, 80), dp(activity, 700))));
        }
        panel.setFocusableInTouchMode(true);
        panel.requestFocus();
        if (search.hasFocus()) {
            InputMethodManager input = activity.getSystemService(InputMethodManager.class);
            if (input != null) input.hideSoftInputFromWindow(search.getWindowToken(), 0);
        }
    }

    private static GradientDrawable round(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(radius);
        return shape;
    }

    private static int dp(Context context, int n) { return Math.round(n * context.getResources().getDisplayMetrics().density); }

    private static final class AppAdapter extends ArrayAdapter<PlaybackTarget.Target> {
        private final Activity activity;
        private final String selected;
        AppAdapter(Activity activity, String selected) {
            super(activity, 0);
            this.activity = activity;
            this.selected = selected;
        }

        @Override public View getView(int position, View recycled, ViewGroup parent) {
            LinearLayout row = new LinearLayout(activity);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(activity, 64));
            row.setPadding(dp(activity, 10), dp(activity, 7), dp(activity, 10), dp(activity, 7));
            row.setBackground(new RippleDrawable(ColorStateList.valueOf(activity.getColor(R.color.steady_ripple)),
                    round(activity.getColor(R.color.steady_control), dp(activity, 15)), null));
            PlaybackTarget.Target item = getItem(position);
            ImageView icon = new ImageView(activity);
            try { icon.setImageDrawable(activity.getPackageManager().getApplicationIcon(item.name)); }
            catch (PackageManager.NameNotFoundException | SecurityException missing) {
                icon.setImageResource(android.R.drawable.sym_def_app_icon);
            }
            icon.setContentDescription(null);
            row.addView(icon, new LinearLayout.LayoutParams(dp(activity, 38), dp(activity, 38)));
            LinearLayout labels = new LinearLayout(activity);
            labels.setOrientation(LinearLayout.VERTICAL);
            labels.setPadding(dp(activity, 11), 0, dp(activity, 4), 0);
            TextView name = new TextView(activity);
            name.setText(item.label);
            name.setSingleLine(true);
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            name.setTextSize(15);
            name.setTypeface(null, android.graphics.Typeface.BOLD);
            name.setTextColor(activity.getColor(R.color.steady_text));
            labels.addView(name);
            TextView packageName = new TextView(activity);
            packageName.setText(item.name);
            packageName.setSingleLine(true);
            packageName.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
            packageName.setTextSize(11);
            packageName.setTextColor(activity.getColor(R.color.steady_muted));
            labels.addView(packageName);
            row.addView(labels, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            if (selected != null && selected.equals(item.name)) {
                TextView check = new TextView(activity);
                check.setText("✓");
                check.setTextSize(20);
                check.setTextColor(activity.getColor(R.color.steady_accent));
                row.addView(check);
            }
            return row;
        }
    }
}
