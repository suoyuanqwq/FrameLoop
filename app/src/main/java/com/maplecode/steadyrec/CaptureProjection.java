package com.maplecode.steadyrec;

import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.util.Log;
import android.view.Surface;
import java.io.IOException;

/** Owns the one projection grant and virtual display across all MP4 segments. */
final class CaptureProjection implements AutoCloseable {
    private static final String TAG = "FrameLoopProjection";
    private final Handler main;
    private final RecordingControl control;
    private MediaProjection projection;
    private VirtualDisplay display;
    private volatile long contentSize;
    private volatile boolean hidden;
    private boolean closed;

    private final MediaProjection.Callback callback = new MediaProjection.Callback() {
        @Override public void onCapturedContentResize(int width, int height) {
            if (width > 0 && height > 0) contentSize = ((long) width << 32) | (height & 0xffffffffL);
        }
        @Override public void onCapturedContentVisibilityChanged(boolean visible) { hidden = !visible; }
        @Override public void onStop() {
            control.requestStop(AppLanguage.text(R.string.engine_session_share_ended), System.nanoTime() / 1000L);
        }
    };

    CaptureProjection(Handler main, RecordingControl control) {
        this.main = main;
        this.control = control;
    }

    void open(Context context, int result, Intent grant) throws IOException {
        if (closed) throw new IOException(AppLanguage.text(R.string.engine_session_projection_expired));
        if (projection != null) return;
        MediaProjectionManager manager = context.getSystemService(MediaProjectionManager.class);
        if (manager == null) throw new IOException(AppLanguage.text(R.string.engine_session_projection_unavailable));
        projection = manager.getMediaProjection(result, grant);
        if (projection == null) throw new IOException(AppLanguage.text(R.string.engine_session_projection_expired));
        projection.registerCallback(callback, main);
    }

    MediaProjection projection() { return projection; }
    long contentSize() { return contentSize; }
    boolean contentHidden() { return hidden; }

    void attach(int width, int height, int density, Surface surface) throws IOException {
        if (closed || control.stopped()) throw new IOException(AppLanguage.text(R.string.engine_session_projection_expired));
        if (display == null) {
            display = projection.createVirtualDisplay("FrameLoop", width, height, density,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null);
            if (display == null) throw new IOException(AppLanguage.text(R.string.engine_session_no_display));
        } else {
            display.resize(width, height, density);
            display.setSurface(surface);
        }
    }

    void setSurface(Surface surface) {
        if (closed || display == null) throw new IllegalStateException("Capture display closed");
        display.setSurface(surface);
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        if (display != null) {
            try { display.release(); } catch (RuntimeException e) { Log.w(TAG, "Display release", e); }
            display = null;
        }
        if (projection != null) {
            try { projection.unregisterCallback(callback); } catch (RuntimeException e) { Log.w(TAG, "Callback removal", e); }
            try { projection.stop(); } catch (RuntimeException e) { Log.w(TAG, "Projection release", e); }
            projection = null;
        }
    }
}
