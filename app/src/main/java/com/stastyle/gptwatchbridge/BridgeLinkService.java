package com.stastyle.gptwatchbridge;

import android.content.Context;
import android.os.Process;
import android.util.Log;

/**
 * Shizuku user service: a process that Shizuku starts under the shell identity (uid 2000, which
 * holds BLUETOOTH_PRIVILEGED) with this APK on its classpath, and keeps alive for as long as
 * {@link BridgeService} stays bound to it. It hosts {@link HfpLink}, so the privileged
 * setActiveDevice + SCO sequence runs with the right identity, and the SCO link survives for as
 * long as the binding does. No Touchless change and no root are needed; the one-time cost is the
 * Shizuku permission dialog for this app.
 *
 * <p>Shizuku (API 13+) passes a Context created from the system context for this package; it is
 * wrapped in {@link ShellContext} so Bluetooth permission checks see com.android.shell / uid 2000,
 * the combination already proven from the command-line helper.
 */
public final class BridgeLinkService extends IBridgeLink.Stub {

    private static final String TAG = BridgeService.TAG;

    private final HfpLink link;

    /** Constructor used by Shizuku (API 13+). */
    public BridgeLinkService(Context context) {
        Log.i(TAG, "user service starting pid=" + Process.myPid() + " uid=" + Process.myUid());
        this.link = new HfpLink(ShellContext.wrap(context));
    }

    /** Constructor used by older Shizuku versions: builds the system context itself. */
    public BridgeLinkService() throws Exception {
        Log.i(TAG, "user service starting (no context) pid=" + Process.myPid() + " uid=" + Process.myUid());
        this.link = new HfpLink(ShellContext.create());
    }

    @Override
    public String start(String address, int timeoutMs, int commMode) {
        return guard("start", () -> link.start(address, timeoutMs, commMode));
    }

    @Override
    public String assist() {
        return guard("assist", link::assist);
    }

    @Override
    public String stop(String address) {
        return guard("stop", () -> link.stop(address, null));
    }

    @Override
    public String status() {
        return guard("status", link::status);
    }

    @Override
    public boolean isHeld() {
        return link.isHeld();
    }

    @Override
    public void destroy() {
        Log.i(TAG, "user service destroy");
        try {
            link.close();
        } catch (Throwable t) {
            Log.w(TAG, "close on destroy failed: " + t);
        }
        System.exit(0);
    }

    private interface Op { ResultLine run() throws Exception; }

    private static String guard(String action, Op op) {
        try {
            ResultLine r = op.run();
            Log.i(TAG, "user service " + r);
            return r.toString();
        } catch (Throwable t) {
            Log.w(TAG, "user service " + action + " failed", t);
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            return ResultLine.of(action, false).put("reason", "exception").put("error", root.toString()).toString();
        }
    }
}
