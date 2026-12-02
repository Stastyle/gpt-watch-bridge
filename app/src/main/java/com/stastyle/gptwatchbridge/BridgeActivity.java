package com.stastyle.gptwatchbridge;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * Invisible entry point. Parses the extras, makes sure the Bluetooth permission is granted,
 * hands the request to {@link BridgeService} and finishes at once.
 * <pre>
 * am start -n com.stastyle.gptwatchbridge/.BridgeActivity --es action start --es address AA:BB:CC:DD:EE:FF [--ez open_chatgpt false] [--ei comm_mode 1]
 * am start -n com.stastyle.gptwatchbridge/.BridgeActivity --es action stop
 * am start -n com.stastyle.gptwatchbridge/.BridgeActivity --es action status
 * </pre>
 */
public class BridgeActivity extends Activity {

    private static final int REQ_PERMISSIONS = 1;

    private BridgeRequest request;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Bundle extras = getIntent().getExtras();
        boolean fromLauncher = extras == null || !extras.containsKey(BridgeRequest.EXTRA_ACTION);
        try {
            request = BridgeRequest.parse(
                    str(extras, BridgeRequest.EXTRA_ACTION),
                    str(extras, BridgeRequest.EXTRA_ADDRESS),
                    str(extras, BridgeRequest.EXTRA_TIMEOUT_MS),
                    str(extras, BridgeRequest.EXTRA_COMM_MODE),
                    str(extras, BridgeRequest.EXTRA_OPEN_CHATGPT));
        } catch (IllegalArgumentException e) {
            BridgeService.report(this, ResultLine.of("invalid", false).put("reason", e.getMessage()));
            Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        if (fromLauncher) {
            Toast.makeText(this, R.string.toast_usage, Toast.LENGTH_LONG).show();
        }
        List<String> missing = missingPermissions();
        if (missing.isEmpty()) {
            dispatch();
        } else {
            requestPermissions(missing.toArray(new String[0]), REQ_PERMISSIONS);
        }
    }

    private static String str(Bundle b, String key) {
        if (b == null) return null;
        Object o = b.get(key);
        return o == null ? null : String.valueOf(o);
    }

    private List<String> missingPermissions() {
        List<String> m = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            m.add(Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            m.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        return m;
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
            dispatch();
        } else {
            BridgeService.report(this, ResultLine.of(request.actionName(), false)
                    .put("reason", "permission_denied")
                    .put("permission", "BLUETOOTH_CONNECT"));
            Toast.makeText(this, R.string.toast_permission_denied, Toast.LENGTH_LONG).show();
            finish();
        }
    }

    private void dispatch() {
        Intent svc = new Intent(this, BridgeService.class);
        svc.putExtra(BridgeRequest.EXTRA_ACTION, request.actionName());
        if (request.address != null) svc.putExtra(BridgeRequest.EXTRA_ADDRESS, request.address);
        svc.putExtra(BridgeRequest.EXTRA_TIMEOUT_MS, request.timeoutMs);
        svc.putExtra(BridgeRequest.EXTRA_COMM_MODE, request.commMode);
        svc.putExtra(BridgeRequest.EXTRA_OPEN_CHATGPT, request.openChatgpt);
        startForegroundService(svc);
        finish();
    }
}
