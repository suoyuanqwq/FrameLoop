package com.maplecode.steadyrec;

/** Deterministic control/format checks; does not emulate Android MediaProjection. */
public final class RecordingLifecycleTest {
    public static void main(String[] args) throws Exception {
        stopSurvivesQueuedRollover();
        pauseConsumption();
        formatSurvivesPreroll();
        orientationDebounce();
        System.out.println("PASS: sticky stop across rollover, atomic pause, pre-roll format and orientation debounce");
    }

    private static void stopSurvivesQueuedRollover() throws Exception {
        RecordingControl control = new RecordingControl();
        check(!control.stopped(), "initial state");
        Thread oldSegment = new Thread(() -> control.requestStop("user", 55));
        oldSegment.start();
        oldSegment.join();
        control.attach(new Thread()); // the next segment keeps the same control, not a fresh stop flag
        check(control.stopped() && control.stop().reason.equals("user"), "queued stop must cancel the next segment");
        check(!control.requestStop("engine", 90), "later shutdown must not replace the original reason");
        check(control.stop().atUs == 55, "stop timestamp must stay stable");
        RecordingControl normal = new RecordingControl();
        check(normal.requestStop(null, 100) && normal.stop() != null, "null reason still has a valid terminal event");
    }

    private static void pauseConsumption() {
        RecordingControl control = new RecordingControl();
        control.requestPause(true, 1);
        check(control.takePause().pause, "pause delivered");
        check(control.takePause() == null, "pause consumed once");
        control.requestPause(false, 2);
        control.requestStop("stop", 3);
        control.requestPause(true, 4);
        check(!control.takePause().pause, "new pauses rejected after stop");
    }

    private static void formatSurvivesPreroll() {
        VideoStartState<String> state = new VideoStartState<>();
        state.setFormat("AVC with SPS/PPS");
        check("AVC with SPS/PPS".equals(state.format()), "one-time format event must survive pre-roll draining");
        state.clear();
        check(state.format() == null, "new encoder instance cannot reuse the old format");
        state.setFormat("new AVC format");
        check("new AVC format".equals(state.format()), "replacement encoder format cached");
    }

    private static void orientationDebounce() {
        OrientationStability gate = new OrientationStability();
        check(!gate.changed(1080, 2400, 2400, 1080, 0), "one size callback is not a settled rotation");
        check(!gate.changed(1080, 2400, 2400, 1080, 299_999), "less than stable interval");
        check(gate.changed(1080, 2400, 2400, 1080, 300_000), "stable mismatch becomes rollover");
        check(!gate.changed(2400, 1080, 2400, 1080, 400_000), "new matching segment resets candidate");
        check(!gate.changed(2400, 1080, 1080, 2400, 500_000), "next rotation starts a fresh interval");
        gate.reset();
        check(!gate.changed(2400, 1080, 1080, 2400, 1_000_000), "reset discards transient mismatch");
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
