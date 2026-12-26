package com.maplecode.steadyrec;

import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.media.Image;
import java.nio.ByteBuffer;

/** Uses pixel-storage doubles for host verification of the real FrameImage implementation. */
public final class FrameImageTest {
    public static void main(String[] args) {
        rgbaPaddingAndOffset();
        widerPixelStride();
        invalidBuffer();
        System.out.println("PASS: screenshot RGBA colors, row padding, input offset, pixel stride and invalid layouts");
    }

    private static void rgbaPaddingAndOffset() {
        ByteBuffer source = ByteBuffer.allocate(40);
        source.position(3);
        rgba(source, 3, 255, 0, 0, 255);
        rgba(source, 7, 0, 255, 0, 255);
        rgba(source, 19, 0, 0, 255, 255);
        rgba(source, 23, 255, 255, 255, 128);
        Bitmap image = FrameImage.fromImage(new Image(2, 2, PixelFormat.RGBA_8888, source, 4, 16));
        eq(2, image.getWidth()); eq(2, image.getHeight());
        eq(0xffff0000, image.getPixel(0, 0)); eq(0xff00ff00, image.getPixel(1, 0));
        eq(0xff0000ff, image.getPixel(0, 1)); eq(0x80ffffff, image.getPixel(1, 1));
        eq(3, source.position());
    }

    private static void widerPixelStride() {
        ByteBuffer source = ByteBuffer.allocate(16);
        rgba(source, 0, 10, 20, 30, 255);
        rgba(source, 8, 40, 50, 60, 255);
        Bitmap image = FrameImage.fromImage(new Image(2, 1, PixelFormat.RGBA_8888, source, 8, 16));
        eq(0xff0a141e, image.getPixel(0, 0)); eq(0xff28323c, image.getPixel(1, 0));
    }

    private static void invalidBuffer() {
        try {
            FrameImage.fromImage(new Image(2, 2, PixelFormat.RGBA_8888, ByteBuffer.allocate(12), 4, 8));
            throw new AssertionError("truncated plane accepted");
        } catch (IllegalArgumentException expected) { }
    }

    private static void rgba(ByteBuffer b, int at, int r, int g, int blue, int a) {
        b.put(at, (byte) r); b.put(at + 1, (byte) g); b.put(at + 2, (byte) blue); b.put(at + 3, (byte) a);
    }
    private static void eq(int expected, int actual) {
        if (expected != actual) throw new AssertionError(Integer.toHexString(expected) + " != " + Integer.toHexString(actual));
    }
}
