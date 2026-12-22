package com.maplecode.steadyrec;

import java.nio.ByteBuffer;

/** Fixed-size, single-producer/single-consumer queue. A volatile index transfers each slot's ownership. */
final class PcmQueue {
    static final class Slot {
        final ByteBuffer data;
        int size;
        long ptsUs;

        Slot(int bytes) { data = ByteBuffer.allocateDirect(bytes); }
    }

    private final Slot[] slots;
    private volatile long readIndex, writeIndex;

    PcmQueue(int capacity, int bytesPerSlot) {
        if (capacity < 1 || bytesPerSlot < 1) throw new IllegalArgumentException("Invalid PCM queue dimensions");
        slots = new Slot[capacity];
        for (int i = 0; i < capacity; i++) slots[i] = new Slot(bytesPerSlot);
    }

    Slot beginWrite() {
        return writeIndex - readIndex == slots.length ? null : slots[(int) (writeIndex % slots.length)];
    }

    void commitWrite(Slot slot, int size, long ptsUs) {
        slot.size = size;
        slot.ptsUs = ptsUs;
        writeIndex++;
    }

    Slot beginRead() {
        return readIndex == writeIndex ? null : slots[(int) (readIndex % slots.length)];
    }

    void commitRead() { readIndex++; }
}
