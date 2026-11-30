package com.kkmcn.kgatewaylib.demo;

import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.Intent;
import android.os.Bundle;
import android.text.TextUtils;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.WindowCompat;

import com.kkmcn.kgatewaylib.KGatewayDevice;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;

public class DeviceConfigActivity extends AppCompatActivity {
    private TextView infoView;
    private ProgressDialog progressDialog;
    private KGatewayDevice device;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), true);
        setContentView(R.layout.activity_device_config);
        setTitle("Device configuration");
        if (getSupportActionBar() != null) {
            getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        }

        device = DemoSession.device;
        if (device == null || !device.isConnected()) {
            Toast.makeText(this, "No active BLE connection", Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        infoView = findViewById(R.id.txt_info);
        bindInfo(DemoSession.lastGetPara);

        findViewById(R.id.btn_mqtt).setOnClickListener(v -> sendMqtt());
        findViewById(R.id.btn_http).setOnClickListener(v -> sendHttp());
        findViewById(R.id.btn_cert).setOnClickListener(v ->
                startActivity(new Intent(this, CertConfigActivity.class)));
        findViewById(R.id.btn_reboot).setOnClickListener(v -> sendReboot());
        findViewById(R.id.btn_upgrade).setOnClickListener(v -> sendUpgrade());
        findViewById(R.id.btn_reset_config).setOnClickListener(v -> confirmResetConfiguration());
    }

    @Override
    public boolean onSupportNavigateUp() {
        finish();
        return true;
    }

    @Override
    protected void onDestroy() {
        if (isFinishing() && DemoSession.device != null) {
            try {
                DemoSession.device.disconnect();
            } catch (Exception ignored) {
            }
            DemoSession.device = null;
            DemoSession.lastGetPara = null;
        }
        super.onDestroy();
    }

    private void bindInfo(JSONObject para) {
        if (para == null) {
            infoView.setText("No getPara data");
            return;
        }
        JSONObject common = para.optJSONObject("common");
        String protocol = common != null ? common.optString("protocol", "-") : "-";
        int networkType = common != null ? common.optInt("network_type", -1) : -1;
        String wan = networkTypeLabel(networkType);
        String bleVer = DemoSession.record != null ? DemoSession.record.bleVersion : "";
        if (TextUtils.isEmpty(bleVer)) {
            bleVer = para.optString("ble_ver", "-");
        }
        infoView.setText(
                "Model: " + para.optString("model", "-") + "\n"
                        + "Software: " + para.optString("ver", "-") + "\n"
                        + "Hardware: " + para.optString("hver", "-") + "\n"
                        + "BLE version: " + bleVer + "\n"
                        + "WAN type: " + wan + "\n"
                        + "Protocol: " + protocol
        );
    }

    private static String networkTypeLabel(int type) {
        switch (type) {
            case 0:
                return "Ethernet";
            case 1:
                return "Wi-Fi";
            case 2:
                return "LTE";
            default:
                return "Unknown (" + type + ")";
        }
    }

    private void sendMqtt() {
        try {
            // seq is assigned by LocalSecSession (hello/auth/config each +1).
            JSONObject cfg = new JSONObject();
            cfg.put("msg", "config");
            JSONObject mqtt = new JSONObject();
            mqtt.put("mhost", "api.kkmiot.com");
            mqtt.put("mport", 61613);
            mqtt.put("publish_topic", "kbeacon/mydevice/{mac}");
            mqtt.put("client_id", "{mac}");
            mqtt.put("musername", "kkmtest");
            mqtt.put("mpassword", "testpassword");
            mqtt.put("mssl", 0);
            cfg.put("mqtt", mqtt);
            JSONObject common = new JSONObject();
            common.put("protocol", "mqtt");
            cfg.put("common", common);
            sendConfig(cfg, "MQTT configured");
        } catch (Exception e) {
            Toast.makeText(this, "Build MQTT JSON failed", Toast.LENGTH_SHORT).show();
        }
    }

    private void sendHttp() {
        try {
            JSONObject cfg = new JSONObject();
            cfg.put("msg", "config");
            JSONObject http = new JSONObject();
            http.put("hurl", "http://api.kkmiot.cn:8091/postdata");
            http.put("hssl", 0);
            cfg.put("http", http);
            JSONObject common = new JSONObject();
            common.put("protocol", "http");
            cfg.put("common", common);
            sendConfig(cfg, "HTTP configured");
        } catch (Exception e) {
            Toast.makeText(this, "Build HTTP JSON failed", Toast.LENGTH_SHORT).show();
        }
    }

    private void sendReboot() {
        try {
            JSONObject cfg = new JSONObject();
            cfg.put("msg", "reboot");
            sendConfig(cfg, "Reboot command sent");
        } catch (Exception e) {
            Toast.makeText(this, "Build reboot JSON failed", Toast.LENGTH_SHORT).show();
        }
    }

    private void sendUpgrade() {
        try {
            JSONObject cfg = new JSONObject();
            cfg.put("msg", "upgrade");
            cfg.put("url", "http://download.kkmiot.com:8091/KGatewayFirmware/xxx.bin");
            cfg.put("keep", 1);
            sendConfig(cfg, "Upgrade command sent");
        } catch (Exception e) {
            Toast.makeText(this, "Build upgrade JSON failed", Toast.LENGTH_SHORT).show();
        }
    }

    private void confirmResetConfiguration() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.reset_configuration_title)
                .setMessage(R.string.reset_configuration_message)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.reset_configuration, (d, w) -> sendResetConfiguration())
                .show();
    }

    private void sendResetConfiguration() {
        try {
            // Device restores factory settings and reboots by itself; no separate reboot needed.
            JSONObject cfg = new JSONObject();
            cfg.put("msg", "clrConfig");
            sendConfig(cfg, "Factory reset sent");
        } catch (Exception e) {
            Toast.makeText(this, "Build reset JSON failed", Toast.LENGTH_SHORT).show();
        }
    }

    private void sendConfig(JSONObject cfg, String successToast) {
        if (device == null || !device.isConnected()) {
            Toast.makeText(this, "Device disconnected", Toast.LENGTH_SHORT).show();
            return;
        }
        final String msgType = cfg.optString("msg");
        final boolean closesPage = "reboot".equals(msgType) || "clrConfig".equals(msgType);
        showProgress("Sending…");
        device.startConfig(cfg, (ok, data, error) -> runOnUiThread(() -> {
            hideProgress();
            if (isFinishing()) {
                return;
            }
            if (!ok || data == null) {
                Toast.makeText(this, "Command failed", Toast.LENGTH_LONG).show();
                return;
            }
            try {
                JSONObject rsp = new JSONObject(new String(data, StandardCharsets.UTF_8));
                if (rsp.optInt("code", -1) != 0) {
                    Toast.makeText(this, "Error code=" + rsp.optInt("code"), Toast.LENGTH_LONG).show();
                    return;
                }
                // reboot / clrConfig both end the BLE session; leave this page.
                if (closesPage) {
                    int toastRes = "clrConfig".equals(msgType)
                            ? R.string.reset_sent_closing
                            : R.string.reboot_sent_closing;
                    Toast.makeText(this, toastRes, Toast.LENGTH_SHORT).show();
                    finishAfterReboot();
                    return;
                }
                if (rsp.optInt("need_reboot", 0) == 1) {
                    new AlertDialog.Builder(this)
                            .setMessage(R.string.need_reboot)
                            .setNegativeButton(R.string.later, null)
                            .setPositiveButton(R.string.reboot, (d, w) -> sendReboot())
                            .show();
                } else {
                    Toast.makeText(this, successToast, Toast.LENGTH_SHORT).show();
                }
            } catch (Exception e) {
                Toast.makeText(this, "Invalid response", Toast.LENGTH_LONG).show();
            }
        }));
    }

    /** Disconnect and leave config UI; gateway will drop BLE while rebooting. */
    private void finishAfterReboot() {
        try {
            if (device != null) {
                device.disconnect();
            }
        } catch (Exception ignored) {
        }
        DemoSession.device = null;
        DemoSession.lastGetPara = null;
        finish();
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
}
