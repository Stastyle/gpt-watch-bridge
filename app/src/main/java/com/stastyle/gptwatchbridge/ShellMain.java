package com.stastyle.gptwatchbridge;

import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;

/**
 * Privileged command-line entry point, run as the shell user through Shizuku (uid 2000 holds
 * BLUETOOTH_PRIVILEGED). Used for diagnostics from a shell; the automation path is the Shizuku
 * user service ({@link BridgeLinkService}) driven by {@link BridgeService}.
 * <pre>
 * CP=$(pm path com.stastyle.gptwatchbridge | head -1 | cut -d: -f2)
 * CLASSPATH=$CP app_process /system/bin com.stastyle.gptwatchbridge.ShellMain start AA:BB:CC:DD:EE:FF [timeout_ms] [comm_mode 0|1|2]
 * CLASSPATH=$CP app_process /system/bin com.stastyle.gptwatchbridge.ShellMain stop
 * CLASSPATH=$CP app_process /system/bin com.stastyle.gptwatchbridge.ShellMain status
 * </pre>
 * {@code start} opens the link (see {@link HfpLink}) and then keeps running, holding it, until
 * {@code stop} or until the headset closes SCO. The result is one {@link ResultLine} on stdout and
 * in logcat; the exit code is 0 on success, 1 on failure, 2 on an unexpected error.
 */
public final class ShellMain {

    private static final String TAG = BridgeService.TAG;
    private static final File STATE_FILE = new File("/data/local/tmp/gpt-watch-bridge.state");
    private static final File PID_FILE = new File("/data/local/tmp/gpt-watch-bridge.pid");
    private static final long HOLD_POLL_MS = 400;

    private final HfpLink link;
    private final String command;
    private final String address;
    private final int timeoutMs;
    private final int commMode;

    private ShellMain(HfpLink link, String command, String address, int timeoutMs, int commMode) {
        this.link = link;
        this.command = command;
        this.address = address;
        this.timeoutMs = timeoutMs;
        this.commMode = commMode;
    }

    public static void main(String[] args) {
        final String command = args.length > 0 ? args[0].toLowerCase(Locale.ROOT) : "status";
        final String address;
        final int timeout;
        final int commMode;
        try {
            address = args.length > 1 ? BridgeRequest.normalizeAddress(args[1]) : null;
            timeout = args.length > 2 ? Integer.parseInt(args[2]) : BridgeRequest.DEFAULT_TIMEOUT_MS;
            commMode = args.length > 3 ? Integer.parseInt(args[3]) : BridgeRequest.COMM_MODE_NONE;
        } catch (IllegalArgumentException e) {
            emit(ResultLine.of(command, false).put("reason", "bad_arguments").put("error", e.getMessage()));
            System.exit(1);
            return;
        }
        Looper.prepareMainLooper();
        final ShellContext ctx;
        try {
            ctx = ShellContext.create();
        } catch (Throwable t) {
            Log.w(TAG, "no context", t);
            t.printStackTrace();
            emit(ResultLine.of(command, false).put("reason", "no_context").put("error", rootCause(t)));
            System.exit(2);
            return;
        }
        final ShellMain main = new ShellMain(new HfpLink(ctx), command, address, timeout, commMode);
        new Thread(() -> {
            int rc;
            try {
                rc = main.run();
            } catch (Throwable t) {
                Log.w(TAG, "shell helper failed", t);
                t.printStackTrace();
                emit(ResultLine.of(command, false).put("reason", "exception").put("error", rootCause(t)));
                rc = 2;
            }
            System.exit(rc);
        }, "gwb-shell").start();
        Looper.loop();
    }

    private int run() throws Exception {
        switch (command) {
            case "start": return start();
            case "stop": return stop();
            case "status": return status();
            default: return fail(ResultLine.of(command, false).put("reason", "unknown_command"));
        }
    }

    // ---------------------------------------------------------------- commands

    private int start() throws Exception {
        ResultLine r = link.start(address, timeoutMs, commMode);
        if (!r.ok()) return fail(r);
        saveState(link.previousActive());
        // SCO stays up only while this process lives, so hold it until stop kills us or SCO drops.
        // Release the link and restore the previous active device whichever way we exit.
        Runtime.getRuntime().addShutdownHook(new Thread(this::releaseAndClean));
        writePid();
        emit(r);
        while (PID_FILE.isFile() && link.isHeld()) {
            SystemClock.sleep(HOLD_POLL_MS);
        }
        Log.i(TAG, "hold ended (pid_file=" + PID_FILE.isFile() + " audio=" + link.isHeld() + ")");
        releaseAndClean();
        return 0;
    }

    private synchronized void releaseAndClean() {
        link.release();
        PID_FILE.delete();
        STATE_FILE.delete();
    }

    private int stop() throws Exception {
        // Signal the holding start process to exit (its shutdown hook releases SCO), then kill it.
        int heldPid = readPid();
        PID_FILE.delete();
        if (heldPid > 0 && heldPid != android.os.Process.myPid()) {
            Log.i(TAG, "killing held pid " + heldPid);
            android.os.Process.killProcess(heldPid);
            HfpLink.waitFor(1500, () -> !isPidAlive(heldPid));
        }
        // Also release directly, in case no holder was running, restoring the saved active device.
        String previous = loadState();
        STATE_FILE.delete();
        ResultLine r = link.stop(address, previous);
        if (heldPid > 0) r.put("killed_pid", heldPid);
        emit(r);
        return r.ok() ? 0 : 1;
    }

    private int status() throws Exception {
        ResultLine r = link.status();
        int heldPid = readPid();
        r.put("holder_pid", heldPid > 0 ? heldPid : null)
                .put("holder_alive", heldPid > 0 && isPidAlive(heldPid))
                .put("saved_previous", loadState());
        emit(r);
        return 0;
    }

    // ---------------------------------------------------------------- files

    private static void writePid() {
        try (FileOutputStream out = new FileOutputStream(PID_FILE)) {
            out.write(String.valueOf(android.os.Process.myPid()).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "cannot write pid: " + e);
        }
    }

    private static int readPid() {
        try {
            if (!PID_FILE.isFile()) return -1;
            return Integer.parseInt(new String(Files.readAllBytes(PID_FILE.toPath()), StandardCharsets.UTF_8).trim());
        } catch (Exception e) {
            return -1;
        }
    }

    private static boolean isPidAlive(int pid) {
        return new File("/proc/" + pid).exists();
    }

    private static void saveState(String previousActive) {
        try (FileOutputStream out = new FileOutputStream(STATE_FILE)) {
            out.write(previousActive.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "cannot write state: " + e);
        }
    }

    private static String loadState() {
        try {
            if (!STATE_FILE.isFile()) return null;
            return new String(Files.readAllBytes(STATE_FILE.toPath()), StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return null;
        }
    }

    // ---------------------------------------------------------------- output

    /** The innermost cause, so reflection wrappers do not hide the real error. */
    private static String rootCause(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        return root.toString();
    }

    private static int fail(ResultLine line) {
        emit(line);
        return 1;
    }

    private static void emit(ResultLine line) {
        String s = line.toString();
        Log.i(TAG, s);
        System.out.println(s);
        System.out.flush();
    }
}
