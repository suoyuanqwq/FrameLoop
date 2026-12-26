package com.maplecode.steadyrec;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.Locale;
import java.util.function.Consumer;

/** Two small touchable windows, owned by the opt-in floating-control service. Main thread only. */
final class FloatingControls {
    private static final String PREFS = "steady_floating", ENABLED = "enabled", X = "x", Y = "y", DOCK = "edge_dock";
    private static final int BALL_DP = 42, TAB_DP = 20, DOCK_TRIGGER_DP = 20;
    private static final String TAG = "SteadyFloatWindow";
    private static final int RECORDING_RED = 0xffa12e43, PAUSED_AMBER = 0xff64501f;
    private final Context app;
    private final SharedPreferences prefs;
    private final Runnable start, stop, screenshot, close, windowFailed;
    private final Consumer<Boolean> setPaused;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable tick = this::updateClock;
    private final Runnable reposition = this::reposition;
    private final Rect safe = new Rect();
    private Context windowContext;
    private WindowManager windows;
    private WindowManager.LayoutParams ballParams, menuParams;
    private Ball ball;
    private ScrollView menu;
    private LinearLayout menuActions;
    private TextView menuStatus;
    private Button menuStart, menuPause, menuStop;
    private RecorderState state;
    private FloatingPlacement.Side dock = FloatingPlacement.Side.NONE;
    private boolean stopPending, dragging, tracking, startedDocked;
    private float downX, downY;
    private int downWindowX, downWindowY, touchSlop;

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }
    static boolean enabled(Context c) { return prefs(c).getBoolean(ENABLED, false); }
    static void setEnabled(Context c, boolean value) { prefs(c).edit().putBoolean(ENABLED, value).apply(); }
    static boolean permitted(Context c) { return Settings.canDrawOverlays(c); }

    FloatingControls(Context context, Runnable start, Consumer<Boolean> setPaused, Runnable stop, Runnable screenshot,
            Runnable close, Runnable windowFailed) {
        app = context.getApplicationContext();
        prefs = prefs(app);
        this.start = start;
        this.setPaused = setPaused;
        this.stop = stop;
        this.screenshot = screenshot;
        this.close = close;
        this.windowFailed = windowFailed;
    }

    boolean show() {
        if (ball != null) return true;
        if (!permitted(app)) return false;
        try {
            DisplayManager manager = app.getSystemService(DisplayManager.class);
            Display display = manager == null ? null : manager.getDisplay(Display.DEFAULT_DISPLAY);
            if (display == null) return false;
            Context displayContext = app.createDisplayContext(display);
            windowContext = Build.VERSION.SDK_INT >= 30
                    ? displayContext.createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
                    : displayContext;
            windows = windowContext.getSystemService(WindowManager.class);
            if (windows == null) { hide(); return false; }
            touchSlop = ViewConfiguration.get(windowContext).getScaledTouchSlop();
            ball = new Ball(windowContext);
            ball.setOnClickListener(v -> clickBall());
            ball.setOnTouchListener((v, event) -> moveBall(v, event));
            ballParams = layout(dp(BALL_DP), dp(BALL_DP), "FrameLoop floating ball");
            updateSafeArea();
            applySavedPosition();
            refreshBall();
            windows.addView(ball, ballParams);
            return true;
        } catch (RuntimeException rejected) {
            Log.w(TAG, "Floating ball unavailable", rejected);
            hide();
            return false;
        }
    }

    void hide() {
        main.removeCallbacks(reposition);
        savePosition();
        closeMenu();
        detach(ball);
        ball = null;
        windows = null;
        ballParams = null;
        windowContext = null;
        tracking = startedDocked = false;
    }

    void configurationChanged() {
        if (ball != null) {
            main.removeCallbacks(reposition);
            main.post(reposition);
        }
    }

    void refreshLanguage() {
        boolean wasOpen = menu != null;
        closeMenu();
        if (ball != null) {
            refreshBall();
            if (wasOpen) openMenu();
        }
    }

    void setState(RecorderState value, boolean stopping) {
        RecorderState.Phase before = phase();
        state = value;
        stopPending = stopping;
        if (ball != null && before != phase()) refreshBall();
        if (menu != null) refreshMenu();
    }

    private RecorderState.Phase phase() {
        return stopPending ? RecorderState.Phase.STOPPING : state == null ? RecorderState.Phase.IDLE : state.phase;
    }

    private int status() {
        switch (phase()) {
            case RECORDING: return R.string.floating_recording;
            case PAUSED: return R.string.floating_paused;
            case PAUSING: return R.string.floating_pausing;
            case RESUMING: return R.string.floating_resuming;
            case STARTING: return R.string.floating_starting;
            case STOPPING: return R.string.floating_saving;
            case SAVED: return R.string.floating_saved;
            case ERROR: return R.string.floating_error;
            default: return R.string.floating_idle;
        }
    }

    private void reposition() {
        if (ball == null) return;
        try {
            savePosition();
            tracking = startedDocked = false;
            ball.setPressed(false);
            closeMenu();
            updateSafeArea();
            applySavedPosition();
            refreshBall();
            windows.updateViewLayout(ball, ballParams);
        } catch (RuntimeException rejected) {
            Log.w(TAG, "Cannot reposition floating ball", rejected);
            windowFailed.run();
        }
    }

    private WindowManager.LayoutParams layout(int width, int height, String title) {
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(width, height,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.LEFT;
        if (Build.VERSION.SDK_INT >= 30) {
            p.setFitInsetsTypes(0);
            p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        }
        p.setTitle(title);
        return p;
    }

    private static boolean transitioning(RecorderState.Phase phase) {
        return phase == RecorderState.Phase.STARTING || phase == RecorderState.Phase.STOPPING
                || phase == RecorderState.Phase.PAUSING || phase == RecorderState.Phase.RESUMING;
    }

    private void clickBall() {
        if (dock != FloatingPlacement.Side.NONE) {
            prefs.edit().putInt(DOCK, 0).apply();
            applySavedPosition();
            redrawBall();
        } else if (menu == null) openMenu();
        else closeMenu();
    }

    private void redrawBall() {
        if (ball == null) return;
        refreshBall();
        try { windows.updateViewLayout(ball, ballParams); }
        catch (RuntimeException rejected) { windowFailed.run(); }
    }

    private void refreshBall() {
        RecorderState.Phase phase = phase();
        boolean recording = phase == RecorderState.Phase.RECORDING;
        boolean amber = phase == RecorderState.Phase.PAUSED || transitioning(phase);
        int base = recording ? RECORDING_RED : amber ? PAUSED_AMBER : color(R.color.steady_accent);
        ball.iconColor = recording || amber ? Color.WHITE : color(R.color.steady_on_accent);
        GradientDrawable fill = rounded(base, dock == FloatingPlacement.Side.NONE ? 40 : 11,
                color(R.color.steady_outline));
        int touchColor = (ball.iconColor & 0x00ffffff) | 0x33000000;
        ball.setBackground(new RippleDrawable(ColorStateList.valueOf(touchColor), fill, null));
        ball.setContentDescription(AppLanguage.text(dock == FloatingPlacement.Side.NONE ? R.string.floating_ball_hint
                : R.string.floating_tab_hint, AppLanguage.text(status())));
        ball.invalidate();
    }

    private void openMenu() {
        if (ball == null || dock != FloatingPlacement.Side.NONE) return;
        try {
            menu = new ScrollView(windowContext);
            menu.setBackground(rounded(color(R.color.steady_surface), 22, color(R.color.steady_outline)));
            menu.setAccessibilityPaneTitle(AppLanguage.text(R.string.floating_title));
            LinearLayout content = new LinearLayout(windowContext);
            content.setOrientation(LinearLayout.VERTICAL);
            content.setPadding(dp(8), dp(8), dp(8), dp(8));
            menu.addView(content, new ScrollView.LayoutParams(-1, -2));

            LinearLayout header = new LinearLayout(windowContext);
            header.setGravity(Gravity.CENTER_VERTICAL);
            header.setPaddingRelative(dp(12), 0, 0, 0);
            header.setBackground(rounded(color(R.color.steady_selected), 16, 0));
            menuStatus = new TextView(windowContext);
            menuStatus.setTextColor(color(R.color.steady_accent));
            menuStatus.setTextSize(14);
            menuStatus.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            menuStatus.setAccessibilityHeading(true);
            header.addView(menuStatus, new LinearLayout.LayoutParams(0, -2, 1));
            Button collapse = button("×", R.color.steady_selected, R.color.steady_accent);
            collapse.setPadding(0, 0, 0, 0);
            collapse.setTextSize(22);
            collapse.setContentDescription(AppLanguage.text(R.string.floating_collapse));
            collapse.setOnClickListener(v -> closeMenu());
            header.addView(collapse, new LinearLayout.LayoutParams(dp(42), dp(42)));
            content.addView(header, new LinearLayout.LayoutParams(-1, -2));

            menuActions = new LinearLayout(windowContext);
            menuActions.setOrientation(LinearLayout.VERTICAL);
            menuActions.setPadding(dp(4), dp(4), dp(4), dp(4));
            menuActions.setBackground(rounded(color(R.color.steady_control), 18, 0));
            LinearLayout.LayoutParams actionsLayout = new LinearLayout.LayoutParams(-1, -2);
            actionsLayout.topMargin = dp(8);
            content.addView(menuActions, actionsLayout);

            menuStart = button("", R.color.steady_accent, R.color.steady_on_accent);
            menuStart.setOnClickListener(v -> { closeMenu(); start.run(); });
            menuActions.addView(menuStart, new LinearLayout.LayoutParams(-1, -2));

            menuPause = button("", R.color.steady_selected, R.color.steady_accent);
            menuPause.setOnClickListener(v -> {
                RecorderState.Phase phase = phase();
                if (phase == RecorderState.Phase.RECORDING || phase == RecorderState.Phase.PAUSED) {
                    closeMenu();
                    setPaused.accept(phase == RecorderState.Phase.RECORDING);
                }
            });
            menuActions.addView(menuPause, new LinearLayout.LayoutParams(-1, -2));

            menuStop = button(AppLanguage.text(R.string.floating_stop), R.color.steady_danger,
                    R.color.steady_on_danger);
            menuStop.setOnClickListener(v -> { closeMenu(); stop.run(); });
            LinearLayout.LayoutParams stopLayout = new LinearLayout.LayoutParams(-1, -2);
            stopLayout.topMargin = dp(6);
            menuActions.addView(menuStop, stopLayout);

            if (FeatureAvailability.SCREENSHOTS) {
                Button capture = button(AppLanguage.text(R.string.screenshot_action), R.color.steady_selected,
                        R.color.steady_accent);
                capture.setOnClickListener(v -> { closeMenu(); screenshot.run(); });
                LinearLayout.LayoutParams captureLayout = new LinearLayout.LayoutParams(-1, -2);
                captureLayout.topMargin = dp(8);
                content.addView(capture, captureLayout);
            }

            LinearLayout exitRow = new LinearLayout(windowContext);
            exitRow.setGravity(Gravity.END);
            TextView shut = new TextView(windowContext);
            shut.setText(AppLanguage.text(R.string.floating_close));
            shut.setTextSize(12);
            shut.setTextColor(color(R.color.steady_muted));
            shut.setGravity(Gravity.CENTER);
            shut.setPadding(dp(12), dp(8), dp(12), dp(8));
            shut.setMinHeight(dp(40));
            shut.setClickable(true);
            shut.setFocusable(true);
            shut.setContentDescription(AppLanguage.text(R.string.floating_close_hint));
            shut.setBackground(new RippleDrawable(ColorStateList.valueOf(color(R.color.steady_ripple)),
                    rounded(color(R.color.steady_control), 12, 0), null));
            shut.setOnClickListener(v -> close.run());
            exitRow.addView(shut, new LinearLayout.LayoutParams(-2, -2));
            LinearLayout.LayoutParams exitLayout = new LinearLayout.LayoutParams(-1, -2);
            exitLayout.topMargin = dp(10);
            content.addView(exitRow, exitLayout);
            refreshMenu();

            int width = Math.min(dp(202), Math.max(1, safe.width()));
            menuParams = layout(width, measureMenuHeight(width), "SteadyRec floating menu");
            placeMenu(menuParams);
            windows.addView(menu, menuParams);
        } catch (RuntimeException rejected) {
            onMenuFailure(rejected);
        }
    }

    private int measureMenuHeight(int width) {
        menu.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(Math.max(1, safe.height()), View.MeasureSpec.AT_MOST));
        return menu.getMeasuredHeight();
    }

    private void resizeMenu() {
        if (menuParams == null) return;
        int height = measureMenuHeight(menuParams.width);
        if (menuParams.height == height) return;
        menuParams.height = height;
        placeMenu(menuParams);
        try {
            windows.updateViewLayout(menu, menuParams);
        } catch (RuntimeException rejected) {
            onMenuFailure(rejected);
        }
    }

    private void onMenuFailure(RuntimeException rejected) {
        Log.w(TAG, "Floating menu unavailable", rejected);
        closeMenu();
        Toast.makeText(app, AppLanguage.text(R.string.floating_menu_failed), Toast.LENGTH_SHORT).show();
    }

    private void placeMenu(WindowManager.LayoutParams p) {
        int gap = dp(8), bx = ballParams.x, by = ballParams.y;
        int right = bx + ballParams.width + gap, left = bx - gap - p.width;
        if (left >= safe.left || right + p.width <= safe.right) {
            p.x = left >= safe.left && (right + p.width > safe.right || bx >= safe.centerX()) ? left : right;
            p.y = FloatingPlacement.clamp(by + (ballParams.height - p.height) / 2, safe.top, safe.bottom, p.height);
        } else {
            p.x = FloatingPlacement.clamp(bx + (ballParams.width - p.width) / 2, safe.left, safe.right, p.width);
            int above = by - safe.top, below = safe.bottom - by - ballParams.height;
            p.y = below >= p.height + gap || below >= above ? by + ballParams.height + gap : by - gap - p.height;
            p.y = FloatingPlacement.clamp(p.y, safe.top, safe.bottom, p.height);
        }
    }

    private void refreshMenu() {
        RecorderState.Phase phase = phase();
        boolean canStop = !stopPending && state != null && state.canStop();
        boolean canToggle = phase == RecorderState.Phase.RECORDING || phase == RecorderState.Phase.PAUSED;
        boolean canStart = !stopPending && (state == null || !state.busy());
        menuActions.setVisibility(canStart || canStop ? View.VISIBLE : View.GONE);
        menuStart.setVisibility(canStart ? View.VISIBLE : View.GONE);
        if (canStart) {
            int action = CaptureScope.prefersDisplay(app) ? R.string.floating_start_screen : R.string.floating_start_app;
            String label = AppLanguage.text(action);
            menuStart.setText(label);
            menuStart.setContentDescription(label + ", " + AppLanguage.text(R.string.floating_recent_settings));
        }
        menuPause.setVisibility(canStop ? View.VISIBLE : View.GONE);
        menuPause.setEnabled(canToggle);
        if (canStop) {
            boolean resume = phase == RecorderState.Phase.PAUSED || phase == RecorderState.Phase.RESUMING;
            menuPause.setText(AppLanguage.text(resume ? R.string.floating_resume : R.string.floating_pause));
        }
        menuStop.setVisibility(canStop ? View.VISIBLE : View.GONE);
        main.removeCallbacks(tick);
        updateClock();
        resizeMenu();
    }

    private void updateClock() {
        if (menuStatus == null) return;
        RecorderState.Phase phase = phase();
        boolean paused = phase == RecorderState.Phase.PAUSED;
        long ms;
        if (paused) {
            ms = Math.max(0, state.pausedElapsedMs);
        } else if (phase == RecorderState.Phase.RECORDING && state.startedAtMs > 0) {
            ms = Math.max(0, SystemClock.elapsedRealtime() - state.startedAtMs);
        } else {
            menuStatus.setText(AppLanguage.text(status()));
            resizeMenu();
            return;
        }
        long seconds = ms / 1000;
        String time = seconds < 3600 ? String.format(Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60)
                : String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60);
        menuStatus.setText(AppLanguage.text(paused ? R.string.floating_paused_time : R.string.floating_recording_time, time));
        if (!paused) main.postDelayed(tick, 1000 - ms % 1000);
        // A timer update changes only the text, not row visibility or control size.
    }

    private void closeMenu() {
        main.removeCallbacks(tick);
        detach(menu);
        menu = null;
        menuParams = null;
        menuStatus = null;
        menuActions = null;
        menuStart = menuPause = menuStop = null;
    }

    private void detach(View view) {
        if (view == null || windows == null || view.getParent() == null) return;
        try { windows.removeViewImmediate(view); }
        catch (RuntimeException rejected) { Log.d(TAG, "Floating view already detached", rejected); }
    }

    private boolean moveBall(View view, MotionEvent event) {
        if (ball == null) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = event.getRawX(); downY = event.getRawY();
                downWindowX = ballParams.x; downWindowY = ballParams.y;
                tracking = true;
                dragging = false;
                startedDocked = dock != FloatingPlacement.Side.NONE;
                view.setPressed(true);
                return true;
            case MotionEvent.ACTION_MOVE:
                if (!tracking || startedDocked) return true;
                int dx = Math.round(event.getRawX() - downX), dy = Math.round(event.getRawY() - downY);
                if (!dragging && Math.max(Math.abs(dx), Math.abs(dy)) <= touchSlop) return true;
                if (!dragging) {
                    dragging = true;
                    view.setPressed(false);
                    closeMenu();
                }
                int x = FloatingPlacement.clamp(downWindowX + dx, safe.left, safe.right, ballParams.width);
                int y = FloatingPlacement.clamp(downWindowY + dy, safe.top, safe.bottom, ballParams.height);
                if (x != ballParams.x || y != ballParams.y) {
                    ballParams.x = x; ballParams.y = y;
                    try { windows.updateViewLayout(ball, ballParams); }
                    catch (RuntimeException rejected) { windowFailed.run(); }
                }
                return true;
            case MotionEvent.ACTION_UP:
                boolean click = tracking && !dragging;
                tracking = startedDocked = false;
                view.setPressed(false);
                if (dragging) finishDrag();
                if (click) view.performClick();
                return true;
            case MotionEvent.ACTION_CANCEL:
            case MotionEvent.ACTION_POINTER_DOWN:
                tracking = startedDocked = false;
                view.setPressed(false);
                savePosition();
                return true;
            default:
                return true;
        }
    }

    private void finishDrag() {
        if (ballParams == null) return;
        FloatingPlacement.Side target = FloatingPlacement.dockSide(ballParams.x, safe.left, safe.right,
                ballParams.width, dp(DOCK_TRIGGER_DP));
        savePosition(target);
        if (target != FloatingPlacement.Side.NONE) {
            applySavedPosition();
            redrawBall();
        }
    }

    private void savePosition() { savePosition(dock); }

    private void savePosition(FloatingPlacement.Side target) {
        if (!dragging || ballParams == null) return;
        dragging = false;
        int side = target == FloatingPlacement.Side.LEFT ? -1 : target == FloatingPlacement.Side.RIGHT ? 1 : 0;
        SharedPreferences.Editor position = prefs.edit().putInt(DOCK, side);
        if (side != 0) position.putFloat(X, side < 0 ? 0f : 1f);
        else if (safe.width() > ballParams.width) position.putFloat(X,
                FloatingPlacement.fraction(ballParams.x, safe.left, safe.right, ballParams.width));
        if (safe.height() > ballParams.height) position.putFloat(Y,
                FloatingPlacement.fraction(ballParams.y, safe.top, safe.bottom, ballParams.height));
        position.apply();
    }

    private void applySavedPosition() {
        int savedDock = prefs.getInt(DOCK, 0);
        dock = savedDock < 0 ? FloatingPlacement.Side.LEFT : savedDock > 0 ? FloatingPlacement.Side.RIGHT : FloatingPlacement.Side.NONE;
        ballParams.height = dp(BALL_DP);
        ballParams.width = dp(dock == FloatingPlacement.Side.NONE ? BALL_DP : TAB_DP);
        ballParams.x = dock == FloatingPlacement.Side.NONE
                ? FloatingPlacement.at(prefs.getFloat(X, 1f), safe.left, safe.right, ballParams.width)
                : FloatingPlacement.dockX(dock, safe.left, safe.right, ballParams.width);
        ballParams.y = FloatingPlacement.at(prefs.getFloat(Y, 0.20f), safe.top, safe.bottom, ballParams.height);
    }

    @SuppressWarnings("deprecation")
    private void updateSafeArea() {
        int margin = dp(8);
        if (Build.VERSION.SDK_INT >= 30) {
            WindowMetrics metrics = windows.getMaximumWindowMetrics();
            Rect bounds = metrics.getBounds();
            Insets insets = metrics.getWindowInsets().getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            safe.set(insets.left + margin, insets.top + margin,
                    bounds.width() - insets.right - margin, bounds.height() - insets.bottom - margin);
        } else {
            Point screen = new Point();
            windows.getDefaultDisplay().getRealSize(screen);
            int sides = screen.x > screen.y ? dp(48) : margin;
            safe.set(sides, dp(40), screen.x - sides, screen.y - dp(52));
        }
    }

    private Button button(CharSequence text, int background, int foreground) {
        Button b = new Button(windowContext, null, android.R.attr.borderlessButtonStyle);
        b.setText(text);
        b.setGravity(Gravity.CENTER);
        b.setHorizontallyScrolling(false);
        b.setBackgroundTintList(null);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        int[] disabled = {-android.R.attr.state_enabled};
        b.setTextColor(new ColorStateList(new int[][] {disabled, new int[0]},
                new int[] {color(R.color.steady_on_button_disabled), color(foreground)}));
        b.setPadding(dp(8), dp(4), dp(8), dp(4));
        b.setMinHeight(dp(42));
        b.setMinimumHeight(dp(42));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setStateListAnimator(null);
        StateListDrawable fills = new StateListDrawable();
        fills.addState(disabled, rounded(color(R.color.steady_button_disabled), 14, 0));
        fills.addState(new int[0], rounded(color(background), 14, 0));
        int rippleColor = color(R.color.steady_ripple);
        if (background == R.color.steady_accent || background == R.color.steady_danger) {
            rippleColor = (rippleColor & 0xff000000) | (color(foreground) & 0x00ffffff);
        }
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(rippleColor), fills, null));
        return b;
    }

    private int color(int id) { return windowContext.getColor(id); }

    private GradientDrawable rounded(int color, int radius, int edge) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        if (edge != 0) shape.setStroke(dp(1), edge);
        return shape;
    }

    private int dp(int n) { return Math.round(n * windowContext.getResources().getDisplayMetrics().density); }

    private final class Ball extends Button {
        private final Paint icon = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int iconColor;
        private final android.graphics.Path lens = new android.graphics.Path();

        Ball(Context context) {
            super(context);
            setPadding(0, 0, 0, 0);
            setBackgroundTintList(null);
            setStateListAnimator(null);
        }

        @Override protected void onDraw(Canvas c) {
            super.onDraw(c);
            if (dock != FloatingPlacement.Side.NONE) {
                float midX = getWidth() / 2f, midY = getHeight() / 2f;
                float dx = dp(3), dy = dp(5);
                int inward = dock == FloatingPlacement.Side.LEFT ? 1 : -1;
                icon.setColor(iconColor);
                icon.setStyle(Paint.Style.STROKE);
                icon.setStrokeCap(Paint.Cap.ROUND);
                icon.setStrokeWidth(dp(2));
                c.drawLine(midX - inward * dx, midY - dy, midX + inward * dx, midY, icon);
                c.drawLine(midX + inward * dx, midY, midX - inward * dx, midY + dy, icon);
                return;
            }
            int save = c.save();
            float size = Math.min(getWidth(), getHeight());
            c.translate((getWidth() - size) / 2f, (getHeight() - size) / 2f);
            c.scale(size / 52f, size / 52f);
            icon.setColor(iconColor);
            icon.setStyle(Paint.Style.STROKE);
            icon.setStrokeWidth(2f);
            icon.setStrokeJoin(Paint.Join.ROUND);
            c.drawRoundRect(11f, 17f, 31f, 36f, 4f, 4f, icon);
            lens.reset();
            lens.moveTo(32f, 23f);
            lens.lineTo(40f, 18.5f);
            lens.lineTo(40f, 34.5f);
            lens.lineTo(32f, 30f);
            lens.close();
            c.drawPath(lens, icon);
            icon.setStyle(Paint.Style.FILL);
            RecorderState.Phase phase = phase();
            if (phase == RecorderState.Phase.PAUSED) {
                c.drawRoundRect(17f, 23f, 19.5f, 30f, 0.8f, 0.8f, icon);
                c.drawRoundRect(23f, 23f, 25.5f, 30f, 0.8f, 0.8f, icon);
            } else if (transitioning(phase)) {
                for (int x = 17; x <= 25; x += 4) c.drawCircle(x, 26.5f, 1.2f, icon);
            } else c.drawCircle(21f, 26.5f, phase == RecorderState.Phase.RECORDING ? 3.5f : 2.5f, icon);
            c.restoreToCount(save);
        }
    }
}
