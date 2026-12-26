package com.maplecode.steadyrec;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.util.Log;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.UUID;

/** Publish a complete gallery PNG first; a failed SAF export never sacrifices that copy. */
final class ScreenshotOutput {
    private ScreenshotOutput() {}

    static String save(Context context, Bitmap bitmap) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        String name = "FrameLoop_" + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.ROOT).format(new Date())
                + "_" + UUID.randomUUID().toString().substring(0, 8) + ".png";
        Uri gallery = null;
        boolean published = false;
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
            values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/FrameLoop/");
            values.put(MediaStore.Images.Media.IS_PENDING, 1);
            gallery = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
            if (gallery == null) throw new IOException("No gallery item");
            try (OutputStream output = resolver.openOutputStream(gallery, "w")) {
                if (output == null || !bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                    throw new IOException("PNG encoding failed");
                }
                output.flush();
            }
            ContentValues ready = new ContentValues();
            ready.put(MediaStore.Images.Media.IS_PENDING, 0);
            if (resolver.update(gallery, ready, null, null) != 1) throw new IOException("Cannot publish PNG");
            published = true;
        } catch (IOException | RuntimeException error) {
            throw new IOException(AppLanguage.text(R.string.screenshot_save_failed), error);
        } finally {
            if (!published && gallery != null) delete(resolver, gallery, false);
        }
        Uri document = null;
        try {
            Uri tree = SaveLocation.customTree(context);
            if (tree == null) return AppLanguage.text(R.string.screenshot_saved_gallery);
            if (!SaveLocation.hasAccess(resolver, tree)) throw new IOException("Tree grant unavailable");
            document = DocumentsContract.createDocument(resolver, SaveLocation.rootDocument(tree), "image/png", name);
            if (document == null) throw new IOException("No destination document");
            try (InputStream input = resolver.openInputStream(gallery);
                    OutputStream output = resolver.openOutputStream(document, "w")) {
                if (input == null || output == null) throw new IOException("Cannot open PNG export");
                byte[] bytes = new byte[64 * 1024];
                int count;
                while ((count = input.read(bytes)) != -1) output.write(bytes, 0, count);
                output.flush();
            }
            // Keep the published gallery copy too: it is a durable fallback even for remote providers.
            return AppLanguage.text(R.string.screenshot_saved_custom);
        } catch (IOException | RuntimeException error) {
            Log.w("ScreenshotOutput", "Custom PNG export failed; gallery copy retained", error);
            if (document != null) delete(resolver, document, true);
            return AppLanguage.text(R.string.screenshot_saved_fallback);
        }
    }

    private static void delete(ContentResolver resolver, Uri uri, boolean document) {
        try {
            if (document) DocumentsContract.deleteDocument(resolver, uri);
            else resolver.delete(uri, null, null);
        } catch (Exception error) { Log.w("ScreenshotOutput", "Cannot remove incomplete PNG", error); }
    }
}
