package io.github.mbanucu.freebuffnative;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import java.security.KeyPair;
import java.util.Collections;
import java.util.List;

import io.github.mbanucu.termux.setup.SetupHostAction;
import io.github.mbanucu.termux.setup.SetupHostCheck;

/**
 * The ADB check, drawn as one row of the Termux readiness card.
 *
 * <p>adb over loopback can do two repairs the card's Termux commands cannot:
 * it can write {@code allow-external-apps} into Termux's private home, and it
 * can grant this app RUN_COMMAND without a Settings detour. The check keeps the
 * last result and asks the activity to rebuild the card after every step, so
 * the row always shows what the last command left behind.
 *
 * <p>The authorised session is reused between actions: a fresh socket would
 * make adbd ask again for the key.
 */
final class AdbReadiness {

    private static final String ID = "adb";
    private static final int PORT = 5555;

    /** Where a successful authorisation is remembered across launches. */
    private static final String PREFS = "adb";
    private static final String KEY_AUTHORIZED = "authorized";

    /** Long enough to read and accept the first authorisation prompt. */
    private static final int TIMEOUT_MILLIS = 120_000;

    /** How often the window focus is checked while a prompt may be up. */
    private static final int PROMPT_POLL_MILLIS = 400;

    /** How long an approval needs to reach us once the dialog has closed. */
    private static final int APPROVAL_GRACE_MILLIS = 2_500;

    /** How long a repaired Termux needs before it can run a command again. */
    private static final int SETTLE_DELAY_MILLIS = 1_500;

    private final Activity activity;
    private final Runnable refresh;
    private final Runnable settle;
    private final Handler main = new Handler(Looper.getMainLooper());

    private KeyPair key;
    private AdbClient client;
    private boolean busy;
    // Set when the authorisation dialog closed without letting us in.
    private volatile boolean declined;
    private boolean watchingPrompt;
    private boolean promptShown;
    // True once a connection to adbd succeeded and no later attempt failed.
    private boolean adbReachable;
    private SetupHostCheck.State state = SetupHostCheck.State.UNKNOWN;
    private String detail;

    /**
     * @param activity the activity that owns the card
     * @param refresh rebuilds the readiness card; usually
     *     {@code SetupActivity#refreshHostChecks()}
     */
    AdbReadiness(Activity activity, Runnable refresh, Runnable settle) {
        this.activity = activity;
        this.settle = settle;
        this.refresh = refresh;
    }

    /**
     * The readiness row, and the card that carries the connect button.
     *
     * <p>Nothing touches the adb port until the user asks: the row starts out
     * as "not connected" and the ADB card under the readiness card on the
     * Overview offers {@code Connect adb}. Opening the app therefore never
     * raises the device's "Allow USB debugging?" prompt.
     */
    SetupHostCheck check() {
        return new SetupHostCheck(ID, activity.getString(R.string.adb_title), state,
                detail(), Collections.singletonList(connectAction()));
    }

    /** Starts the connection, and only when it is pressed. */
    private SetupHostAction connectAction() {
        return SetupHostAction.of("adb-connect",
                activity.getString(R.string.adb_connect),
                activity.getString(R.string.adb_connect_description),
                this::connect)
                .enabledWhen(ignored -> !busy);
    }

    /** Releases the socket the last check opened. */
    void close() {
        closeClient();
    }

    private String detail() {
        return detail == null ? activity.getString(R.string.adb_not_checked) : detail;
    }

    /**
     * The repair that belongs in the allow-external-apps check's own tile.
     *
     * <p>adb can write Termux's private properties file where a Termux command
     * cannot run yet, so the alternative to pasting the command lives with the
     * check it settles rather than under the connect button. It is offered only
     * once a session has reached adbd, because without a port it cannot repair
     * anything.
     *
     * @return the action, or {@code null} when adb is not reachable
     */
    SetupHostAction fixExternalAppsAction() {
        if (!adbReachable) {
            return null;
        }
        return SetupHostAction.of("adb-fix-external",
                activity.getString(R.string.adb_fix_external),
                activity.getString(R.string.adb_fix_external_description),
                this::fixExternalApps)
                .enabledWhen(ignored -> !busy);
    }

    /**
     * The grant that belongs in the RUN_COMMAND permission check's tile.
     *
     * <p>It grants over adb instead of through the system dialog, so it sits
     * with the check it settles. It is offered only while it can do something:
     * once a check has reached adbd and the permission is still missing. With
     * no reachable adb port, or nothing left to fix, the tile shows no adb
     * action at all.
     *
     * @return the action, or {@code null} when adb cannot grant right now
     */
    SetupHostAction grantAction() {
        if (!adbReachable || AdbRepair.hasRunCommandPermission(activity)) {
            return null;
        }
        return SetupHostAction.of("adb-grant",
                activity.getString(R.string.adb_grant),
                activity.getString(R.string.adb_grant_description),
                this::grant)
                .enabledWhen(ignored -> !busy);
    }

    private void connect() {
        if (busy) {
            return;
        }
        closeClient();
        publish(SetupHostCheck.State.UNKNOWN, activity.getString(R.string.adb_checking, PORT));
        watchPrompt();
        new Thread(() -> {
            try {
                key = AdbKey.load(activity);
                AdbClient connected = AdbClient.connect("127.0.0.1", PORT, key,
                        TIMEOUT_MILLIS);
                client = connected;
                adbReachable = true;
                rememberAuthorized(true);
                String identity = connected.exec("id -un");
                String model = connected.exec("getprop ro.product.model");
                finish(SetupHostCheck.State.OK, report(model, identity), false);
            } catch (Exception failed) {
                closeClient();
                adbReachable = false;
                if (failed instanceof AdbClient.NotAuthorizedException) {
                    rememberAuthorized(false);
                }
                if (declined) {
                    return;
                }
                finish(SetupHostCheck.State.ATTENTION, failure(failed), false);
            }
        }, "adb-check").start();
    }

    /**
     * Connects on launch, but only once the device has authorised this app.
     *
     * <p>The first session always waits for the button, because nothing can tell
     * in advance whether adbd would raise its prompt. Afterwards the device holds
     * this app's key, so a connection needs no dialog and the user should not have
     * to press the button on every launch. A refusal clears the memory, so a
     * revoked authorisation goes back to the button and its prompt.
     */
    void connectIfAuthorized() {
        if (client != null || busy || !authorized()) {
            return;
        }
        connect();
    }

    private boolean authorized() {
        return activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTHORIZED, false);
    }

    private void rememberAuthorized(boolean authorized) {
        activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_AUTHORIZED, authorized)
                .apply();
    }

    private String report(String model, String identity) {
        return activity.getString(R.string.adb_connected,
                model == null || model.trim().isEmpty() ? "this device" : model.trim())
                + "\n\n" + identity.trim();
    }

    /**
     * Watches the authorisation dialog by its effect on the window focus.
     *
     * <p>adbd says nothing when “Allow USB debugging?” is dismissed: the
     * socket stays open and silent, so waiting for a reply costs the whole
     * timeout. The dialog is another activity, so our window loses focus while
     * it is up and gets it back when it closes; an approval then arrives as a
     * CNXN within a moment, while a dismissal leaves the socket quiet.
     */
    private void watchPrompt() {
        declined = false;
        promptShown = false;
        watchingPrompt = true;
        main.removeCallbacks(promptWatch);
        main.postDelayed(promptWatch, PROMPT_POLL_MILLIS);
    }

    private final Runnable promptWatch = new Runnable() {
        @Override
        public void run() {
            if (!watchingPrompt || !busy) {
                watchingPrompt = false;
                return;
            }
            if (!activity.hasWindowFocus()) {
                promptShown = true;
                main.postDelayed(this, PROMPT_POLL_MILLIS);
                return;
            }
            if (!promptShown) {
                main.postDelayed(this, PROMPT_POLL_MILLIS);
                return;
            }
            watchingPrompt = false;
            main.postDelayed(AdbReadiness.this::afterPromptClosed, APPROVAL_GRACE_MILLIS);
        }
    };

    /** Runs once the dialog has closed; an approval has connected by then. */
    private void afterPromptClosed() {
        if (!busy || client != null) {
            return;
        }
        declined = true;
        closeClient();
        rememberAuthorized(false);
        finish(SetupHostCheck.State.ATTENTION,
                activity.getString(R.string.adb_authorize_declined), false);
    }

    private String failure(Exception failed) {
        if (failed instanceof AdbClient.NotAuthorizedException) {
            return activity.getString(R.string.adb_authorize_declined);
        }
        if (failed instanceof java.net.SocketTimeoutException) {
            return activity.getString(R.string.adb_authorize_timeout, PORT);
        }
        String message = failed.getMessage() == null ? failed.toString() : failed.getMessage();
        return activity.getString(R.string.adb_unreachable, PORT) + "\n\n" + message;
    }

    private void fixExternalApps() {
        runRepair(client -> AdbRepair.allowExternalApps(client));
    }

    private void grant() {
        if (AdbRepair.hasRunCommandPermission(activity)) {
            return;
        }
        // pm grant on our own package makes Android kill the process, so say
        // why the card is about to disappear.
        Toast.makeText(activity, R.string.adb_grant_restart, Toast.LENGTH_LONG).show();
        runRepair(client -> AdbRepair.grantRunCommand(client, activity));
    }

    /**
     * Runs one repair over the authorised session.
     *
     * <p>The result is toasted as well as written to the card: restarting
     * Termux to apply {@code allow-external-apps} tears this window down on
     * some devices, and a toast outlives that.
     */
    private void runRepair(Repair repair) {
        if (busy) {
            return;
        }
        publish(SetupHostCheck.State.UNKNOWN, activity.getString(R.string.adb_working));
        if (client == null) {
            watchPrompt();
        }
        new Thread(() -> {
            try {
                AdbClient session = client;
                if (session == null) {
                    key = AdbKey.load(activity);
                    session = AdbClient.connect("127.0.0.1", PORT, key, TIMEOUT_MILLIS);
                    client = session;
                    adbReachable = true;
                }
                String result = repair.run(session);
                finish(SetupHostCheck.State.OK, result, true);
                // The repair changed what Termux accepts, so settle the readiness
                // card with a real command instead of waiting for the next launch.
                // The beat lets the restarted Termux come back up first.
                main.postDelayed(settle, SETTLE_DELAY_MILLIS);
            } catch (Exception failed) {
                closeClient();
                adbReachable = false;
                if (declined) {
                    return;
                }
                finish(SetupHostCheck.State.ATTENTION, failure(failed), true);
            }
        }, "adb-repair").start();
    }

    /** Marks the check busy and shows the step that is running. */
    private void publish(SetupHostCheck.State next, String message) {
        state = next;
        detail = message;
        busy = true;
        refreshNow();
    }

    /** Records the result and clears the busy flag. */
    private void finish(SetupHostCheck.State next, String message, boolean toast) {
        main.post(() -> {
            state = next;
            detail = message;
            busy = false;
            if (toast) {
                Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
            }
            refreshNow();
        });
    }

    private void refreshNow() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            refresh.run();
        } else {
            main.post(refresh);
        }
    }

    private void closeClient() {
        if (client != null) {
            client.close();
            client = null;
        }
    }

    /** One repair, run over the authorised session. */
    private interface Repair {
        String run(AdbClient client) throws Exception;
    }
}
