package io.github.mbanucu.freebuffnative;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Headless relay between the Android clipboard and Termux.
 *
 * <p>Android 10+ only lets the focused app read the clipboard. Freebuff runs in
 * Termux's terminal view, but the {@code xclip}/{@code wl-paste} child process it
 * starts is not the focused app, so it cannot call {@link ClipboardManager}
 * itself. This activity takes focus for a moment, copies the current clip into
 * {@code getExternalMediaDirs()/freebuff-clipboard/}, and finishes. The shims in
 * {@code $PREFIX/lib/freebuff-native/clipboard/bin} then answer Freebuff's
 * {@code xclip}/{@code wl-paste} calls from that copy.
 *
 * <p>It is exported because Termux reaches it through its own
 * {@code termux-open} command and an implicit VIEW intent.  {@link
 * #isFromTermux()} accepts the launching uid when Android records one.  A
 * launch started from Termux's broadcast receiver usually has none, so the
 * activity also requires a fresh one-shot request file that carries the
 * shim's 128-bit token; the shim writes it immediately before the launch and
 * the activity deletes it after reading.  That keeps the activity from being
 * usable as a silent clipboard oracle by other apps.
 *
 * <p>The exported activity is intentionally tiny: it reads only the current
 * primary clip, never writes the clipboard, and does not touch the network. A
 * clip marked sensitive (Android 13+) is refused rather than copied to shared
 * storage.
 */
public final class ClipboardRelayActivity extends Activity {

    /** Matches the scheme the installer's clipboard shims open. */
    public static final String SCHEME = "freebuff-clipboard";
    public static final String HOST = "relay";

    /** Matches the default directory in the installer's clipboard shims. */
    public static final String DIRECTORY = "freebuff-clipboard";

    private static final String TAG = "FreebuffClipboard";
    private static final String TERMUX_PACKAGE = "com.termux";
    private static final long FOCUS_TIMEOUT_MS = 1500;
    private static final long READ_DELAY_MS = 60;
    private static final int READ_RETRIES = 4;
    private static final int MAX_BITMAP_EDGE = 4096;

    private static final Pattern TOKEN = Pattern.compile("[0-9a-f]{16,64}");
    private static final Pattern IMG_SRC =
            Pattern.compile("(?i)<img[^>]+src=[\"']([^\"']+)[\"']");

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean started;
    private String token;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        token = tokenFrom(getIntent().getData());
        if (token == null) {
            finish();
            return;
        }
        if (!isFromTermux()) {
            Log.w(TAG, "refusing relay for caller "
                    + getLaunchedFromPackage() + " (uid " + getLaunchedFromUid()
                    + ") and no matching request");
            finish();
            return;
        }

        // A transparent, focusable window: visible enough for Android's
        // foreground clipboard rule, with nothing to draw or tap. Touch must not
        // be intercepted, but focus must remain with us.
        setContentView(new View(this));
        getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL);
        // Do not take the input method away from Termux just to read the clip.
        getWindow().setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED
                        | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING);

        handler.postDelayed(() -> {
            if (!started) {
                writeError("no-focus");
                finishRelay();
            }
        }, FOCUS_TIMEOUT_MS);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus || started) {
            return;
        }
        started = true;
        handler.removeCallbacksAndMessages(null);
        // Focus and the clipboard service do not always agree in the same
        // frame; a small delay plus the retry loop below makes it reliable.
        handler.postDelayed(
                () -> new Thread(this::relay, "freebuff-clipboard").start(),
                READ_DELAY_MS);
    }

    private boolean isFromTermux() {
        // An activity started from Termux's broadcast receiver often has no
        // launched-from information: Android records the caller for
        // startActivityForResult, not for a receiver's startActivity.  When it
        // is available, it is the strongest check and is used first.
        try {
            int uid = getLaunchedFromUid();
            int termuxUid = termuxUid();
            if (uid != -1 && termuxUid != -1 && uid == termuxUid) {
                return true;
            }
            if (TERMUX_PACKAGE.equals(getLaunchedFromPackage())) {
                return true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "could not verify the caller", t);
        }
        // Fall back to a one-shot request file.  The shim writes it into this
        // app's external media directory, which is the only storage both apps
        // can reach; the activity deletes it after checking the token.  Other
        // apps cannot write there without broad storage access, and without the
        // current token a copied request is useless.
        return consumeRequest();
    }

    private int termuxUid() {
        try {
            return getPackageManager()
                    .getPackageUid(TERMUX_PACKAGE, PackageManager.MATCH_UNINSTALLED_PACKAGES);
        } catch (Throwable t) {
            return -1;
        }
    }

    private boolean consumeRequest() {
        File dir = outputDir();
        if (dir == null) {
            return false;
        }
        File request = new File(dir, "request");
        if (!request.isFile()) {
            return false;
        }
        // Android's shared-storage FUSE layer reports the media directory's app
        // uid for every file in it, so the owner cannot distinguish Termux.  A
        // fresh request carrying the current token is accepted instead; it is
        // deleted as soon as it has been read.
        StringBuilder body = new StringBuilder();
        try (InputStream in = new java.io.FileInputStream(request)) {
            byte[] buffer = new byte[512];
            int read;
            while ((read = in.read(buffer)) > 0 && body.length() < 4096) {
                body.append(new String(buffer, 0, read, StandardCharsets.UTF_8));
            }
        } catch (Throwable t) {
            Log.w(TAG, "could not read the relay request", t);
            request.delete();
            return false;
        }
        //noinspection ResultOfMethodCallIgnored
        request.delete();

        String expected = null;
        long stamp = -1;
        for (String line : body.toString().split("\n")) {
            if (line.startsWith("token=")) {
                expected = line.substring("token=".length()).trim();
            } else if (line.startsWith("time=")) {
                try {
                    stamp = Long.parseLong(line.substring("time=".length()).trim());
                } catch (NumberFormatException ignored) {
                    stamp = -1;
                }
            }
        }
        long now = System.currentTimeMillis();
        if (expected == null || !expected.equals(token)) {
            return false;
        }
        // Allow a small clock skew, but not an old request left behind by a
        // previous paste.
        if (stamp < 0 || now - stamp > 5000 || stamp > now + 1000) {
            Log.w(TAG, "stale relay request (" + (now - stamp) + " ms)");
            return false;
        }
        return true;
    }

    private void relay() {
        File dir = outputDir();
        if (dir == null) {
            writeError("no-storage");
            finishRelay();
            return;
        }
        clear(dir);

        StringBuilder status = new StringBuilder();
        status.append("token=").append(token).append('\n');
        status.append("time=").append(System.currentTimeMillis()).append('\n');

        boolean image = false;
        boolean text = false;
        boolean uri = false;
        String error = null;

        try {
            ClipboardManager clipboard =
                    (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            ClipData clip = readClip(clipboard);
            if (clip == null) {
                error = "no-clipboard";
            } else if (isSensitive(clip)) {
                error = "sensitive";
            } else {
                ContentResolver resolver = getContentResolver();
                boolean sawImage = false;

                // Images win over the text representation a provider may also
                // attach: for an image clip that text is usually the content
                // URI, which Freebuff would otherwise paste as plain text.
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri candidate = clip.getItemAt(i).getUri();
                    if (candidate == null || "file".equals(candidate.getScheme())) {
                        // A file:// path is handed to Freebuff as a URI so it
                        // can attach the file directly (Termux can read it).
                        continue;
                    }
                    if (!isImage(resolver, candidate)) {
                        continue;
                    }
                    sawImage = true;
                    if (copyImage(resolver, candidate, new File(dir, "clipboard.png"))) {
                        image = true;
                        break;
                    }
                    error = "image-unreadable";
                }

                if (!image) {
                    for (int i = 0; i < clip.getItemCount(); i++) {
                        ClipData.Item item = clip.getItemAt(i);
                        Uri candidate = item.getUri();
                        if (candidate != null && "file".equals(candidate.getScheme()) && !uri) {
                            if (writeUri(dir, candidate.toString())) {
                                uri = true;
                            }
                        }
                        if (candidate != null && isImage(resolver, candidate)) {
                            // Do not turn a failed image copy into pasted text.
                            continue;
                        }
                        CharSequence value = safeText(item);
                        if (value == null || value.length() == 0) {
                            continue;
                        }
                        String body = value.toString();
                        if (!text) {
                            writeText(dir, body);
                            text = true;
                        }
                        if (!uri) {
                            String trimmed = body.trim();
                            if (trimmed.startsWith("file://") && writeUri(dir, trimmed)) {
                                uri = true;
                            }
                        }
                    }
                    if (!text && !uri) {
                        image = copyFromHtml(clip, resolver, dir);
                    }
                }
                if (!image && !text && !uri && error == null) {
                    error = sawImage ? "image-unreadable" : "no-data";
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "clipboard relay failed", t);
            error = "relay-failed";
        }

        if (image) {
            status.append("image=image/png\n");
        }
        if (text) {
            status.append("text=1\n");
        }
        if (uri) {
            status.append("uri=1\n");
        }
        if (error != null) {
            status.append("error=").append(error).append('\n');
        }
        writeStatus(status.toString());
        finishRelay();
    }

    private ClipData readClip(ClipboardManager clipboard) {
        if (clipboard == null) {
            return null;
        }
        ClipData clip = null;
        for (int attempt = 0; attempt < READ_RETRIES; attempt++) {
            if (attempt > 0) {
                try {
                    Thread.sleep(80);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            clip = clipboard.getPrimaryClip();
            if (clip == null) {
                Log.d(TAG, "primary clip is null (attempt " + attempt + ")");
            } else {
                ClipDescription description = clip.getDescription();
                Log.d(TAG, "primary clip: items=" + clip.getItemCount()
                        + " mime=" + (description == null ? "null"
                        : java.util.Arrays.toString(description.filterMimeTypes("*/*"))));
                if (clip.getItemCount() > 0) {
                    return clip;
                }
            }
        }
        return null;
    }

    private boolean isSensitive(ClipData clip) {
        if (Build.VERSION.SDK_INT < 33) {
            return false;
        }
        ClipDescription description = clip.getDescription();
        if (description == null) {
            return false;
        }
        PersistableBundle extras = description.getExtras();
        return extras != null
                && extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false);
    }

    private File outputDir() {
        File[] dirs = getExternalMediaDirs();
        if (dirs == null || dirs.length == 0 || dirs[0] == null) {
            return null;
        }
        File dir = new File(dirs[0], DIRECTORY);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            return null;
        }
        return dir;
    }

    private void clear(File dir) {
        delete(dir, "status");
        delete(dir, "status.tmp");
        delete(dir, "clipboard.png");
        delete(dir, "clipboard.txt");
        delete(dir, "clipboard.uri");
        delete(dir, "request");
        delete(dir, "request.tmp");
    }

    private CharSequence safeText(ClipData.Item item) {
        try {
            return item.coerceToText(this);
        } catch (Throwable t) {
            return null;
        }
    }

    private boolean isImage(ContentResolver resolver, Uri uri) {
        String scheme = uri.getScheme();
        if (!("content".equals(scheme) || "file".equals(scheme)
                || "android.resource".equals(scheme))) {
            return false;
        }
        try {
            String type = resolver.getType(uri);
            if (type != null && type.startsWith("image/")) {
                return true;
            }
        } catch (Throwable ignored) {
            // Fall through to the extension check.
        }
        String name = uri.getLastPathSegment();
        if (name == null) {
            return false;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".png") || lower.endsWith(".jpg")
                || lower.endsWith(".jpeg") || lower.endsWith(".webp")
                || lower.endsWith(".gif") || lower.endsWith(".bmp")
                || lower.endsWith(".heic") || lower.endsWith(".heif");
    }

    private boolean copyImage(ContentResolver resolver, Uri uri, File target) {
        try (InputStream in = resolver.openInputStream(uri)) {
            if (in == null) {
                return false;
            }
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeStream(in, null, bounds);
            if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                int sample = 1;
                while (bounds.outWidth / sample > MAX_BITMAP_EDGE
                        || bounds.outHeight / sample > MAX_BITMAP_EDGE) {
                    sample *= 2;
                }
                try (InputStream pixels = resolver.openInputStream(uri)) {
                    if (pixels != null) {
                        BitmapFactory.Options options = new BitmapFactory.Options();
                        options.inSampleSize = sample;
                        Bitmap bitmap = BitmapFactory.decodeStream(pixels, null, options);
                        if (bitmap != null) {
                            try (OutputStream out = new FileOutputStream(target)) {
                                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                                    return false;
                                }
                            } finally {
                                bitmap.recycle();
                            }
                            return target.length() > 0;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "could not decode clipboard image", t);
        }
        // Some providers hand back bytes BitmapFactory does not understand (an
        // animated image, for example). Preserve them: Freebuff only checks
        // that the stream is non-empty and lets its own image code decide.
        try (InputStream in = resolver.openInputStream(uri);
             OutputStream out = new FileOutputStream(target)) {
            if (in == null) {
                return false;
            }
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return target.length() > 0;
        } catch (Throwable t) {
            Log.w(TAG, "could not copy clipboard image", t);
            return false;
        }
    }

    private boolean copyFromHtml(ClipData clip, ContentResolver resolver, File dir) {
        for (int i = 0; i < clip.getItemCount(); i++) {
            CharSequence html = clip.getItemAt(i).getHtmlText();
            if (html == null) {
                continue;
            }
            Matcher match = IMG_SRC.matcher(html.toString());
            if (!match.find()) {
                continue;
            }
            try {
                Uri src = Uri.parse(match.group(1));
                if (isImage(resolver, src)
                        && copyImage(resolver, src, new File(dir, "clipboard.png"))) {
                    return true;
                }
            } catch (Throwable ignored) {
                // Not a usable URI; keep looking.
            }
        }
        return false;
    }

    private boolean writeText(File dir, String body) {
        return write(dir, "clipboard.txt", body.getBytes(StandardCharsets.UTF_8));
    }

    private boolean writeUri(File dir, String value) {
        if (!value.startsWith("file://")) {
            return false;
        }
        return write(dir, "clipboard.uri",
                (value + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private boolean write(File dir, String name, byte[] bytes) {
        try (OutputStream out = new FileOutputStream(new File(dir, name))) {
            out.write(bytes);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "could not write " + name, t);
            return false;
        }
    }

    private void writeStatus(String status) {
        File dir = outputDir();
        if (dir == null) {
            return;
        }
        File tmp = new File(dir, "status.tmp");
        try (OutputStream out = new FileOutputStream(tmp)) {
            out.write(status.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            Log.w(TAG, "could not write clipboard status", t);
            return;
        }
        // The shim polls for "status", so publish the complete file atomically.
        //noinspection ResultOfMethodCallIgnored
        tmp.renameTo(new File(dir, "status"));
    }

    private void writeError(String code) {
        StringBuilder status = new StringBuilder();
        status.append("token=").append(token).append('\n');
        status.append("time=").append(System.currentTimeMillis()).append('\n');
        status.append("error=").append(code).append('\n');
        writeStatus(status.toString());
    }

    private void finishRelay() {
        runOnUiThread(() -> {
            finish();
            overridePendingTransition(0, 0);
        });
    }

    private static void delete(File dir, String name) {
        //noinspection ResultOfMethodCallIgnored
        new File(dir, name).delete();
    }

    static String tokenFrom(Uri data) {
        if (data == null || !SCHEME.equals(data.getScheme())
                || !HOST.equals(data.getHost())) {
            return null;
        }
        String value = data.getQueryParameter("token");
        if (value == null || !TOKEN.matcher(value).matches()) {
            return null;
        }
        return value;
    }
}
