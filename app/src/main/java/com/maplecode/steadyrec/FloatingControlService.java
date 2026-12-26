package com.maplecode.steadyrec;

import android.app.AppOpsManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.view.Display;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Set;

/** A user-started foreground service for the floating UI, independent of RecordingService. */
public final class FloatingControlService extends Service {
    private static final String TAG = "SteadyFloating";
    private static final String START = "com.maplecode.steadyrec.action.OPEN_FLOATING";
    private static final String CLOSE = "com.maplecode.steadyrec.action.CLOSE_FLOATING";
    private static final String GENERATION = "generation";
    private static final String CHANNEL = "floating_v1";
    private static final int NOTIFICATION_ID = 1725;
    private static final Set<Runnable> LISTENERS = new LinkedHashSet<>();
    // This is deliberately process-local. A persisted preference or a stale intent cannot restart the ball.
    private static FloatingControlService current;
    private static long generationSequence, requested;
    private static boolean homeConsent, cancelPending;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final RecorderState.Listener recorderListener = this::onRecorderState;
    private final Runnable stopTimeout = this::onStopTimeout;
    private final Runnable permissionPoll = this::pollPermission;
    private final AppOpsManager.OnOpChangedListener overlayOp = (op, pkg) -> main.post(this::checkPermission);
    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) { onDisplayChanged(id); }
        @Override public void onDisplayRemoved(int id) { onDisplayChanged(id); }
        @Override public void onDisplayChanged(int id) {
            if (id == Display.DEFAULT_DISPLAY && checkPermission() && controls != null) controls.configurationChanged();
        }
    };
    private FloatingControls controls;
    private AppOpsManager appOps;
    private DisplayManager displays;
    private long generation;
    private boolean foreground, waitingForStop, watchingPermission, watchingDisplay;

    /** All static interfaces and recording callbacks are confined to the main thread. */
    static boolean running() { return current != null; }
    static void addListener(Runnable listener) { LISTENERS.add(listener); }
    static void removeListener(Runnable listener) { LISTENERS.remove(listener); }

    static void setRunning(Context context, boolean enable) {
        Context app = context.getApplicationContext();
        if (!enable) {
            if (current != null) {
                current.close();
            } else {
                // Let an already-scheduled foreground start satisfy its deadline before closing.
                cancelPending = requested != 0;
                FloatingControls.setEnabled(app, false);
            }
            return;
        }
        cancelPending = false;
        if (requested != 0) return;
        FloatingControls.setEnabled(app, false); // Also clears a stale preference after process death.
        if (!FloatingControls.permitted(app)) throw new IllegalStateException("Overlay permission is required");
        long token = ++generationSequence;
        Intent intent = new Intent(app, FloatingControlService.class).setAction(START).putExtra(GENERATION, token);
        if (context.startForegroundService(intent) == null) throw new IllegalStateException("Missing floating service");
        requested = token;
    }

    /** May be used around recording permission dialogs started by the home screen. */
    static void suppressForHomeConsent(boolean suppress) {
        homeConsent = suppress;
        refreshCaptureVisibility();
    }

    static void refreshLanguage() {
        FloatingControlService service = current;
        if (service == null || !service.foreground) return;
        if (service.controls != null) service.controls.refreshLanguage();
        try {
            NotificationManager manager = service.getSystemService(NotificationManager.class);
            if (manager != null) manager.notify(NOTIFICATION_ID, service.makeNotification());
        } catch (RuntimeException rejected) {
            Log.w(TAG, "Cannot refresh floating control notification", rejected);
        }
    }

    static void refreshCaptureVisibility() {
        if (current != null) current.syncVisibility();
    }

    private static void notifyListeners() {
        for (Runnable listener : new ArrayList<>(LISTENERS)) listener.run();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        long token = intent == null ? 0 : intent.getLongExtra(GENERATION, 0);
        if (intent == null || !START.equals(intent.getAction()) || token == 0 || token != requested) {
            if (requested == 0 && current == null) stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (current == this) return START_NOT_STICKY;
        generation = token;
        try {
            Notification notification = makeNotification();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
            foreground = true;
            if (cancelPending) {
                close();
                return START_NOT_STICKY;
            }
            if (!FloatingControls.permitted(this)) {
                fail(R.string.floating_permission_needed);
                return START_NOT_STICKY;
            }
            controls = new FloatingControls(this, this::onMenuStart, this::onMenuPause, this::onMenuStop, this::onScreenshot,
                    this::close, this::onWindowFailed);
            controls.setState(RecordingService.state(), false);
            if (!hideForConsent() && !controls.show()) {
                fail(R.string.floating_enable_failed);
                return START_NOT_STICKY;
            }
            current = this;
            FloatingControls.setEnabled(this, true);
            RecordingService.addListener(recorderListener);
            watchPermission();
            watchDisplay();
            notifyListeners();
        } catch (RuntimeException rejected) {
            Log.w(TAG, "Cannot start floating controls", rejected);
            fail(R.string.floating_enable_failed);
        }
        return START_NOT_STICKY;
    }

    private Notification makeNotification() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager == null) throw new IllegalStateException("Missing notification manager");
        NotificationChannel channel = new NotificationChannel(CHANNEL,
                AppLanguage.text(R.string.floating_channel), NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(AppLanguage.text(R.string.floating_channel_description));
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
        Intent home = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        Intent close = new Intent(this, CloseReceiver.class).setAction(CLOSE).putExtra(GENERATION, generation);
        int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        Notification.Builder result = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_record).setContentTitle(AppLanguage.text(R.string.floating_title))
                .setContentText(AppLanguage.text(R.string.floating_notification))
                .setContentIntent(PendingIntent.getActivity(this, 31, home, flags))
                .addAction(new Notification.Action.Builder(null, AppLanguage.text(R.string.floating_close),
                        PendingIntent.getBroadcast(this, 32, close, flags)).build())
                .setCategory(Notification.CATEGORY_SERVICE).setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false);
        if (Build.VERSION.SDK_INT >= 31) result.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return result.build();
    }

    /** Closing a floating notification stops an existing service; it never requests a new FGS start. */
    public static final class CloseReceiver extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            if (intent != null && CLOSE.equals(intent.getAction()) && current != null
                    && current.generation == intent.getLongExtra(GENERATION, 0)) current.close();
        }
    }

    private void watchPermission() {
        appOps = getSystemService(AppOpsManager.class);
        if (appOps != null) {
            try {
                appOps.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, getPackageName(), overlayOp);
                watchingPermission = true;
            } catch (RuntimeException unavailable) {
                Log.w(TAG, "No overlay permission watcher; checking periodically", unavailable);
            }
        }
        if (!watchingPermission) main.postDelayed(permissionPoll, 2500);
    }

    private void watchDisplay() {
        displays = getSystemService(DisplayManager.class);
        if (displays != null) {
            try { displays.registerDisplayListener(displayListener, main); watchingDisplay = true; }
            catch (RuntimeException unavailable) { Log.w(TAG, "No display watcher", unavailable); }
        }
    }

    private void pollPermission() {
        if (checkPermission()) main.postDelayed(permissionPoll, 2500);
    }

    private boolean checkPermission() {
        if (current != this) return false;
        if (FloatingControls.permitted(this)) return true;
        fail(R.string.floating_permission_revoked);
        return false;
    }

    private static boolean hideForConsent() { return homeConsent || FloatingCaptureActivity.inProgress() || ScreenshotCoordinator.busy(); }

    private void syncVisibility() {
        if (!checkPermission() || controls == null) return;
        if (hideForConsent()) controls.hide();
        else if (!controls.show()) onWindowFailed();
    }

    private void onWindowFailed() {
        if (checkPermission()) fail(R.string.floating_enable_failed);
    }

    private void onScreenshot() {
        if (!FeatureAvailability.screenshots(this) || !checkPermission() || ScreenshotCoordinator.busy()) return;
        if (AppAudioService.busy() || (RecordingService.state().busy() && !RecordingService.state().canStop())) {
            toast(R.string.screenshot_wait);
            return;
        }
        if (!ScreenshotCoordinator.begin(this)) return;
        // Let the compositor remove both windows before collecting pixels.
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (!ScreenshotCoordinator.busy()) return;
            if (RecordingService.state().busy()) {
                if (!RecordingService.captureScreenshot()) ScreenshotCoordinator.finish(this, R.string.screenshot_wait);
            } else ScreenshotActivity.launch(this);
        }, 1200L);
    }

    private void onMenuStart() {
        if (!checkPermission() || waitingForStop || hideForConsent()) return;
        RecorderState recorder = RecordingService.state();
        if (AppAudioService.busy()) {
            toast(R.string.app_audio_active);
            return;
        }
        if (recorder == null || !recorder.busy()) FloatingCaptureActivity.launch(this);
    }

    private void onMenuPause(boolean pause) {
        if (!checkPermission() || waitingForStop) return;
        RecorderState recorder = RecordingService.state();
        RecorderState.Phase expected = pause ? RecorderState.Phase.RECORDING : RecorderState.Phase.PAUSED;
        if (recorder == null || recorder.phase != expected) return;
        try {
            Intent command = RecordingService.pauseIntent(this, pause);
            if (startService(command) == null) throw new IllegalStateException("Missing recording service");
        } catch (RuntimeException rejected) {
            Log.w(TAG, "Cannot send recording pause or resume", rejected);
            toast(R.string.floating_pause_change_failed);
        }
    }

    private void onMenuStop() {
        if (!checkPermission() || waitingForStop) return;
        RecorderState recorder = RecordingService.state();
        if (recorder == null || !recorder.canStop()) return;
        waitingForStop = true;
        controls.setState(recorder, true);
        try {
            // The recording service is already foreground; no new startForegroundService or grant.
            Intent stop = RecordingService.stopIntent(this, R.string.stop_source_floating);
            if (startService(stop) == null) throw new IllegalStateException("Missing recording service");
            main.postDelayed(stopTimeout, 3000);
        } catch (RuntimeException rejected) {
            Log.w(TAG, "Cannot send recording stop", rejected);
            onStopTimeout();
        }
    }

    private void onStopTimeout() {
        if (current != this || !waitingForStop) return;
        waitingForStop = false;
        controls.setState(RecordingService.state(), false);
        toast(R.string.floating_stop_failed);
    }

    private void onRecorderState(RecorderState recorder) {
        if (!checkPermission() || controls == null) return;
        if (!recorder.canStop()) {
            waitingForStop = false;
            main.removeCallbacks(stopTimeout);
        }
        controls.setState(recorder, waitingForStop);
    }

    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        if (checkPermission() && controls != null) controls.configurationChanged();
    }

    private void toast(int message) { Toast.makeText(getApplicationContext(), AppLanguage.text(message), Toast.LENGTH_SHORT).show(); }

    private void fail(int message) {
        toast(message);
        close();
    }

    private void close() {
        cleanup();
        stopSelf();
    }

    private void cleanup() {
        boolean wasCurrent = current == this;
        if (wasCurrent) current = null;
        boolean clearEnabled = generation != 0 && generation == requested;
        if (clearEnabled) {
            requested = 0;
            cancelPending = false;
            FloatingControls.setEnabled(this, false);
        }
        if (watchingPermission) {
            watchingPermission = false;
            try { appOps.stopWatchingMode(overlayOp); }
            catch (RuntimeException error) { Log.w(TAG, "Cannot unregister permission watcher", error); }
        }
        if (watchingDisplay) {
            watchingDisplay = false;
            try { displays.unregisterDisplayListener(displayListener); }
            catch (RuntimeException error) { Log.w(TAG, "Cannot unregister display watcher", error); }
        }
        RecordingService.removeListener(recorderListener);
        main.removeCallbacksAndMessages(null);
        waitingForStop = false;
        if (controls != null) {
            controls.hide();
            controls = null;
        }
        if (foreground) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            foreground = false;
        }
        if (wasCurrent || clearEnabled) notifyListeners();
    }

    @Override public void onDestroy() {
        cleanup();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
