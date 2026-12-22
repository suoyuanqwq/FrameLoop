package com.maplecode.steadyrec;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** Places two timestamped PCM streams on one fixed-rate output grid without waiting for either input. */
final class PcmMixer {
    private static final long HOLD_BACK_US = 60_000L;
    private final Input playback, microphone;
    private final int rate, channels, chunkFrames;

    PcmMixer(int rate, int channels, PcmQueue playback, int playbackChannels, PcmQueue microphone) {
        this.rate = rate;
        this.channels = channels;
        chunkFrames = rate / 100;
        this.playback = new Input(playback, playbackChannels, chunkFrames);
        this.microphone = new Input(microphone, 1, chunkFrames);
    }

    static long frameAt(long ptsUs, int rate) {
        // Nearest frame, including negative timestamps and encoder microsecond truncation.
        return Math.floorDiv(ptsUs * rate + 500_000L, 1_000_000L);
    }

    int framesReady(long nextFrame, long elapsedUs, boolean ending, long lastPcmFrame) {
        long limit = Math.min(lastPcmFrame, frameAt(ending ? elapsedUs : elapsedUs - HOLD_BACK_US, rate));
        long n = limit - nextFrame;
        if (n <= 0 || (!ending && n < chunkFrames)) return 0;
        return (int) Math.min(n, chunkFrames);
    }

    void render(ByteBuffer output, long firstFrame, int frames) {
        playback.fill(firstFrame, frames, rate);
        microphone.fill(firstFrame, frames, rate);
        output.order(ByteOrder.nativeOrder());
        for (int i = 0; i < frames; i++) {
            int play = i * playback.channels;
            short mic = microphone.samples[i];
            output.putShort(mix(playback.samples[play], mic));
            if (channels == 2) output.putShort(mix(playback.samples[play + playback.channels - 1], mic));
        }
    }

    static short mix(short playback, short mic) {
        // 75% playback + 50% mic, with headroom per source and explicit saturation.
        int mixed = (playback * 3 + mic * 2) / 4;
        return (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, mixed));
    }

    private static final class Input {
        final PcmQueue queue;
        final int channels;
        final short[] samples;

        Input(PcmQueue queue, int channels, int chunkFrames) {
            this.queue = queue;
            this.channels = channels;
            samples = new short[channels * chunkFrames];
        }

        void fill(long firstFrame, int frames, int rate) {
            Arrays.fill(samples, 0, frames * channels, (short) 0);
            if (queue == null) return;
            long limit = firstFrame + frames;
            long writtenThrough = firstFrame;
            PcmQueue.Slot slot;
            while ((slot = queue.beginRead()) != null) {
                long begin = frameAt(slot.ptsUs, rate);
                long end = begin + slot.size / (channels * 2);
                if (begin >= limit) break;
                long from = Math.max(writtenThrough, begin);
                long through = Math.min(end, limit);
                if (from < through) {
                    int src = (int) (from - begin) * channels;
                    int dest = (int) (from - firstFrame) * channels;
                    int count = (int) (through - from) * channels;
                    for (int i = 0; i < count; i++) samples[dest + i] = slot.data.getShort((src + i) * 2);
                    writtenThrough = through;
                }
                // Preserve the unused tail for the next output chunk; release old/overlapping frames.
                if (end > limit) break;
                queue.commitRead();
            }
        }
    }
}
