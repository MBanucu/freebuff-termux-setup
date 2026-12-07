package io.github.mbanucu.freebuffnative;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;

import java.security.KeyPair;

/**
 * The ADB panel: checks adb from inside the app and offers the repairs adb can
 * actually run.
 *
 * <p>The check connects to adbd over loopback and runs {@code id}. A first-time
 * key makes Android ask the user to allow this app for debugging, which is the
 * only interaction required. The panel then offers the two fixes that do not
 * need Termux to be opened by hand: setting {@code allow-external-apps} (where
 * root or a debuggable Termux allows it) and granting the RUN_COMMAND
 * permission.
 */
final class AdbPanel {

    private static final int PORT = 5555;

    /** Long enough to read and accept the first authorisation prompt. */
    private static final int TIMEOUT_MILLIS = 120_000;

    private final Activity activity;
    private final Handler main = new Handler(Looper.getMainLooper());
    private AlertDialog dialog;
    private KeyPair key;
    private AdbClient client;
    private boolean busy;

    private AdbPanel(Activity activity) {
        this.activity = activity;
    }

    /** Opens the panel and starts the check. */
    static void show(Activity activity) {
        new AdbPanel(activity).start();
    }

    private void start() {
        dialog = new AlertDialog.Builder(activity)
                .setTitle(R.string.adb_title)
                .setMessage(activity.getString(R.string.adb_checking, PORT))
                .setPositiveButton(R.string.adb_fix_external, null)
                .setNeutralButton(R.string.adb_grant, null)
                .setNegativeButton(R.string.adb_recheck, (d, w) -> check())
                .create();
        dialog.setOnDismissListener((d) -> closeClient());
        dialog.show();
        check();
    }

    private void check() {
        closeClient();
        setBusy(true, activity.getString(R.string.adb_checking, PORT));
        new Thread(() -> {
            try {
                key = AdbKey.load(activity);
                AdbClient connected = AdbClient.connect("127.0.0.1", PORT, key,
                        TIMEOUT_MILLIS);
                client = connected;
                String identity = connected.exec("id -un");
                String model = connected.exec("getprop ro.product.model");
                main.post(() -> ready(clientReport(model, identity)));
            } catch (Exception failed) {
                main.post(() -> show(failure(failed)));
            }
        }, "adb-check").start();
    }

    private String clientReport(String model, String identity) {
        return activity.getString(R.string.adb_connected,
                model == null || model.trim().isEmpty() ? "this device" : model.trim())
                + "\n\n" + identity.trim();
    }

    private String failure(Exception failed) {
        if (failed instanceof java.net.SocketTimeoutException) {
            return activity.getString(R.string.adb_authorize_timeout, PORT);
        }
        String message = failed.getMessage() == null ? failed.toString() : failed.getMessage();
        return activity.getString(R.string.adb_unreachable, PORT) + "\n\n" + message;
    }

    private void ready(String report) {
        readyButtonsAfterRepair();
        setBusy(false, report);
    }

    private void runRepair(Repair repair) {
        if (busy) {
            return;
        }
        setBusy(true, activity.getString(R.string.adb_working));
        new Thread(() -> {
            try {
                // The authorised session is reused: a fresh socket would make
                // adbd ask again for the key.
                AdbClient session = client;
                if (session == null) {
                    session = AdbClient.connect("127.0.0.1", PORT, key, TIMEOUT_MILLIS);
                    client = session;
                }
                String result = repair.run(session);
                main.post(() -> {
                    setBusy(false, result);
                    readyButtonsAfterRepair();
                });
            } catch (Exception failed) {
                main.post(() -> {
                    setBusy(false, failure(failed));
                    readyButtonsAfterRepair();
                });
            }
        }, "adb-repair").start();
    }

    private void readyButtonsAfterRepair() {
        dialog.setButton(DialogInterface.BUTTON_POSITIVE,
                activity.getString(R.string.adb_fix_external), (d, w) -> runRepair(
                        client -> AdbRepair.allowExternalApps(client)));
        dialog.setButton(DialogInterface.BUTTON_NEUTRAL,
                activity.getString(R.string.adb_grant), (d, w) -> runRepair(
                        client -> AdbRepair.grantRunCommand(client, activity)));
    }

    private void setBusy(boolean value, String message) {
        busy = value;
        dialog.setMessage(message);
        Button positive = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
        Button neutral = dialog.getButton(DialogInterface.BUTTON_NEUTRAL);
        if (positive != null) {
            positive.setEnabled(!value);
        }
        if (neutral != null) {
            neutral.setEnabled(!value);
        }
    }

    private void show(String message) {
        setBusy(false, message);
    }

    private void closeClient() {
        if (client != null) {
            client.close();
            client = null;
        }
    }

    /** One repair, run over a fresh connection. */
    private interface Repair {
        String run(AdbClient client) throws Exception;
    }
}
