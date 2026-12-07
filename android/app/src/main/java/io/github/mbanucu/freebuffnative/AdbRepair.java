package io.github.mbanucu.freebuffnative;

import android.content.Context;
import android.content.Intent;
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
        String runAs = client.exec("run-as " + TERMUX + " sh -c 'echo " + ALLOW + " >> "
                + RELATIVE + "' 2>&1");
        String checked = client.exec("run-as " + TERMUX + " cat " + RELATIVE
                + " 2>/dev/null | grep -qx " + ALLOW + "; echo $?");
        if ("0".equals(checked.trim())) {
            return "Set with run-as (debuggable Termux). " + restart(client);
        }
        String su = client.exec("su -c \"echo " + ALLOW + " >> " + ABSOLUTE + "\" 2>&1");
        String rootCheck = client.exec("su -c \"grep -qx " + ALLOW + " " + ABSOLUTE
                + "\" 2>/dev/null; echo $?");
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
        String result = client.exec("pm grant " + context.getPackageName() + " "
                + TermuxCommands.PERMISSION + " 2>&1");
        String trimmed = oneLine(result);
        if (trimmed.isEmpty()) {
            return "RUN_COMMAND permission granted.";
        }
        return "pm grant said: " + trimmed;
    }

    /** @return whether this app already holds the RUN_COMMAND permission */
    static boolean hasRunCommandPermission(Context context) {
        return context.checkSelfPermission(TermuxCommands.PERMISSION)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** Opens Termux's app info page, the fallback when adb cannot help. */
    static void openTermuxSettings(Context context) {
        Intent intent = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.parse("package:" + TERMUX));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
    }

    private static String oneLine(String text) {
        return text == null ? "" : text.trim().replace('\n', ' ');
    }
}
