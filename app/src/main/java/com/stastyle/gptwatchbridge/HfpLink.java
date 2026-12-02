package com.stastyle.gptwatchbridge;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.SystemClock;
import android.util.Log;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The privileged HFP/SCO logic, shared by the {@code app_process} helper ({@link ShellMain}) and
 * the Shizuku user service ({@link BridgeLinkService}). Must run as the shell user (uid 2000, which
 * holds BLUETOOTH_PRIVILEGED): it makes the headset the active HFP device
 * ({@code BluetoothHeadset.setActiveDevice}) and opens SCO to it, which AudioService then treats
 * as an external SCO link and routes communication audio to.
 *
 * <p>The link lives only as long as the hosting process and its headset proxy, so the host keeps
 * running while {@link #isHeld()} is true and calls {@link #release()} when it is done.
 */
final class HfpLink {

    private static final String TAG = BridgeService.TAG;
    private static final long POLL_MS = 100;
    private static final long STABLE_MS = 1500;

    private final Context ctx;
    private final VoiceSession voiceSession;
    private BluetoothAdapter adapter;
    private BluetoothHeadset headset;

    private BluetoothDevice held;        // device whose SCO link we opened
    private BluetoothDevice previous;    // active device before start(), restored on release
    private String method;               // how SCO was opened

    HfpLink(Context ctx) {
        this.ctx = ctx;
        this.voiceSession = new VoiceSession(ctx);
    }

    /** Injects KEYCODE_ASSIST through the shell's input command (this process runs as shell). */
    ResultLine assist() {
        final long t0 = SystemClock.elapsedRealtime();
        try {
            Process p = new ProcessBuilder("input", "keyevent", "219").redirectErrorStream(true).start();
            byte[] out = new byte[512];
            int n = p.getInputStream().read(out);
            int rc = p.waitFor();
            String text = n > 0 ? new String(out, 0, n, java.nio.charset.StandardCharsets.UTF_8).trim() : null;
            Log.i(TAG, "input keyevent 219 -> rc=" + rc + (text == null ? "" : " " + text));
            return ResultLine.of("assist", rc == 0).put("rc", rc).put("output", text)
                    .put("elapsed_ms", SystemClock.elapsedRealtime() - t0);
        } catch (Exception e) {
            Log.w(TAG, "input keyevent failed: " + e);
            return ResultLine.of("assist", false).put("reason", "exception").put("error", e.toString());
        }
    }

    /** Connects to the adapter and the headset profile; returns a failure line or null when ready. */
    synchronized ResultLine open(String action) throws Exception {
        if (headset != null) return null;
        if (adapter == null) {
            adapter = ctx instanceof ShellContext ? ((ShellContext) ctx).adapter() : BluetoothAdapter.getDefaultAdapter();
        }
        if (adapter == null || !adapter.isEnabled()) {
            return ResultLine.of(action, false).put("reason", "bluetooth_off");
        }
        headset = proxy();
        if (headset == null) {
            return ResultLine.of(action, false).put("reason", "no_headset_profile");
        }
        return null;
    }

    BluetoothAdapter adapter() {
        return adapter;
    }

    BluetoothHeadset headset() {
        return headset;
    }

    synchronized boolean isHeld() {
        return held != null && headset != null && headset.isAudioConnected(held);
    }

    BluetoothDevice heldDevice() {
        return held;
    }

    String method() {
        return method;
    }

    String previousActive() {
        return previous == null ? "none" : previous.getAddress();
    }

    // ---------------------------------------------------------------- start

    /**
     * Makes the headset the active HFP device and opens SCO to it. On success the link is held by
     * this object (see {@link #isHeld()}) until {@link #release()}.
     */
    synchronized ResultLine start(String address, int timeoutMs) throws Exception {
        return start(address, timeoutMs, BridgeRequest.COMM_MODE_NONE);
    }

    /**
     * @param commMode 0: nothing; 1: put this process in MODE_IN_COMMUNICATION and play a silent
     *                 VOICE_COMMUNICATION track while the link is held; 2: also keep a
     *                 VOICE_COMMUNICATION recorder open. Tests the theory that the stack (or the
     *                 watch) tears HFP audio down when no app is in a voice session.
     */
    synchronized ResultLine start(String address, int timeoutMs, int commMode) throws Exception {
        final long t0 = SystemClock.elapsedRealtime();
        ResultLine notReady = open("start");
        if (notReady != null) return notReady;
        if (held != null && headset.isAudioConnected(held)) {
            return ResultLine.of("start", true).put("note", "already_active").put("method", method)
                    .put("device", held.getAddress()).put("name", nameOf(held)).put("audio_connected", true)
                    .put("held", true);
        }
        List<BluetoothDevice> connected = headset.getConnectedDevices();
        BluetoothDevice device = address != null
                ? DeviceChooser.byAddress(connected, BluetoothDevice::getAddress, address)
                : DeviceChooser.pick(connected, this::nameOf);
        if (device == null) {
            return ResultLine.of("start", false)
                    .put("reason", address != null ? "device_not_hfp_connected" : "no_connected_hfp_device")
                    .put("address", address).put("hfp_devices", describe(connected));
        }
        // Optional voice session in this process (see commMode), begun before the link is opened.
        String comm = commMode == BridgeRequest.COMM_MODE_NONE ? null : voiceSession.begin(commMode);
        BluetoothDevice before = getActiveDevice();
        StringBuilder steps = new StringBuilder();
        if (!device.equals(before)) {
            boolean set = invokeOk(headset, "setActiveDevice", new Class<?>[]{BluetoothDevice.class}, device);
            steps.append("set_active:").append(set);
            if (!set) {
                voiceSession.end();
                return ResultLine.of("start", false).put("reason", "set_active_device_refused")
                        .put("device", device.getAddress()).put("name", nameOf(device)).put("steps", steps);
            }
            waitFor(2000, () -> device.equals(getActiveDevice()));
            // Give AudioService a moment to register the headset as the SCO device.
            SystemClock.sleep(300);
        } else {
            steps.append("already_active");
        }
        // HeadsetService accepts SCO only while a call, voice recognition or a virtual call is in
        // progress (plain connectAudio() with nothing in progress returns 1119), so a virtual voice
        // call is started first. If its SCO does not stay up (the watch may drop it and the stack
        // then clears the active device), the active device is re-asserted and connectAudio() is
        // tried. Methods return boolean or an int status code (0 = SUCCESS).
        String used = "virtual_voice_call";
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
            if (ca) used = "connect_audio";
            up = waitFor(timeoutMs, () -> headset.isAudioConnected(device));
        }
        // The Galaxy Watch sometimes accepts SCO and closes it ~100 ms later (seen when it is off
        // the wrist). Confirm the link survives a moment before reporting success; otherwise try
        // the sequence once more, and if it drops again say so rather than report a dead link.
        String reason = up ? null : "sco_timeout";
        if (up) {
            long upAt = SystemClock.elapsedRealtime();
            boolean dropped = waitFor(STABLE_MS, () -> !headset.isAudioConnected(device));
            if (dropped) {
                steps.append(",dropped_after_ms:").append(SystemClock.elapsedRealtime() - upAt);
                SystemClock.sleep(500);
                if (!device.equals(getActiveDevice())) {
                    boolean reset = invokeOk(headset, "setActiveDevice", new Class<?>[]{BluetoothDevice.class}, device);
                    steps.append(",set_active_retry:").append(reset);
                    waitFor(2000, () -> device.equals(getActiveDevice()));
                }
                boolean vc2 = invokeOk(headset, "startScoUsingVirtualVoiceCall", new Class<?>[0]);
                steps.append(",virtual_call_retry:").append(vc2);
                up = vc2 && waitFor(timeoutMs, () -> headset.isAudioConnected(device));
                if (up) {
                    used = "virtual_voice_call";
                    upAt = SystemClock.elapsedRealtime();
                    if (waitFor(STABLE_MS, () -> !headset.isAudioConnected(device))) {
                        steps.append(",dropped_again_after_ms:").append(SystemClock.elapsedRealtime() - upAt);
                        up = false;
                        reason = "sco_dropped_by_peer";
                    }
                } else {
                    reason = "sco_dropped_by_peer";
                }
            }
        }
        if (!up) {
            tryInvoke(headset, "stopScoUsingVirtualVoiceCall");
            tryInvoke(headset, "disconnectAudio");
            if (!device.equals(before)) {
                invokeOk(headset, "setActiveDevice", new Class<?>[]{BluetoothDevice.class}, before);
            }
            voiceSession.end();
            return ResultLine.of("start", false).put("reason", reason)
                    .put("device", device.getAddress()).put("name", nameOf(device))
                    .put("comm", comm)
                    .put("steps", steps).put("elapsed_ms", SystemClock.elapsedRealtime() - t0);
        }
        held = device;
        previous = before;
        method = used;
        return ResultLine.of("start", true)
                .put("method", used)
                .put("device", device.getAddress())
                .put("name", nameOf(device))
                .put("audio_connected", true)
                .put("held", true)
                .put("comm", comm)
                .put("pid", android.os.Process.myPid())
                .put("previous_active", previousActive())
                .put("steps", steps)
                .put("elapsed_ms", SystemClock.elapsedRealtime() - t0);
    }

    // ---------------------------------------------------------------- stop

    /** Closes the held SCO link and restores the previous active device. Idempotent. */
    synchronized void release() {
        if (held == null || headset == null) return;
        BluetoothDevice device = held;
        BluetoothDevice before = previous;
        String used = method;
        held = null;
        previous = null;
        method = null;
        try {
            tryInvoke(headset, "stopScoUsingVirtualVoiceCall");
            if (headset.isAudioConnected(device)) tryInvoke(headset, "disconnectAudio");
            if (!Objects.equals(device, before)) {
                invokeOk(headset, "setActiveDevice", new Class<?>[]{BluetoothDevice.class}, before);
            }
        } catch (Throwable t) {
            Log.w(TAG, "release failed: " + t);
        }
        voiceSession.end();
        Log.i(TAG, "released (method=" + used + ")");
    }

    /**
     * Stops the link to {@code address} (or to the held / active device) whether or not this
     * object opened it, and restores {@code restoreActive} as the active device when given
     * ("none" for no active device, null to leave it alone).
     */
    synchronized ResultLine stop(String address, String restoreActive) throws Exception {
        final long t0 = SystemClock.elapsedRealtime();
        ResultLine notReady = open("stop");
        if (notReady != null) return notReady;
        String used = method;
        String restoreFromHold = held != null ? previousActive() : null;
        release();
        BluetoothDevice device = address != null
                ? DeviceChooser.byAddress(headset.getConnectedDevices(), BluetoothDevice::getAddress, address)
                : getActiveDevice();
        tryInvoke(headset, "stopScoUsingVirtualVoiceCall");
        if (device != null && headset.isAudioConnected(device)) {
            tryInvoke(headset, "disconnectAudio");
        }
        boolean down = device == null || waitFor(1500, () -> !headset.isAudioConnected(device));
        String restore = restoreActive != null ? restoreActive : restoreFromHold;
        String restored = null;
        if (restore != null && device != null) {
            BluetoothDevice prev = "none".equals(restore) ? null : adapter.getRemoteDevice(restore);
            if (!Objects.equals(prev, getActiveDevice())) {
                boolean set = invokeOk(headset, "setActiveDevice", new Class<?>[]{BluetoothDevice.class}, prev);
                restored = restore + ":" + set;
            }
        }
        return ResultLine.of("stop", down)
                .put("method", used)
                .put("device", device == null ? null : device.getAddress())
                .put("name", nameOf(device))
                .put("audio_connected", !down)
                .put("restored_active", restored)
                .put("elapsed_ms", SystemClock.elapsedRealtime() - t0);
    }

    // ---------------------------------------------------------------- status

    synchronized ResultLine status() throws Exception {
        ResultLine notReady = open("status");
        if (notReady != null) return notReady;
        BluetoothDevice active = getActiveDevice();
        return ResultLine.of("status", true)
                .put("held", isHeld())
                .put("method", method)
                .put("pid", android.os.Process.myPid())
                .put("uid", android.os.Process.myUid())
                .put("active_device", active == null ? "none" : active.getAddress())
                .put("active_name", nameOf(active))
                .put("active_audio", active != null && headset.isAudioConnected(active))
                .put("hfp_devices", describe(headset.getConnectedDevices()));
    }

    synchronized void close() {
        release();
        if (headset != null && adapter != null) {
            adapter.closeProfileProxy(BluetoothProfile.HEADSET, headset);
            headset = null;
        }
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

    BluetoothDevice getActiveDevice() {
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

    interface Check { boolean test() throws Exception; }

    static boolean waitFor(long timeoutMs, Check check) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        while (true) {
            if (check.test()) return true;
            if (SystemClock.elapsedRealtime() >= deadline) return false;
            SystemClock.sleep(POLL_MS);
        }
    }

    String nameOf(BluetoothDevice d) {
        if (d == null) return null;
        try {
            String n = d.getName();
            return n == null ? d.getAddress() : n;
        } catch (SecurityException e) {
            return d.getAddress();
        }
    }

    String describe(List<BluetoothDevice> devices) {
        StringBuilder sb = new StringBuilder();
        for (BluetoothDevice d : devices) {
            if (sb.length() > 0) sb.append(";");
            sb.append(d.getAddress()).append("|").append(nameOf(d)).append("|")
                    .append(headset.isAudioConnected(d) ? "audio" : "idle");
        }
        return sb.length() == 0 ? "none" : sb.toString();
    }
}
