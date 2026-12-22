package com.maplecode.steadyrec;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;

public final class RecordingCopyTest {
    public static void main(String[] args) throws IOException {
        byte[] movie = new byte[812_470];
        for (int i = 0; i < movie.length; i++) movie[i] = (byte) (i * 17 + i / 256);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        RecordingCopy.transfer(new ByteArrayInputStream(movie), out, movie.length);
        if (!Arrays.equals(movie, out.toByteArray())) throw new AssertionError("Video copy mismatch");
        reject(movie, movie.length + 1, new ByteArrayOutputStream());
        reject(movie, movie.length - 1, new ByteArrayOutputStream());
        reject(new byte[0], 0, new ByteArrayOutputStream());
        reject(movie, movie.length, new OutputStream() {
            @Override public void write(int b) throws IOException { throw new IOException("disk full"); }
        });
        System.out.println("PASS: full copy, truncated read, length mismatch, empty source and destination write failure");
    }

    private static void reject(byte[] data, long expected, OutputStream out) {
        try {
            RecordingCopy.transfer(new ByteArrayInputStream(data), out, expected);
            throw new AssertionError("Expected write failure");
        } catch (IOException expectedFailure) { }
    }
}
