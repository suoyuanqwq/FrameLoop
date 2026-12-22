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
import android.provider.MediaStore;
import android.provider.DocumentsContract;
import android.util.Log;
import java.io.IOException;
import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.UUID;

/** Pending MediaStore output, or a private staging MP4 exported to a user-selected folder. */
final class RecordingOutput {
    static final String FOLDER = "Movies/稳录";
    private static final String TAG = "SteadyOutput";
    private static final String PREFS = "steady_output", ACTIVE = "pending", LAST = "last";
    private static final String PENDING = MediaStore.Video.Media.IS_PENDING;
    private Uri uri;
    private final ContentResolver resolver;
    private final SharedPreferences journal;
    private final Uri tree;
    private final File stage, recovery;
    private boolean published;

    private RecordingOutput(ContentResolver resolver, SharedPreferences journal, Uri uri, Uri tree, File stage, File recovery) {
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
        Saved(Uri uri, boolean recovery) { this.uri = uri; this.recovery = recovery; }
    }

    boolean isCustom() { return tree != null; }

    boolean hasReserve(long reserve) {
        if (!isCustom()) return freeBytes() >= reserve;
        long free = new StatFs(stage.getParentFile().getAbsolutePath()).getAvailableBytes();
        return free >= reserve + (SaveLocation.isInternalTree(tree) ? stage.length() : 0L);
    }

    static long freeBytes() {
        return new StatFs(Environment.getExternalStorageDirectory().getAbsolutePath()).getAvailableBytes();
    }

    static Uri lastSaved(Context context) {
        String saved = prefs(context).getString(LAST, null);
        return saved == null ? null : Uri.parse(saved);
    }

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    static RecordingOutput create(Context c, int bps) throws IOException {
        ContentResolver resolver = c.getContentResolver();
        SharedPreferences journal = prefs(c);
        recover(resolver, journal);
        File dir = RecoveryProvider.directory(c);
        recoverStages(dir, journal);
        Uri tree = SaveLocation.customTree(c);
        String time = new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.ROOT).format(new Date());
        String name = "稳录_" + time + "_" + UUID.randomUUID().toString().substring(0, 8) + ".mp4";
        long minimum = Math.max(CapturePolicy.START_FREE_BYTES, CapturePolicy.stopFreeBytes(bps) + 16 * CapturePolicy.MIB);
        if (tree != null) {
            checkCustomDestination(resolver, tree);
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException(AppLanguage.text(R.string.engine_output_stage_dir));
            if (new StatFs(dir.getAbsolutePath()).getAvailableBytes() < minimum) throw new IOException(AppLanguage.text(R.string.engine_output_stage_space));
            File recovery = new File(dir, name);
            File stage = new File(dir, name + ".part");
            boolean created;
            try {
                created = stage.createNewFile();
            } catch (IOException cause) {
                throw new IOException(AppLanguage.text(R.string.engine_output_stage_file), cause);
            }
            if (!created) throw new IOException(AppLanguage.text(R.string.engine_output_stage_file));
            return new RecordingOutput(resolver, journal, null, tree, stage, recovery);
        }
        if (freeBytes() < minimum) throw new IOException(AppLanguage.text(R.string.engine_output_low_space));
        ContentValues values = new ContentValues();
        values.put(MediaStore.Video.Media.DISPLAY_NAME, name);
        values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/稳录/");
        values.put(PENDING, 1);
        Uri uri = resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
        if (uri == null) throw new IOException(AppLanguage.text(R.string.engine_output_gallery_create));
        RecordingOutput output = new RecordingOutput(resolver, journal, uri, null, null, null);
        if (!journal.edit().putString(ACTIVE, uri.toString()).commit()) {
            output.discard();
            throw new IOException(AppLanguage.text(R.string.engine_output_journal_create));
        }
        return output;
    }

    MediaMuxer openMuxer() throws IOException {
        try {
            if (isCustom()) return new MediaMuxer(stage.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            // MediaMuxer duplicates the fd. Writing into the final pending item avoids a full-file copy.
            try (ParcelFileDescriptor fd = resolver.openFileDescriptor(uri, "rw")) {
                if (fd != null) return new MediaMuxer(fd.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            }
        } catch (IOException cause) {
            throw new IOException(AppLanguage.text(isCustom() ? R.string.engine_output_stage_open
                    : R.string.engine_output_gallery_open), cause);
        }
        throw new IOException(AppLanguage.text(R.string.engine_output_gallery_open));
    }

    Saved publish() throws IOException {
        if (!isCustom()) {
            checkReadable(resolver, uri);
            makeVisible(resolver, uri);
            published = true;
            journal.edit().putString(LAST, uri.toString()).remove(ACTIVE).apply();
            return new Saved(uri, false);
        }
        checkReadable(stage);
        if (!stage.renameTo(recovery)) throw new IOException(AppLanguage.text(R.string.engine_output_stage_rename));
        Uri local = RecoveryProvider.uri(recovery);
        if (!journal.edit().putString(LAST, local.toString()).commit()) return new Saved(local, true);
        Uri document = null;
        try {
            checkCustomDestination(resolver, tree);
            document = DocumentsContract.createDocument(resolver, SaveLocation.rootDocument(tree), "video/mp4", recovery.getName());
            if (document == null) throw new IOException(AppLanguage.text(R.string.engine_output_folder_create));
            long expected = recovery.length();
            try (FileInputStream src = new FileInputStream(recovery);
                 OutputStream dest = resolver.openOutputStream(document, "w")) {
                if (dest == null) throw new IOException(AppLanguage.text(R.string.engine_output_folder_write));
                try {
                    RecordingCopy.transfer(src, dest, expected);
                } catch (RecordingCopy.InvalidCopyException invalid) {
                    throw new IOException(AppLanguage.text(exportFailureText(invalid.failure)), invalid);
                }
            }
            try (ParcelFileDescriptor written = resolver.openFileDescriptor(document, "r")) {
                if (written == null || (written.getStatSize() >= 0 && written.getStatSize() != expected)) {
                    throw new IOException(AppLanguage.text(R.string.engine_output_export_mismatch));
                }
                // Android's local DocumentsProvider offers seekable descriptors; some other providers return streams.
                if (written.getStatSize() >= 0) checkReadable(written);
            }
        } catch (IOException | RuntimeException error) {
            Log.w(TAG, "Custom export failed before completion; local recording retained", error);
            if (document != null) {
                try { DocumentsContract.deleteDocument(resolver, document); }
                catch (IOException | RuntimeException cleanup) { Log.w(TAG, "Cannot remove incomplete export", cleanup); }
            }
            return new Saved(local, true);
        }
        // Never remove the only verified copy before the destination stream has closed successfully.
        if (journal.edit().putString(LAST, document.toString()).commit() && !recovery.delete()) {
            Log.w(TAG, "Local export backup retained");
        }
        published = true;
        return new Saved(document, false);
    }

    private static int exportFailureText(RecordingCopy.Failure failure) {
        switch (failure) {
            case EMPTY: return R.string.engine_output_copy_empty;
            case LENGTH_CHANGED: return R.string.engine_output_copy_length_changed;
            case INCOMPLETE: return R.string.engine_output_copy_incomplete;
            default: throw new AssertionError(failure);
        }
    }

    private static void checkCustomDestination(ContentResolver resolver, Uri tree) throws IOException {
        try {
            if (!SaveLocation.hasAccess(resolver, tree)) throw new IOException(AppLanguage.text(R.string.engine_output_folder_grant_expired));
            Uri root = SaveLocation.rootDocument(tree);
            try (Cursor c = resolver.query(root, new String[] {DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_FLAGS}, null, null, null)) {
                if (c != null && c.moveToFirst() && DocumentsContract.Document.MIME_TYPE_DIR.equals(c.getString(0))
                        && (c.getInt(1) & DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE) != 0) return;
            }
        } catch (RuntimeException inaccessible) {
            throw new IOException(AppLanguage.text(R.string.engine_output_folder_inaccessible), inaccessible);
        }
        throw new IOException(AppLanguage.text(R.string.engine_output_folder_unwritable));
    }

    private static void recoverStages(File dir, SharedPreferences journal) {
        File[] leftovers = dir.listFiles((d, n) -> n.endsWith(".part") && RecoveryProvider.isRecordingName(n.substring(0, n.length() - 5)));
        if (leftovers == null) return;
        java.util.Arrays.sort(leftovers);
        for (File stage : leftovers) {
            String name = stage.getName();
            File file = new File(dir, name.substring(0, name.length() - 5));
            try {
                checkReadable(stage);
                if (!file.exists() && stage.renameTo(file)) journal.edit().putString(LAST, RecoveryProvider.uri(file).toString()).apply();
            } catch (IOException | IllegalArgumentException invalid) {
                if (!stage.delete()) Log.w(TAG, "Unfinished staging file retained", invalid);
            }
        }
    }

    void discard() {
        if (published) return;
        if (isCustom()) {
            if (!stage.delete() && stage.exists()) Log.w(TAG, "Unfinished staging file retained");
            return;
        }
        try {
            // If MediaStore finished publishing but its reply was lost, don't delete a good video.
            Integer pending = pendingFlag(resolver, uri);
            if (pending != null && pending == 0) {
                journal.edit().putString(LAST, uri.toString()).remove(ACTIVE).apply();
                return;
            }
            if (pending != null) resolver.delete(uri, null, null);
            journal.edit().remove(ACTIVE).apply();
        } catch (RuntimeException e) {
            Log.w(TAG, "Pending item will be revisited on the next recording", e);
        }
    }

    private static void recover(ContentResolver resolver, SharedPreferences journal) throws IOException {
        String old = journal.getString(ACTIVE, null);
        if (old == null) return;
        Uri uri = Uri.parse(old);
        Integer pending = pendingFlag(resolver, uri);
        SharedPreferences.Editor edit = journal.edit().remove(ACTIVE);
        if (pending != null) {
            if (pending == 0) {
                edit.putString(LAST, old);
            } else {
                boolean readable = true;
                try {
                    checkReadable(resolver, uri);
                } catch (IOException | IllegalArgumentException invalid) {
                    readable = false; // typically missing moov because the process died mid-recording
                    Log.i(TAG, "Removing unfinished recording", invalid);
                }
                if (readable) {
                    makeVisible(resolver, uri);
                    edit.putString(LAST, old);
                } else {
                    resolver.delete(uri, null, null);
                }
            }
        }
        if (!edit.commit()) throw new IOException(AppLanguage.text(R.string.engine_output_journal_update));
    }

    @SuppressWarnings("deprecation")
    private static Integer pendingFlag(ContentResolver resolver, Uri uri) {
        Bundle options = new Bundle();
        Cursor cursor;
        if (Build.VERSION.SDK_INT >= 30) {
            options.putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE);
            cursor = resolver.query(uri, new String[]{PENDING}, options, null);
        } else {
            cursor = resolver.query(MediaStore.setIncludePending(uri), new String[]{PENDING}, null, null, null);
        }
        try (Cursor c = cursor) {
            if (c == null) throw new IllegalStateException(AppLanguage.text(R.string.engine_output_gallery_query));
            return c.moveToFirst() ? c.getInt(0) : null;
        }
    }

    private static void makeVisible(ContentResolver resolver, Uri uri) throws IOException {
        ContentValues values = new ContentValues();
        values.put(PENDING, 0);
        if (resolver.update(uri, values, null, null) != 1) throw new IOException(AppLanguage.text(R.string.engine_output_gallery_publish));
    }

    private static void checkReadable(File file) throws IOException {
        ParcelFileDescriptor input;
        try {
            input = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        } catch (IOException cause) {
            throw new IOException(AppLanguage.text(R.string.engine_output_unreadable), cause);
        }
        try (ParcelFileDescriptor fd = input) {
            checkReadable(fd);
        }
    }

    private static void checkReadable(ContentResolver resolver, Uri uri) throws IOException {
        ParcelFileDescriptor input;
        try {
            input = resolver.openFileDescriptor(uri, "r");
        } catch (IOException cause) {
            throw new IOException(AppLanguage.text(R.string.engine_output_unreadable), cause);
        }
        try (ParcelFileDescriptor fd = input) {
            if (fd == null) throw new IOException(AppLanguage.text(R.string.engine_output_unreadable));
            checkReadable(fd);
        }
    }

    private static void checkReadable(ParcelFileDescriptor fd) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try {
            try {
                extractor.setDataSource(fd.getFileDescriptor());
            } catch (IOException cause) {
                throw new IOException(AppLanguage.text(R.string.engine_output_unreadable), cause);
            }
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                String mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (!RecordingConfig.AVC.equals(mime) && !RecordingConfig.HEVC.equals(mime)) continue;
                extractor.selectTrack(i);
                if (extractor.getSampleSize() > 0 && (extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0) return;
                extractor.unselectTrack(i);
            }
            throw new IOException(AppLanguage.text(R.string.engine_output_no_keyframe));
        } finally {
            extractor.release();
        }
    }
}
