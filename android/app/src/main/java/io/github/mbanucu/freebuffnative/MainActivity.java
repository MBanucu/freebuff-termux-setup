package io.github.mbanucu.freebuffnative;

import android.os.Bundle;

import java.io.File;

import io.github.mbanucu.termux.setup.SetupActivity;
import io.github.mbanucu.termux.setup.SetupAgent;

/**
 * The launcher activity.
 *
 * <p>The shared setup framework owns the navigation shell with its Overview,
 * Setup, Tools, Help and About destinations, the About/version block, the
 * contextual help, and the consent, run, result and uninstall screens, the
 * Termux preflight and the RUN_COMMAND transport. This app only supplies its
 * branding (label, icon and theme) and the Freebuff recipe in
 * {@link FreebuffAgent}.
 */
public final class MainActivity extends SetupActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Create the clipboard exchange directory while the app is in the
        // foreground, so it is owned by this app.  The Termux shim writes a
        // one-shot request into it before opening ClipboardRelayActivity; a
        // directory created by Termux instead would not belong to this app.
        prepareClipboardDirectory();
    }

    private void prepareClipboardDirectory() {
        File[] dirs = getExternalMediaDirs();
        if (dirs == null || dirs.length == 0 || dirs[0] == null) {
            return;
        }
        //noinspection ResultOfMethodCallIgnored
        new File(dirs[0], ClipboardRelayActivity.DIRECTORY).mkdirs();
    }

    @Override
    protected SetupAgent agent() {
        return new FreebuffAgent();
    }
}
