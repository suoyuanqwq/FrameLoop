package com.maplecode.steadyrec;

/** In-memory-only consent result that can be handed from one Activity instance to its replacement. */
final class ConsentHandoff<T> {
    private long owner;
    private T value;

    void store(long owner, T value) {
        this.owner = owner;
        this.value = value;
    }

    T take(long owner) {
        if (owner == 0 || this.owner != owner) return null;
        T result = value;
        clear(owner);
        return result;
    }

    boolean has(long owner) { return owner != 0 && owner == this.owner && value != null; }

    void clear(long owner) {
        if (this.owner != owner) return;
        this.owner = 0;
        value = null;
    }
}
