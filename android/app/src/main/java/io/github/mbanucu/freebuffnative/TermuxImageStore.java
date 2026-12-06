package io.github.mbanucu.freebuffnative;

import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

import io.github.mbanucu.terminal.TerminalView;

/**
 * Saves a clipboard image somewhere the Termux process can open.
 *
 * <p>The terminal's default store writes into this app's cache, which is
 * private: freebuff running as Termux cannot read the path it would receive.
 * From Android 10 that means the public Downloads collection, which needs no
 * permission for the app's own inserts; older releases get the app's shared
 * files directory, which is readable with Termux's storage permission.
 *
 * <p>The path is pasted, not the bytes, because that is how Freebuff and the
 * other CLI agents attach an image.
 */
final class TermuxImageStore implements TerminalView.ImageStore {

    private static final String FOLDER = "freebuff";
    private static final String PREFIX = "freebuff-clipboard-";

    private final Context context;

    TermuxImageStore(Context context) {
        this.context = context.getApplicationContext();
    }

    @Override
    public String store(ClipData.Item item, String mimeType) throws IOException {
        Uri source = item.getUri();
        if (source == null) {
            return null;
        }
        String extension = extension(mimeType);
        if (extension == null) {
            return null;
        }
        String name = PREFIX + System.currentTimeMillis() + "." + extension;
        ContentResolver resolver = context.getContentResolver();

        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.MIME_TYPE, mimeType);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER);
            Uri target = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (target == null) {
                return null;
            }
            try (InputStream in = resolver.openInputStream(source);
                    OutputStream out = resolver.openOutputStream(target)) {
                if (in == null || out == null) {
                    resolver.delete(target, null, null);
                    return null;
                }
                copy(in, out);
            } catch (IOException | RuntimeException failed) {
                resolver.delete(target, null, null);
                throw failed;
            }
            File shared = new File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    FOLDER + "/" + name);
            return shared.getAbsolutePath();
        }

        File external = context.getExternalFilesDir(null);
        if (external == null) {
            return null;
        }
        File directory = new File(external, "clipboard");
        if (!directory.isDirectory() && !directory.mkdirs()) {
            return null;
        }
        File target = new File(directory, name);
        try (InputStream in = resolver.openInputStream(source);
                OutputStream out = new FileOutputStream(target)) {
            if (in == null) {
                return null;
            }
            copy(in, out);
        }
        return target.getAbsolutePath();
    }

    private static String extension(String mimeType) {
        if (mimeType == null) {
            return null;
        }
        switch (mimeType) {
            case "image/png":
                return "png";
            case "image/jpeg":
                return "jpg";
            case "image/gif":
                return "gif";
            case "image/webp":
                return "webp";
            case "image/heic":
            case "image/heif":
                return "heic";
            case "image/bmp":
                return "bmp";
            default:
                return null;
        }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[16 * 1024];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
    }
}
