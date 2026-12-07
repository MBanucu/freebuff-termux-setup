package io.github.mbanucu.freebuffnative;

import android.content.Context;
import android.content.pm.PackageManager;

import java.io.IOException;

/**
 * The repairs an adb shell can run on this device.
 *
 * <p>Termux keeps {@code allow-external-apps} in its private home, so only a
 * process running as Termux's UID can write it. Over adb that means
 * {@code run-as} (a debuggable Termux) or {@code su} (a rooted device); a plain
 * shell cannot. This class tries both, verifies the file, and restarts Termux so
 * it re-reads its properties, and reports what happened instead of pretending.
 */
final class AdbRepair {

    static final String TERMUX = "com.termux";
    static final String TERMUX_ACTIVITY = "com.termux/com.termux.app.TermuxActivity";
    private static final String RELATIVE = "files/home/.termux/termux.properties";
    private static final String ABSOLUTE =
            "/data/data/com.termux/" + RELATIVE;
    private static final String ALLOW = "allow-external-apps=true";

    private AdbRepair() {
    }

    /**
     * Sets {@code allow-external-apps=true} through adb and restarts Termux.
     *
     * @param client a connected ADB client
     * @return a short report of what ran and what it printed
     */
    static String allowExternalApps(AdbClient client) throws IOException {
        String runAs = client.exec("run-as " + TERMUX + " sh -c '" + append(RELATIVE) + "' 2>&1");
        String checked = client.exec("run-as " + TERMUX + " cat " + RELATIVE
                + " 2>/dev/null | grep -qx " + ALLOW + "; echo $?");
        if ("0".equals(checked.trim())) {
            return "Set with run-as (debuggable Termux). " + restart(client);
        }
        String su = client.exec("su -c '" + append(ABSOLUTE) + "' 2>&1");
        String rootCheck = client.exec("su -c 'grep -qx " + ALLOW + " " + ABSOLUTE
                + " 2>/dev/null; echo $?'");
        if ("0".equals(rootCheck.trim())) {
            return "Set with su (rooted device). " + restart(client);
        }
        return "adb connected, but this device cannot write Termux's private file.\n"
                + "run-as: " + oneLine(runAs) + "\n"
                + "su: " + oneLine(su) + "\n"
                + "A debuggable Termux or root is required; the readiness page's "
                + "Run in Termux command works on any device.";
    }

    /** Restarts Termux so it reads the new properties. */
    static String restart(AdbClient client) throws IOException {
        client.exec("am force-stop " + TERMUX);
        String started = client.exec("am start -n " + TERMUX_ACTIVITY + " 2>&1");
        return started.contains("Error") || started.contains("Exception")
                ? "Termux restart failed: " + oneLine(started)
                : "Termux restarted.";
    }

    /**
     * Grants this app Termux's RUN_COMMAND permission without the Settings
     * detour. Some devices treat the permission as non-grantable this way, so
     * the result is reported rather than assumed.
     *
     * @param client a connected ADB client
     * @param context the app context, for its package name
     * @return a short report
     */
    static String grantRunCommand(AdbClient client, Context context) throws IOException {
        if (hasRunCommandPermission(context)) {
            return "RUN_COMMAND permission is already granted.";
        }
        String result = client.exec("pm grant " + context.getPackageName() + " "
                + TermuxCommands.PERMISSION + " 2>&1");
        // An empty output does not prove success: adbd can close a stream with
        // nothing printed, and that is also what a silent no-op looks like.
        if (hasRunCommandPermission(context)) {
            return "RUN_COMMAND permission granted. Android restarts the app "
                    + "so it sees the new permission.";
        }
        String trimmed = oneLine(result);
        return trimmed.isEmpty()
                ? "pm grant printed nothing, but RUN_COMMAND is still not granted."
                : "pm grant said: " + trimmed;
    }

    /** @return whether this app already holds the RUN_COMMAND permission */
    static boolean hasRunCommandPermission(Context context) {
        return context.checkSelfPermission(TermuxCommands.PERMISSION)
                == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * A shell snippet that adds the setting only when it is missing and always
     * separates it from the previous line, so a file without a trailing newline
     * cannot glue the two together.
     *
     * @param path the properties file, relative to {@code run-as} or absolute
     * @return one shell command, safe inside single quotes
     */
    private static String append(String path) {
        return "p=" + path + "; grep -qx " + ALLOW + " \"$p\" 2>/dev/null"
                + " || printf \"\\n%s\\n\" " + ALLOW + " >> \"$p\"";
    }

    private static String oneLine(String text) {
        return text == null ? "" : text.trim().replace('\n', ' ');
    }
}
