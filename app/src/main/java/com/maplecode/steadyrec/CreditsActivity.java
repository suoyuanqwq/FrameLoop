package com.maplecode.steadyrec;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** A small, read-only thanks page reachable from the top of the home screen. */
public final class CreditsActivity extends Activity {
    @Override protected void attachBaseContext(Context base) {
        super.attachBaseContext(AppLanguage.wrap(base));
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(getColor(R.color.steady_screen));
        root.setPadding(dp(18), dp(16), dp(18), dp(18));
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = new TextView(this);
        back.setText("‹");
        back.setTextSize(32);
        back.setGravity(Gravity.CENTER);
        back.setTextColor(getColor(R.color.steady_accent));
        back.setContentDescription(getString(R.string.credits_back));
        back.setClickable(true);
        back.setFocusable(true);
        back.setBackground(ripple(round(getColor(R.color.steady_control), dp(14))));
        back.setOnClickListener(v -> finish());
        header.addView(back, new LinearLayout.LayoutParams(dp(46), dp(46)));
        TextView title = new TextView(this);
        title.setText(R.string.credits_page_title);
        title.setTextSize(24);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setTextColor(getColor(R.color.steady_text));
        title.setAccessibilityHeading(true);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        titleParams.leftMargin = dp(10);
        header.addView(title, titleParams);
        root.addView(header);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(0, dp(18), 0, dp(12));
        TextView intro = new TextView(this);
        intro.setText(R.string.credits_intro);
        intro.setTextSize(14);
        intro.setLineSpacing(dp(2), 1f);
        intro.setTextColor(getColor(R.color.steady_muted));
        body.addView(intro);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(16), dp(16), dp(16));
        card.setBackground(round(getColor(R.color.steady_status_surface), dp(22)));
        TextView section = new TextView(this);
        section.setText(R.string.credits_thanks_title);
        section.setTextSize(13);
        section.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        section.setTextColor(getColor(R.color.steady_accent));
        card.addView(section);
        LinearLayout person = new LinearLayout(this);
        person.setGravity(Gravity.CENTER_VERTICAL);
        person.setPadding(0, dp(12), 0, 0);
        TextView badge = new TextView(this);
        badge.setText("谢");
        badge.setTextSize(20);
        badge.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        badge.setGravity(Gravity.CENTER);
        badge.setTextColor(getColor(R.color.steady_on_accent));
        badge.setBackground(round(getColor(R.color.steady_accent), dp(22)));
        person.addView(badge, new LinearLayout.LayoutParams(dp(44), dp(44)));
        LinearLayout personText = new LinearLayout(this);
        personText.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams personTextParams = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        personTextParams.leftMargin = dp(12);
        TextView name = new TextView(this);
        name.setText(R.string.credits_contributor_name);
        name.setTextSize(18);
        name.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        name.setTextColor(getColor(R.color.steady_text));
        personText.addView(name);
        TextView role = new TextView(this);
        role.setText(R.string.credits_contributor_role);
        role.setTextSize(13);
        role.setTextColor(getColor(R.color.steady_muted));
        role.setPadding(0, dp(3), 0, 0);
        personText.addView(role);
        person.addView(personText, personTextParams);
        card.addView(person);
        body.addView(card, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView thanks = new TextView(this);
        thanks.setText(R.string.credits_outro);
        thanks.setTextSize(14);
        thanks.setLineSpacing(dp(2), 1f);
        thanks.setTextColor(getColor(R.color.steady_muted));
        LinearLayout.LayoutParams thanksParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        thanksParams.topMargin = dp(16);
        body.addView(thanks, thanksParams);
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        setContentView(root);
    }

    private GradientDrawable round(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(radius);
        return shape;
    }

    private RippleDrawable ripple(GradientDrawable shape) {
        return new RippleDrawable(ColorStateList.valueOf(getColor(R.color.steady_ripple)), shape, null);
    }

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }
}
