package com.kkmcn.kgatewaylib.demo;

import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.WindowCompat;

import com.kkmcn.kgatewaylib.KGConnState;
import com.kkmcn.kgatewaylib.KGErrorCode;
import com.kkmcn.kgatewaylib.KGatewayDevice;
import com.kkmcn.kgatewaylib.KGatewayMgr;
import com.kkmcn.kgatewaylib.security.LocalSecCrypto;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class MainActivity extends AppCompatActivity implements KGatewayMgr.KGatewayMgrDelegate {
    private static final long PERIOD_MS = 30_000L;
    private static final long SCAN_MS = 4_000L;

    private DeviceStore store;
    private List<DeviceRecord> devices = new ArrayList<>();
    private DeviceListAdapter adapter;
    private TextView emptyView;
    private KGatewayMgr mgr;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Set<String> seenThisScan = new HashSet<>();
    private ProgressDialog progressDialog;
    private DeviceRecord pendingConnectRecord;
    private String pendingConnectPassword;
    private boolean connectScanActive;

    private final Runnable periodScan = new Runnable() {
        @Override
        public void run() {
            startPeriodScan();
            handler.postDelayed(this, PERIOD_MS);
        }
    };

    private final Runnable stopScanRunnable = () -> {
        if (mgr != null) {
            mgr.stopScanning();
            applyMissCounts();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // targetSdk 35 enables edge-to-edge; keep content below system bars for this demo.
        WindowCompat.setDecorFitsSystemWindows(getWindow(), true);
        setContentView(R.layout.activity_main);
        setTitle(R.string.app_name);

        store = new DeviceStore(this);
        devices = store.loadAll();

        ListView listView = findViewById(R.id.device_list);
        emptyView = findViewById(R.id.empty_view);
        adapter = new DeviceListAdapter();
        listView.setAdapter(adapter);
        listView.setEmptyView(emptyView);
        listView.setOnItemClickListener((parent, view, position, id) -> onDeviceClicked(devices.get(position)));

        mgr = KGatewayMgr.sharedBeaconManager(this);
        if (mgr != null) {
            mgr.delegate = this;
        }

        if (!PermissionHelper.hasBlePermissions(this)) {
            PermissionHelper.requestBlePermissions(this);
        }
        refreshEmpty();
    }

    @Override
    protected void onResume() {
        super.onResume();
        devices = store.loadAll();
        adapter.notifyDataSetChanged();
        refreshEmpty();
        if (mgr != null) {
            mgr.delegate = this;
        }
        handler.removeCallbacks(periodScan);
        handler.post(periodScan);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(periodScan);
        handler.removeCallbacks(stopScanRunnable);
        if (mgr != null) {
            mgr.stopScanning();
        }
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.main_menu, menu);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem item) {
        if (item.getItemId() == R.id.menu_add_device) {
            startActivity(new Intent(this, AddDeviceActivity.class));
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PermissionHelper.REQ_BLE && !PermissionHelper.hasBlePermissions(this)) {
            Toast.makeText(this, "Bluetooth/Location permission is required", Toast.LENGTH_LONG).show();
        }
    }

    private void startPeriodScan() {
        if (mgr == null || !PermissionHelper.hasBlePermissions(this)) {
            return;
        }
        seenThisScan.clear();
        mgr.startScanning(null, -100);
        handler.removeCallbacks(stopScanRunnable);
        handler.postDelayed(stopScanRunnable, SCAN_MS);
    }

    private void applyMissCounts() {
        boolean changed = false;
        for (DeviceRecord r : devices) {
            String key = DeviceStore.normalize(r.wifiMac);
            if (seenThisScan.contains(key)) {
                if (r.missScanCount != 0 || !r.bleConfigurable) {
                    r.missScanCount = 0;
                    r.bleConfigurable = true;
                    changed = true;
                }
            } else {
                r.missScanCount++;
                if (r.missScanCount >= 3 && r.bleConfigurable) {
                    r.bleConfigurable = false;
                    changed = true;
                }
            }
        }
        if (changed) {
            store.saveAll(devices);
            adapter.notifyDataSetChanged();
        }
    }

    private void onDeviceClicked(DeviceRecord record) {
        new AlertDialog.Builder(this)
                .setMessage(R.string.connect_hint)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.ok, (d, w) -> connectSavedDevice(record, record.password))
                .show();
    }

    private void connectSavedDevice(DeviceRecord record, String password) {
        if (mgr == null || !PermissionHelper.hasBlePermissions(this)) {
            PermissionHelper.requestBlePermissions(this);
            return;
        }
        showProgress(getString(R.string.connecting));
        pendingConnectRecord = record;
        pendingConnectPassword = password;
        connectScanActive = true;
        mgr.stopScanning();
        // Filter by Wi-Fi MAC from advertisement (see KGatewayMgr.scanMACFilter).
        String filter = record.wifiMac;
        if (!TextUtils.isEmpty(filter)) {
            // Escape regex metacharacters; Pattern.matches is used in the library.
            filter = java.util.regex.Pattern.quote(filter);
        }
        mgr.startScanning(filter, -100);
        handler.postDelayed(() -> {
            if (!connectScanActive) {
                return;
            }
            connectScanActive = false;
            mgr.stopScanning();
            hideProgress();
            Toast.makeText(this, "Device not found. Make sure it is advertising.", Toast.LENGTH_LONG).show();
            pendingConnectRecord = null;
            pendingConnectPassword = null;
        }, 8000);
    }

    private void startConnectToDevice(KGatewayDevice device, DeviceRecord record, String password) {
        connectScanActive = false;
        mgr.stopScanning();
        device.setLocalPassword(password);
        device.connectEnhanced(20, (beacon, state, reason) -> runOnUiThread(() -> {
            if (state == KGConnState.Connected) {
                beacon.authenticate((ok, data, error) -> runOnUiThread(() -> {
                    if (!ok) {
                        hideProgress();
                        try {
                            beacon.disconnect();
                        } catch (Exception ignored) {
                        }
                        int code = error != null ? error.errorCode : 0;
                        if (code == LocalSecCrypto.ERR_AUTH_FAIL
                                || code == KGErrorCode.CfgLocalSecurityFailed
                                || code == KGErrorCode.CfgLocalPasswordMissing) {
                            promptPassword(record);
                        } else {
                            Toast.makeText(this, "Auth failed: " + code, Toast.LENGTH_LONG).show();
                        }
                        return;
                    }
                    fetchParaAndOpen(beacon, record);
                }));
            } else if (state == KGConnState.Disconnected) {
                hideProgress();
            }
        }));
    }

    private void promptPassword(DeviceRecord record) {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setHint(R.string.password_hint);
        new AlertDialog.Builder(this)
                .setTitle(R.string.enter_password)
                .setMessage(R.string.wrong_password)
                .setView(input)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.ok, (d, w) -> {
                    String pwd = input.getText().toString();
                    if (TextUtils.isEmpty(pwd)) {
                        return;
                    }
                    record.password = pwd;
                    store.upsert(record);
                    connectSavedDevice(record, pwd);
                })
                .show();
    }

    private void fetchParaAndOpen(KGatewayDevice device, DeviceRecord record) {
        try {
            JSONObject req = new JSONObject();
            req.put("msg", "getPara");
            device.startConfig(req, (ok, data, error) -> runOnUiThread(() -> {
                hideProgress();
                if (!ok || data == null) {
                    Toast.makeText(this, "getPara failed", Toast.LENGTH_LONG).show();
                    device.disconnect();
                    return;
                }
                try {
                    JSONObject para = new JSONObject(new String(data, StandardCharsets.UTF_8));
                    String bleVer = device.getBleSoftwareVersion();
                    if (!TextUtils.isEmpty(bleVer)) {
                        record.bleVersion = bleVer;
                    }
                    JSONObject common = para.optJSONObject("common");
                    if (common != null && !TextUtils.isEmpty(common.optString("name"))) {
                        record.name = common.optString("name");
                    }
                    if (!TextUtils.isEmpty(para.optString("ver"))) {
                        record.softVersion = para.optString("ver");
                    }
                    if (!TextUtils.isEmpty(para.optString("hver"))) {
                        record.hardwareVersion = para.optString("hver");
                    }
                    store.upsert(record);

                    DemoSession.device = device;
                    DemoSession.lastGetPara = para;
                    DemoSession.record = record;
                    startActivity(new Intent(this, DeviceConfigActivity.class));
                } catch (Exception e) {
                    Toast.makeText(this, "Invalid getPara response", Toast.LENGTH_LONG).show();
                    device.disconnect();
                }
            }));
        } catch (Exception e) {
            hideProgress();
            device.disconnect();
        }
    }

    @Override
    public void onBeaconDiscovered(KGatewayDevice[] beacons) {
        if (beacons == null) {
            return;
        }
        if (connectScanActive && pendingConnectRecord != null) {
            String want = DeviceStore.normalize(pendingConnectRecord.wifiMac);
            for (KGatewayDevice b : beacons) {
                if (want.equals(DeviceStore.normalize(b.getWifiMac())) && b.isConnectable()) {
                    DeviceRecord record = pendingConnectRecord;
                    String password = pendingConnectPassword;
                    pendingConnectRecord = null;
                    pendingConnectPassword = null;
                    startConnectToDevice(b, record, password);
                    return;
                }
            }
        }
        boolean changed = false;
        for (KGatewayDevice b : beacons) {
            String wifiMac = b.getWifiMac();
            if (TextUtils.isEmpty(wifiMac)) {
                continue;
            }
            String key = DeviceStore.normalize(wifiMac);
            seenThisScan.add(key);
            for (DeviceRecord r : devices) {
                if (!DeviceStore.normalize(r.wifiMac).equals(key)) {
                    continue;
                }
                String name = b.getName();
                String ip = b.getWifiIpAddress();
                if (ip == null || ip.isEmpty()) {
                    ip = "0.0.0.0";
                }
                boolean upd = false;
                if (!TextUtils.isEmpty(name) && !name.equals(r.name)) {
                    r.name = name;
                    upd = true;
                }
                if (!ip.equals(r.ipAddress)) {
                    r.ipAddress = ip;
                    upd = true;
                }
                if (!TextUtils.isEmpty(b.getMac()) && !b.getMac().equalsIgnoreCase(r.bleMac)) {
                    r.bleMac = b.getMac();
                    upd = true;
                }
                if (!TextUtils.isEmpty(b.getWifiFirmwareVersion())) {
                    r.softVersion = b.getWifiFirmwareVersion();
                }
                if (!TextUtils.isEmpty(b.getWifiHardwareVersion())) {
                    r.hardwareVersion = b.getWifiHardwareVersion();
                }
                r.bleConfigurable = true;
                r.missScanCount = 0;
                if (upd) {
                    changed = true;
                }
            }
        }
        if (changed) {
            store.saveAll(devices);
            adapter.notifyDataSetChanged();
        }
    }

    @Override
    public void onRawDataDiscovered(android.bluetooth.le.ScanResult beacon) {
    }

    @Override
    public void onCentralBleStateChang(int nNewState) {
    }

    @Override
    public void onScanFailed(int errorCode) {
    }

    private void showProgress(String msg) {
        hideProgress();
        progressDialog = ProgressDialog.show(this, null, msg, true, false);
    }

    private void hideProgress() {
        if (progressDialog != null && progressDialog.isShowing()) {
            progressDialog.dismiss();
        }
        progressDialog = null;
    }

    private void refreshEmpty() {
        emptyView.setVisibility(devices.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private class DeviceListAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return devices.size();
        }

        @Override
        public Object getItem(int position) {
            return devices.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            if (convertView == null) {
                convertView = LayoutInflater.from(MainActivity.this)
                        .inflate(R.layout.item_device, parent, false);
            }
            DeviceRecord r = devices.get(position);
            TextView nameView = convertView.findViewById(R.id.txt_name);
            TextView detailView = convertView.findViewById(R.id.txt_detail);

            String title = TextUtils.isEmpty(r.name) ? r.wifiMac : r.name;
            if (r.bleConfigurable) {
                String suffix = " (" + getString(R.string.ble_configurable) + ")";
                SpannableString ss = new SpannableString(title + suffix);
                ss.setSpan(new ForegroundColorSpan(getResources().getColor(R.color.ble_configurable_green)),
                        title.length(), title.length() + suffix.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                nameView.setText(ss);
            } else {
                nameView.setText(title);
                nameView.setTextColor(Color.BLACK);
            }
            detailView.setText("BLE: " + nullToDash(r.bleMac)
                    + "\nWi-Fi MAC: " + nullToDash(r.wifiMac)
                    + "\nIP: " + nullToDash(r.ipAddress));
            return convertView;
        }
    }

    private static String nullToDash(String s) {
        return TextUtils.isEmpty(s) ? "-" : s;
    }
}
