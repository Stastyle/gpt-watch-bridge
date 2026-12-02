package com.stastyle.gptwatchbridge;

import android.bluetooth.BluetoothAdapter;
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Process;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * A Context for code that runs outside any app, as the shell user, through
 * {@code app_process} (the way scrcpy and Shizuku do it). It wraps the system context and
 * identifies itself as {@code com.android.shell} / uid 2000, so Bluetooth permission checks
 * see the shell user, which holds BLUETOOTH_PRIVILEGED.
 */
final class ShellContext extends ContextWrapper {

    static final String PACKAGE_NAME = "com.android.shell";

    private ShellContext(Context base) {
        super(base);
    }

    /**
     * Wraps a context that already belongs to a shell-identity process (the one Shizuku hands to a
     * user service) so that Bluetooth sees com.android.shell / uid 2000 as the caller.
     */
    static ShellContext wrap(Context base) {
        return base instanceof ShellContext ? (ShellContext) base : new ShellContext(base);
    }

    /**
     * Prepares the fake ActivityThread and takes its system context. Call after
     * Looper.prepareMainLooper(). The ActivityThread's AppBindData and ConfigurationController are
     * filled first; otherwise some OEM builds (Samsung's CompatSandbox) hit a null Configuration
     * while reading display metrics inside getSystemContext(). This mirrors scrcpy's Workarounds.
     */
    static ShellContext create() throws Exception {
        Class<?> atClass = Class.forName("android.app.ActivityThread");
        Constructor<?> ctor = atClass.getDeclaredConstructor();
        ctor.setAccessible(true);
        Object activityThread = ctor.newInstance();
        Field current = atClass.getDeclaredField("sCurrentActivityThread");
        current.setAccessible(true);
        current.set(null, activityThread);

        fillAppInfo(atClass, activityThread);
        fillConfigurationController(atClass, activityThread);

        Method getSystemContext = atClass.getDeclaredMethod("getSystemContext");
        getSystemContext.setAccessible(true);
        return new ShellContext((Context) getSystemContext.invoke(activityThread));
    }

    /** Give the ActivityThread an AppBindData with a minimal ApplicationInfo. */
    private static void fillAppInfo(Class<?> atClass, Object activityThread) {
        try {
            Class<?> abdClass = Class.forName("android.app.ActivityThread$AppBindData");
            Constructor<?> abdCtor = abdClass.getDeclaredConstructor();
            abdCtor.setAccessible(true);
            Object appBindData = abdCtor.newInstance();

            android.content.pm.ApplicationInfo appInfo = new android.content.pm.ApplicationInfo();
            appInfo.packageName = PACKAGE_NAME;
            Field fAppInfo = abdClass.getDeclaredField("appInfo");
            fAppInfo.setAccessible(true);
            fAppInfo.set(appBindData, appInfo);

            Field fBound = atClass.getDeclaredField("mBoundApplication");
            fBound.setAccessible(true);
            fBound.set(activityThread, appBindData);
        } catch (Throwable t) {
            android.util.Log.w(BridgeService.TAG, "fillAppInfo skipped: " + t);
        }
    }

    /** Give the ActivityThread a ConfigurationController holding a default Configuration. */
    @android.annotation.SuppressLint("BlockedPrivateApi") // runs in app_process as shell, where hidden-API limits do not apply
    private static void fillConfigurationController(Class<?> atClass, Object activityThread) {
        try {
            Class<?> ccClass = Class.forName("android.app.ConfigurationController");
            Class<?> atInternal = Class.forName("android.app.ActivityThreadInternal");
            Constructor<?> ccCtor = ccClass.getDeclaredConstructor(atInternal);
            ccCtor.setAccessible(true);
            Object cc = ccCtor.newInstance(activityThread);

            Method setConfig = ccClass.getDeclaredMethod("setConfiguration", android.content.res.Configuration.class);
            setConfig.setAccessible(true);
            setConfig.invoke(cc, new android.content.res.Configuration());

            Field fCc = atClass.getDeclaredField("mConfigurationController");
            fCc.setAccessible(true);
            fCc.set(activityThread, cc);
        } catch (Throwable t) {
            android.util.Log.w(BridgeService.TAG, "fillConfigurationController skipped: " + t);
        }
    }

    /**
     * A BluetoothAdapter whose calls carry the shell attribution. Several ways of getting one are
     * tried, because the hidden entry points move between Android versions; each attempt is logged.
     * Returns the first adapter that reports STATE_ON, else the last one obtained (or null).
     */
    BluetoothAdapter adapter() {
        bootstrapBluetoothServiceManager();
        BluetoothAdapter last = null;
        String[] names = {"createAdapter(Context)", "ctor(IBluetoothManager,Context)",
                "getSystemService(BluetoothManager)", "getDefaultAdapter()"};
        for (int i = 0; i < names.length; i++) {
            try {
                BluetoothAdapter a;
                switch (i) {
                    case 0: {
                        Method create = BluetoothAdapter.class.getDeclaredMethod("createAdapter", Context.class);
                        create.setAccessible(true);
                        a = (BluetoothAdapter) create.invoke(null, this);
                        break;
                    }
                    case 1: {
                        a = adapterFromBinder();
                        break;
                    }
                    case 2: {
                        android.bluetooth.BluetoothManager bm = getSystemService(android.bluetooth.BluetoothManager.class);
                        a = bm == null ? null : bm.getAdapter();
                        break;
                    }
                    default:
                        a = BluetoothAdapter.getDefaultAdapter();
                }
                if (a == null) {
                    android.util.Log.w(BridgeService.TAG, "adapter via " + names[i] + ": null");
                    continue;
                }
                int state = a.getState();
                android.util.Log.i(BridgeService.TAG, "adapter via " + names[i] + ": state=" + state);
                last = a;
                if (state == BluetoothAdapter.STATE_ON) return a;
            } catch (Throwable t) {
                Throwable root = t;
                while (root.getCause() != null && root.getCause() != root) root = root.getCause();
                android.util.Log.w(BridgeService.TAG, "adapter via " + names[i] + " failed: " + root);
            }
        }
        if (last == null) probe();
        return last;
    }

    /**
     * In app_process (no real app bootstrap) BluetoothFrameworkInitializer's BluetoothServiceManager
     * is never set, so createAdapter() NPEs on getBluetoothManagerServiceRegisterer(). Construct one
     * and register it, the way scrcpy wires its own service managers. No-op if already set.
     */
    private static boolean btBootstrapped;

    private static void bootstrapBluetoothServiceManager() {
        if (btBootstrapped) return;
        btBootstrapped = true;
        try {
            Class<?> bsmClass = Class.forName("android.os.BluetoothServiceManager");
            Constructor<?> ctor = bsmClass.getDeclaredConstructor();
            ctor.setAccessible(true);
            Object bsm = ctor.newInstance();
            Class<?> bfiClass = null;
            for (String name : new String[]{"android.bluetooth.BluetoothFrameworkInitializer",
                    "android.os.BluetoothFrameworkInitializer"}) {
                try { bfiClass = Class.forName(name); break; } catch (ClassNotFoundException ignore) { }
            }
            if (bfiClass == null) throw new ClassNotFoundException("BluetoothFrameworkInitializer");
            Method set = bfiClass.getDeclaredMethod("setBluetoothServiceManager", bsmClass);
            set.setAccessible(true);
            set.invoke(null, bsm);
            android.util.Log.i(BridgeService.TAG, "BluetoothServiceManager registered via " + bfiClass.getName());
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            android.util.Log.w(BridgeService.TAG, "bootstrapBluetoothServiceManager: " + root);
        }
    }

    /** Builds a BluetoothAdapter from the live bluetooth_manager binder and this context. */
    private BluetoothAdapter adapterFromBinder() throws Exception {
        Class<?> smClass = Class.forName("android.os.ServiceManager");
        android.os.IBinder binder = (android.os.IBinder)
                smClass.getMethod("getService", String.class).invoke(null, "bluetooth_manager");
        if (binder == null) return null;
        Class<?> stub = Class.forName("android.bluetooth.IBluetoothManager$Stub");
        Object mgr = stub.getMethod("asInterface", android.os.IBinder.class).invoke(null, binder);
        Class<?> iface = Class.forName("android.bluetooth.IBluetoothManager");
        Constructor<BluetoothAdapter> c = BluetoothAdapter.class.getDeclaredConstructor(iface, Context.class);
        c.setAccessible(true);
        return c.newInstance(mgr, this);
    }

    /** One-shot diagnostic: logs the BluetoothAdapter/Manager API shape and the IBluetoothManager binder. */
    private void probe() {
        try {
            for (Constructor<?> c : BluetoothAdapter.class.getDeclaredConstructors()) {
                android.util.Log.i(BridgeService.TAG, "PROBE BluetoothAdapter ctor " + c);
            }
            for (Method m : BluetoothAdapter.class.getDeclaredMethods()) {
                if (m.getReturnType() == BluetoothAdapter.class) {
                    android.util.Log.i(BridgeService.TAG, "PROBE BluetoothAdapter factory " + m);
                }
            }
            for (Constructor<?> c : android.bluetooth.BluetoothManager.class.getDeclaredConstructors()) {
                android.util.Log.i(BridgeService.TAG, "PROBE BluetoothManager ctor " + c);
            }
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method get = sm.getMethod("getService", String.class);
            for (String svc : new String[]{"bluetooth_manager", "bluetooth"}) {
                Object b = get.invoke(null, svc);
                android.util.Log.i(BridgeService.TAG, "PROBE ServiceManager " + svc + " = " + b);
            }
            Object svc = getSystemService(Context.BLUETOOTH_SERVICE);
            android.util.Log.i(BridgeService.TAG, "PROBE getSystemService(bluetooth)=" + svc);
            android.util.Log.i(BridgeService.TAG, "PROBE attributionSource=" + getAttributionSource());
        } catch (Throwable t) {
            android.util.Log.w(BridgeService.TAG, "probe failed: " + t);
        }
    }

    @Override
    public String getPackageName() {
        return PACKAGE_NAME;
    }

    @Override
    public String getOpPackageName() {
        return PACKAGE_NAME;
    }

    @Override
    public AttributionSource getAttributionSource() {
        return new AttributionSource.Builder(Process.SHELL_UID).setPackageName(PACKAGE_NAME).build();
    }

    @Override
    public Context getApplicationContext() {
        return this;
    }

    /** Android 14+ asks contexts for their device id. */
    public int getDeviceId() {
        return 0;
    }
}
