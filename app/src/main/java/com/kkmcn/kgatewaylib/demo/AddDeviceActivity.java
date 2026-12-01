package com.kkmcn.kgatewaylib.demo;

import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.Spinner;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class AddDeviceActivity extends AppCompatActivity implements KGatewayMgr.KGatewayMgrDelegate {
    private Spinner networkSpinner;
    private EditText editSsid;
    private View layoutWifiPassword;
    private EditText editWifiPassword;
    private Button btnScan;
    private ProgressBar scanProgress;
    private KGatewayMgr mgr;
    private DeviceStore store;
    private final Map<String, KGatewayDevice> found = new LinkedHashMap<>();
    private final List<KGatewayDevice> foundList = new ArrayList<>();
    private ScanAdapter adapter;
    private boolean scanning;
    private ProgressDialog progressDialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), true);
        setContentView(R.layout.activity_add_device);
        setTitle(R.string.add_device);
        if (getSupportActionBar() != null) {
            getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        }

        store = new DeviceStore(this);
        networkSpinner = findViewById(R.id.spinner_network);
        editSsid = findViewById(R.id.edit_ssid);
        layoutWifiPassword = findViewById(R.id.layout_wifi_password);
        editWifiPassword = findViewById(R.id.edit_wifi_password);
        // Lab Wi-Fi used for BLE provision测试 (do not put seq here; LocalSecSession assigns it).
        editSsid.setText("WiFi_2G_Test");
        editWifiPassword.setText("741852963");
        btnScan = findViewById(R.id.btn_scan);
        scanProgress = findViewById(R.id.scan_progress);
        ListView scanList = findViewById(R.id.scan_list);

        ArrayAdapter<CharSequence> netAdapter = ArrayAdapter.createFromResource(
                this, R.array.network_types, android.R.layout.simple_spinner_dropdown_item);
        networkSpinner.setAdapter(netAdapter);
        networkSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                boolean wifi = position == 0;
                editSsid.setVisibility(wifi ? View.VISIBLE : View.GONE);
                layoutWifiPassword.setVisibility(wifi ? View.VISIBLE : View.GONE);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });

        adapter = new ScanAdapter();
        scanList.setAdapter(adapter);
        scanList.setOnItemClickListener((parent, view, position, id) ->
                promptPasswordAndConnect(foundList.get(position)));

        btnScan.setOnClickListener(v -> toggleScan());

        mgr = KGatewayMgr.sharedBeaconManager(this);
        if (mgr != null) {
            mgr.delegate = this;
        }
    }

    @Override
    public boolean onSupportNavigateUp() {
        finish();
        return true;
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopScan();
    }

    private void toggleScan() {
        if (scanning) {
            stopScan();
            return;
        }
        if (!PermissionHelper.hasBlePermissions(this)) {
            PermissionHelper.requestBlePermissions(this);
            return;
        }
        int net = networkSpinner.getSelectedItemPosition();
        if (net == 2) {
            Toast.makeText(this, "LTE is reserved for a future release", Toast.LENGTH_SHORT).show();
            return;
        }
        if (net == 0 && TextUtils.isEmpty(editSsid.getText())) {
            Toast.makeText(this, "Please enter Wi-Fi SSID", Toast.LENGTH_SHORT).show();
            return;
        }
        found.clear();
        foundList.clear();
        adapter.notifyDataSetChanged();
        if (mgr == null) {
            Toast.makeText(this, "BLE not available", Toast.LENGTH_SHORT).show();
            return;
        }
        mgr.delegate = this;
        mgr.startScanning(null, -100);
        setScanning(true);
    }

    private void stopScan() {
        if (mgr != null) {
            mgr.stopScanning();
        }
        setScanning(false);
    }

    private void setScanning(boolean active) {
        scanning = active;
        btnScan.setText(active ? R.string.stop_ble_scan : R.string.start_ble_scan);
        if (scanProgress != null) {
            scanProgress.setVisibility(active ? View.VISIBLE : View.GONE);
        }
    }

    private void promptPasswordAndConnect(KGatewayDevice device) {
        // Match iOS: stop scan + spinner as soon as a device is selected for connect.
        stopScan();
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setHint(R.string.password_hint);
        input.setText(LocalSecCrypto.DEFAULT_PASSWORD);
        new AlertDialog.Builder(this)
                .setTitle(R.string.enter_password)
                .setView(input)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.ok, (d, w) -> {
                    String pwd = input.getText().toString();
                    if (TextUtils.isEmpty(pwd)) {
                        Toast.makeText(this, "Password required", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    connectAndProvision(device, pwd);
                })
                .show();
    }

    private void connectAndProvision(KGatewayDevice device, String password) {
        stopScan();
        showProgress(getString(R.string.connecting));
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
                            Toast.makeText(this, R.string.wrong_password, Toast.LENGTH_LONG).show();
                            promptPasswordAndConnect(device);
                        } else {
                            Toast.makeText(this, "Auth failed: " + code, Toast.LENGTH_LONG).show();
                        }
                        return;
                    }
                    sendProvision(beacon, password);
                }));
            } else if (state == KGConnState.Disconnected) {
                hideProgress();
            }
        }));
    }

    private void sendProvision(KGatewayDevice device, String password) {
        try {
            // Do not set "seq": LocalSecSession overwrites it with a strictly increasing value.
            JSONObject cfg = new JSONObject();
            cfg.put("msg", "config");
            cfg.put("reboot", 1);
            JSONObject common = new JSONObject();
            int net = networkSpinner.getSelectedItemPosition();
            if (net == 0) {
                common.put("network_type", 1);
                JSONObject wifi = new JSONObject();
                wifi.put("type", 0);
                wifi.put("ssid", editSsid.getText().toString());
                wifi.put("password", editWifiPassword.getText().toString());
                wifi.put("dhcp", 1);
                cfg.put("wifi", wifi);
            } else {
                common.put("network_type", 0);
            }
            cfg.put("common", common);

            device.startConfig(cfg, (ok, data, error) -> runOnUiThread(() -> {
                hideProgress();
                if (!ok || data == null) {
                    Toast.makeText(this, "Config failed", Toast.LENGTH_LONG).show();
                    device.disconnect();
                    return;
                }
                try {
                    JSONObject rsp = new JSONObject(new String(data, StandardCharsets.UTF_8));
                    if (rsp.optInt("code", -1) != 0) {
                        Toast.makeText(this, "Config error code=" + rsp.optInt("code"), Toast.LENGTH_LONG).show();
                        device.disconnect();
                        return;
                    }
                    DeviceRecord record = new DeviceRecord();
                    record.wifiMac = device.getWifiMac();
                    record.bleMac = device.getMac();
                    record.name = device.getName();
                    record.password = password;
                    record.hardwareVersion = device.getWifiHardwareVersion();
                    record.softVersion = device.getWifiFirmwareVersion();
                    String bleVer = device.getBleSoftwareVersion();
                    if (!TextUtils.isEmpty(bleVer)) {
                        record.bleVersion = bleVer;
                    }
//                    record.ipAddress = "0.0.0.0";
                    store.upsert(record);

                    device.disconnect();
                    new AlertDialog.Builder(this)
                            .setMessage(R.string.add_success)
                            .setCancelable(false)
                            .setPositiveButton(R.string.ok, (d, w) -> finish())
                            .show();
                } catch (Exception e) {
                    Toast.makeText(this, "Invalid config response", Toast.LENGTH_LONG).show();
                    device.disconnect();
                }
            }));
        } catch (Exception e) {
            hideProgress();
            device.disconnect();
            Toast.makeText(this, "Build config failed", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onBeaconDiscovered(KGatewayDevice[] beacons) {
        if (beacons == null || !scanning) {
            return;
        }
        for (KGatewayDevice b : beacons) {
            if (!b.isConnectable()) {
                continue;
            }
            String ip = b.getWifiIpAddress();
            if (ip != null && !"0.0.0.0".equals(ip) && !"0".equals(ip)) {
                continue;
            }
            String key = b.getMac();
            if (key == null) {
                continue;
            }
            found.put(key, b);
        }
        foundList.clear();
        foundList.addAll(found.values());
        adapter.notifyDataSetChanged();
    }

    @Override
    public void onRawDataDiscovered(android.bluetooth.le.ScanResult beacon) {
    }

    @Override
    public void onCentralBleStateChang(int nNewState) {
    }

    @Override
    public void onScanFailed(int errorCode) {
        stopScan();
        Toast.makeText(this, "Scan failed: " + errorCode, Toast.LENGTH_SHORT).show();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PermissionHelper.REQ_BLE && PermissionHelper.hasBlePermissions(this)) {
            toggleScan();
        }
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

    private class ScanAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return foundList.size();
        }

        @Override
        public Object getItem(int position) {
            return foundList.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            if (convertView == null) {
                convertView = LayoutInflater.from(AddDeviceActivity.this)
                        .inflate(R.layout.item_scan_device, parent, false);
            }
            KGatewayDevice d = foundList.get(position);
            TextView name = convertView.findViewById(R.id.txt_scan_name);
            TextView detail = convertView.findViewById(R.id.txt_scan_detail);
            name.setText(d.getName());
            detail.setText(String.format(Locale.US, "Wi-Fi MAC: %s\nRSSI: %d dBm",
                    d.getWifiMac(), d.getRssi()));
            return convertView;
        }
    }
}
