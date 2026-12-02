package com.stastyle.gptwatchbridge;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothProfile;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Privileged entry point, run as the shell user through Shizuku (uid 2000 holds
 * BLUETOOTH_PRIVILEGED), for headsets that refuse {@code startVoiceRecognition}:
 * <pre>
 * CP=$(pm path com.stastyle.gptwatchbridge | head -1 | cut -d: -f2)
 * CLASSPATH=$CP app_process /system/bin com.stastyle.gptwatchbridge.ShellMain start AA:BB:CC:DD:EE:FF [timeout_ms]
 * CLASSPATH=$CP app_process /system/bin com.stastyle.gptwatchbridge.ShellMain stop
 * CLASSPATH=$CP app_process /system/bin com.stastyle.gptwatchbridge.ShellMain status
 * </pre>
 * {@code start} makes the headset the active HFP device ({@code BluetoothHeadset.setActiveDevice})
 * and opens SCO as a virtual voice call ({@code startScoUsingVirtualVoiceCall}); AudioService sees
 * that link as external and routes communication audio to it. {@code stop} closes the link and
 * restores the previous active device. The result is one {@link ResultLine} on stdout and in logcat;
 * the exit code is 0 on success, 1 on failure, 2 on an unexpected error.
 */
public final class ShellMain {

    private static final String TAG = BridgeService.TAG;
    private static final File STATE_FILE = new File("/data/local/tmp/gpt-watch-bridge.state");
    private static final File PID_FILE = new File("/data/local/tmp/gpt-watch-bridge.pid");
    private static final long POLL_MS = 100;
    private static final long HOLD_POLL_MS = 400;

    private volatile boolean released;

    private final ShellContext ctx;
    private final String command;
    private final String address;
    private final int timeoutMs;
    private BluetoothHeadset headset;
    private BluetoothAdapter adapter;

    private ShellMain(ShellContext ctx, String command, String address, int timeoutMs) {
        this.ctx = ctx;
        this.command = command;
        this.address = address;
        this.timeoutMs = timeoutMs;
    }

    public static void main(String[] args) {
        final String command = args.length > 0 ? args[0].toLowerCase(Locale.ROOT) : "status";
        final String address;
        final int timeout;
        try {
            address = args.length > 1 ? BridgeRequest.normalizeAddress(args[1]) : null;
            timeout = args.length > 2 ? Integer.parseInt(args[2]) : BridgeRequest.DEFAULT_TIMEOUT_MS;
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
        final ShellMain main = new ShellMain(ctx, command, address, timeout);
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
        adapter = ctx.adapter();
        if (adapter == null || !adapter.isEnabled()) {
            return fail(ResultLine.of(command, false).put("reason", "bluetooth_off"));
        }
        headset = proxy();
        if (headset == null) {
            return fail(ResultLine.of(command, false).put("reason", "no_headset_profile"));
        }
        switch (command) {
            case "start": return start();
            case "stop": return stop();
            case "status": return status();
            default: return fail(ResultLine.of(command, false).put("reason", "unknown_command"));
        }
    }

    // ---------------------------------------------------------------- commands

    private int start() throws Exception {
        final long t0 = SystemClock.elapsedRealtime();
        List<BluetoothDevice> connected = headset.getConnectedDevices();
        BluetoothDevice device = address != null
                ? DeviceChooser.byAddress(connected, BluetoothDevice::getAddress, address)
                : DeviceChooser.pick(connected, this::nameOf);
        if (device == null) {
            return fail(ResultLine.of("start", false)
                    .put("reason", address != null ? "device_not_hfp_connected" : "no_connected_hfp_device")
                    .put("address", address).put("hfp_devices", describe(connected)));
        }
        BluetoothDevice previous = getActiveDevice();
        StringBuilder steps = new StringBuilder();
        if (!device.equals(previous)) {
            boolean set = invokeOk(headset, "setActiveDevice", new Class<?>[]{BluetoothDevice.class}, device);
            steps.append("set_active:").append(set);
            if (!set) {
                return fail(ResultLine.of("start", false).put("reason", "set_active_device_refused")
                        .put("device", device.getAddress()).put("name", nameOf(device)).put("steps", steps));
            }
            waitFor(2000, () -> device.equals(getActiveDevice()));
            // Give AudioService a moment to register the headset as the SCO device.
            SystemClock.sleep(300);
        } else {
            steps.append("already_active");
        }
        // HeadsetService accepts SCO only while a call, voice recognition or a virtual call is in
        // progress (plain connectAudio() with nothing in progress returns 1119 ERROR_CALL_ACTIVE), so
        // a virtual voice call is started first. If its SCO does not stay up (the watch may drop it
        // and the stack then clears the active device), the active device is re-asserted and
        // connectAudio() is tried while the virtual call is still marked as started. Methods return
        // boolean or an int status code (0 = SUCCESS). Either way AudioService sees an external SCO.
        String method = "virtual_voice_call";
        boolean vc = invokeOk(headset, "startScoUsingVirtualVoiceCall", new Class<?>[0]);
        steps.append(",virtual_call:").append(vc);
        boolean up = vc && waitFor(timeoutMs, () -> headset.isAudioConnected(device));
        if (!up) {
            if (!device.equals(getActiveDevice())) {
                boolean reset = invokeOk(headset, "setActiveDevice", new Class<?>[]{BluetoothDevice.class}, device);
                steps.append(",set_active_again:").append(reset);
                waitFor(2000, () -> device.equals(getActiveDevice()));
            }
            boolean ca = invokeOk(headset, "connectAudio", new Class<?>[0]);
            steps.append(",connect_audio:").append(ca);
            if (ca) method = "connect_audio";
            up = waitFor(timeoutMs, () -> headset.isAudioConnected(device));
        }
        if (!up) {
            tryInvoke(headset, "stopScoUsingVirtualVoiceCall");
            tryInvoke(headset, "disconnectAudio");
            if (!device.equals(previous)) {
                invokeOk(headset, "setActiveDevice", new Class<?>[]{BluetoothDevice.class}, previous);
            }
            return fail(ResultLine.of("start", false).put("reason", "sco_timeout")
                    .put("device", device.getAddress()).put("name", nameOf(device))
                    .put("steps", steps).put("elapsed_ms", SystemClock.elapsedRealtime() - t0));
        }
        saveState(previous == null ? "none" : previous.getAddress());
        final BluetoothDevice held = device;
        final BluetoothDevice prev = previous;
        final String usedMethod = method;
        // SCO stays up only while this process lives, so hold it until stop kills us or SCO drops.
        // Release the link and restore the previous active device whichever way we exit.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> release(held, prev, usedMethod)));
        writePid();
        emit(ResultLine.of("start", true)
                .put("method", method)
                .put("device", device.getAddress())
                .put("name", nameOf(device))
                .put("audio_connected", true)
                .put("held", true)
                .put("pid", android.os.Process.myPid())
                .put("previous_active", previous == null ? "none" : previous.getAddress())
                .put("steps", steps)
                .put("elapsed_ms", SystemClock.elapsedRealtime() - t0));
        // Block here, keeping SCO open, until stop removes the pid file or the link drops.
        while (PID_FILE.isFile() && headset.isAudioConnected(held)) {
            SystemClock.sleep(HOLD_POLL_MS);
        }
        Log.i(TAG, "hold ended (pid_file=" + PID_FILE.isFile() + " audio=" + headset.isAudioConnected(held) + ")");
        release(held, prev, usedMethod);
        return 0;
    }

    /** Closes the SCO link and restores the previous active device. Idempotent. */
    private synchronized void release(BluetoothDevice device, BluetoothDevice previous, String method) {
        if (released) return;
        released = true;
        try {
            tryInvoke(headset, "stopScoUsingVirtualVoiceCall");
            if (device != null && headset.isAudioConnected(device)) tryInvoke(headset, "disconnectAudio");
            if (!java.util.Objects.equals(device, previous)) {
                invokeOk(headset, "setActiveDevice", new Class<?>[]{BluetoothDevice.class}, previous);
            }
        } catch (Throwable t) {
            Log.w(TAG, "release failed: " + t);
        }
        PID_FILE.delete();
        STATE_FILE.delete();
        Log.i(TAG, "released (method=" + method + ")");
    }

    private static void writePid() {
        try (FileOutputStream out = new FileOutputStream(PID_FILE)) {
            out.write(String.valueOf(android.os.Process.myPid()).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "cannot write pid: " + e);
        }
    }

    private int stop() throws Exception {
        final long t0 = SystemClock.elapsedRealtime();
        // Signal the holding start process to exit (its shutdown hook releases SCO), then kill it.
        int heldPid = readPid();
        PID_FILE.delete();
        if (heldPid > 0 && heldPid != android.os.Process.myPid()) {
            Log.i(TAG, "killing held pid " + heldPid);
            android.os.Process.killProcess(heldPid);
            waitFor(1500, () -> !isPidAlive(heldPid));
        }
        // Also release directly, in case no holder was running.
        BluetoothDevice active = getActiveDevice();
        BluetoothDevice device = address != null
                ? DeviceChooser.byAddress(headset.getConnectedDevices(), BluetoothDevice::getAddress, address)
                : active;
        tryInvoke(headset, "stopScoUsingVirtualVoiceCall");
        if (device != null && headset.isAudioConnected(device)) {
            tryInvoke(headset, "disconnectAudio");
        }
        boolean down = device == null || waitFor(1500, () -> !headset.isAudioConnected(device));
        String previous = loadState();
        String restored = null;
        if (previous != null) {
            BluetoothDevice prev = "none".equals(previous) ? null : adapter.getRemoteDevice(previous);
            boolean set = invokeOk(headset, "setActiveDevice", new Class<?>[]{BluetoothDevice.class}, prev);
            restored = previous + ":" + set;
            STATE_FILE.delete();
        }
        emit(ResultLine.of("stop", down)
                .put("device", device == null ? null : device.getAddress())
                .put("name", nameOf(device))
                .put("audio_connected", !down)
                .put("killed_pid", heldPid > 0 ? heldPid : null)
                .put("restored_active", restored)
                .put("elapsed_ms", SystemClock.elapsedRealtime() - t0));
        return down ? 0 : 1;
    }

    private static int readPid() {
        try {
            if (!PID_FILE.isFile()) return -1;
            return Integer.parseInt(new String(java.nio.file.Files.readAllBytes(PID_FILE.toPath()),
                    StandardCharsets.UTF_8).trim());
        } catch (Exception e) {
            return -1;
        }
    }

    private static boolean isPidAlive(int pid) {
        return new File("/proc/" + pid).exists();
    }

    private int status() throws Exception {
        BluetoothDevice active = getActiveDevice();
        int heldPid = readPid();
        emit(ResultLine.of("status", true)
                .put("held", heldPid > 0 && isPidAlive(heldPid))
                .put("held_pid", heldPid > 0 ? heldPid : null)
                .put("active_device", active == null ? "none" : active.getAddress())
                .put("active_name", nameOf(active))
                .put("active_audio", active != null && headset.isAudioConnected(active))
                .put("hfp_devices", describe(headset.getConnectedDevices()))
                .put("saved_previous", loadState()));
        return 0;
    }

    // ---------------------------------------------------------------- helpers

    private BluetoothHeadset proxy() throws InterruptedException {
        final CountDownLatch latch = new CountDownLatch(1);
        final BluetoothHeadset[] out = new BluetoothHeadset[1];
        boolean ok = adapter.getProfileProxy(ctx, new BluetoothProfile.ServiceListener() {
            @Override
            public void onServiceConnected(int profile, BluetoothProfile p) {
                out[0] = (BluetoothHeadset) p;
                latch.countDown();
            }

            @Override
            public void onServiceDisconnected(int profile) {
            }
        }, BluetoothProfile.HEADSET);
        if (!ok) return null;
        latch.await(5, TimeUnit.SECONDS);
        return out[0];
    }

    private BluetoothDevice getActiveDevice() {
        try {
            return call(headset, "getActiveDevice", new Class<?>[0]);
        } catch (Exception e) {
            Log.w(TAG, "getActiveDevice failed: " + e);
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T call(Object target, String name, Class<?>[] types, Object... args) throws Exception {
        Method m = target.getClass().getMethod(name, types);
        return (T) m.invoke(target, args);
    }

    /**
     * Invokes a headset action method and reads success tolerantly: these methods return a boolean
     * on some builds and an int BluetoothStatusCodes (0 = SUCCESS) on others (e.g. this Samsung
     * build). The raw value is logged. void/null is treated as success.
     */
    private boolean invokeOk(Object target, String name, Class<?>[] types, Object... args) throws Exception {
        Method m = target.getClass().getMethod(name, types);
        Object r = m.invoke(target, args);
        Log.i(TAG, name + " -> " + r);
        if (r == null) return true;
        if (r instanceof Boolean) return (Boolean) r;
        if (r instanceof Integer) return (Integer) r == 0; // BluetoothStatusCodes.SUCCESS
        return true;
    }

    /** Best-effort no-arg action; swallows a missing method or failure (used on cleanup/stop paths). */
    private void tryInvoke(Object target, String name) {
        try {
            invokeOk(target, name, new Class<?>[0]);
        } catch (Throwable t) {
            Log.w(TAG, name + " skipped: " + t);
        }
    }

    private interface Check { boolean test() throws Exception; }

    private static boolean waitFor(long timeoutMs, Check check) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (true) {
            if (check.test()) return true;
            if (SystemClock.elapsedRealtime() >= deadline) return false;
            SystemClock.sleep(POLL_MS);
        }
    }

    private String nameOf(BluetoothDevice d) {
        if (d == null) return null;
        try {
            String n = d.getName();
            return n == null ? d.getAddress() : n;
        } catch (SecurityException e) {
            return d.getAddress();
        }
    }

    private String describe(List<BluetoothDevice> devices) {
        StringBuilder sb = new StringBuilder();
        for (BluetoothDevice d : devices) {
            if (sb.length() > 0) sb.append(";");
            sb.append(d.getAddress()).append("|").append(nameOf(d)).append("|")
                    .append(headset.isAudioConnected(d) ? "audio" : "idle");
        }
        return sb.length() == 0 ? "none" : sb.toString();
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
