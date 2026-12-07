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
 * shell cannot. When neither is available the setting is typed into a new Termux
 * session instead, because Termux's terminal takes adb key events like a
 * keyboard. Each route is verified and the outcome reported instead of
 * pretended.
 */
final class AdbRepair {

    static final String TERMUX = "com.termux";
    static final String TERMUX_ACTIVITY = "com.termux/com.termux.app.TermuxActivity";
    private static final String RELATIVE = "files/home/.termux/termux.properties";
    private static final String ABSOLUTE =
            "/data/data/com.termux/" + RELATIVE;
    private static final String ALLOW = "allow-external-apps=true";

    /**
     * Written by Termux itself when the typed command ran to the end. The
     * properties file cannot be read back, so this is how a typed command is
     * proved to have run; it lives in Termux's own external directory, which adb
     * can read without any storage permission.
     */
    private static final String WITNESS =
            "/sdcard/Android/data/com.termux/files/.freebuff-allow-external-apps";

    /** The same setting on one line, so a terminal can run it as typed. */
    private static final String SETTING_COMMAND =
            "echo " + ALLOW + " >> ~/.termux/termux.properties && termux-reload-settings"
                    + " && echo ok > " + WITNESS;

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
        String typed = typeIntoTemux(client);
        if (typed != null) {
            return typed;
        }
        return "adb connected, but this device cannot write Termux's private file.\n"
                + "run-as: " + oneLine(runAs) + "\n"
                + "su: " + oneLine(su) + "\n"
                + "A debuggable Termux or root is required; the readiness page's "
                + "Run in Termux command works on any device.";
    }

    /**
     * Types the setting into a new Termux session, the last resort.
     *
     * <p>Termux's terminal takes key events from adb the way a hardware keyboard
     * does, so the command runs exactly as if the user had typed it - with no
     * root and no debuggable Termux. Termux is stopped first so the next start
     * opens a session of its own: typing into a session that is already running
     * a program would send the command to that program instead. A terminal that
     * is still drawing swallows the first keystrokes, so the whole attempt is
     * repeated until Termux writes the witness file the command ends with.
     *
     * @param client a connected ADB client
     * @return what happened, or {@code null} when the typed command never ran
     */
    private static String typeIntoTemux(AdbClient client) throws IOException {
        client.exec("rm -f " + WITNESS);
        for (int attempt = 0; attempt < 3; attempt++) {
            client.exec("am force-stop " + TERMUX);
            client.exec("am start -n " + TERMUX_ACTIVITY + " 2>&1");
            if (!awaitTermux(client)) {
                continue;
            }
            // Spaces travel as %s: input text would otherwise stop at the first one.
            client.exec("input text '" + SETTING_COMMAND.replace(" ", "%s") + "'");
            client.exec("input keyevent KEYCODE_ENTER");
            if (awaitWitness(client)) {
                // The command reloads the settings itself, which is all Termux
                // needs: a second restart would only close the session it ran in.
                return "Set in a new Termux session: the command was typed into the "
                        + "terminal and Termux ran it.";
            }
        }
        return null;
    }

    /** Waits until Termux owns the input focus, for about four seconds. */
    private static boolean awaitTermux(AdbClient client) throws IOException {
        for (int attempt = 0; attempt < 20; attempt++) {
            String focus = client.exec("dumpsys window 2>/dev/null | grep -m1 mCurrentFocus");
            if (focus.contains(TERMUX + "/")) {
                return true;
            }
            if (!pause(200)) {
                return false;
            }
        }
        return false;
    }

    /** Waits for the witness the typed command writes, for about three seconds. */
    private static boolean awaitWitness(AdbClient client) throws IOException {
        for (int attempt = 0; attempt < 15; attempt++) {
            if ("ok".equals(client.exec("cat " + WITNESS + " 2>/dev/null").trim())) {
                client.exec("rm -f " + WITNESS);
                return true;
            }
            if (!pause(200)) {
                return false;
            }
        }
        return false;
    }

    /** @return {@code false} when the thread was interrupted while waiting */
    private static boolean pause(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Restarts Termux so it reads the new properties.
     *
     * <p>The restart also re-arms RUN_COMMAND, so this waits until Termux's
     * service is registered again: a check started before that is refused even
     * though the setting is right.
     */
    static String restart(AdbClient client) throws IOException {
        client.exec("am force-stop " + TERMUX);
        String started = client.exec("am start -n " + TERMUX_ACTIVITY + " 2>&1");
        if (started.contains("Error") || started.contains("Exception")) {
            return "Termux restart failed: " + oneLine(started);
        }
        return awaitService(client)
                ? "Termux restarted."
                : "Termux restarted, but its service is not up yet.";
    }

    /** Waits until Termux's service is registered again, for about six seconds. */
    private static boolean awaitService(AdbClient client) throws IOException {
        for (int attempt = 0; attempt < 12; attempt++) {
            String services = client.exec("dumpsys activity services " + TERMUX
                    + " 2>/dev/null | grep -c ServiceRecord").trim();
            if (!services.isEmpty() && !"0".equals(services)) {
                return true;
            }
            if (!pause(500)) {
                return false;
            }
        }
        return false;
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
