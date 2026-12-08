package org.remast.baralga.gui;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.TimerTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.remast.baralga.gui.model.PresentationModel;
import org.remast.baralga.gui.settings.UserSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Periodically checks whether the user is inactive (e.g. away from the
 * computer) and pauses the running activity while the inactivity lasts.
 *
 * The pause is realized by shifting the start time of the activity forward
 * once the user becomes active again, so the inactive period is not tracked.
 *
 * The system idle time is queried via the freedesktop ScreenSaver D-Bus
 * interface which is supported by KDE Plasma and other modern desktop
 * environments on Linux. On platforms where the idle time cannot be
 * determined the monitor does nothing.
 */
public class InactivityMonitor extends TimerTask {

    /** The logger. */
    private static final Logger log = LoggerFactory.getLogger(InactivityMonitor.class);

    /** How often the system idle time is polled (in millis). */
    private static final long POLL_INTERVAL_MILLIS = 30L * 1000;

    /** The model. */
    private final PresentationModel model;

    /** Timestamp (in millis) when the current inactivity period started. */
    private long inactivityStart = -1L;

    /** The command used to query the idle time, or <code>null</code> if none worked yet. */
    private String[] idleTimeCommand;

    /** Sentinel for <code>idleTimeCommand</code> meaning the Wayland helper is used. */
    private static final String[] USE_WAYLAND_HELPER = new String[0];

    /** Whether querying the idle time is supported on this system. */
    private boolean idleTimeSupported = true;

    /** The helper process reporting idle state via ext_idle_notifier_v1. */
    private Process idleHelper;

    /** Epoch millis when the current inactivity period started, -1 if active/unknown. */
    private volatile long idleHelperIdleSince = -1L;

    /** Whether the helper reported its first state event. */
    private volatile boolean idleHelperGotEvent;

    /** Whether starting the helper failed permanently. */
    private boolean idleHelperFailed;

    private static final Pattern NUMBER_PATTERN = Pattern.compile("\\d+");

    public InactivityMonitor(final PresentationModel model) {
        this.model = model;
    }

    /**
     * The polling interval of this monitor in milliseconds.
     * @return the poll interval in milliseconds
     */
    public static long getPollIntervalMillis() {
        return POLL_INTERVAL_MILLIS;
    }

    @Override
    public void run() {
        try {
            check();
        } catch (Exception e) {
            log.error(e.getLocalizedMessage(), e);
        }
    }

    private void check() {
        final UserSettings settings = UserSettings.instance();

        // Reset state if tracking is disabled or no activity is running.
        if (!settings.isUserActivityTrackingEnabled() || !model.isActive()) {
            inactivityStart = -1L;
            return;
        }

        final long idleMillis = getSystemIdleTimeMillis();
        if (idleMillis < 0L) {
            return;
        }

        final long threshold = settings.getInactivityThreshold();
        final long now = System.currentTimeMillis();

        if (inactivityStart < 0L) {
            if (idleMillis > threshold) {
                // The user has been inactive for longer than the threshold.
                // The inactivity started approximately idleMillis ago.
                inactivityStart = now - idleMillis;
                log.info("User inactive for {} ms, pausing activity tracking.", idleMillis);
            }
        } else if (idleMillis <= threshold) {
            // The user is active again: exclude the whole inactivity period.
            final long pausedMillis = now - inactivityStart;
            inactivityStart = -1L;

            if (pausedMillis > 0L) {
                log.info("User active again after {} ms of inactivity, resuming activity tracking.", pausedMillis);
                model.shiftStartForward(pausedMillis);
            }
        }
    }

    /**
     * Determines how long the user has been inactive in milliseconds.
     * @return the idle time in milliseconds or <code>-1</code> if it cannot
     *         be determined on this system
     */
    private long getSystemIdleTimeMillis() {
        if (!idleTimeSupported) {
            return -1L;
        }

        if (idleTimeCommand == USE_WAYLAND_HELPER) {
            return getIdleTimeViaHelper();
        }

        if (idleTimeCommand == null) {
            idleTimeCommand = detectIdleTimeCommand();
            if (idleTimeCommand == null) {
                idleTimeCommand = USE_WAYLAND_HELPER;
                return getIdleTimeViaHelper();
            }
        }

        final String output = runCommand(idleTimeCommand);
        if (output == null) {
            // The cached command failed, try to detect again next time.
            idleTimeCommand = null;
            return -1L;
        }

        return parseIdleTime(output);
    }

    /**
     * Determines the idle time using the bundled Wayland helper which reports
     * idle state through the ext_idle_notifier_v1 protocol. This is needed on
     * compositors (e.g. KDE Plasma on Wayland) where the freedesktop
     * GetSessionIdleTime call is not implemented.
     * @return the idle time in milliseconds or <code>-1</code> if unknown
     */
    private long getIdleTimeViaHelper() {
        if (idleHelperFailed) {
            return -1L;
        }

        if (idleHelper == null || !idleHelper.isAlive()) {
            if (!startIdleHelper()) {
                idleHelperFailed = true;
                log.warn("Cannot determine user idle time on this system. User activity tracking is disabled.");
                return -1L;
            }
        }

        if (!idleHelperGotEvent) {
            // Wait for the first state event from the helper.
            return -1L;
        }

        final long idleSince = idleHelperIdleSince;
        return idleSince < 0L ? 0L : System.currentTimeMillis() - idleSince;
    }

    /**
     * Extracts the bundled helper binary to a temporary file and starts it.
     * @return <code>true</code> if the helper was started successfully
     */
    private boolean startIdleHelper() {
        try {
            final Path exe = Files.createTempFile("baralga-idle-helper", "");
            exe.toFile().deleteOnExit();

            try (InputStream in = InactivityMonitor.class.getResourceAsStream("/native/baralga-idle-helper")) {
                if (in == null) {
                    return false;
                }
                Files.copy(in, exe, StandardCopyOption.REPLACE_EXISTING);
            }

            if (!exe.toFile().setExecutable(true)) {
                return false;
            }

            idleHelper = new ProcessBuilder(exe.toString()).start();

            final Thread reader = new Thread(() -> readIdleHelperOutput(idleHelper),
                    "baralga-idle-helper-reader"); //$NON-NLS-1$
            reader.setDaemon(true);
            reader.start();

            log.info("Using Wayland idle notifier helper for user activity tracking.");
            return true;
        } catch (Exception e) {
            log.debug("Failed to start idle helper: {}", e.getMessage());
            return false;
        }
    }

    /**
     * Reads the state lines printed by the helper process until it exits.
     */
    private void readIdleHelperOutput(final Process process) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("IDLE ")) { //$NON-NLS-1$
                    try {
                        idleHelperIdleSince = Long.parseLong(line.substring(5).trim());
                        idleHelperGotEvent = true;
                    } catch (NumberFormatException e) {
                        // Ignore malformed lines
                    }
                } else if ("ACTIVE".equals(line)) { //$NON-NLS-1$
                    idleHelperIdleSince = -1L;
                    idleHelperGotEvent = true;
                }
            }
        } catch (IOException e) {
            // The helper exited
        }

        idleHelperFailed = true;
        log.warn("Idle helper process exited. User activity tracking is disabled.");
    }

    /**
     * Tries to find a working command to query the session idle time.
     * @return the command or <code>null</code> if none works
     */
    private String[] detectIdleTimeCommand() {
        final String[][] candidates = {
                { "gdbus", "call", "--session", "--dest", "org.freedesktop.ScreenSaver",
                        "--object-path", "/ScreenSaver",
                        "--method", "org.freedesktop.ScreenSaver.GetSessionIdleTime" },
                { "qdbus", "org.freedesktop.ScreenSaver", "/ScreenSaver", "GetSessionIdleTime" },
                { "dbus-send", "--session", "--print-reply", "--dest=org.freedesktop.ScreenSaver",
                        "/ScreenSaver", "org.freedesktop.ScreenSaver.GetSessionIdleTime" }
        };

        for (String[] candidate : candidates) {
            final String output = runCommand(candidate);
            if (output != null && parseIdleTime(output) >= 0L) {
                return candidate;
            }
        }

        return null;
    }

    /**
     * Runs the given command and returns its stdout or <code>null</code> on
     * failure or timeout.
     */
    private String runCommand(final String[] command) {
        try {
            final Process process = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .start();

            if (!process.waitFor(5L, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }

            final StringBuilder output = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    output.append(line).append('\n');
                }
            }

            return process.exitValue() == 0 ? output.toString() : null;
        } catch (Exception e) {
            log.debug("Failed to run command {}: {}", String.join(" ", command), e.getMessage());
            return null;
        }
    }

    /**
     * Parses the idle time (in milliseconds) from the command output.
     * @param output the command output
     * @return the idle time in milliseconds or <code>-1</code> if none found
     */
    private long parseIdleTime(final String output) {
        // Take the last number in the output: gdbus prints e.g.
        // "(uint64 12345,)" where "64" of "uint64" must not be matched.
        final Matcher matcher = NUMBER_PATTERN.matcher(output);
        String lastMatch = null;
        while (matcher.find()) {
            lastMatch = matcher.group();
        }

        if (lastMatch != null) {
            try {
                return Long.parseLong(lastMatch);
            } catch (NumberFormatException e) {
                // Ignore
            }
        }
        return -1L;
    }
}
