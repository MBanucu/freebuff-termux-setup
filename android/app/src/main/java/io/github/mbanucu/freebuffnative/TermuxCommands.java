package io.github.mbanucu.freebuffnative;

import android.content.Context;
import android.content.Intent;
import android.util.Log;

import io.github.mbanucu.termux.TermuxCommand;
import io.github.mbanucu.termux.TermuxContract;

/**
 * Hands one command to Termux, under a pseudo terminal, with both loopback
 * sockets attached.
 *
 * <p>The wrapper is a single {@code bash -lc} string. It opens the app's
 * output socket as fd 3, starts a watcher that resizes the PTY on demand, and
 * runs {@code script} so the program sees a terminal: colours, cursor movement
 * and box drawing all depend on that. The PTY's output is {@code tee}d to fd 3
 * and its stdin is fd 3, which is how typing reaches the program.
 *
 * <p>The command runs with the {@code app-shell} runner, so it inherits
 * Termux's own environment - the installer's wrapper, its glibc loader and the
 * spawn shim.
 */
final class TermuxCommands {

    static final String PERMISSION = TermuxContract.PERMISSION_RUN_COMMAND;
    static final String ALLOW_EXTERNAL_APPS = TermuxContract.ALLOW_EXTERNAL_APPS_COMMAND;

    private static final String TAG = "FreebuffSetup";
    private static final String HOME = TermuxContract.DEFAULT_HOME;
    private static final String STATE_DIR = HOME + "/.freebuff-setup";
    private static final String TTY_FILE = STATE_DIR + "/pty";

    private TermuxCommands() {
    }

    /**
     * Starts {@code command} in Termux and streams it to this app.
     *
     * @throws RuntimeException when Termux is missing, the permission was
     *         refused, or {@code allow-external-apps} is off; the caller shows
     *         the settings hint.
     */
    static void send(Context context, String command, int port, int controlPort,
            int columns, int rows) {
        Intent intent = TermuxCommand.builder(context)
                .script(TermuxContract.DEFAULT_BASH)
                .args("-lc", wrap(command, port, controlPort, columns, rows))
                .workdir(HOME)
                .runner("app-shell")
                .background(true)
                .label("freebuff")
                .description("Run the Freebuff TUI")
                .build()
                .build();
        context.startService(intent);
        Log.i(TAG, "started freebuff in Termux");
    }

    private static String wrap(String command, int port, int controlPort, int columns, int rows) {
        String quoted = "'" + command.replace("'", "'\\''") + "'";
        // The $ is escaped for the wrapping shell: this must reach the command
        // inside the pseudo terminal, where "$(tty)" finally names its device.
        String sized = "printf '%s' \\\"\\$(tty)\\\" > " + TTY_FILE + " 2>/dev/null; "
                + (columns > 0 && rows > 0
                        ? "stty cols " + columns + " rows " + rows + " 2>/dev/null; " : "");
        String run = "if command -v script >/dev/null 2>&1; then "
                + "TERM=xterm-256color script -q -f -e -c \"" + sized
                + "bash -lc " + quoted + "\" /dev/null; "
                + "else bash -lc " + quoted + "; fi";
        String open = "exec 3<>/dev/tcp/127.0.0.1/" + port + " 2>/dev/null || exec 3<>/dev/null; ";
        // stdbuf is not in a minimal Termux; unbuffered tee still streams, just
        // in larger chunks, so the fallback keeps output rather than dropping it.
        String tee = "if command -v stdbuf >/dev/null 2>&1; then "
                + "stdbuf -oL tee >(cat >&3); else tee >(cat >&3); fi";
        return "mkdir -p " + STATE_DIR + " 2>/dev/null; "
                + open
                + watch(controlPort)
                + "{ " + run + " ; } <&3 2>&1 | " + tee + "; "
                + "exit ${PIPESTATUS[0]}";
    }

    /**
     * A background reader that applies the app's grid size to the PTY.
     *
     * <p>{@code script} made the PTY, so its master descriptor is Termux's and
     * not this app's; a process on Termux's side can still {@code stty} the
     * slave. The loop reads {@code cols rows} lines from the control port; the
     * command writes its own {@code /dev/pts} name to {@link #TTY_FILE} once it
     * has one. The watcher is killed when the wrapper exits.
     */
    private static String watch(int controlPort) {
        if (controlPort <= 0) {
            return "";
        }
        return "exec 4<>/dev/tcp/127.0.0.1/" + controlPort + " 2>/dev/null; "
                + "( while IFS=' ' read -r wc wr <&4; do "
                + "p=$(cat " + TTY_FILE + " 2>/dev/null); "
                + "{ [ -n \"$p\" ] && [ -n \"$wr\" ]; } || continue; "
                + "stty -F \"$p\" cols \"$wc\" rows \"$wr\" 2>/dev/null "
                + "|| stty cols \"$wc\" rows \"$wr\" < \"$p\" 2>/dev/null; "
                + "done ) 2>/dev/null & "
                + "watch=$!; trap 'kill $watch 2>/dev/null' EXIT; ";
    }
}
