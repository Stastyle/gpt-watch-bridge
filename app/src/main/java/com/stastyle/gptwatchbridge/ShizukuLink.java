package com.stastyle.gptwatchbridge;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.util.function.Consumer;

import rikka.shizuku.Shizuku;

/**
 * Client side of the privileged path: waits for the Shizuku binder, gets the Shizuku permission
 * (a one-time dialog), binds {@link BridgeLinkService} as a Shizuku user service and hands the
 * {@link IBridgeLink} to the caller. All callbacks run on the main thread.
 */
final class ShizukuLink {

    private static final String TAG = BridgeService.TAG;
    private static final int REQ_SHIZUKU = 7;
    static final long BINDER_WAIT_MS = 3000;
    static final long PERMISSION_WAIT_MS = 60_000;
    static final long BIND_WAIT_MS = 15_000;

    /** Why the privileged path is not usable; null when it is. */
    static final String UNAVAILABLE = "shizuku_not_running";
    static final String DENIED = "shizuku_permission_denied";
    static final String BIND_TIMEOUT = "shizuku_bind_timeout";
    static final String DIED = "shizuku_service_died";

    private final Context ctx;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Shizuku.UserServiceArgs args;
    private ServiceConnection connection;
    private IBridgeLink link;
    private Runnable onDied;

    ShizukuLink(Context ctx) {
        this.ctx = ctx;
        this.args = new Shizuku.UserServiceArgs(new ComponentName(ctx.getPackageName(), BridgeLinkService.class.getName()))
                .daemon(false)
                .processNameSuffix("link")
                .debuggable(BuildConfig.DEBUG)
                .version(BuildConfig.VERSION_CODE);
    }

    IBridgeLink link() {
        return link;
    }

    boolean isBound() {
        return link != null && link.asBinder().isBinderAlive();
    }

    /** True once the Shizuku server has handed us its binder (it does so shortly after process start). */
    static boolean binderReady() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Waits briefly for the Shizuku binder (it arrives asynchronously after process start), then
     * calls {@code done} with null if Shizuku is usable, else with {@link #UNAVAILABLE}.
     */
    void whenBinderReady(Consumer<String> done) {
        if (binderReady()) {
            done.accept(null);
            return;
        }
        final long deadline = SystemClock.elapsedRealtime() + BINDER_WAIT_MS;
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (binderReady()) {
                    done.accept(null);
                } else if (SystemClock.elapsedRealtime() >= deadline) {
                    done.accept(UNAVAILABLE);
                } else {
                    handler.postDelayed(this, 200);
                }
            }
        }, 200);
    }

    /** Ensures the Shizuku permission, showing Shizuku's dialog if needed; {@code done} gets null or a reason. */
    void ensurePermission(Consumer<String> done, Runnable onDialogShown) {
        if (!binderReady()) {
            done.accept(UNAVAILABLE);
            return;
        }
        try {
            if (Shizuku.isPreV11()) {
                done.accept("shizuku_too_old");
                return;
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                done.accept(null);
                return;
            }
            if (Shizuku.shouldShowRequestPermissionRationale()) {
                // The user chose "deny" before; Shizuku will not ask again.
                done.accept(DENIED);
                return;
            }
            final boolean[] finished = {false};
            final Shizuku.OnRequestPermissionResultListener listener = new Shizuku.OnRequestPermissionResultListener() {
                @Override
                public void onRequestPermissionResult(int requestCode, int grantResult) {
                    if (requestCode != REQ_SHIZUKU || finished[0]) return;
                    finished[0] = true;
                    Shizuku.removeRequestPermissionResultListener(this);
                    handler.post(() -> done.accept(grantResult == PackageManager.PERMISSION_GRANTED ? null : DENIED));
                }
            };
            Shizuku.addRequestPermissionResultListener(listener);
            Shizuku.requestPermission(REQ_SHIZUKU);
            if (onDialogShown != null) onDialogShown.run();
            handler.postDelayed(() -> {
                if (finished[0]) return;
                finished[0] = true;
                Shizuku.removeRequestPermissionResultListener(listener);
                done.accept(DENIED + "_timeout");
            }, PERMISSION_WAIT_MS);
        } catch (Throwable t) {
            Log.w(TAG, "shizuku permission check failed: " + t);
            done.accept("shizuku_error:" + t.getClass().getSimpleName());
        }
    }

    /** Binds the user service; {@code done} gets the link, or null with the reason in {@code failed}. */
    void bind(Consumer<IBridgeLink> done, Consumer<String> failed, Runnable died) {
        if (isBound()) {
            done.accept(link);
            return;
        }
        this.onDied = died;
        final boolean[] finished = {false};
        connection = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder binder) {
                Log.i(TAG, "user service bound: " + binder);
                if (binder == null || !binder.pingBinder()) {
                    if (!finished[0]) { finished[0] = true; handler.post(() -> failed.accept(DIED)); }
                    return;
                }
                link = IBridgeLink.Stub.asInterface(binder);
                try {
                    binder.linkToDeath(() -> handler.post(ShizukuLink.this::serviceDied), 0);
                } catch (Exception e) {
                    Log.w(TAG, "linkToDeath failed: " + e);
                }
                if (!finished[0]) { finished[0] = true; handler.post(() -> done.accept(link)); }
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                Log.i(TAG, "user service disconnected");
                handler.post(ShizukuLink.this::serviceDied);
            }
        };
        try {
            Shizuku.bindUserService(args, connection);
        } catch (Throwable t) {
            Log.w(TAG, "bindUserService failed: " + t);
            connection = null;
            finished[0] = true;
            failed.accept("shizuku_bind_failed:" + t.getClass().getSimpleName());
            return;
        }
        handler.postDelayed(() -> {
            if (finished[0]) return;
            finished[0] = true;
            unbind();
            failed.accept(BIND_TIMEOUT);
        }, BIND_WAIT_MS);
    }

    private void serviceDied() {
        if (link == null && connection == null) return;
        link = null;
        connection = null;
        Runnable r = onDied;
        onDied = null;
        if (r != null) r.run();
    }

    /** Unbinds (Shizuku then calls destroy() in the service, which releases the link and exits). */
    void unbind() {
        onDied = null;
        link = null;
        if (connection == null) return;
        ServiceConnection c = connection;
        connection = null;
        try {
            Shizuku.unbindUserService(args, c, true);
        } catch (Throwable t) {
            Log.w(TAG, "unbindUserService failed: " + t);
        }
    }
}
