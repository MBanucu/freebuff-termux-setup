package io.github.mbanucu.freebuffnative;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import io.github.mbanucu.terminal.TerminalExtraKeys;
import io.github.mbanucu.terminal.TerminalView;
import io.github.mbanucu.terminal.TerminalWithExtraKeys;

/**
 * Runs the Freebuff TUI inside Termux and shows it in the accessible terminal.
 *
 * <p>The program runs on Termux's side, where the installer put it, under the
 * pseudo terminal {@code script} creates. Its output reaches this page through
 * a loopback socket, and typing goes back the same way, so the page is a thin
 * window onto the real session: the TUI, its colours, its box drawing and its
 * screen-reader rows are all the program's own.
 *
 * <p>The clipboard bridge this app used to carry is gone. A pasted image is now
 * a file: the terminal's Paste button saves it under Download/freebuff (or the
 * app's shared files on older releases) and pastes the path, which is how
 * Freebuff attaches an image. Text pastes directly.
 */
public final class TerminalActivity extends Activity {

    private static final String EXTRA_COMMAND = "io.github.mbanucu.freebuffnative.COMMAND";

    private final LiveStream live = new LiveStream();
    private volatile ControlPort control;

    private TerminalView terminal;
    /** The two-row key grid; typed input goes through it for Ctrl and Alt. */
    private TerminalExtraKeys extraKeys;
    private int columns = 80;
    private int rows = 24;
    private boolean started;

    /** Opens the terminal on {@code command}, for example the agent's opener. */
    public static Intent intent(Context context, String command) {
        return new Intent(context, TerminalActivity.class)
                .putExtra(EXTRA_COMMAND, command);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle(R.string.terminal_title);

        String command = getIntent().getStringExtra(EXTRA_COMMAND);
        if (command == null || command.isEmpty()) {
            command = FreebuffAgent.OPEN_COMMAND;
        }
        final String openCommand = command;
        setContentView(buildContent());

        terminal.setListener(line -> send(line + "\r"));
        terminal.setRawInput(this::typedInput);
        // The keys go straight to the program: there is no local typing line for
        // the terminal to keep a row for, and the row it would reserve is the
        // gap above the grid. The sample page sets this too, so both pages show
        // the same number of rows on the same screen.
        terminal.setDirectInput(true);
        terminal.setReplySink(this::send);
        terminal.setImageStore(new TermuxImageStore(this));
        terminal.setHistoryLimit(5000);
        terminal.setAnnounceOutput(true);
        terminal.setSizeListener((cols, newRows) -> {
            columns = cols;
            rows = newRows;
            if (!started) {
                start(openCommand);
            } else if (control != null) {
                control.resize(cols, newRows);
            }
        });
        // A layout pass normally announces the grid first; this is the fallback
        // for a device that never reports one, so the button on the Overview
        // page always starts something.
        terminal.postDelayed(() -> start(openCommand), 500);
        terminal.requestFocus();
    }

    private View buildContent() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF101418);

        // No header bar: the terminal is the page, and the system Back gesture
        // is the way out. The library's pane owns how the grid sits under the
        // terminal, so this page and the library's own pages look the same.
        TerminalWithExtraKeys pane = new TerminalWithExtraKeys(this);
        terminal = pane.getTerminal();
        extraKeys = pane.getKeys();
        extraKeys.setListener(this::send);
        extraKeys.setPasteAction(getString(R.string.key_paste_description), () -> {
            if (!terminal.pasteFromClipboard()) {
                Toast.makeText(this, R.string.terminal_paste_empty,
                        Toast.LENGTH_SHORT).show();
            }
        });
        extraKeys.setCopyAction(getString(R.string.key_copy_description),
                this::copyScreen);
        extraKeys.setKeyboardAction(getString(R.string.key_keyboard_description),
                this::toggleKeyboard);
        root.addView(pane, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1));

        if (Build.VERSION.SDK_INT >= 30) {
            applyEdgeToEdge(root);
        } else {
            root.setFitsSystemWindows(true);
        }
        return root;
    }

    /**
     * Keeps the grid clear of the status bar, navigation bar and keyboard.
     *
     * <p>Android 15 draws a target-35 app edge to edge, so the window no longer
     * insets the content by itself. The IME inset grows when the keyboard
     * opens, which shrinks the grid and, through the size listener, the PTY.
     */
    @android.annotation.TargetApi(30)
    private void applyEdgeToEdge(View root) {
        getWindow().setDecorFitsSystemWindows(false);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
            Insets ime = insets.getInsets(WindowInsets.Type.ime());
            view.setPadding(0, bars.top, 0, Math.max(bars.bottom, ime.bottom));
            return insets;
        });
    }

    /**
     * Sends what was typed, with an armed Ctrl or Alt applied to that one key.
     *
     * <p>The keyboard and the grid share this path, so Ctrl then c on the
     * keyboard is the interrupt the old CTRL+C key sent, and Alt prefixes the
     * next character with an escape.
     */
    private void typedInput(String typed) {
        send(extraKeys == null ? typed : extraKeys.applyModifiers(typed));
    }

    /** Copies the screen, the grid's copy key. */
    private void copyScreen() {
        ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (clipboard != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText(
                    getString(R.string.terminal_title), terminal.screenText()));
        }
    }

    /**
     * Shows the keyboard, or hides it when it is already up.
     *
     * <p>The page opens with the terminal focused and no keyboard, so focus
     * alone would make the first press do nothing: the key asks whether the IME
     * is visible.
     */
    private void toggleKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm == null) {
            return;
        }
        if (isImeVisible()) {
            imm.hideSoftInputFromWindow(terminal.getWindowToken(), 0);
            terminal.clearFocus();
        } else {
            showKeyboard();
        }
    }

    private boolean isImeVisible() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsets insets = getWindow().getDecorView().getRootWindowInsets();
            return insets != null && insets.isVisible(WindowInsets.Type.ime());
        }
        return terminal.hasFocus();
    }

    private void showKeyboard() {
        terminal.requestFocus();
        getWindow().getDecorView().postDelayed(() -> {
            InputMethodManager imm =
                    (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.showSoftInput(terminal, InputMethodManager.SHOW_IMPLICIT);
            }
        }, 50);
    }

    /**
     * Opens the loopback sockets and hands one command to Termux.
     *
     * <p>The command needs both ports before it starts: it connects back to
     * them as its first step, and a port opened afterwards would be a dead
     * connection the program never retries. Both are therefore listening here,
     * before {@link TermuxCommands#send}.
     */
    private void start(String command) {
        if (started) {
            return;
        }
        started = true;
        final int startColumns = columns;
        final int startRows = rows;
        live.setOnClosed(() -> runOnUiThread(() -> {
            if (terminal != null && !isFinishing()) {
                terminal.feed("\r\n[" + getString(R.string.terminal_exited) + "]\r\n");
            }
        }));
        // Binding a socket is network I/O too, and StrictMode is fatal for it on
        // the UI thread. Everything up to handing the command over runs here.
        new Thread(() -> {
            try {
                int port = live.open(this::feed);
                ControlPort opened = new ControlPort();
                control = opened;
                TermuxCommands.send(this, command, port, opened.port(),
                        startColumns, startRows);
            } catch (IOException | RuntimeException failed) {
                started = false;
                runOnUiThread(() -> showStartFailure(failed));
            }
        }, "freebuff-start").start();
    }

    private void showStartFailure(Exception failed) {
        String detail = failed.getMessage() == null ? failed.toString() : failed.getMessage();
        String message = getString(R.string.terminal_start_failed_message, detail);
        if (terminal != null) {
            terminal.feed("\r\n" + message + "\r\n");
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.terminal_start_failed_title)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private void feed(String text) {
        runOnUiThread(() -> {
            if (terminal != null && !isFinishing()) {
                terminal.feed(text);
            }
        });
    }

    private void send(String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        live.send(text.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    protected void onDestroy() {
        live.close();
        if (control != null) {
            control.close();
        }
        super.onDestroy();
    }

}
