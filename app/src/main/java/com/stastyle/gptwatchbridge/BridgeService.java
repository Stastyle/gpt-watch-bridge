package com.stastyle.gptwatchbridge;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Opens (and closes) the HFP voice link (SCO) between the phone and a connected headset, so that
 * a voice assistant started afterwards (ChatGPT via KEYCODE_ASSIST) uses the headset's microphone
 * and speaker.
 *
 * <p>Primary method: {@link BluetoothHeadset#startVoiceRecognition(BluetoothDevice)}. The Bluetooth
 * stack opens SCO itself, AudioService sees it as started "externally" (SCO_STATE_ACTIVE_EXTERNAL)
 * and routes communication audio to the headset ahead of the app's own device request.
 *
 * <p>Fallbacks, tried in order when that is refused or times out:
 * {@link AudioManager#setCommunicationDevice(AudioDeviceInfo)} with the headset's SCO device, then the
 * legacy {@link AudioManager#startBluetoothSco()}. Both keep this foreground service alive as the
 * requesting client; they may be overridden by an app that is the audio-mode owner.
 *
 * <p>Every command ends with one {@code RESULT ...} line (see {@link ResultLine}) in logcat and in
 * files/last_result.txt, plus a notification.
 */
public class BridgeService extends Service {

    public static final String TAG = "GptWatchBridge";

    static final String METHOD_VOICE_RECOGNITION = "voice_recognition";
    static final String METHOD_COMM_DEVICE = "set_communication_device";
    static final String METHOD_LEGACY_SCO = "start_bluetooth_sco";

    private static final String CHANNEL_ID = "bridge";
    private static final int NOTIF_FOREGROUND = 1;
    private static final int NOTIF_RESULT = 2;
    private static final long POLL_MS = 150;
    private static final long STOP_WAIT_MS = 1500;
    private static final String RESULT_FILE = "last_result.txt";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private AudioManager audio;
    private NotificationManager notifications;
    private BluetoothAdapter adapter;
    private ShizukuLink shizuku;         // privileged path (Shizuku user service)
    private boolean privileged;          // the active link is held by the user service
    private Runnable watchdog;           // polls the user service while the link is held

    private BluetoothHeadset headset;    // profile proxy while bound
    private BluetoothDevice device;      // the headset we opened SCO to
    private String method;               // how SCO was opened
    private boolean active;              // SCO opened by us and not stopped yet
    private final List<String> attempts = new ArrayList<>();
    private Runnable pending;            // current poll loop; replaced on every new command
    private boolean receiverRegistered;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        @SuppressWarnings("deprecation")
        public void onReceive(Context c, Intent i) {
            String action = i.getAction();
            BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            int state = i.getIntExtra(BluetoothProfile.EXTRA_STATE, -1);
            int prev = i.getIntExtra(BluetoothProfile.EXTRA_PREVIOUS_STATE, -1);
            boolean audioEvent = BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED.equals(action);
            Log.i(TAG, "EVENT " + (audioEvent ? "audio_state=" + audioStateName(state) + " prev=" + audioStateName(prev)
                    : "connection_state=" + connectionStateName(state) + " prev=" + connectionStateName(prev))
                    + " device=" + (d == null ? "null" : d.getAddress()));
            if (!active || device == null || d == null || !device.getAddress().equals(d.getAddress())) return;
            if (audioEvent && state == BluetoothHeadset.STATE_AUDIO_DISCONNECTED) {
                endSession("sco_closed_by_peer");
            } else if (!audioEvent && state == BluetoothProfile.STATE_DISCONNECTED) {
                endSession("hfp_disconnected");
            }
        }
    };

    private final BluetoothProfile.ServiceListener proxyListener = new BluetoothProfile.ServiceListener() {
        @Override
        public void onServiceConnected(int profile, BluetoothProfile proxy) {
            if (profile != BluetoothProfile.HEADSET) return;
            headset = (BluetoothHeadset) proxy;
            Log.i(TAG, "headset profile proxy connected");
            Runnable r = onProxy;
            onProxy = null;
            if (r != null) handler.post(r);
        }

        @Override
        public void onServiceDisconnected(int profile) {
            if (profile != BluetoothProfile.HEADSET) return;
            Log.i(TAG, "headset profile proxy disconnected");
            headset = null;
        }
    };
    private Runnable onProxy;

    // ---------------------------------------------------------------- lifecycle

    @Override
    public void onCreate() {
        super.onCreate();
        audio = getSystemService(AudioManager.class);
        notifications = getSystemService(NotificationManager.class);
        BluetoothManager bm = getSystemService(BluetoothManager.class);
        adapter = bm == null ? null : bm.getAdapter();
        shizuku = new ShizukuLink(this);
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, getString(R.string.channel_name),
                NotificationManager.IMPORTANCE_LOW);
        ch.setDescription(getString(R.string.channel_description));
        notifications.createNotificationChannel(ch);
        IntentFilter f = new IntentFilter();
        f.addAction(BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED);
        f.addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, f, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(receiver, f);
        }
        receiverRegistered = true;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        BridgeRequest req;
        try {
            req = BridgeRequest.parse(
                    intent == null ? null : intent.getStringExtra(BridgeRequest.EXTRA_ACTION),
                    intent == null ? null : intent.getStringExtra(BridgeRequest.EXTRA_ADDRESS),
                    intent == null ? null : String.valueOf(intent.getIntExtra(BridgeRequest.EXTRA_TIMEOUT_MS,
                            BridgeRequest.DEFAULT_TIMEOUT_MS)));
        } catch (IllegalArgumentException e) {
            report(this, ResultLine.of("invalid", false).put("reason", e.getMessage()));
            if (!active) stopSelf();
            return START_NOT_STICKY;
        }
        try {
            startForeground(NOTIF_FOREGROUND, notification(getString(R.string.app_name), req.actionName(), true, false),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } catch (RuntimeException e) {
            // Android 14+ refuses the connectedDevice type without a granted Bluetooth permission.
            report(this, ResultLine.of(req.actionName(), false).put("reason", "foreground_refused").put("error", e.toString()));
            stopSelf();
            return START_NOT_STICKY;
        }
        Log.i(TAG, "command action=" + req.actionName() + " address=" + req.address + " timeout_ms=" + req.timeoutMs);
        cancelPending();
        if (adapter == null || !adapter.isEnabled()) {
            fail(req.actionName(), "bluetooth_off", null);
            return START_NOT_STICKY;
        }
        switch (req.action) {
            case START: doStart(req); break;
            case STOP: doStop(req); break;
            default: doStatus(req); break;
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        cancelPending();
        stopWatchdog();
        shizuku.unbind();
        worker.shutdownNow();
        if (receiverRegistered) {
            unregisterReceiver(receiver);
            receiverRegistered = false;
        }
        closeProxy();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---------------------------------------------------------------- commands

    private void doStart(BridgeRequest req) {
        if (active && device != null) {
            boolean up = isScoUp();
            finishCommand(ResultLine.of("start", up)
                    .put("note", "already_active")
                    .put("method", method)
                    .put("device", device.getAddress())
                    .put("name", nameOf(device))
                    .put("audio_connected", up)
                    .put("sco_on", audio.isBluetoothScoOn()), true);
            return;
        }
        final long t0 = SystemClock.elapsedRealtime();
        attempts.clear();
        // Privileged path first: a Shizuku user service (shell identity) makes the headset the
        // active HFP device and holds SCO. Falls back to the in-app methods when Shizuku is not
        // running, the permission is refused, or the service cannot open the link.
        shizuku.whenBinderReady(reason -> {
            if (reason != null) {
                attempts.add("shizuku:" + reason);
                startInApp(req, t0);
                return;
            }
            shizuku.ensurePermission(denied -> {
                if (denied != null) {
                    attempts.add("shizuku:" + denied);
                    startInApp(req, t0);
                    return;
                }
                updateForeground(getString(R.string.notif_shizuku_binding), null, false);
                shizuku.bind(link -> privilegedStart(link, req, t0), failed -> {
                    attempts.add("shizuku:" + failed);
                    startInApp(req, t0);
                }, () -> {
                    if (privileged && active) endSession(ShizukuLink.DIED);
                });
            }, () -> updateForeground(getString(R.string.notif_shizuku_permission),
                    getString(R.string.notif_shizuku_permission_text), false));
        });
    }

    /** start() in the user service; runs the blocking binder call off the main thread. */
    private void privilegedStart(IBridgeLink link, BridgeRequest req, long t0) {
        worker.execute(() -> {
            String s;
            try {
                s = link.start(req.address, req.timeoutMs);
            } catch (Exception e) {
                s = ResultLine.of("start", false).put("reason", "binder:" + e.getClass().getSimpleName()).toString();
            }
            final ResultLine r = ResultLine.parse(s);
            handler.post(() -> {
                if (!r.ok()) {
                    attempts.add("shizuku:" + r.get("reason")
                            + (r.get("steps") != null ? "(" + r.get("steps") + ")" : ""));
                    shizuku.unbind();
                    startInApp(req, t0);
                    return;
                }
                String addr = r.get("device");
                device = addr == null ? null : adapter.getRemoteDevice(addr);
                method = "shizuku/" + r.get("method");
                privileged = true;
                active = true;
                AudioDeviceInfo comm = audio.getCommunicationDevice();
                finishCommand(ResultLine.of("start", true)
                        .put("method", method)
                        .put("device", addr)
                        .put("name", r.get("name"))
                        .put("audio_connected", true)
                        .put("sco_on", audio.isBluetoothScoOn())
                        .put("comm_device", comm == null ? null : deviceTypeName(comm.getType()))
                        .put("audio_mode", audio.getMode())
                        .put("steps", r.get("steps"))
                        .put("previous_active", r.get("previous_active"))
                        .put("service_pid", r.get("pid"))
                        .put("attempts", attempts.isEmpty() ? null : String.join(",", attempts))
                        .put("elapsed_ms", SystemClock.elapsedRealtime() - t0), true);
                updateForeground(getString(R.string.notif_active, r.get("name")),
                        getString(R.string.notif_active_text, method), true);
                startWatchdog();
            });
        });
    }

    /** Polls the user service once a second; ends the session when it reports the link gone. */
    private void startWatchdog() {
        stopWatchdog();
        watchdog = new Runnable() {
            @Override
            public void run() {
                if (watchdog != this) return;
                IBridgeLink link = shizuku.link();
                boolean held;
                try {
                    held = link != null && link.isHeld();
                } catch (Exception e) {
                    held = false;
                }
                if (!held) {
                    watchdog = null;
                    endSession("sco_closed");
                } else {
                    handler.postDelayed(this, 1000);
                }
            }
        };
        handler.postDelayed(watchdog, 1000);
    }

    private void stopWatchdog() {
        if (watchdog != null) {
            handler.removeCallbacks(watchdog);
            watchdog = null;
        }
    }

    /** The unprivileged, in-app methods (work only for headsets that accept voice recognition). */
    private void startInApp(BridgeRequest req, long t0) {
        withHeadset("start", () -> {
            List<BluetoothDevice> connected = headset.getConnectedDevices();
            BluetoothDevice target = req.address != null
                    ? DeviceChooser.byAddress(connected, BluetoothDevice::getAddress, req.address)
                    : DeviceChooser.pick(connected, this::nameOf);
            if (target == null) {
                fail("start", req.address != null ? "device_not_hfp_connected" : "no_connected_hfp_device",
                        ResultLine.of("start", false).put("address", req.address).put("hfp_devices", describe(connected)));
                return;
            }
            device = target;
            updateForeground(getString(R.string.notif_connecting, nameOf(target)), null, false);
            boolean vr = headset.startVoiceRecognition(target);
            Log.i(TAG, "startVoiceRecognition(" + target.getAddress() + ") -> " + vr);
            if (vr) {
                method = METHOD_VOICE_RECOGNITION;
                waitFor(req.timeoutMs, this::isScoUp, () -> succeed(t0), () -> {
                    attempts.add(METHOD_VOICE_RECOGNITION + ":timeout");
                    headset.stopVoiceRecognition(device);
                    fallbackCommDevice(req, t0);
                });
            } else {
                attempts.add(METHOD_VOICE_RECOGNITION + ":refused");
                fallbackCommDevice(req, t0);
            }
        });
    }

    private void fallbackCommDevice(BridgeRequest req, long t0) {
        AudioDeviceInfo sco = findScoDevice(device.getAddress());
        if (sco == null) {
            attempts.add(METHOD_COMM_DEVICE + ":no_sco_device");
            fallbackLegacySco(req, t0);
            return;
        }
        boolean ok = audio.setCommunicationDevice(sco);
        Log.i(TAG, "setCommunicationDevice(" + sco.getAddress() + ") -> " + ok);
        if (!ok) {
            attempts.add(METHOD_COMM_DEVICE + ":refused");
            fallbackLegacySco(req, t0);
            return;
        }
        method = METHOD_COMM_DEVICE;
        waitFor(req.timeoutMs, this::isScoUp, () -> succeed(t0), () -> {
            attempts.add(METHOD_COMM_DEVICE + ":timeout");
            audio.clearCommunicationDevice();
            fallbackLegacySco(req, t0);
        });
    }

    @SuppressWarnings("deprecation")
    private void fallbackLegacySco(BridgeRequest req, long t0) {
        method = METHOD_LEGACY_SCO;
        audio.startBluetoothSco();
        audio.setBluetoothScoOn(true);
        Log.i(TAG, "startBluetoothSco() requested");
        waitFor(req.timeoutMs, this::isScoUp, () -> succeed(t0), () -> {
            attempts.add(METHOD_LEGACY_SCO + ":timeout");
            audio.stopBluetoothSco();
            audio.setBluetoothScoOn(false);
            method = null;
            fail("start", "sco_timeout", ResultLine.of("start", false)
                    .put("device", device.getAddress())
                    .put("name", nameOf(device))
                    .put("attempts", String.join(",", attempts))
                    .put("elapsed_ms", SystemClock.elapsedRealtime() - t0));
        });
    }

    private void succeed(long t0) {
        active = true;
        AudioDeviceInfo comm = audio.getCommunicationDevice();
        finishCommand(ResultLine.of("start", true)
                .put("method", method)
                .put("device", device.getAddress())
                .put("name", nameOf(device))
                .put("audio_connected", true)
                .put("sco_on", audio.isBluetoothScoOn())
                .put("comm_device", comm == null ? null : deviceTypeName(comm.getType()))
                .put("audio_mode", audio.getMode())
                .put("attempts", attempts.isEmpty() ? null : String.join(",", attempts))
                .put("elapsed_ms", SystemClock.elapsedRealtime() - t0), true);
        updateForeground(getString(R.string.notif_active, nameOf(device)),
                getString(R.string.notif_active_text, method), true);
    }

    @SuppressWarnings("deprecation")
    private void doStop(BridgeRequest req) {
        final long t0 = SystemClock.elapsedRealtime();
        if (privileged && shizuku.isBound()) {
            stopWatchdog();
            final IBridgeLink link = shizuku.link();
            final String usedMethod = method;
            worker.execute(() -> {
                String s;
                try {
                    s = link.stop(req.address);
                } catch (Exception e) {
                    s = ResultLine.of("stop", false).put("reason", "binder:" + e.getClass().getSimpleName()).toString();
                }
                final ResultLine r = ResultLine.parse(s);
                handler.post(() -> {
                    shizuku.unbind();
                    active = false;
                    privileged = false;
                    method = null;
                    device = null;
                    finishCommand(ResultLine.of("stop", r.ok())
                            .put("method", usedMethod)
                            .put("device", r.get("device"))
                            .put("name", r.get("name"))
                            .put("audio_connected", r.get("audio_connected"))
                            .put("restored_active", r.get("restored_active"))
                            .put("reason", r.get("reason"))
                            .put("sco_on", audio.isBluetoothScoOn())
                            .put("elapsed_ms", SystemClock.elapsedRealtime() - t0), false);
                    notifications.notify(NOTIF_RESULT, notification(getString(R.string.notif_stopped),
                            r.get("name"), false, false));
                });
            });
            return;
        }
        withHeadset("stop", () -> {
            List<BluetoothDevice> connected = headset.getConnectedDevices();
            List<BluetoothDevice> targets = new ArrayList<>();
            if (device != null) {
                targets.add(device);
            } else if (req.address != null) {
                BluetoothDevice d = DeviceChooser.byAddress(connected, BluetoothDevice::getAddress, req.address);
                if (d != null) targets.add(d);
            } else {
                targets.addAll(connected);
            }
            for (BluetoothDevice d : targets) {
                boolean r = headset.stopVoiceRecognition(d);
                Log.i(TAG, "stopVoiceRecognition(" + d.getAddress() + ") -> " + r);
            }
            if (METHOD_COMM_DEVICE.equals(method)) audio.clearCommunicationDevice();
            if (METHOD_LEGACY_SCO.equals(method)) {
                audio.stopBluetoothSco();
                audio.setBluetoothScoOn(false);
            }
            final BluetoothDevice watched = targets.isEmpty() ? null : targets.get(0);
            final String usedMethod = method;
            Runnable done = () -> {
                boolean stillUp = watched != null && headset != null && headset.isAudioConnected(watched);
                active = false;
                method = null;
                device = null;
                finishCommand(ResultLine.of("stop", !stillUp)
                        .put("method", usedMethod)
                        .put("device", watched == null ? null : watched.getAddress())
                        .put("name", watched == null ? null : nameOf(watched))
                        .put("audio_connected", stillUp)
                        .put("sco_on", audio.isBluetoothScoOn())
                        .put("elapsed_ms", SystemClock.elapsedRealtime() - t0), false);
                notifications.notify(NOTIF_RESULT, notification(getString(R.string.notif_stopped),
                        watched == null ? null : nameOf(watched), false, false));
            };
            waitFor(STOP_WAIT_MS, () -> watched == null || headset == null || !headset.isAudioConnected(watched), done, done);
        });
    }

    private void doStatus(BridgeRequest req) {
        withHeadset("status", () -> {
            List<BluetoothDevice> connected = headset.getConnectedDevices();
            AudioDeviceInfo comm = audio.getCommunicationDevice();
            ResultLine r = ResultLine.of("status", true)
                    .put("active", active)
                    .put("method", method)
                    .put("privileged", privileged)
                    .put("shizuku_binder", ShizukuLink.binderReady())
                    .put("shizuku_bound", shizuku.isBound())
                    .put("device", device == null ? null : device.getAddress())
                    .put("hfp_devices", describe(connected))
                    .put("sco_on", audio.isBluetoothScoOn())
                    .put("comm_device", comm == null ? null : deviceTypeName(comm.getType()))
                    .put("audio_mode", audio.getMode());
            notifications.notify(NOTIF_RESULT, notification(getString(R.string.notif_status), r.toString(), false, false));
            finishCommand(r, active);
            if (active) {
                updateForeground(getString(R.string.notif_active, nameOf(device)),
                        getString(R.string.notif_active_text, method), true);
            }
        });
    }

    // ---------------------------------------------------------------- helpers

    /** Runs {@code body} once the headset profile proxy is available. */
    private void withHeadset(String action, Runnable body) {
        if (headset != null) {
            body.run();
            return;
        }
        onProxy = body;
        boolean ok = adapter.getProfileProxy(this, proxyListener, BluetoothProfile.HEADSET);
        if (!ok) {
            onProxy = null;
            fail(action, "no_headset_profile", null);
        }
    }

    private interface Check { boolean test(); }

    /** Polls {@code check} every POLL_MS until true (onOk) or until the timeout (onTimeout). */
    private void waitFor(long timeoutMs, Check check, Runnable onOk, Runnable onTimeout) {
        final long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        pending = new Runnable() {
            @Override
            public void run() {
                if (pending != this) return;
                if (check.test()) {
                    pending = null;
                    onOk.run();
                } else if (SystemClock.elapsedRealtime() >= deadline) {
                    pending = null;
                    onTimeout.run();
                } else {
                    handler.postDelayed(this, POLL_MS);
                }
            }
        };
        handler.postDelayed(pending, POLL_MS);
    }

    private void cancelPending() {
        if (pending != null) {
            handler.removeCallbacks(pending);
            pending = null;
        }
    }

    private boolean isScoUp() {
        return headset != null && device != null && headset.isAudioConnected(device);
    }

    private AudioDeviceInfo findScoDevice(String address) {
        AudioDeviceInfo any = null;
        for (AudioDeviceInfo info : audio.getAvailableCommunicationDevices()) {
            if (info.getType() != AudioDeviceInfo.TYPE_BLUETOOTH_SCO) continue;
            if (address.equalsIgnoreCase(info.getAddress())) return info;
            if (any == null) any = info;
        }
        return any;
    }

    /** Ends an active session from outside (headset closed SCO or disconnected). */
    private void endSession(String why) {
        Log.i(TAG, "EVENT " + why + " device=" + (device == null ? "null" : device.getAddress()));
        cancelPending();
        stopWatchdog();
        shizuku.unbind();
        notifications.notify(NOTIF_RESULT, notification(getString(R.string.notif_stopped), why, false, false));
        if (METHOD_COMM_DEVICE.equals(method)) audio.clearCommunicationDevice();
        report(this, ResultLine.of("ended", true).put("reason", why).put("method", method)
                .put("device", device == null ? null : device.getAddress()));
        active = false;
        privileged = false;
        method = null;
        device = null;
        closeProxy();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void fail(String action, String reason, ResultLine detail) {
        ResultLine r = detail != null ? detail : ResultLine.of(action, false);
        r.put("reason", reason);
        report(this, r);
        notifications.notify(NOTIF_RESULT, notification(getString(R.string.notif_failed), reason, false, false));
        if (!active) {
            shizuku.unbind();
            method = null;
            device = null;
            closeProxy();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    }

    /** Reports the result; keeps the service in the foreground only while a session stays active. */
    private void finishCommand(ResultLine result, boolean keepRunning) {
        report(this, result);
        if (!keepRunning) {
            closeProxy();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    }

    private void closeProxy() {
        if (headset != null && adapter != null) {
            adapter.closeProfileProxy(BluetoothProfile.HEADSET, headset);
            headset = null;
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
                    .append(headset != null && headset.isAudioConnected(d) ? "audio" : "idle");
        }
        return sb.length() == 0 ? "none" : sb.toString();
    }

    private void updateForeground(String title, String text, boolean withStop) {
        notifications.notify(NOTIF_FOREGROUND, notification(title, text, true, withStop));
    }

    private Notification notification(String title, String text, boolean ongoing, boolean withStop) {
        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_bridge)
                .setContentTitle(title)
                .setOngoing(ongoing)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE);
        if (text != null) b.setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text));
        if (withStop) {
            Intent stop = new Intent(this, BridgeService.class).putExtra(BridgeRequest.EXTRA_ACTION, "stop");
            PendingIntent pi = PendingIntent.getForegroundService(this, 1, stop,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            b.addAction(new Notification.Action.Builder(null, getString(R.string.action_stop), pi).build());
        }
        return b.build();
    }

    /** Writes the result line to logcat and to files/last_result.txt. */
    static void report(Context ctx, ResultLine line) {
        String s = line.toString();
        Log.i(TAG, s);
        File dir = ctx.getExternalFilesDir(null);
        if (dir == null) return;
        try (FileOutputStream out = new FileOutputStream(new File(dir, RESULT_FILE))) {
            out.write((s + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "cannot write " + RESULT_FILE + ": " + e);
        }
    }

    private static String audioStateName(int s) {
        switch (s) {
            case BluetoothHeadset.STATE_AUDIO_DISCONNECTED: return "disconnected";
            case BluetoothHeadset.STATE_AUDIO_CONNECTING: return "connecting";
            case BluetoothHeadset.STATE_AUDIO_CONNECTED: return "connected";
            default: return String.valueOf(s);
        }
    }

    private static String connectionStateName(int s) {
        switch (s) {
            case BluetoothProfile.STATE_DISCONNECTED: return "disconnected";
            case BluetoothProfile.STATE_CONNECTING: return "connecting";
            case BluetoothProfile.STATE_CONNECTED: return "connected";
            case BluetoothProfile.STATE_DISCONNECTING: return "disconnecting";
            default: return String.valueOf(s);
        }
    }

    private static String deviceTypeName(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: return "bluetooth_sco";
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: return "bluetooth_a2dp";
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "speaker";
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE: return "earpiece";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET: return "wired_headset";
            case AudioDeviceInfo.TYPE_USB_HEADSET: return "usb_headset";
            case AudioDeviceInfo.TYPE_BLE_HEADSET: return "ble_headset";
            default: return "type_" + type;
        }
    }
}
