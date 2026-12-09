package io.github.mbanucu.freebuffnative;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.os.SystemClock;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.By;
import androidx.test.uiautomator.BySelector;
import androidx.test.uiautomator.UiDevice;
import androidx.test.uiautomator.UiObject2;
import androidx.test.uiautomator.Until;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

/**
 * The setup flow as one continuous take, for the {@code setup-recording} MP4.
 *
 * <p>This is not a coverage test: the suite already drives every page, and its
 * methods each start from their own state. What was missing was a recording of
 * the one thing a new user does - open the app, install the agent, see it
 * verified - without the other pages, restarts or test harness gestures in
 * between. Each step is held on screen long enough to read, and the install
 * itself is the real one: the app sends the recipe's command to Termux and its
 * output streams into the run page while the recording is rolling.
 *
 * <p>The job that runs this starts from a clean state, so the Overview card
 * must say the agent is not installed. The assertion is deliberate: a recording
 * that silently shows a reinstall under an "install" story is worse than a red
 * job. The device is left with freebuff installed afterwards, which is what the
 * recording ends on.
 */
@RunWith(AndroidJUnit4.class)
public final class SetupRecordingTest {

    private static final String PACKAGE = "io.github.mbanucu.freebuffnative";
    private static final String PERMISSION = "com.termux.permission.RUN_COMMAND";
    private static final String FRAMEWORK = PACKAGE + ":id/";
    private static final long SHORT = 10_000;
    private static final long LONG = 120_000;
    /** The real install downloads about 540 MB; the app is not the slow part. */
    private static final long INSTALL = 900_000;
    private static final String READY = "Ready";
    private static final String INSTALLED = "Installed";
    private static final String NOT_INSTALLED = "Not installed";

    private UiDevice device;

    @Rule
    public final ScreenstreamRule screenstream = new ScreenstreamRule();

    @Before
    public void openApp() throws Exception {
        device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        device.executeShellCommand("pm grant " + PACKAGE + " " + PERMISSION);
        device.executeShellCommand("am start -W --activity-clear-task -n "
                + PACKAGE + "/.MainActivity");
        assertTrue("the app starts on the Overview page",
                device.wait(Until.hasObject(By.res(FRAMEWORK + "setup_page_title")
                        .text("Overview")), 20_000));
        assertTrue("the shell shows the readiness summary",
                device.wait(Until.hasObject(By.res(FRAMEWORK + "setup_readiness")),
                        20_000));

        // The app runs the recipe's check by itself when it opens. The recording
        // starts from that answer, so a job that did not remove the agent must
        // fail here instead of recording a reinstall.
        awaitAgentState(NOT_INSTALLED);
        if (device.hasObject(tileState("setup_status", INSTALLED))) {
            fail("the agent is already installed; the recording job must start "
                    + "from a clean state (see .github/workflows/setup-recording.yml)");
        }
        assertNotNull("the readiness summary reports Termux ready",
                device.findObject(tileState("setup_readiness", READY)));
        screenstream.markTest();
    }

    /**
     * Records the setup in the order a first-time user meets it.
     *
     * <p>The holds are not filler: a still frame of the consent or the result is
     * the part a viewer has to read, and the terminal is the only place the real
     * download is visible.
     */
    @Test
    public void setupFromOverviewToVerified() throws Exception {
        hold(4_000);

        // The readiness page: Termux, the permission and allow-external-apps.
        Navigation.open(device, "setup_menu_setup", "Setup");
        assertNotNull("the full readiness card",
                Scrolling.find(device, By.res(FRAMEWORK + "setup_preflight")));
        hold(4_000);

        // Install: what is downloaded, from where, and the exact command.
        Scrolling.click(device, By.res(FRAMEWORK + "setup_install"));
        assertTrue("the consent page opens",
                device.wait(Until.hasObject(By.textContains("Download about 540 MB?")),
                        SHORT));
        hold(8_000);

        // Start: the app stays in front and streams Termux's output.
        Scrolling.click(device, By.res(FRAMEWORK + "setup_primary"));
        // The terminal is a custom view with virtual accessibility children, so
        // its own id is not a node UI Automator can find; the run page's
        // subtitle is. The output itself is what the recording shows.
        assertTrue("the run page streams the command",
                device.wait(Until.hasObject(
                        By.textContains("Running in Termux")), SHORT));
        hold(3_000);

        // The real install. The terminal keeps changing until it exits.
        assertTrue("the install finishes successfully",
                device.wait(Until.hasObject(By.text("Finished successfully.")),
                        INSTALL));
        hold(5_000);

        // Verify: the read-only check reports the installed version.
        Scrolling.click(device, By.res(FRAMEWORK + "setup_check"));
        assertTrue("the check reports the installed agent",
                device.wait(Until.hasObject(By.text(INSTALLED)), LONG));
        assertTrue("the result carries the version",
                device.wait(Until.hasObject(By.textStartsWith("Version:")), SHORT));
        hold(6_000);

        // Back to where a user would start: the Overview now says installed.
        device.pressBack();
        assertTrue("Back returns to the Setup page",
                device.wait(Until.hasObject(By.res(FRAMEWORK + "setup_page_title")
                        .text("Setup")), SHORT));
        Navigation.open(device, "setup_menu_overview", "Overview");
        assertTrue("the Overview reports the installed agent",
                device.wait(Until.hasObject(tileState("setup_status", INSTALLED)),
                        LONG));
        hold(4_000);
    }

    /**
     * Waits for the background check to settle on a state.
     *
     * <p>The check starts with the app, so before it answers the card's mark has
     * no state at all. Waiting for either state first would hide a reinstall.
     */
    private void awaitAgentState(String wanted) {
        BySelector wantedMark = tileState("setup_status", wanted);
        BySelector other = wanted.equals(INSTALLED)
                ? tileState("setup_status", NOT_INSTALLED)
                : tileState("setup_status", INSTALLED);
        long deadline = SystemClock.uptimeMillis() + LONG;
        while (SystemClock.uptimeMillis() < deadline) {
            if (device.hasObject(wantedMark)) {
                return;
            }
            if (device.hasObject(other)) {
                return;
            }
            SystemClock.sleep(200);
        }
        fail("the app never reported the agent state (wanted \"" + wanted + "\")");
    }

    /** Keeps a state on screen long enough for the MP4. */
    private void hold(long millis) throws Exception {
        SystemClock.sleep(millis);
        device.waitForIdle(1_000);
    }

    /** A card whose tile mark reports the state as its content description. */
    private static BySelector tileState(String id, String state) {
        return By.res(FRAMEWORK + id).hasDescendant(By.desc(state));
    }
}
