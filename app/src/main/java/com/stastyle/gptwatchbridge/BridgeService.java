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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Foreground service that owns the voice link (HFP SCO) between the phone and the watch, so that
 * a voice assistant started afterwards (ChatGPT via KEYCODE_ASSIST) uses the watch's microphone
 * and speaker.
 *
 * <p>The privileged work happens in a Shizuku user service ({@link BridgeLinkService}, shell
 * identity): make the watch the active HFP device and open SCO. That process lives, and the link
 * holds, for as long as this service stays bound to it. {@code stop}, the headset closing SCO or
 * disconnecting, a lost ACL link, or the maximum hold time end the session: the link is released,
 * the previous active device restored, the user service unbound and this service stopped.
 *
 * <p>Without Shizuku (server not running, permission missing) {@code start} fails fast. Every
 * command ends with one {@code RESULT ...} line ({@link ResultLine}) in logcat and in
 * files/last_result.txt, plus a notification; every session transition is logged.
 */
public class BridgeService extends Service {

    public static final String TAG = "GptWatchBridge";

    /** Safety net: the link is released by itself after this long, whatever happens. */
    static final long MAX_HOLD_MS = 20 * 60 * 1000L;
    private static final long WATCHDOG_MS = 1000;

    private static final String CHANNEL_ID = "bridge";
    private static final int NOTIF_FOREGROUND = 1;
    private static final int NOTIF_RESULT = 2;
    private static final String RESULT_FILE = "last_result.txt";

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private AudioManager audio;
    private NotificationManager notifications;
    private BluetoothAdapter adapter;
    private ShizukuLink shizuku;

    private BluetoothDevice device;      // the watch whose link is held
    private String method;               // how SCO was opened (from the user service)
    private boolean active;              // link held and not stopped yet
    private boolean busy;                // a start/stop is in progress
    private long startedAt;
    private Runnable watchdog;
    private Runnable maxHold;
    private boolean receiverRegistered;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        @SuppressWarnings("deprecation")
        public void onReceive(Context c, Intent i) {
            String action = i.getAction();
            BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            String addr = d == null ? "null" : d.getAddress();
            if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
                Log.i(TAG, "EVENT acl_disconnected device=" + addr);
                if (active && device != null && device.getAddress().equals(addr)) endSession("acl_lost");
                return;
            }
            int state = i.getIntExtra(BluetoothProfile.EXTRA_STATE, -1);
            int prev = i.getIntExtra(BluetoothProfile.EXTRA_PREVIOUS_STATE, -1);
            boolean audioEvent = BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED.equals(action);
            Log.i(TAG, "EVENT " + (audioEvent ? "audio_state=" + audioStateName(state) + " prev=" + audioStateName(prev)
                    : "connection_state=" + connectionStateName(state) + " prev=" + connectionStateName(prev))
                    + " device=" + addr);
            if (!active || device == null || !device.getAddress().equals(addr)) return;
            if (audioEvent && state == BluetoothHeadset.STATE_AUDIO_DISCONNECTED) {
                endSession("sco_closed_by_peer");
            } else if (!audioEvent && state == BluetoothProfile.STATE_DISCONNECTED) {
                endSession("hfp_disconnected");
            }
        }
    };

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
        f.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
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
                            BridgeRequest.DEFAULT_TIMEOUT_MS)),
                    intent == null ? null : String.valueOf(intent.getIntExtra(BridgeRequest.EXTRA_COMM_MODE,
                            BridgeRequest.DEFAULT_COMM_MODE)),
                    intent == null ? null : String.valueOf(intent.getBooleanExtra(BridgeRequest.EXTRA_OPEN_CHATGPT,
                            BridgeRequest.DEFAULT_OPEN_CHATGPT)));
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
        Log.i(TAG, "command action=" + req.actionName() + " address=" + req.address + " timeout_ms=" + req.timeoutMs
                + " comm_mode=" + req.commMode + " open_chatgpt=" + req.openChatgpt);
        if (adapter == null || !adapter.isEnabled()) {
            fail(req.actionName(), "bluetooth_off", null);
            return START_NOT_STICKY;
        }
        if (busy) {
            report(this, ResultLine.of(req.actionName(), false).put("reason", "busy"));
            return START_NOT_STICKY;
        }
        switch (req.action) {
            case START: doStart(req); break;
            case STOP: doStop(req); break;
            default: doStatus(); break;
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "service destroyed (active=" + active + ")");
        stopTimers();
        shizuku.unbind();
        worker.shutdownNow();
        if (receiverRegistered) {
            unregisterReceiver(receiver);
            receiverRegistered = false;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---------------------------------------------------------------- start

    private void doStart(BridgeRequest req) {
        if (active && device != null) {
            finishCommand(ResultLine.of("start", true)
                    .put("note", "already_active")
                    .put("method", method)
                    .put("device", device.getAddress())
                    .put("name", nameOf(device))
                    .put("held_ms", SystemClock.elapsedRealtime() - startedAt), true);
            return;
        }
        final long t0 = SystemClock.elapsedRealtime();
        busy = true;
        shizuku.whenBinderReady(reason -> {
            if (reason != null) {
                startFailed(reason, null, t0);
                return;
            }
            shizuku.ensurePermission(denied -> {
                if (denied != null) {
                    startFailed(denied, null, t0);
                    return;
                }
                updateForeground(getString(R.string.notif_shizuku_binding), null, false);
                shizuku.bind(link -> privilegedStart(link, req, t0),
                        failed -> startFailed(failed, null, t0),
                        () -> { if (active) endSession(ShizukuLink.DIED); });
            }, () -> updateForeground(getString(R.string.notif_shizuku_permission),
                    getString(R.string.notif_shizuku_permission_text), false));
        });
    }

    /** start() in the user service; the blocking binder call runs off the main thread. */
    private void privilegedStart(IBridgeLink link, BridgeRequest req, long t0) {
        worker.execute(() -> {
            String s;
            try {
                s = link.start(req.address, req.timeoutMs, req.commMode);
            } catch (Exception e) {
                s = ResultLine.of("start", false).put("reason", "binder:" + e.getClass().getSimpleName()).toString();
            }
            final ResultLine r = ResultLine.parse(s);
            // Link up: open the assistant (ChatGPT voice) from the shell identity, unless told not to.
            ResultLine assistResult = null;
            if (r.ok() && req.openChatgpt) {
                try {
                    assistResult = ResultLine.parse(link.assist());
                } catch (Exception e) {
                    assistResult = ResultLine.of("assist", false).put("reason", "binder:" + e.getClass().getSimpleName());
                }
            }
            final ResultLine assist = assistResult;
            handler.post(() -> {
                if (!r.ok()) {
                    startFailed(r.get("reason"), r, t0);
                    return;
                }
                String addr = r.get("device");
                device = addr == null ? null : adapter.getRemoteDevice(addr);
                method = r.get("method");
                active = true;
                busy = false;
                startedAt = SystemClock.elapsedRealtime();
                Log.i(TAG, "session started device=" + addr + " method=" + method);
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
                        .put("comm", r.get("comm"))
                        .put("assist", assist == null ? "skipped" : (assist.ok() ? "sent" : "failed:" + assist.get("reason")))
                        .put("previous_active", r.get("previous_active"))
                        .put("service_pid", r.get("pid"))
                        .put("max_hold_ms", MAX_HOLD_MS)
                        .put("elapsed_ms", SystemClock.elapsedRealtime() - t0), true);
                updateForeground(getString(R.string.notif_active, r.get("name")),
                        getString(R.string.notif_active_text, method), true);
                startTimers();
            });
        });
    }

    private void startFailed(String reason, ResultLine detail, long t0) {
        busy = false;
        shizuku.unbind();
        ResultLine r = ResultLine.of("start", false).put("reason", reason);
        if (detail != null) {
            r.put("device", detail.get("device")).put("name", detail.get("name"))
                    .put("steps", detail.get("steps")).put("comm", detail.get("comm")).put("error", detail.get("error"));
        }
        r.put("elapsed_ms", SystemClock.elapsedRealtime() - t0);
        fail("start", reason, r);
    }

    // ---------------------------------------------------------------- stop

    private void doStop(BridgeRequest req) {
        final long t0 = SystemClock.elapsedRealtime();
        if (!active || !shizuku.isBound()) {
            finishCommand(ResultLine.of("stop", true).put("note", "not_active")
                    .put("sco_on", audio.isBluetoothScoOn()), false);
            return;
        }
        busy = true;
        stopTimers();
        final IBridgeLink link = shizuku.link();
        final String usedMethod = method;
        final long heldMs = SystemClock.elapsedRealtime() - startedAt;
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
                clearSession();
                Log.i(TAG, "session stopped by command");
                finishCommand(ResultLine.of("stop", r.ok())
                        .put("method", usedMethod)
                        .put("device", r.get("device"))
                        .put("name", r.get("name"))
                        .put("audio_connected", r.get("audio_connected"))
                        .put("restored_active", r.get("restored_active"))
                        .put("reason", r.get("reason"))
                        .put("sco_on", audio.isBluetoothScoOn())
                        .put("held_ms", heldMs)
                        .put("elapsed_ms", SystemClock.elapsedRealtime() - t0), false);
                notifications.notify(NOTIF_RESULT, notification(getString(R.string.notif_stopped), r.get("name"), false, false));
            });
        });
    }

    /** Ends an active session from inside (headset gone, ACL lost, user service died, max hold). */
    private void endSession(String why) {
        Log.i(TAG, "session ending reason=" + why + " device=" + (device == null ? "null" : device.getAddress()));
        stopTimers();
        final IBridgeLink link = shizuku.isBound() ? shizuku.link() : null;
        final String usedMethod = method;
        final String addr = device == null ? null : device.getAddress();
        final long heldMs = SystemClock.elapsedRealtime() - startedAt;
        clearSession();
        busy = true;
        Runnable done = () -> {
            shizuku.unbind();
            busy = false;
            report(this, ResultLine.of("ended", true).put("reason", why).put("method", usedMethod)
                    .put("device", addr).put("held_ms", heldMs).put("sco_on", audio.isBluetoothScoOn()));
            notifications.notify(NOTIF_RESULT, notification(getString(R.string.notif_stopped), why, false, false));
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        };
        if (link == null) {
            done.run();
            return;
        }
        // Release explicitly (restores the previous active device), then unbind.
        worker.execute(() -> {
            try {
                Log.i(TAG, "release on end: " + link.stop(addr));
            } catch (Exception e) {
                Log.w(TAG, "release on end failed: " + e);
            }
            handler.post(done);
        });
    }

    private void clearSession() {
        active = false;
        method = null;
        device = null;
    }

    // ---------------------------------------------------------------- status

    private void doStatus() {
        final boolean held = active;
        ResultLine r = ResultLine.of("status", true)
                .put("active", active)
                .put("method", method)
                .put("device", device == null ? null : device.getAddress())
                .put("name", nameOf(device))
                .put("held_ms", active ? SystemClock.elapsedRealtime() - startedAt : null)
                .put("shizuku_binder", ShizukuLink.binderReady())
                .put("shizuku_bound", shizuku.isBound())
                .put("sco_on", audio.isBluetoothScoOn())
                .put("audio_mode", audio.getMode());
        AudioDeviceInfo comm = audio.getCommunicationDevice();
        r.put("comm_device", comm == null ? null : deviceTypeName(comm.getType()));
        if (shizuku.isBound()) {
            final IBridgeLink link = shizuku.link();
            worker.execute(() -> {
                String s;
                try {
                    s = link.status();
                } catch (Exception e) {
                    s = null;
                }
                final ResultLine svc = s == null ? null : ResultLine.parse(s);
                handler.post(() -> {
                    if (svc != null) {
                        r.put("service_held", svc.get("held")).put("active_device", svc.get("active_device"))
                                .put("active_audio", svc.get("active_audio")).put("hfp_devices", svc.get("hfp_devices"));
                    }
                    publishStatus(r, held);
                });
            });
        } else {
            publishStatus(r, held);
        }
    }

    private void publishStatus(ResultLine r, boolean keepRunning) {
        notifications.notify(NOTIF_RESULT, notification(getString(R.string.notif_status), r.toString(), false, false));
        finishCommand(r, keepRunning);
        if (keepRunning) {
            updateForeground(getString(R.string.notif_active, nameOf(device)),
                    getString(R.string.notif_active_text, method), true);
        }
    }

    // ---------------------------------------------------------------- timers

    private void startTimers() {
        stopTimers();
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
                    handler.postDelayed(this, WATCHDOG_MS);
                }
            }
        };
        handler.postDelayed(watchdog, WATCHDOG_MS);
        maxHold = () -> {
            maxHold = null;
            endSession("max_hold_reached");
        };
        handler.postDelayed(maxHold, MAX_HOLD_MS);
    }

    private void stopTimers() {
        if (watchdog != null) {
            handler.removeCallbacks(watchdog);
            watchdog = null;
        }
        if (maxHold != null) {
            handler.removeCallbacks(maxHold);
            maxHold = null;
        }
    }

    // ---------------------------------------------------------------- helpers

    private void fail(String action, String reason, ResultLine detail) {
        ResultLine r = detail != null ? detail : ResultLine.of(action, false);
        r.put("reason", reason);
        report(this, r);
        notifications.notify(NOTIF_RESULT, notification(getString(R.string.notif_failed), reason, false, false));
        if (!active) {
            shizuku.unbind();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    }

    /** Reports the result; keeps the service in the foreground only while a session stays active. */
    private void finishCommand(ResultLine result, boolean keepRunning) {
        report(this, result);
        if (!keepRunning) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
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
