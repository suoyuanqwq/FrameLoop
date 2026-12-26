package com.maplecode.steadyrec;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.Context;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Set;

/** Visible, user-started foreground service. Projection grants are neither persisted nor reused. */
public final class RecordingService extends Service implements RecordingSession.Events {
    static final String ACTION_START = "com.maplecode.steadyrec.action.START";
    static final String ACTION_STOP = "com.maplecode.steadyrec.action.STOP";
    private static final String ACTION_PAUSE = "com.maplecode.steadyrec.action.PAUSE";
    private static final String ACTION_RESUME = "com.maplecode.steadyrec.action.RESUME";
    static final String EXTRA_GRANT = "com.maplecode.steadyrec.extra.GRANT";
    static final String EXTRA_RESULT = "com.maplecode.steadyrec.extra.RESULT";
    private static final String TAG = "SteadyService", CHANNEL = "recording_v1";
    private static final int NOTIFICATION_ID = 1724;
    private static final Set<RecorderState.Listener> LISTENERS = new LinkedHashSet<>();
    private static RecorderState current = new RecorderState(RecorderState.Phase.IDLE, "", "", 0, null, AppLanguage.CHINESE);
    private static RecordingSession active;
    private static long nextSessionId = SystemClock.elapsedRealtimeNanos(), activeId;
    private static final String EXTRA_SESSION = "capture_session", EXTRA_STOP_SOURCE = "stop_source";
    private final Handler main = new Handler(Looper.getMainLooper());
    private RecordingSession session;
    private NotificationManager notifications;
    private PendingIntent stopNotificationAction, pauseNotificationAction, resumeNotificationAction;
    private boolean foreground, destroyed;
    private int segments = 1;
    private Uri lastSegmentUri;

    static RecorderState state() { return current; }
    static boolean captureScreenshot() {
        if (!FeatureAvailability.SCREENSHOTS || active == null || (current.phase != RecorderState.Phase.RECORDING && current.phase != RecorderState.Phase.PAUSED)) return false;
        return active.requestScreenshot();
    }

    static Intent stopIntent(Context c, int source) {
        return new Intent(c, RecordingService.class).setAction(ACTION_STOP)
                .putExtra(EXTRA_SESSION, activeId).putExtra(EXTRA_STOP_SOURCE, source);
    }
    static Intent pauseIntent(Context c, boolean pause) {
        return new Intent(c, RecordingService.class).setAction(pause ? ACTION_PAUSE : ACTION_RESUME)
                .putExtra(EXTRA_SESSION, activeId);
    }
    static void addListener(RecorderState.Listener listener) { LISTENERS.add(listener); }
    static void removeListener(RecorderState.Listener listener) { LISTENERS.remove(listener); }

    private void publish(RecorderState.Phase phase, String message, String detail, long startedAtMs, Uri uri) {
        publish(phase, message, detail, startedAtMs, uri, 0L);
    }

    private void publish(RecorderState.Phase phase, String message, String detail, long startedAtMs, Uri uri, long pausedElapsedMs) {
        RecorderState value = new RecorderState(phase, message, detail, startedAtMs, uri, AppLanguage.tag(this), pausedElapsedMs);
        current = value;
        for (RecorderState.Listener listener : new ArrayList<>(LISTENERS)) listener.onState(value);
    }

    @Override public void onCreate() {
        super.onCreate();
        notifications = getSystemService(NotificationManager.class);
        if (notifications != null) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, AppLanguage.text(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW);
            channel.setDescription(AppLanguage.text(R.string.notification_channel_desc));
            notifications.createNotificationChannel(channel);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            if (session != null) {
                long target = intent.getLongExtra(EXTRA_SESSION, 0L);
                if (SessionCommands.targets(activeId, target)) stopRecording(intent.getIntExtra(EXTRA_STOP_SOURCE, 0));
                else Log.i(TAG, "Ignored stop action addressed to a different recording");
            } else {
                stopSelf(startId);
            }
            return START_NOT_STICKY;
        }
        if (ACTION_PAUSE.equals(action) || ACTION_RESUME.equals(action)) {
            if (session == null) stopSelf(startId);
            else if (SessionCommands.targets(activeId, intent.getLongExtra(EXTRA_SESSION, 0L))) changePause(ACTION_PAUSE.equals(action));
            return START_NOT_STICKY;
        }
        if (!ACTION_START.equals(action) || active != null) {
            if (session == null) stopSelf(startId);
            return START_NOT_STICKY;
        }
        try {
            if (ScreenshotCoordinator.busy()) throw new IllegalArgumentException(AppLanguage.text(R.string.screenshot_wait));
            RecordingConfig config = RecordingConfig.from(intent);
            int result = intent.getIntExtra(EXTRA_RESULT, Activity.RESULT_CANCELED);
            Intent grant = grantFrom(intent);
            if (result != Activity.RESULT_OK || grant == null) throw new IllegalArgumentException(AppLanguage.text(R.string.service_consent_missing));
            int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
            if (Build.VERSION.SDK_INT >= 30 && config.usesMicrophone()) {
                type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            }
            // Order matters on API 34+: consent -> startForeground(mediaProjection) -> getMediaProjection().
            activeId = ++nextSessionId;
            segments = 1;
            lastSegmentUri = null;
            startForeground(NOTIFICATION_ID, makeNotification(AppLanguage.text(R.string.notification_preparing), 0), type);
            foreground = true;
            if (AppAudioService.busy()) throw new IllegalStateException(AppLanguage.text(R.string.app_audio_active));
            session = new RecordingSession(getApplicationContext(), main, this, config, result, grant,
                    intent.getBooleanExtra(CaptureScope.EXTRA_DISPLAY, false));
            active = session;
            publish(RecorderState.Phase.STARTING, AppLanguage.text(R.string.notification_preparing), config.describe(), 0, null);
            session.start();
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to start recording service", error);
            if (active == session) active = null;
            activeId = 0L;
            session = null;
            String message = error instanceof SecurityException ? AppLanguage.text(R.string.service_foreground_denied)
                    : AppAudioService.busy() ? AppLanguage.text(R.string.app_audio_active)
                    : error instanceof IllegalArgumentException ? error.getMessage() : AppLanguage.text(R.string.service_start_failed);
            stopForegroundIfNeeded();
            RecorderResult.save(this, true, message, AppLanguage.text(R.string.service_start_detail));
            publish(RecorderState.Phase.ERROR, message, "", 0, null);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @SuppressWarnings("deprecation")
    private static Intent grantFrom(Intent intent) {
        return Build.VERSION.SDK_INT >= 33 ? intent.getParcelableExtra(EXTRA_GRANT, Intent.class)
                : intent.getParcelableExtra(EXTRA_GRANT);
    }

    @Override public void onRecording(RecordingSession owner, String detail, long startedAtMs) {
        if (owner != session || owner != active || destroyed || current.phase == RecorderState.Phase.STOPPING) return;
        if (current.phase != RecorderState.Phase.STARTING && current.phase != RecorderState.Phase.RECORDING) return;
        boolean first = current.phase == RecorderState.Phase.STARTING;
        publish(RecorderState.Phase.RECORDING, AppLanguage.text(R.string.state_recording), detail, startedAtMs, null);
        if (first) updateNotification(AppLanguage.text(R.string.notification_recording), startedAtMs);
    }

    private void changePause(boolean pause) {
        if (session == null || current.phase != (pause ? RecorderState.Phase.RECORDING : RecorderState.Phase.PAUSED)) return;
        long elapsed = pause ? Math.max(0L, SystemClock.elapsedRealtime() - current.startedAtMs) : current.pausedElapsedMs;
        String message = AppLanguage.text(pause ? R.string.pause_state_pausing : R.string.pause_state_resuming);
        publish(pause ? RecorderState.Phase.PAUSING : RecorderState.Phase.RESUMING, message, current.detail, 0, null, elapsed);
        updateNotification(message, 0);
        session.requestPause(pause);
    }

    @Override public void onPaused(RecordingSession owner, long elapsedMs, boolean retry) {
        if (owner != session || owner != active || destroyed || current.phase == RecorderState.Phase.STOPPING) return;
        String message = AppLanguage.text(retry ? R.string.pause_resume_retry : R.string.pause_state_paused);
        publish(RecorderState.Phase.PAUSED, message, current.detail, 0, null, elapsedMs);
        updateNotification(message, 0);
    }

    @Override public void onResumed(RecordingSession owner, String detail, long startedAtMs) {
        if (owner != session || owner != active || destroyed || current.phase != RecorderState.Phase.RESUMING) return;
        publish(RecorderState.Phase.RECORDING, AppLanguage.text(R.string.state_recording), detail, startedAtMs, null);
        updateNotification(AppLanguage.text(R.string.notification_recording), startedAtMs);
    }

    private void stopRecording(int source) {
        RecordingSession owner = session;
        if (owner != null) {
            owner.requestStop(source == 0 ? AppLanguage.text(R.string.stop_manually) : AppLanguage.text(R.string.stop_from, AppLanguage.text(source)));
            onStopping(owner);
        }
    }

    @Override public void onStopping(RecordingSession owner) {
        if (owner != session || owner != active || current.phase == RecorderState.Phase.STOPPING) return;
        publish(RecorderState.Phase.STOPPING, AppLanguage.text(R.string.notification_saving), current.detail, current.startedAtMs, null);
        if (!destroyed) updateNotification(AppLanguage.text(R.string.notification_saving), 0);
    }

    @Override public void onHandoff(RecordingSession owner, RecordingConfig next, CaptureProjection capture,
                                   RecordingControl control, long elapsedMs, Uri savedUri) {
        if (owner != session || owner != active) { capture.close(); return; }
        lastSegmentUri = savedUri;
        if (destroyed || control.stopped() || current.phase == RecorderState.Phase.STOPPING) {
            capture.close();
            RecordingControl.Stop stopped = control.stop();
            String message = stopped == null || stopped.reason == null ? AppLanguage.text(R.string.engine_session_saved)
                    : AppLanguage.text(R.string.engine_session_stopped_and_saved, stopped.reason);
            onFinished(owner, message, current.detail, savedUri, false);
            return;
        }
        try {
            // One shared control survives the boundary: a queued stop cannot be lost.
            RecordingSession nextSession = new RecordingSession(getApplicationContext(), main, this,
                    next, capture, control, elapsedMs);
            session = nextSession;
            active = nextSession;
            segments++;
            long start = SystemClock.elapsedRealtime() - elapsedMs;
            publish(RecorderState.Phase.STARTING, AppLanguage.text(R.string.orientation_switching), next.describe(), start, null);
            updateNotification(AppLanguage.text(R.string.orientation_switching), 0);
            nextSession.start();
        } catch (RuntimeException error) {
            capture.close();
            session = owner;
            active = owner;
            onFinished(owner, AppLanguage.text(R.string.orientation_switch_failed), current.detail, savedUri, true);
        }
    }

    @Override public void onFinished(RecordingSession owner, String message, String detail, Uri uri, boolean error) {
        if (owner != session || owner != active) return;
        session = null;
        active = null;
        activeId = 0L;
        if (uri == null && lastSegmentUri != null) {
            uri = lastSegmentUri;
            message = AppLanguage.text(R.string.orientation_previous_saved, message);
        }
        if (segments > 1 && !error) message = AppLanguage.text(R.string.orientation_segments_saved, message, segments);
        RecorderResult.save(this, error, message, detail);
        if (!destroyed) {
            stopForegroundIfNeeded();
            stopSelf();
        }
        publish(error ? RecorderState.Phase.ERROR : RecorderState.Phase.SAVED, message, detail, 0, uri);
    }

    @Override public void onDestroy() {
        destroyed = true;
        if (session != null) session.requestStop(AppLanguage.text(R.string.service_stopped_system));
        stopForegroundIfNeeded();
        super.onDestroy();
    }

    private void stopForegroundIfNeeded() {
        if (stopNotificationAction != null) {
            stopNotificationAction.cancel();
            stopNotificationAction = null;
        }
        if (pauseNotificationAction != null) { pauseNotificationAction.cancel(); pauseNotificationAction = null; }
        if (resumeNotificationAction != null) { resumeNotificationAction.cancel(); resumeNotificationAction = null; }
        if (foreground) {
            foreground = false;
            stopForeground(STOP_FOREGROUND_REMOVE);
        }
    }

    private Notification makeNotification(String text, long startedAtMs) {
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        Intent stop = stopIntent(this, R.string.stop_source_notification).setData(Uri.parse("steadyrec://stop/" + activeId));
        int pendingFlags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        if (stopNotificationAction == null) stopNotificationAction = PendingIntent.getService(this, 22, stop, pendingFlags);
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_record).setContentTitle(AppLanguage.text(R.string.steady_name)).setContentText(text)
                .setContentIntent(PendingIntent.getActivity(this, 21, open, pendingFlags))
                .setCategory(Notification.CATEGORY_SERVICE).setVisibility(Notification.VISIBILITY_PRIVATE)
                .setOnlyAlertOnce(true).setOngoing(true)
                .addAction(new Notification.Action.Builder(null, AppLanguage.text(R.string.notification_stop), stopNotificationAction).build())
                .setShowWhen(startedAtMs > 0);
        if (current.phase == RecorderState.Phase.RECORDING || current.phase == RecorderState.Phase.PAUSED) {
            boolean pause = current.phase == RecorderState.Phase.RECORDING;
            Intent action = pauseIntent(this, pause).setData(Uri.parse("steadyrec://pause/" + activeId));
            if (pause && pauseNotificationAction == null) pauseNotificationAction = PendingIntent.getService(this, 23, action, pendingFlags);
            if (!pause && resumeNotificationAction == null) resumeNotificationAction = PendingIntent.getService(this, 24, action, pendingFlags);
            builder.addAction(new Notification.Action.Builder(null,
                    AppLanguage.text(pause ? R.string.pause_action_pause : R.string.pause_action_resume),
                    pause ? pauseNotificationAction : resumeNotificationAction).build());
        }
        if (Build.VERSION.SDK_INT >= 31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        if (startedAtMs > 0) {
            builder.setWhen(System.currentTimeMillis() - Math.max(0, SystemClock.elapsedRealtime() - startedAtMs));
            builder.setUsesChronometer(true);
        }
        return builder.build();
    }

    private void updateNotification(String text, long start) {
        if (notifications == null || !foreground) return;
        try { notifications.notify(NOTIFICATION_ID, makeNotification(text, start)); }
        catch (RuntimeException e) { Log.w(TAG, "Unable to update recording notification", e); }
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
