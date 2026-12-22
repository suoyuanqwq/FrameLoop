package com.maplecode.steadyrec;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.os.StatFs;
import android.provider.DocumentsContract;
import android.provider.MediaStore;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.UUID;

/** Owns one AAC recording's pending MediaStore item or private staging file. */
final class AppAudioOutput {
    private static final String TAG = "AppAudioOutput";
    private static final String PREFS = "steady_app_audio_output", ACTIVE = "pending", LAST = "last";
    private static final String MIME = "audio/mp4";
    private static final String PENDING = MediaStore.Audio.Media.IS_PENDING;
    private static final Uri COLLECTION = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
    private static final long RESERVE = CapturePolicy.stopFreeBytes(0);

    private final ContentResolver resolver;
    private final SharedPreferences journal;
    private final Uri uri, tree;
    private final File stage, recovery;
    private boolean keep;

    private AppAudioOutput(ContentResolver resolver, SharedPreferences journal, Uri uri, Uri tree,
            File stage, File recovery) {
        this.resolver = resolver;
        this.journal = journal;
        this.uri = uri;
        this.tree = tree;
        this.stage = stage;
        this.recovery = recovery;
    }

    static final class Saved {
        final Uri uri;
        final boolean recovery;

        Saved(Uri uri, boolean recovery) {
            this.uri = uri;
            this.recovery = recovery;
        }
    }

    static AppAudioOutput create(Context context) throws IOException {
        ContentResolver resolver = context.getContentResolver();
        SharedPreferences journal = prefs(context);
        File dir = RecoveryProvider.audioDirectory(context);
        recover(resolver, journal, dir);

        Uri tree = SaveLocation.customTree(context);
        String time = new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.ROOT).format(new Date());
        String name = "FrameLoop_Audio_" + time + "_" + UUID.randomUUID().toString().substring(0, 8) + ".m4a";
        AppAudioOutput output;
        String active;
        if (tree != null) {
            if (!dir.isDirectory() && !dir.mkdirs()) throw error(R.string.app_audio_output_stage);
            if (availableBytes(dir) < CapturePolicy.START_FREE_BYTES) throw error(R.string.engine_output_low_space);
            File stage = stageFile(dir, name);
            if (!stage.createNewFile()) throw error(R.string.app_audio_output_stage);
            output = new AppAudioOutput(resolver, journal, null, tree, stage, new File(dir, name));
            active = name;
        } else {
            if (RecordingOutput.freeBytes() < CapturePolicy.START_FREE_BYTES) throw error(R.string.engine_output_low_space);
            ContentValues values = new ContentValues();
            values.put(MediaStore.Audio.Media.DISPLAY_NAME, name);
            values.put(MediaStore.Audio.Media.MIME_TYPE, MIME);
            values.put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/FrameLoop/");
            values.put(PENDING, 1);
            Uri uri = resolver.insert(COLLECTION, values);
            if (uri == null) throw error(R.string.app_audio_output_create);
            output = new AppAudioOutput(resolver, journal, uri, null, null, null);
            active = uri.toString();
        }
        if (!journal.edit().putString(ACTIVE, active).commit()) {
            output.discard();
            throw error(R.string.engine_output_journal_create);
        }
        return output;
    }

    MediaMuxer openMuxer() throws IOException {
        if (stage != null) return new MediaMuxer(stage.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        // MediaMuxer duplicates the descriptor, so the pending item needs no intermediate copy.
        try (ParcelFileDescriptor fd = resolver.openFileDescriptor(uri, "rw")) {
            if (fd == null) throw error(R.string.app_audio_output_open);
            return new MediaMuxer(fd.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        }
    }

    boolean hasReserve() {
        if (stage == null) return RecordingOutput.freeBytes() >= RESERVE;
        long exportBytes = SaveLocation.isInternalTree(tree) ? stage.length() : 0;
        return availableBytes(stage.getParentFile()) >= RESERVE + exportBytes;
    }

    /** The caller must stop and release its muxer before publishing. */
    Saved publish() throws IOException {
        if (stage == null) {
            verify(resolver.openFileDescriptor(uri, "r"));
            makeVisible(resolver, uri);
            keep = true;
            remember(uri);
            return new Saved(uri, false);
        }
        verify(open(stage));
        keep = true; // A verified stage is recoverable even if the rename or export fails.
        moveToRecovery(stage, recovery);
        Uri local = RecoveryProvider.audioUri(recovery);
        if (!remember(local)) return new Saved(local, true);

        Uri document = null;
        try {
            if (!SaveLocation.hasAccess(resolver, tree)) throw error(R.string.app_audio_output_export);
            document = DocumentsContract.createDocument(resolver, SaveLocation.rootDocument(tree), MIME, recovery.getName());
            if (document == null) throw error(R.string.app_audio_output_export);
            long expected = recovery.length();
            try (FileInputStream input = new FileInputStream(recovery);
                 OutputStream dest = resolver.openOutputStream(document, "w")) {
                if (dest == null) throw error(R.string.app_audio_output_export);
                RecordingCopy.transfer(input, dest, expected);
            }
            verifyExport(document, expected);
        } catch (IOException | RuntimeException failure) {
            Log.w(TAG, "Audio export failed; local recording retained", failure);
            if (document != null) {
                try {
                    DocumentsContract.deleteDocument(resolver, document);
                } catch (IOException | RuntimeException cleanup) {
                    Log.w(TAG, "Could not remove incomplete audio export", cleanup);
                }
            }
            return new Saved(local, true);
        }
        if (remember(document) && !recovery.delete()) Log.w(TAG, "Local audio backup retained");
        return new Saved(document, false);
    }

    void discard() {
        if (keep) return;
        try {
            if (stage != null) {
                if (!stage.delete() && stage.exists()) return;
            } else {
                Integer pending = pendingFlag(resolver, uri);
                if (pending != null && pending == 0) {
                    // Publication may have succeeded even if the provider's reply was lost.
                    remember(uri);
                    return;
                }
                if (pending != null && resolver.delete(uri, null, null) != 1) return;
            }
            journal.edit().remove(ACTIVE).apply();
        } catch (IOException | RuntimeException failure) {
            Log.w(TAG, "Could not clean up audio output; will retry on the next recording", failure);
        }
    }

    static Uri lastSaved(Context context) {
        String saved = prefs(context).getString(LAST, null);
        return saved == null ? null : Uri.parse(saved);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private boolean remember(Uri saved) {
        return journal.edit().putString(LAST, saved.toString()).remove(ACTIVE).commit();
    }

    private static void recover(ContentResolver resolver, SharedPreferences journal, File dir) throws IOException {
        String active = journal.getString(ACTIVE, null);
        if (active == null) return;
        Uri saved = RecoveryProvider.isAudioName(active) ? recoverLocal(dir, active) : recoverPending(resolver, active);
        SharedPreferences.Editor update = journal.edit().remove(ACTIVE);
        if (saved != null) update.putString(LAST, saved.toString());
        if (!update.commit()) throw error(R.string.engine_output_journal_update);
    }

    private static Uri recoverLocal(File dir, String name) throws IOException {
        File recovery = new File(dir, name);
        if (recovery.isFile()) return RecoveryProvider.audioUri(recovery); // Renamed only after verification.
        File stage = stageFile(dir, name);
        if (!stage.isFile()) return null;
        try {
            verify(open(stage));
        } catch (IOException invalid) {
            if (!stage.delete() && stage.exists()) throw invalid;
            return null;
        }
        moveToRecovery(stage, recovery);
        return RecoveryProvider.audioUri(recovery);
    }

    private static Uri recoverPending(ContentResolver resolver, String active) throws IOException {
        Uri uri = Uri.parse(active);
        if (!active.startsWith(COLLECTION.toString() + "/") || (uri.getLastPathSegment() == null || !uri.getLastPathSegment().matches("[0-9]+"))
                || uri.getPathSegments().size() != COLLECTION.getPathSegments().size() + 1
                || uri.getEncodedQuery() != null || uri.getEncodedFragment() != null) return null;
        Integer pending = pendingFlag(resolver, uri);
        if (pending == null) return null;
        if (pending == 0) return uri;
        try {
            verify(resolver.openFileDescriptor(uri, "r"));
        } catch (IOException invalid) {
            if (resolver.delete(uri, null, null) != 1) throw invalid;
            return null;
        }
        makeVisible(resolver, uri);
        return uri;
    }

    @SuppressWarnings("deprecation")
    private static Integer pendingFlag(ContentResolver resolver, Uri uri) throws IOException {
        String[] columns = {PENDING};
        Cursor cursor;
        if (Build.VERSION.SDK_INT >= 30) {
            Bundle options = new Bundle();
            options.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
            cursor = resolver.query(uri, columns, options, null);
        } else {
            cursor = resolver.query(MediaStore.setIncludePending(uri), columns, null, null, null);
        }
        try (Cursor result = cursor) {
            if (result == null) throw error(R.string.app_audio_output_open);
            return result.moveToFirst() ? result.getInt(0) : null;
        }
    }

    private static void makeVisible(ContentResolver resolver, Uri uri) throws IOException {
        ContentValues values = new ContentValues();
        values.put(PENDING, 0);
        if (resolver.update(uri, values, null, null) != 1) throw error(R.string.app_audio_output_publish);
    }

    private static File stageFile(File dir, String name) {
        return new File(dir, name + ".part");
    }

    private static void moveToRecovery(File stage, File recovery) throws IOException {
        if (recovery.exists() || !stage.renameTo(recovery)) throw error(R.string.app_audio_output_move);
    }

    private static long availableBytes(File dir) {
        return new StatFs(dir.getAbsolutePath()).getAvailableBytes();
    }

    private static ParcelFileDescriptor open(File file) throws IOException {
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    private void verifyExport(Uri document, long expected) throws IOException {
        try (ParcelFileDescriptor fd = resolver.openFileDescriptor(document, "r")) {
            if (fd == null) throw error(R.string.app_audio_output_export);
            long size = fd.getStatSize();
            // Stream-only providers cannot be inspected by MediaExtractor. The local source was verified.
            if (size < 0) return;
            if (size != expected) throw error(R.string.app_audio_output_export);
            verifyDescriptor(fd);
        }
    }

    private static void verify(ParcelFileDescriptor input) throws IOException {
        try (ParcelFileDescriptor fd = input) {
            if (fd == null) throw error(R.string.app_audio_output_unreadable);
            verifyDescriptor(fd);
        }
    }

    private static void verifyDescriptor(ParcelFileDescriptor fd) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(fd.getFileDescriptor());
            if (extractor.getTrackCount() == 1 && MediaFormat.MIMETYPE_AUDIO_AAC.equals(
                    extractor.getTrackFormat(0).getString(MediaFormat.KEY_MIME))) {
                extractor.selectTrack(0);
                if (extractor.getSampleSize() > 0 && extractor.readSampleData(ByteBuffer.allocateDirect(64 * 1024), 0) > 0) return;
            }
            throw error(R.string.app_audio_output_unreadable);
        } catch (IllegalArgumentException | IllegalStateException invalid) {
            throw new IOException(AppLanguage.text(R.string.app_audio_output_unreadable), invalid);
        } finally {
            extractor.release();
        }
    }

    private static IOException error(int message) {
        return new IOException(AppLanguage.text(message));
    }
}
