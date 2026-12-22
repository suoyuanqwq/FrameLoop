package com.maplecode.steadyrec;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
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

/** Owns a user-authorized audio session. All state changes and listeners run on the main thread. */
public final class AppAudioService extends Service implements AppAudioSession.Events {
    private static final String TAG = "AppAudioService";
    static final String ACTION_START = "com.maplecode.steadyrec.action.APP_AUDIO_START";
    private static final String ACTION_STOP = "com.maplecode.steadyrec.action.APP_AUDIO_STOP";
    static final String EXTRA_PACKAGE = "app_audio_package";
    static final String EXTRA_UID = "app_audio_uid";
    static final String EXTRA_RESULT = "app_audio_result";
    static final String EXTRA_GRANT = "app_audio_grant";
    private static final String EXTRA_SESSION = "app_audio_session";
    private static final String CHANNEL = "app_audio_capture";
    private static final int NOTIFICATION_ID = 1726;
    private static final Set<RecorderState.Listener> LISTENERS = new LinkedHashSet<>();
    private static RecorderState current = new RecorderState(RecorderState.Phase.IDLE, "", "", 0, null, AppLanguage.CHINESE);
    private static AppAudioSession active;
    private static long sessionId, sequence = SystemClock.elapsedRealtimeNanos();
    private final Handler main = new Handler(Looper.getMainLooper());
    private AppAudioSession session;
    private NotificationManager notifications;
    private PendingIntent stopAction;
    private boolean foreground, destroyed;

    static RecorderState state() { return current; }
    static boolean busy() { return active != null; }
    static void addListener(RecorderState.Listener listener) { LISTENERS.add(listener); }
    static void removeListener(RecorderState.Listener listener) { LISTENERS.remove(listener); }

    static Intent stopIntent(Context context) {
        return new Intent(context, AppAudioService.class).setAction(ACTION_STOP).putExtra(EXTRA_SESSION, sessionId);
    }

    @Override public void onCreate() {
        super.onCreate();
        notifications = getSystemService(NotificationManager.class);
        if (notifications != null) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, AppLanguage.text(R.string.app_audio_title),
                    NotificationManager.IMPORTANCE_LOW);
            channel.setShowBadge(false);
            notifications.createNotificationChannel(channel);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            if (owns(session) && SessionCommands.targets(sessionId, intent.getLongExtra(EXTRA_SESSION, 0L))) {
                session.requestStop(0);
            } else if (!owns(session)) {
                stopSelf(startId);
            }
            return START_NOT_STICKY;
        }
        if (!ACTION_START.equals(action) || busy()) {
            if (!owns(session)) stopSelf(startId);
            return START_NOT_STICKY;
        }
        try {
            sessionId = ++sequence;
            startForeground(NOTIFICATION_ID, notification(R.string.app_audio_starting, 0),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            foreground = true;
            if (RecordingService.state().busy()) return refuse(R.string.app_audio_video_busy, startId);
            Intent grant = grantFrom(intent);
            int result = intent.getIntExtra(EXTRA_RESULT, Activity.RESULT_CANCELED);
            if (result != Activity.RESULT_OK || grant == null) return refuse(R.string.service_consent_missing, startId);
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                return refuse(R.string.app_audio_permission_denied, startId);
            }
            String target = intent.getStringExtra(EXTRA_PACKAGE);
            int uid = intent.getIntExtra(EXTRA_UID, -1);
            if (uid < 0 || PlaybackTarget.verifiedUid(this, target) != uid) {
                return refuse(R.string.app_audio_invalid_target, startId);
            }
            session = new AppAudioSession(getApplicationContext(), main, this, result, grant, target, uid);
            active = session;
            publish(RecorderState.Phase.STARTING, AppLanguage.text(R.string.app_audio_starting), 0, null);
            session.start();
        } catch (RuntimeException error) {
            Log.w(TAG, "Cannot start audio recording", error);
            refuse(error instanceof SecurityException ? R.string.service_foreground_denied
                    : R.string.app_audio_start_failed, startId);
        }
        return START_NOT_STICKY;
    }

    private int refuse(int message, int startId) {
        if (owns(session)) active = null;
        session = null;
        sessionId = 0L;
        stopNotification();
        publish(RecorderState.Phase.ERROR, AppLanguage.text(message), 0, null);
        stopSelf(startId);
        return START_NOT_STICKY;
    }

    @SuppressWarnings("deprecation")
    private static Intent grantFrom(Intent request) {
        return Build.VERSION.SDK_INT >= 33 ? request.getParcelableExtra(EXTRA_GRANT, Intent.class)
                : request.getParcelableExtra(EXTRA_GRANT);
    }

    @Override public void onRecording(AppAudioSession sender, long startedAtMs) {
        if (!owns(sender) || destroyed || current.phase != RecorderState.Phase.STARTING) return;
        publish(RecorderState.Phase.RECORDING, AppLanguage.text(R.string.app_audio_recording), startedAtMs, null);
        updateNotification(R.string.app_audio_recording, startedAtMs);
    }

    @Override public void onStopping(AppAudioSession sender) {
        if (!owns(sender) || current.phase == RecorderState.Phase.STOPPING) return;
        publish(RecorderState.Phase.STOPPING, AppLanguage.text(R.string.app_audio_saving), 0, null);
        updateNotification(R.string.app_audio_saving, 0);
    }

    @Override public void onFinished(AppAudioSession sender, String message, Uri uri, boolean error) {
        if (!owns(sender)) return;
        session = null;
        active = null;
        sessionId = 0L;
        if (!destroyed) {
            stopNotification();
            stopSelf();
        }
        publish(error ? RecorderState.Phase.ERROR : RecorderState.Phase.SAVED, message, 0, uri);
    }

    private boolean owns(AppAudioSession candidate) { return candidate != null && session == candidate && active == candidate; }

    private void publish(RecorderState.Phase phase, String message, long startedAtMs, Uri uri) {
        current = new RecorderState(phase, message, "", startedAtMs, uri, AppLanguage.tag(this));
        for (RecorderState.Listener listener : new ArrayList<>(LISTENERS)) listener.onState(current);
    }

    @Override public void onDestroy() {
        destroyed = true;
        if (owns(session)) session.requestStop(R.string.service_stopped_system);
        stopNotification();
        super.onDestroy();
    }

    private void stopNotification() {
        if (stopAction != null) { stopAction.cancel(); stopAction = null; }
        if (foreground) {
            foreground = false;
            stopForeground(STOP_FOREGROUND_REMOVE);
        }
    }

    private Notification notification(int text, long startedAtMs) {
        int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        Intent open = new Intent(this, AppAudioActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_record)
                .setContentTitle(AppLanguage.text(R.string.app_audio_title))
                .setContentText(AppLanguage.text(text))
                .setContentIntent(PendingIntent.getActivity(this, 34, open, flags))
                .setCategory(Notification.CATEGORY_SERVICE).setOngoing(true).setVisibility(Notification.VISIBILITY_PRIVATE)
                .setOnlyAlertOnce(true).setShowWhen(startedAtMs > 0);
        if (text != R.string.app_audio_saving) {
            if (stopAction == null) {
                Intent stop = stopIntent(this).setData(Uri.parse("frameloop://audio/stop/" + sessionId));
                stopAction = PendingIntent.getService(this, 35, stop, flags);
            }
            builder.addAction(new Notification.Action.Builder(null, AppLanguage.text(R.string.app_audio_stop), stopAction).build());
        }
        if (Build.VERSION.SDK_INT >= 31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        if (startedAtMs > 0) {
            builder.setWhen(System.currentTimeMillis() - Math.max(0, SystemClock.elapsedRealtime() - startedAtMs));
            builder.setUsesChronometer(true);
        }
        return builder.build();
    }

    private void updateNotification(int text, long startedAtMs) {
        if (!foreground || notifications == null) return;
        try { notifications.notify(NOTIFICATION_ID, notification(text, startedAtMs)); }
        catch (RuntimeException error) { Log.w(TAG, "Cannot refresh audio recording notification", error); }
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
