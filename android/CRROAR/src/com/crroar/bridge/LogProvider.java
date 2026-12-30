package com.crroar.bridge;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Serves the exported log archive (cache/exports/<name>.zip) to the app chosen in Export log's share sheet,
 * read-only, through a per-share URI grant. The app has no androidx, hence this instead of FileProvider.
 */
public final class LogProvider extends ContentProvider {
    private static final Pattern SAFE_NAME = Pattern.compile("^[A-Za-z0-9._-]+\\.zip$");

    @Override public boolean onCreate() { return true; }

    /** Pure-JVM validation helper: resolves a plain .zip directly inside {@code exportsDir}, else null. */
    static File validateExportFile(File exportsDir, String name) {
        if (exportsDir == null || name == null || name.startsWith(".") || name.contains("..")
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0
                || !SAFE_NAME.matcher(name).matches()) return null;
        File f = new File(exportsDir, name);
        try {
            String dirCanon = exportsDir.getCanonicalPath() + File.separator;
            if (!f.getCanonicalPath().startsWith(dirCanon)) return null;
        } catch (IOException e) {
            return null;
        }
        return f.isFile() ? f : null;
    }

    static boolean isReadOnlyMode(String mode) {
        return "r".equals(mode);
    }

    /** The file a URI names: a plain .zip file name directly under cache/exports, else null. */
    private File file(Uri uri) {
        if (getContext() == null || uri == null) return null;
        List<String> segs = uri.getPathSegments();
        if (segs == null || segs.size() != 1) return null;
        return validateExportFile(new File(getContext().getCacheDir(), "exports"), segs.get(0));
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File f = file(uri);
        if (f == null || !isReadOnlyMode(mode)) throw new FileNotFoundException(String.valueOf(uri));
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        File f = file(uri);
        if (f == null) return null;
        String[] cols = projection != null ? projection : new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor c = new MatrixCursor(cols, 1);
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) row[i] = f.getName();
            else if (OpenableColumns.SIZE.equals(cols[i])) row[i] = f.length();
        }
        c.addRow(row);
        return c;
    }

    @Override public String getType(Uri uri) { return file(uri) != null ? "application/zip" : null; }
    @Override public String[] getStreamTypes(Uri uri, String mimeTypeFilter) {
        if (file(uri) == null) return null;
        if (mimeTypeFilter == null || "*/*".equals(mimeTypeFilter)
                || "application/*".equals(mimeTypeFilter) || "application/zip".equals(mimeTypeFilter)) {
            return new String[]{"application/zip"};
        }
        return null;
    }
    @Override public Uri insert(Uri uri, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
}
