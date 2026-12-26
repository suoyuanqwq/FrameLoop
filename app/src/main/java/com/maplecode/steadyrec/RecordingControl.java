package com.maplecode.steadyrec;

import java.util.concurrent.atomic.AtomicReference;

/** One controller for all segments: stop is sticky, pause requests are consumed exactly once. */
final class RecordingControl {
    static final class Stop {
        final String reason;
        final long atUs;
        Stop(String reason, long atUs) { this.reason = reason; this.atUs = atUs; }
    }
    static final class Pause {
        final boolean pause;
        final long atUs;
        Pause(boolean pause, long atUs) { this.pause = pause; this.atUs = atUs; }
    }

    private final AtomicReference<Stop> stop = new AtomicReference<>();
    private final AtomicReference<Pause> pause = new AtomicReference<>();
    private volatile Thread worker;

    void attach(Thread thread) { worker = thread; }
    Stop stop() { return stop.get(); }
    boolean stopped() { return stop.get() != null; }
    boolean requestStop(String reason, long atUs) {
        boolean first = stop.compareAndSet(null, new Stop(reason, atUs));
        wake();
        return first;
    }
    void requestPause(boolean paused, long atUs) {
        if (!stopped()) pause.set(new Pause(paused, atUs));
        wake();
    }
    Pause takePause() { return pause.getAndSet(null); }
    Pause pendingPause() { return pause.get(); }
    private void wake() {
        Thread target = worker;
        if (target != null) java.util.concurrent.locks.LockSupport.unpark(target);
    }
}
