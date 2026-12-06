package io.github.mbanucu.freebuffnative;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Debug-only provider that exposes the image {@link ClipboardSeedActivity} puts
 * on the clipboard.  The relay and the seed run in the same app, so the
 * provider does not need to be exported or grant URI permissions.
 */
public final class SeedImageProvider extends ContentProvider {

    static final String AUTHORITY = "io.github.mbanucu.freebuffnative.seedimages";
    static final String FILE_NAME = "seed.png";

    @Override
    public boolean onCreate() {
        return true;
    }

    private File image() {
        return new File(getContext().getCacheDir(), FILE_NAME);
    }

    @Override
    public String getType(Uri uri) {
        return "image/png";
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) {
            throw new FileNotFoundException("seed image is read-only");
        }
        return ParcelFileDescriptor.open(image(), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        File file = image();
        MatrixCursor cursor = new MatrixCursor(
                new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        cursor.addRow(new Object[] {FILE_NAME, file.length()});
        return cursor;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
