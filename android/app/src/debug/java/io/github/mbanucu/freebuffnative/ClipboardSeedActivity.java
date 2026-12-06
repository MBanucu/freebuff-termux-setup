package io.github.mbanucu.freebuffnative;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;

/**
 * Debug-only helper for exercising the clipboard relay on a real device.
 *
 * <p>{@code adb shell am start -n io.github.mbanucu.freebuffnative/.ClipboardSeedActivity
 * --es path /sdcard/Android/media/io.github.mbanucu.freebuffnative/test.png} decodes
 * the image, publishes it through {@link SeedImageProvider}, and puts the content
 * URI on the Android clipboard. It never ships in a release build: it lives in
 * the debug source set.
 */
public final class ClipboardSeedActivity extends Activity {

    private static final String TAG = "FreebuffClipboardSeed";
    private static final long FOCUS_TIMEOUT_MS = 3000;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private Uri uri;
    private String text;
    private TextView view;
    private boolean written;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        text = getIntent().getStringExtra("text");
        String path = getIntent().getStringExtra("path");
        if (path == null) {
            path = "/sdcard/Android/media/io.github.mbanucu.freebuffnative/seed-source.png";
        }

        String message;
        if (text != null) {
            message = "Seeding text clip\n" + text;
            view = new TextView(this);
            view.setText(message);
            setContentView(view);
            handler.postDelayed(() -> {
                if (!written) {
                    Log.w(TAG, "seed activity never gained focus");
                    finish();
                }
            }, FOCUS_TIMEOUT_MS);
            return;
        }
        try {
            File target = new File(getCacheDir(), SeedImageProvider.FILE_NAME);
            Bitmap bitmap = BitmapFactory.decodeFile(path);
            if (bitmap == null) {
                throw new IllegalArgumentException("not a decodable image: " + path);
            }
            try (OutputStream out = new FileOutputStream(target)) {
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                    throw new IllegalStateException("could not encode the image");
                }
            } finally {
                bitmap.recycle();
            }

            uri = new Uri.Builder()
                    .scheme("content")
                    .authority(SeedImageProvider.AUTHORITY)
                    .appendPath(SeedImageProvider.FILE_NAME)
                    .build();
            message = "Seeding image clip\n" + uri;
        } catch (Throwable t) {
            message = "Seed failed: " + t;
        }

        view = new TextView(this);
        view.setText(message);
        setContentView(view);

        handler.postDelayed(() -> {
            if (!written) {
                Log.w(TAG, "seed activity never gained focus");
                finish();
            }
        }, FOCUS_TIMEOUT_MS);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus || written || (uri == null && text == null)) {
            return;
        }
        written = true;
        handler.removeCallbacksAndMessages(null);
        ClipboardManager clipboard =
                (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (text != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText("freebuff clipboard test", text));
            Log.i(TAG, "set text clip description=" + clipboard.getPrimaryClipDescription());
        } else {
            clipboard.setPrimaryClip(
                    ClipData.newUri(getContentResolver(), "freebuff clipboard test", uri));
            Log.i(TAG, "set clip " + uri + " description=" + clipboard.getPrimaryClipDescription());
        }
        handler.postDelayed(this::finish, 800);
    }
}
