package com.maplecode.steadyrec;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.net.Uri;
import android.provider.DocumentsContract;

/** The only writable destination is a user-selected, persistently granted document tree. */
final class SaveLocation {
    private static final String PREFS = "steady_destination";
    private static final String TREE = "tree", LEGACY_LABEL = "label";
    private static final String EXTERNAL_STORAGE = "com.android.externalstorage.documents";
    private static final int GRANT = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;

    private SaveLocation() {}
    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    static Uri customTree(Context c) {
        String value = prefs(c).getString(TREE, null);
        return value == null ? null : Uri.parse(value);
    }

    static String folderLabel(Context c) {
        Uri tree = customTree(c);
        if (tree == null) return "";
        // Derive the label in the current language, including for grants saved by older versions.
        // Do not query third-party providers: tree IDs can be opaque.
        if (!EXTERNAL_STORAGE.equals(tree.getAuthority()) || !DocumentsContract.isTreeUri(tree)) {
            return AppLanguage.text(R.string.engine_folder_authorized);
        }
        String treeId = DocumentsContract.getTreeDocumentId(tree);
        int colon = treeId.indexOf(':');
        if (colon < 0) return treeId;
        String volume = treeId.substring(0, colon);
        String relative = treeId.substring(colon + 1);
        String label = "primary".equals(volume) ? AppLanguage.text(R.string.engine_folder_internal) : volume;
        return relative.isEmpty() ? label : label + "/" + relative;
    }

    static boolean hasAccess(ContentResolver resolver, Uri tree) {
        for (UriPermission permission : resolver.getPersistedUriPermissions()) {
            if (tree.equals(permission.getUri()) && permission.isReadPermission() && permission.isWritePermission()) return true;
        }
        return false;
    }

    static void choose(Context c, Intent result) {
        Uri tree = result.getData();
        if (tree == null || !ContentResolver.SCHEME_CONTENT.equals(tree.getScheme()) || !DocumentsContract.isTreeUri(tree)
                || (result.getFlags() & GRANT) != GRANT) {
            throw new IllegalArgumentException(AppLanguage.text(R.string.engine_folder_grant_missing));
        }
        ContentResolver resolver = c.getContentResolver();
        resolver.takePersistableUriPermission(tree, GRANT);
        if (!hasAccess(resolver, tree)) {
            throw new SecurityException(AppLanguage.text(R.string.engine_folder_grant_not_persisted));
        }
        // Validate the tree ID before saving; folderLabel reads it later for local providers.
        DocumentsContract.getTreeDocumentId(tree);
        prefs(c).edit().putString(TREE, tree.toString()).remove(LEGACY_LABEL).apply();
    }

    static void useGallery(Context c) { prefs(c).edit().remove(TREE).remove(LEGACY_LABEL).apply(); }

    static boolean isInternalTree(Uri tree) {
        return EXTERNAL_STORAGE.equals(tree.getAuthority())
                && DocumentsContract.getTreeDocumentId(tree).startsWith("primary:");
    }

    static Uri rootDocument(Uri tree) {
        return DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
    }
}
