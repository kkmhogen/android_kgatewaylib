package com.kkmcn.kgatewaylib.demo;

import android.app.AlertDialog;
import android.app.ProgressDialog;
import android.content.Intent;
import android.os.Bundle;
import android.text.TextUtils;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Spinner;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.WindowCompat;

import com.kkmcn.kgatewaylib.KGatewayDevice;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;

public class CertConfigActivity extends AppCompatActivity {
    private Spinner typeSpinner;
    private EditText editCert;
    private ProgressDialog progressDialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), true);
        setContentView(R.layout.activity_cert_config);
        setTitle("Certificate");
        if (getSupportActionBar() != null) {
            getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        }

        if (DemoSession.device == null || !DemoSession.device.isConnected()) {
            Toast.makeText(this, "No active BLE connection", Toast.LENGTH_LONG).show();
            finish();
            return;
        }

        typeSpinner = findViewById(R.id.spinner_cert_type);
        editCert = findViewById(R.id.edit_cert);
        Button send = findViewById(R.id.btn_send_cert);

        typeSpinner.setAdapter(ArrayAdapter.createFromResource(
                this, R.array.cert_types, android.R.layout.simple_spinner_dropdown_item));

        send.setOnClickListener(v -> sendCert());
    }

    @Override
    public boolean onSupportNavigateUp() {
        finish();
        return true;
    }

    private void sendCert() {
        String body = editCert.getText().toString();
        if (TextUtils.isEmpty(body)) {
            Toast.makeText(this, "Paste certificate content first", Toast.LENGTH_SHORT).show();
            return;
        }
        KGatewayDevice device = DemoSession.device;
        if (device == null || !device.isConnected()) {
            Toast.makeText(this, "Device disconnected", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            JSONObject cfg = new JSONObject();
            cfg.put("msg", "cert");
            cfg.put("namespace", 0);
            cfg.put("type", typeSpinner.getSelectedItemPosition());
            cfg.put("ca_file", body.replace("\r\n", "\n"));

            showProgress("Sending certificate…");
            device.startConfig(cfg, (ok, data, error) -> runOnUiThread(() -> {
                hideProgress();
                if (!ok || data == null) {
                    Toast.makeText(this, "Certificate send failed", Toast.LENGTH_LONG).show();
                    return;
                }
                try {
                    JSONObject rsp = new JSONObject(new String(data, StandardCharsets.UTF_8));
                    if (rsp.optInt("code", -1) != 0) {
                        Toast.makeText(this, "Error code=" + rsp.optInt("code"), Toast.LENGTH_LONG).show();
                        return;
                    }
                    if (rsp.optInt("need_reboot", 0) == 1) {
                        new AlertDialog.Builder(this)
                                .setMessage(R.string.need_reboot)
                                .setNegativeButton(R.string.later, null)
                                .setPositiveButton(R.string.reboot, (d, w) -> sendRebootAndClose(device))
                                .show();
                    } else {
                        Toast.makeText(this, "Certificate sent", Toast.LENGTH_SHORT).show();
                    }
                } catch (Exception e) {
                    Toast.makeText(this, "Invalid response", Toast.LENGTH_LONG).show();
                }
            }));
        } catch (Exception e) {
            Toast.makeText(this, "Build cert JSON failed", Toast.LENGTH_SHORT).show();
        }
    }

    private void sendRebootAndClose(KGatewayDevice device) {
        try {
            JSONObject reboot = new JSONObject();
            reboot.put("msg", "reboot");
            showProgress("Sending…");
            device.startConfig(reboot, (ok, data, error) -> runOnUiThread(() -> {
                hideProgress();
                if (isFinishing()) {
                    return;
                }
                if (!ok || data == null) {
                    Toast.makeText(this, "Reboot command failed", Toast.LENGTH_LONG).show();
                    return;
                }
                try {
                    JSONObject rsp = new JSONObject(new String(data, StandardCharsets.UTF_8));
                    if (rsp.optInt("code", -1) != 0) {
                        Toast.makeText(this, "Error code=" + rsp.optInt("code"), Toast.LENGTH_LONG).show();
                        return;
                    }
                    Toast.makeText(this, R.string.reboot_sent_closing, Toast.LENGTH_SHORT).show();
                    try {
                        device.disconnect();
                    } catch (Exception ignored) {
                    }
                    DemoSession.device = null;
                    DemoSession.lastGetPara = null;
                    // Close cert + device config pages; BLE will drop while the gateway reboots.
                    Intent intent = new Intent(this, MainActivity.class);
                    intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    startActivity(intent);
                    finish();
                } catch (Exception e) {
                    Toast.makeText(this, "Invalid response", Toast.LENGTH_LONG).show();
                }
            }));
        } catch (Exception e) {
            Toast.makeText(this, "Build reboot JSON failed", Toast.LENGTH_SHORT).show();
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
}
