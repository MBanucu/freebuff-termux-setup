package io.github.mbanucu.freebuffnative;

import android.os.Handler;
import android.os.Looper;

import java.util.Collections;
import java.util.List;

import io.github.mbanucu.termux.setup.SetupActivity;
import io.github.mbanucu.termux.setup.SetupAgent;
import io.github.mbanucu.termux.setup.SetupHostAction;
import io.github.mbanucu.termux.setup.SetupHostCheck;
import io.github.mbanucu.termux.setup.TermuxPreflight;

/**
 * The launcher activity.
 *
 * <p>The shared setup framework owns the navigation shell with its Overview,
 * Setup, Tools, Help and About destinations, the About/version block, the
 * contextual help, and the consent, run, result and uninstall screens, the
 * Termux preflight and the RUN_COMMAND transport. This app supplies its
 * branding, the Freebuff recipe in {@link FreebuffAgent}, the one host action
 * the framework cannot know about (opening the Freebuff TUI in this app's
 * accessible terminal), and the adb readiness check that repairs the Termux
 * settings the preflight cannot.
 */
public final class MainActivity extends SetupActivity {

    /** Stable id for the host action; the framework compares it exactly. */
    private static final String HOST_ACTION_OPEN_FREEBUFF = "open_freebuff";

    /** How long to wait between the checks that follow a repair. */
    private static final long SETTLE_INTERVAL_MILLIS = 2_500;

    /** How many times to re-run the check before leaving it to the next launch. */
    private static final int SETTLE_ATTEMPTS = 5;

    private final Handler settleHandler = new Handler(Looper.getMainLooper());
    private AdbReadiness adb;

    @Override
    protected SetupAgent agent() {
        return new FreebuffAgent();
    }

    /**
     * Adds "Open freebuff" to Overview and the menu's "App actions".
     *
     * <p>The framework's own open action only brings Termux to the front. The
     * TUI is much easier to use with this app's terminal: hardware-style keys in
     * the footer, a Paste button that also handles screenshots, and the
     * terminal's accessibility rows, while the program itself keeps running in
     * Termux.
     */
    @Override
    protected List<SetupHostAction> hostActions() {
        return Collections.singletonList(
                SetupHostAction.of(
                        HOST_ACTION_OPEN_FREEBUFF,
                        getString(R.string.action_open_freebuff),
                        getString(R.string.action_open_freebuff_description),
                        () -> startActivity(
                                TerminalActivity.intent(this, FreebuffAgent.OPEN_COMMAND))));
    }

    /**
     * Adds the adb check to the Termux readiness card.
     *
     * <p>adb is how this app can repair Termux's private settings without the
     * user typing in Termux, so the check sits with the readiness checks it
     * repairs: a row in the same card, and its own tile on the readiness
     * details page while a session is still needed. Nothing connects until the
     * user presses {@code Connect adb}, so opening the app never raises the
     * device's debugging prompt.
     */
    @Override
    protected List<SetupHostCheck> hostChecks() {
        return Collections.singletonList(adbReadiness().check());
    }

    /**
     * Puts each adb repair in the tile of the Termux check it settles.
     *
     * <p>The adb write of allow-external-apps is the alternative to pasting the
     * command into Termux, and the adb grant skips the system dialog and the app
     * restart, so both sit with the check they settle instead of in the ADB
     * check's own tile.
     */
    @Override
    protected List<SetupHostAction> checkActions(TermuxPreflight.Result result) {
        if (result.state() == TermuxPreflight.State.OK) {
            // Nothing to fix, so adb has nothing to offer here.
            return Collections.emptyList();
        }
        SetupHostAction repair;
        switch (result.check()) {
            case ALLOW_EXTERNAL_APPS:
                repair = adbReadiness().fixExternalAppsAction();
                break;
            case RUN_COMMAND_PERMISSION:
                repair = adbReadiness().grantAction();
                break;
            default:
                return Collections.emptyList();
        }
        return repair == null
                ? Collections.<SetupHostAction>emptyList()
                : Collections.singletonList(repair);
    }

    /**
     * Reconnects adb silently once the device has authorised this app.
     *
     * <p>The first session still waits for the button and its prompt; later ones
     * need neither, because the device already holds this app's adb key.
     */
    @Override
    protected void onStart() {
        super.onStart();
        adbReadiness().connectIfAuthorized();
    }

    /**
     * Re-checks Termux until it stops refusing, after a repair.
     *
     * <p>The repair restarts Termux, and RUN_COMMAND is refused for a moment
     * while that process comes back, so a single check can land too early. The
     * loop stops as soon as the readiness card says commands can run, and gives
     * up after a few tries rather than checking forever.
     */
    private void settleReadiness() {
        checkTermuxNow();
        settleReadiness(SETTLE_ATTEMPTS);
    }

    private void settleReadiness(int attemptsLeft) {
        if (attemptsLeft <= 0) {
            return;
        }
        settleHandler.postDelayed(() -> {
            if (termuxReady()) {
                return;
            }
            checkTermuxNow();
            settleReadiness(attemptsLeft - 1);
        }, SETTLE_INTERVAL_MILLIS);
    }

    private AdbReadiness adbReadiness() {
        if (adb == null) {
            adb = new AdbReadiness(this, this::refreshHostChecks, this::settleReadiness);
        }
        return adb;
    }

    @Override
    protected void onDestroy() {
        if (adb != null) {
            adb.close();
        }
        super.onDestroy();
    }
}
