package com.maplecode.steadyrec;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.WindowManager;

/** One consent, one virtual display, one PNG. All resource ownership stays on the worker. */
public final class ScreenshotService extends Service {
    static final String ACTION_CAPTURE = "com.maplecode.steadyrec.action.SCREENSHOT";
    static final String EXTRA_RESULT = "screenshot_result", EXTRA_GRANT = "screenshot_grant";
    private static final String CHANNEL = "frameloop_screenshot";
    private final Handler main = new Handler(Looper.getMainLooper());
    private HandlerThread thread;
    private Handler worker;
    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private boolean started, finished, saving;
    private final Runnable timeout = () -> complete(AppLanguage.text(R.string.screenshot_timeout));
    private final MediaProjection.Callback callback = new MediaProjection.Callback() {
        @Override public void onStop() {
            if (!finished && !saving) complete(AppLanguage.text(R.string.screenshot_interrupted));
        }
    };

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (!FeatureAvailability.screenshots(this)) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (started) return START_NOT_STICKY;
        if (intent == null || !ACTION_CAPTURE.equals(intent.getAction())
                || !ScreenshotActivity.claimDispatch(intent.getLongExtra("screenshot_token", 0))) {
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        started = true;
        if (RecordingService.state().busy() || AppAudioService.busy() || !ScreenshotCoordinator.busy()) {
            ScreenshotCoordinator.finish(this, R.string.screenshot_wait);
            stopSelf(startId);
            return START_NOT_STICKY;
        }
        try {
            NotificationManager manager = getSystemService(NotificationManager.class);
            NotificationChannel channel = new NotificationChannel(CHANNEL,
                    AppLanguage.text(R.string.screenshot_title), NotificationManager.IMPORTANCE_LOW);
            channel.setSound(null, null);
            channel.enableVibration(false);
            channel.setShowBadge(false);
            manager.createNotificationChannel(channel);
            Notification.Builder notification = new Notification.Builder(this, CHANNEL)
                    .setSmallIcon(R.drawable.ic_record).setContentTitle(AppLanguage.text(R.string.screenshot_title))
                    .setContentText(AppLanguage.text(R.string.screenshot_capturing))
                    .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false).setDefaults(0)
                    .setCategory(Notification.CATEGORY_SERVICE);
            if (Build.VERSION.SDK_INT >= 31) notification.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
            startForeground(1737, notification.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            thread = new HandlerThread("FrameLoopScreenshot");
            thread.start();
            worker = new Handler(thread.getLooper());
            final int result = intent.getIntExtra(EXTRA_RESULT, Activity.RESULT_CANCELED);
            final Intent grant = grantFrom(intent);
            intent.removeExtra(EXTRA_GRANT);
            worker.post(() -> initialize(result, grant));
        } catch (RuntimeException error) {
            if (worker != null) worker.post(() -> complete(AppLanguage.text(R.string.screenshot_start_failed)));
            else {
                ScreenshotCoordinator.finish(this, R.string.screenshot_start_failed);
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            }
        }
        return START_NOT_STICKY;
    }

    @SuppressWarnings("deprecation")
    private static Intent grantFrom(Intent intent) {
        return Build.VERSION.SDK_INT >= 33 ? intent.getParcelableExtra(EXTRA_GRANT, Intent.class)
                : intent.getParcelableExtra(EXTRA_GRANT);
    }

    private void initialize(int result, Intent grant) {
        try {
            if (!ScreenshotCoordinator.busy()) { complete(AppLanguage.text(R.string.screenshot_cancelled)); return; }
            if (result != Activity.RESULT_OK || grant == null) throw new IllegalArgumentException("No fresh grant");
            projection = getSystemService(MediaProjectionManager.class).getMediaProjection(result, grant);
            if (projection == null) throw new IllegalStateException("No projection");
            projection.registerCallback(callback, worker);
            worker.postDelayed(this::capture, 1200);
        } catch (RuntimeException error) { complete(AppLanguage.text(R.string.screenshot_start_failed)); }
    }

    @SuppressWarnings("deprecation")
    private void capture() {
        if (finished) return;
        if (!ScreenshotCoordinator.busy()) { complete(AppLanguage.text(R.string.screenshot_cancelled)); return; }
        try {
            WindowManager windows = getSystemService(WindowManager.class);
            int width, height;
            if (Build.VERSION.SDK_INT >= 30) {
                Rect bounds = windows.getMaximumWindowMetrics().getBounds();
                width = bounds.width(); height = bounds.height();
            } else {
                DisplayMetrics metrics = new DisplayMetrics();
                windows.getDefaultDisplay().getRealMetrics(metrics);
                width = metrics.widthPixels; height = metrics.heightPixels;
            }
            reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
            reader.setOnImageAvailableListener(this::imageAvailable, worker);
            // Deliberately never recreate a display with this grant, including after rotation.
            display = projection.createVirtualDisplay("FrameLoopScreenshot", width, height,
                    getResources().getDisplayMetrics().densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.getSurface(), null, worker);
            worker.postDelayed(timeout, 3000);
        } catch (RuntimeException | OutOfMemoryError error) { complete(AppLanguage.text(R.string.screenshot_capture_failed)); }
    }

    private void imageAvailable(ImageReader source) {
        if (finished || saving) return;
        Bitmap bitmap = null;
        try (Image image = source.acquireLatestImage()) {
            if (image == null) return;
            bitmap = FrameImage.fromImage(image);
        } catch (RuntimeException | OutOfMemoryError error) {
            complete(AppLanguage.text(R.string.screenshot_capture_failed));
            return;
        }
        saving = true;
        worker.removeCallbacks(timeout);
        // Stop producing frames immediately; compression and SAF I/O run on this worker.
        cleanupCapture();
        String message;
        try { message = ScreenshotOutput.save(getApplicationContext(), bitmap); }
        catch (Exception | OutOfMemoryError error) { message = AppLanguage.text(R.string.screenshot_save_failed); }
        finally { bitmap.recycle(); }
        complete(message);
    }

    private void cleanupCapture() {
        if (reader != null) reader.setOnImageAvailableListener(null, null);
        if (display != null) { try { display.release(); } catch (RuntimeException ignored) {} display = null; }
        if (reader != null) { try { reader.close(); } catch (RuntimeException ignored) {} reader = null; }
        if (projection != null) {
            try { projection.unregisterCallback(callback); projection.stop(); } catch (RuntimeException ignored) {}
            projection = null;
        }
    }

    private void complete(String message) {
        if (finished) return;
        finished = true;
        worker.removeCallbacksAndMessages(null);
        cleanupCapture();
        main.post(() -> {
            ScreenshotCoordinator.finish(getApplicationContext(), message);
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        });
        thread.quitSafely();
    }

    @Override public void onDestroy() {
        if (worker != null) worker.post(() -> {
            if (!finished) complete(AppLanguage.text(R.string.screenshot_interrupted));
        });
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
