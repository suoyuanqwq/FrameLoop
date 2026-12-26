package com.maplecode.steadyrec;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** Runs on a stock JDK. These checks exercise behavior shared with the APK. */
public final class CaptureLogicTest {
    public static void main(String[] args) throws InterruptedException {
        configAndProfiles();
        presentationTime();
        storageBudget();
        audioClock();
        pcmQueue();
        qualityPresets();
        floatingPlacement();
        stopActions();
        consentHandoff();
        pauseTimeline();
        appAudioRules();
        orientationPolicy();
        System.out.println("PASS: configuration, profile fallback, timelines, storage reserve, PCM queue, quality presets, floating control placement, session-scoped stop actions, one-use consent handoff, pause splice timing, and single-app audio isolation rules");
    }

    private static void configAndProfiles() {
        new RecordingConfig(64, 7680, 1, 500_000, RecordingConfig.AVC, 0, 1, 0, false);
        new RecordingConfig(7680, 64, 120, 160_000_000, RecordingConfig.HEVC, 1, 10, 2, true);
        try {
            new RecordingConfig(1080, 2400, 121, 10_000_000, RecordingConfig.AVC, 0, 2, 0, true);
            throw new AssertionError("invalid fps accepted");
        } catch (IllegalArgumentException expected) { }
        RecordingConfig mixed = new RecordingConfig(1080, 2400, 30, 10_000_000, RecordingConfig.AVC,
                RecordingConfig.RATE_VBR, 2, RecordingConfig.AUDIO_MIXED, true);
        check(mixed.usesMicrophone() && mixed.describe().contains("麦克风") && mixed.describe().contains("应用"), "mixed audio configuration");
        check(!mixed.withoutAudio().usesMicrophone(), "silent fallback should not require a microphone");
        List<CapturePolicy.SizeRate> exact = CapturePolicy.variants(1081, 2399, 60, false);
        check(exact.size() == 1 && exact.get(0).width == 1081 && exact.get(0).fps == 60, "strict settings changed");
        List<CapturePolicy.SizeRate> variants = CapturePolicy.variants(1440, 3200, 120, true);
        check(variants.get(0).width == 1440 && variants.get(0).fps == 120, "first candidate changed");
        boolean smaller = false;
        for (CapturePolicy.SizeRate candidate : variants) {
            check(candidate.width <= 1440 && candidate.height <= 3200 && candidate.fps <= 120, "unexpected upgrade");
            check(Math.abs(candidate.width - candidate.height * 1440d / 3200d) < 2d, "aspect drift");
            smaller |= candidate.width < 1440 && candidate.fps == 30;
        }
        check(smaller, "no lower-cost capture mode");
        check(CapturePolicy.align(1081, 8, true) == 1080 && CapturePolicy.align(1081, 8, false) == 0, "dimension alignment");
        check(CapturePolicy.softwareBudget(720, 1920, 30) && !CapturePolicy.softwareBudget(1080, 1920, 30), "software cap");
    }

    private static void presentationTime() {
        long origin = 40_000_000L;
        CaptureTimeline t = new CaptureTimeline(origin);
        check(t.video(origin + 10_000, origin + 20_000) == 10_000, "monotonic clock");
        check(t.video(origin + 10_000, origin + 30_000) == 10_001, "duplicate PTS");
        CaptureTimeline otherClock = new CaptureTimeline(origin);
        check(otherClock.video(0, origin + 30_000) == 30_000, "relative vendor clock");
        check(otherClock.video(40_000, origin + 70_000) == 70_000, "relative vendor clock cadence");
        check(otherClock.video(50_000_000, origin + 90_000) == 90_000, "vendor clock discontinuity");
        check(CaptureTimeline.videoEnd(100_000, 500_000, 30) == 500_000, "still final frame duration");
        check(CaptureTimeline.videoEnd(500_000, 480_000, 25) == 540_000, "drained frame duration");
    }

    private static void storageBudget() {
        long low = CapturePolicy.stopFreeBytes(500_000);
        long high = CapturePolicy.stopFreeBytes(160_000_000);
        check(low >= 48 * CapturePolicy.MIB && high > low && high <= 160 * CapturePolicy.MIB, "free-space thresholds");
    }

    private static void audioClock() {
        long origin = 10_000_000L, start = origin + 25_000L;
        AudioClock c = new AudioClock(48_000);
        check(c.pts(origin, start, start + 13_000, 0, 480) == 28_000, "PCM fallback timestamp");
        check(c.observe(start, start + 600_000L, start + 500_000L, 24_000), "valid hardware timestamp");
        check(!c.observe(start, start + 700_000L, start + 500_000L, 24_000), "duplicated timestamp accepted");
        check(!c.observe(start, start + 700_000L, start + 2_000_000L, 25_000), "future timestamp accepted");
        check(c.pts(origin, start, start + 600_000L, 24_000, 480) == 527_750, "fallback correction should be bounded");
        long previous = 527_750;
        for (int i = 2; i <= 120; i++) {
            long elapsed = i * 500_000L;
            long frame = i * 24_000L;
            long hardware = start + elapsed + i * 75L; // roughly 150 ppm audio-clock mismatch
            check(c.observe(start, hardware + 15_000L, hardware, frame), "valid long-capture timestamp");
            long pts = c.pts(origin, start, hardware + 15_000L, frame, 480);
            check(pts > previous && Math.abs(pts - (hardware - origin)) < 3_000L, "clock drift exceeded bound");
            previous = pts;
        }
    }

    private static void pcmQueue() throws InterruptedException {
        final int samples = 100_000;
        final PcmQueue queue = new PcmQueue(4, 4);
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final long deadline = System.nanoTime() + 8_000_000_000L;
        Thread producer = new Thread(() -> {
            try {
                for (int i = 0; i < samples; i++) {
                    PcmQueue.Slot s;
                    while ((s = queue.beginWrite()) == null) {
                        check(error.get() == null && System.nanoTime() < deadline, "PCM write blocked");
                        Thread.yield();
                    }
                    s.data.putInt(0, i);
                    queue.commitWrite(s, 4, i * 10_000L);
                }
            } catch (Throwable e) { error.compareAndSet(null, e); }
        }, "pcm-producer-test");
        producer.start();
        try {
            for (int i = 0; i < samples; i++) {
                PcmQueue.Slot s;
                while ((s = queue.beginRead()) == null) {
                    check(error.get() == null && System.nanoTime() < deadline, "PCM read blocked");
                    Thread.yield();
                }
                check(s.size == 4 && s.data.getInt(0) == i && s.ptsUs == i * 10_000L, "PCM publication corrupted");
                queue.commitRead();
            }
        } catch (Throwable e) { error.compareAndSet(null, e); }
        producer.join();
        if (error.get() != null) throw new AssertionError(error.get());
        check(queue.beginRead() == null, "PCM queue not empty");
    }

    private static void qualityPresets() {
        int[] p = QualityPresets.estimateSize(1264, 2780, QualityPresets.P1080);
        int[] l = QualityPresets.estimateSize(2780, 1264, QualityPresets.P1080);
        check(p[0] == 1080 && p[1] == 2375 && l[1] == p[0] && l[0] == p[1], "p-label resolution must preserve device aspect");
        int[] normal = QualityPresets.bitrateTenths(1080, 1920, 30, false);
        int[] motion = QualityPresets.bitrateTenths(1920, 1080, 60, false);
        int[] hevc = QualityPresets.bitrateTenths(1920, 1080, 30, true);
        int[] hd = QualityPresets.bitrateTenths(1280, 720, 30, false);
        check(normal[0] == 30 && normal[1] == 50 && normal[2] == 80, "1080p30 mobile tiers");
        check(motion[0] == 50 && motion[1] == 80 && motion[2] == 120, "1080p60 mobile tiers");
        for (int i = 0; i < 3; i++) check(hevc[i] < normal[i] && hd[i] < normal[i], "resolution and codec effect");
        check(QualityPresets.bitrateTenths(7680, 7680, 120, false)[2] <= 1200, "tier exceeds mobile suggestion cap");
        check(QualityPresets.migrateLegacyBitrateTenths(240, 1920, 1080, 60, false) == 120, "legacy high recommendation migrates to 12 Mbps");
        check(QualityPresets.migrateLegacyBitrateTenths(100, 1920, 1080, 30, false) == 50, "legacy balanced recommendation migrates to 5 Mbps");
        check(QualityPresets.migrateLegacyBitrateTenths(200, 1920, 1080, 30, false) == 200, "manual 20 Mbps value is not overwritten");
    }

    private static void floatingPlacement() {
        check(FloatingPlacement.at(1f, 8, 392, 144) == 248, "default right anchor");
        check(FloatingPlacement.at(0f, 38, 790, 52) == 38, "default top anchor");
        check(FloatingPlacement.clamp(-50, 8, 392, 144) == 8, "left hand bound");
        check(FloatingPlacement.clamp(1200, 8, 392, 144) == 248, "right hand bound");
        float anchored = FloatingPlacement.fraction(128, 8, 392, 144);
        check(FloatingPlacement.at(anchored, 8, 792, 144) == 328, "move proportionally after rotation");
        check(FloatingPlacement.at(Float.NaN, 8, 60, 144) == 8, "small displays and invalid state");
        FloatingPlacement.Side left = FloatingPlacement.Side.LEFT, right = FloatingPlacement.Side.RIGHT;
        check(FloatingPlacement.dockSide(30, 8, 392, 46, 22) == left, "left edge magnet includes threshold");
        check(FloatingPlacement.dockSide(31, 8, 392, 46, 22) == FloatingPlacement.Side.NONE, "regular ball stays alone outside edge zone");
        check(FloatingPlacement.dockSide(324, 8, 392, 46, 22) == right, "right edge magnet includes threshold");
        check(FloatingPlacement.dockSide(323, 8, 392, 46, 22) == FloatingPlacement.Side.NONE, "right edge excludes pixels outside threshold");
        check(FloatingPlacement.dockSide(8, 8, 54, 46, 22) == FloatingPlacement.Side.NONE, "disable magnet with no horizontal travel");
        check(FloatingPlacement.dockX(left, 32, 765, 22) == 32, "tab respects left display inset");
        check(FloatingPlacement.dockX(right, 8, 392, 22) == 370, "right tab is fully inside safe area");
        check(FloatingPlacement.dockX(right, 8, 756, 22) == 734, "dock is pinned on the same side after rotation");
        check(FloatingPlacement.at(1f, 8, 756, 46) == 710, "tapping right tab can restore full ball inside safe area");
    }

    private static void stopActions() {
        check(SessionCommands.targets(9L, 9L), "current recording can stop");
        check(!SessionCommands.targets(10L, 9L), "old notification cannot stop the next recording");
        check(!SessionCommands.targets(0L, 0L), "no active recording is not a valid stop target");
        check(!SessionCommands.targets(10L, 0L), "missing session ID cannot stop a recording");
    }

    private static void consentHandoff() {
        ConsentHandoff<String> handoff = new ConsentHandoff<>();
        handoff.store(42L, "approved");
        handoff.clear(41L);
        check(handoff.has(42L) && handoff.take(41L) == null, "older Activity cannot consume approval");
        check("approved".equals(handoff.take(42L)), "replacement Activity with the same launch can consume approval");
        check(handoff.take(42L) == null && !handoff.has(42L), "consent must not dispatch twice");
        handoff.store(43L, "next");
        handoff.clear(43L);
        check(handoff.take(43L) == null, "clear live grant on cancel or timeout");
    }

    private static void pauseTimeline() {
        PauseTimeline clock = new PauseTimeline();
        check(clock.sample(200_000L, 220_000L) == 200_000L, "initial audio is unchanged");
        clock.pause(1_000_000L);
        clock.pause(1_050_000L);
        check(clock.sample(980_000L, 1_000_000L) == 980_000L, "audio ending on pause boundary is kept");
        check(clock.sample(990_000L, 1_010_000L) == PauseTimeline.DROP, "no partial paused audio before cut");
        check(clock.sample(1_000_000L, 1_000_001L) == PauseTimeline.DROP, "video at pause boundary is dropped");
        check(clock.duration(9_000_000L) == 1_000_000L, "stop while paused has no trailing gap");
        clock.resume(5_000_000L);
        check(clock.sample(4_990_000L, 5_010_000L) == PauseTimeline.DROP, "no partial audio after resume boundary");
        check(clock.sample(5_000_000L, 5_000_001L) == 1_000_000L, "resume keyframe follows the pause boundary");
        check(clock.sample(5_023_000L, 5_043_000L) == 1_023_000L, "audio and video use the same cut");
        clock.pause(6_000_000L);
        clock.resume(10_000_000L);
        clock.resume(11_000_000L);
        check(clock.sample(10_040_000L, 10_061_000L) == 2_040_000L, "multiple pauses are removed cumulatively");
        check(clock.sample(950_000L, 970_000L) == 950_000L, "late pre-pause sample still gets its original timestamp");
        check(clock.sample(5_100_000L, 5_121_000L) == 1_100_000L, "late sample across completed cuts finds the correct previous offset");
        check(clock.duration(7_000_000L) == 2_000_000L, "time inside completed cuts clamps to cut start");
        check(clock.duration(11_000_000L) == 3_000_000L, "final duration excludes both pauses");
        clock.pause(12_000_000L);
        check(clock.duration(18_000_000L) == 4_000_000L, "finalizing from the next paused state");
    }

    private static void appAudioRules() {
        String chosen = "demo.selected";
        RecordingConfig target = new RecordingConfig(1080, 1920, 60, 16_000_000, RecordingConfig.AVC,
                RecordingConfig.RATE_VBR, 2, RecordingConfig.AUDIO_TARGET, true, chosen);
        check(chosen.equals(target.audioPackage) && !target.usesMicrophone(), "target video mode keeps the selected package and excludes mic");
        check(target.withoutAudio().audioSource == RecordingConfig.AUDIO_NONE && target.withoutAudio().audioPackage == null,
                "target failure can fall back to silence, never all playback");
        try {
            new RecordingConfig(1080, 1920, 60, 16_000_000, RecordingConfig.AVC,
                    RecordingConfig.RATE_VBR, 2, RecordingConfig.AUDIO_TARGET, true);
            throw new AssertionError("A missing target should fail closed");
        } catch (IllegalArgumentException expected) { }

        check(AppAudioRules.uniqueTarget(chosen, 10001, 10002, null, new String[]{chosen}), "allow exact UID");
        check(!AppAudioRules.uniqueTarget(chosen, 10001, 10002, null, new String[]{chosen, "demo.other"}), "reject ambiguous UID");
        check(!AppAudioRules.uniqueTarget(chosen, 10001, 10002, "shared", new String[]{chosen}), "reject shared UID even if other apps are hidden");
        check(!AppAudioRules.uniqueTarget(chosen, 10002, 10002, null, new String[]{chosen}), "exclude recorder UID");
        check(!AppAudioRules.uniqueTarget(chosen, 10001, 10002, null, new String[]{"demo.other"}), "reject reassigned UID");
        check(!AppAudioRules.uniqueTarget(chosen, 10001, 10002, null, null), "reject missing UID mapping");
        java.nio.ByteBuffer pcm = java.nio.ByteBuffer.allocateDirect(8);
        check(!AppAudioRules.hasSignal(pcm, 8), "silence buffer");
        pcm.putShort(4, (short) -7);
        pcm.position(2);
        check(!AppAudioRules.hasSignal(pcm, 4), "unused buffer tail is not recorded audio");
        check(AppAudioRules.hasSignal(pcm, 6) && pcm.position() == 2, "detect nonzero PCM without advancing the buffer");
    }

    private static void orientationPolicy() {
        check(OrientationPolicy.isLandscape(2800, 1272) && !OrientationPolicy.isLandscape(1080, 2376), "orientation classification");
        check(OrientationPolicy.differs(1080, 2376, 2376, 1080), "cold start mismatch detected");
        check(!OrientationPolicy.differs(1080, 2376, 1080, 2400), "same portrait aspect does not trigger a swap");
        check(!OrientationPolicy.differs(1080, 1080, 2376, 1080), "square canvas stays fixed");
        check(OrientationPolicy.declaredHint(new int[]{6}) == OrientationPolicy.LANDSCAPE, "sensorLandscape hint");
        check(OrientationPolicy.declaredHint(new int[]{1}) == OrientationPolicy.PORTRAIT, "portrait hint");
        check(OrientationPolicy.declaredHint(new int[]{0, 1}) == OrientationPolicy.UNKNOWN, "conflicting declarations stay flexible");
        check(OrientationPolicy.declaredHint(new int[]{4, 10}) == OrientationPolicy.UNKNOWN, "sensor activities follow observed content");
        check(OrientationPolicy.shouldSwapForHint(1080, 2376, OrientationPolicy.LANDSCAPE), "swap portrait preset for landscape game");
        check(!OrientationPolicy.shouldSwapForHint(2376, 1080, OrientationPolicy.LANDSCAPE), "do not swap already landscape preset");
        RecordingConfig portrait = new RecordingConfig(1080, 2376, 60, 16_000_000, RecordingConfig.AVC,
                RecordingConfig.RATE_VBR, 2, RecordingConfig.AUDIO_TARGET, true, "game");
        RecordingConfig landscape = portrait.withSwappedDimensions();
        check(portrait.width == 1080 && portrait.height == 2376 && landscape.width == 2376 && landscape.height == 1080
                && landscape.fps == 60 && landscape.audioPackage.equals("game"), "swapping keeps the preset and audio target");
    }

    private static void check(boolean result, String message) {
        if (!result) throw new AssertionError(message);
    }
}
