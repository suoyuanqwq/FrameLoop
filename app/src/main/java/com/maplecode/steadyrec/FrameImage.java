package com.maplecode.steadyrec;

import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.media.Image;
import java.nio.ByteBuffer;

/** Copies RGBA bytes without including ImageReader row padding. The caller owns the Image. */
final class FrameImage {
    private FrameImage() {}

    static Bitmap fromImage(Image image) {
        if (image == null || image.getFormat() != PixelFormat.RGBA_8888) {
            throw new IllegalArgumentException("Expected an RGBA_8888 image");
        }
        int width = image.getWidth(), height = image.getHeight();
        Image.Plane[] planes = image.getPlanes();
        if (width <= 0 || height <= 0 || planes.length == 0) throw new IllegalArgumentException("Empty image");
        Image.Plane plane = planes[0];
        int pixelStride = plane.getPixelStride(), rowStride = plane.getRowStride();
        ByteBuffer source = plane.getBuffer().duplicate();
        int base = source.position();
        long last = (long) base + (long) (height - 1) * rowStride + (long) (width - 1) * pixelStride + 4;
        if (pixelStride < 4 || rowStride < (long) width * pixelStride || last > source.limit()) {
            throw new IllegalArgumentException("Invalid RGBA plane layout");
        }
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            // setPixels uses ARGB integers, independent of ByteBuffer/device byte order.
            int[] row = new int[width];
            for (int y = 0; y < height; y++) {
                int offset = base + y * rowStride;
                for (int x = 0; x < width; x++, offset += pixelStride) {
                    row[x] = ((source.get(offset + 3) & 255) << 24)
                            | ((source.get(offset) & 255) << 16)
                            | ((source.get(offset + 1) & 255) << 8)
                            | (source.get(offset + 2) & 255);
                }
                bitmap.setPixels(row, 0, width, 0, y, width, 1);
            }
            return bitmap;
        } catch (RuntimeException | OutOfMemoryError error) {
            bitmap.recycle();
            throw error;
        }
    }
}
