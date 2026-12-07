package io.github.mbanucu.freebuffnative;

import java.util.Arrays;
import java.util.List;

import io.github.mbanucu.termux.setup.SetupActivity;
import io.github.mbanucu.termux.setup.SetupAgent;
import io.github.mbanucu.termux.setup.SetupHostAction;

/**
 * The launcher activity.
 *
 * <p>The shared setup framework owns the navigation shell with its Overview,
 * Setup, Tools, Help and About destinations, the About/version block, the
 * contextual help, and the consent, run, result and uninstall screens, the
 * Termux preflight and the RUN_COMMAND transport. This app supplies its
 * branding, the Freebuff recipe in {@link FreebuffAgent}, and the one host
 * action the framework cannot know about: opening the Freebuff TUI in this
 * app's accessible terminal.
 */
public final class MainActivity extends SetupActivity {

    /** Stable id for the host action; the framework compares it exactly. */
    private static final String HOST_ACTION_OPEN_FREEBUFF = "open_freebuff";

    /** Stable id for the adb check and repair panel. */
    private static final String HOST_ACTION_CHECK_ADB = "check_adb";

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
        return Arrays.asList(
                SetupHostAction.of(
                        HOST_ACTION_OPEN_FREEBUFF,
                        getString(R.string.action_open_freebuff),
                        getString(R.string.action_open_freebuff_description),
                        () -> startActivity(
                                TerminalActivity.intent(this, FreebuffAgent.OPEN_COMMAND))),
                SetupHostAction.of(
                        HOST_ACTION_CHECK_ADB,
                        getString(R.string.action_check_adb),
                        getString(R.string.action_check_adb_description),
                        () -> AdbPanel.show(this)));
    }
}
