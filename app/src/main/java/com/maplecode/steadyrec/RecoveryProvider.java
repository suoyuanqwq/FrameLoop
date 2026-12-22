package com.maplecode.steadyrec;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;
import java.util.List;

/** The Share action can grant read access to a single file in this non-exported provider. */
public final class RecoveryProvider extends ContentProvider {
    static final String AUTHORITY = "com.maplecode.steadyrec.recovered";
    private static final String PATH = "recording", AUDIO_PATH = "app_audio";
    private static final String AUDIO_DIRECTORY = "app_audio_recovery";

    static File directory(Context context) { return new File(context.getFilesDir(), "recording_recovery"); }

    static File audioDirectory(Context context) { return new File(context.getFilesDir(), AUDIO_DIRECTORY); }

    static Uri uri(File file) { return recoveryUri(PATH, file.getName()); }

    static Uri audioUri(File file) { return recoveryUri(AUDIO_PATH, file.getName()); }

    private static Uri recoveryUri(String path, String name) {
        return new Uri.Builder().scheme("content").authority(AUTHORITY).appendPath(path).appendPath(name).build();
    }

    static boolean isRecordingName(String name) { return name != null && name.matches("稳录_[0-9]{8}_[0-9]{6}_[0-9]{3}_[0-9a-f]{8}\\.mp4"); }

    static boolean isAudioName(String name) {
        return name != null && name.matches("FrameLoop_Audio_[0-9]{8}_[0-9]{6}_[0-9]{3}_[0-9a-f]{8}\\.m4a");
    }

    private File file(Uri uri) throws FileNotFoundException {
        List<String> parts = uri.getPathSegments();
        if (AUTHORITY.equals(uri.getAuthority()) && parts.size() == 2 && AUDIO_PATH.equals(parts.get(0))) {
            if (!isAudioName(parts.get(1))) throw new FileNotFoundException("Unknown audio recording");
            return audioFile(parts.get(1));
        }
        if (!AUTHORITY.equals(uri.getAuthority()) || parts.size() != 2 || !PATH.equals(parts.get(0)) || !isRecordingName(parts.get(1))) {
            throw new FileNotFoundException("Unknown recording");
        }
        File f = new File(directory(getContext()), parts.get(1));
        if (!f.isFile()) throw new FileNotFoundException("Missing recording");
        return f;
    }

    private File audioFile(String name) throws FileNotFoundException {
        File recording = new File(audioDirectory(getContext()), name);
        if (!recording.isFile()) throw new FileNotFoundException("Missing audio recording");
        return recording;
    }

    @Override public boolean onCreate() { return true; }

    @Override public String getType(Uri uri) {
        List<String> parts = uri.getPathSegments();
        if (!AUTHORITY.equals(uri.getAuthority()) || parts.size() != 2) return null;
        if (AUDIO_PATH.equals(parts.get(0)) && isAudioName(parts.get(1))) return "audio/mp4";
        return PATH.equals(parts.get(0)) && isRecordingName(parts.get(1)) ? "video/mp4" : null;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("Read-only recording");
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
        String[] fields = projection == null ? new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE} : projection;
        MatrixCursor cursor = new MatrixCursor(fields, 1);
        try {
            File f = file(uri);
            Object[] row = new Object[fields.length];
            for (int i = 0; i < fields.length; i++) {
                if (OpenableColumns.DISPLAY_NAME.equals(fields[i])) row[i] = f.getName();
                else if (OpenableColumns.SIZE.equals(fields[i])) row[i] = f.length();
            }
            cursor.addRow(row);
        } catch (FileNotFoundException missing) { /* empty cursor */ }
        return cursor;
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException(); }
}
