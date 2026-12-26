package com.maplecode.steadyrec;

/** Carries the encoder format out of pre-roll; reset whenever the encoder instance changes. */
final class VideoStartState<T> {
    private T format;
    void setFormat(T value) { format = value; }
    T format() { return format; }
    void clear() { format = null; }
}
