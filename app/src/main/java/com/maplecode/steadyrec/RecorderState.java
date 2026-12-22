package com.maplecode.steadyrec;

import android.net.Uri;

/** Immutable snapshots. Only the service's main-thread entry points publish changes. */
final class RecorderState {
    enum Phase { IDLE, STARTING, RECORDING, PAUSING, PAUSED, RESUMING, STOPPING, SAVED, ERROR }
    interface Listener { void onState(RecorderState state); }

    final Phase phase;
    final String message, detail, language;
    final long startedAtMs, pausedElapsedMs;
    final Uri uri;

    RecorderState(Phase phase, String message, String detail, long startedAtMs, Uri uri, String language) {
        this(phase, message, detail, startedAtMs, uri, language, 0L);
    }

    RecorderState(Phase phase, String message, String detail, long startedAtMs, Uri uri, String language, long pausedElapsedMs) {
        this.phase = phase;
        this.message = message;
        this.detail = detail;
        this.startedAtMs = startedAtMs;
        this.uri = uri;
        this.language = language;
        this.pausedElapsedMs = pausedElapsedMs;
    }

    boolean busy() {
        return phase == Phase.STARTING || canStop() || phase == Phase.STOPPING;
    }

    boolean canStop() {
        return phase == Phase.RECORDING || phase == Phase.PAUSING || phase == Phase.PAUSED || phase == Phase.RESUMING;
    }
}
