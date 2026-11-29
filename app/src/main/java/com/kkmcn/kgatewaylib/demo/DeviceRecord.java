package com.kkmcn.kgatewaylib.demo;

import org.json.JSONException;
import org.json.JSONObject;

/** Persisted gateway record for the demo app. */
public class DeviceRecord {
    public String wifiMac = "";
    public String bleMac = "";
    public String name = "";
    public String password = "";
    public String hardwareVersion = "";
    public String softVersion = "";
    public String bleVersion = "";
    public String ipAddress = "0.0.0.0";
    public int missScanCount = 0;
    public boolean bleConfigurable = false;

    public JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("wifiMac", wifiMac);
        o.put("bleMac", bleMac);
        o.put("name", name);
        o.put("password", password);
        o.put("hardwareVersion", hardwareVersion);
        o.put("softVersion", softVersion);
        o.put("bleVersion", bleVersion);
        o.put("ipAddress", ipAddress);
        return o;
    }

    public static DeviceRecord fromJson(JSONObject o) {
        DeviceRecord r = new DeviceRecord();
        r.wifiMac = o.optString("wifiMac", "");
        r.bleMac = o.optString("bleMac", "");
        r.name = o.optString("name", "");
        r.password = o.optString("password", "");
        r.hardwareVersion = o.optString("hardwareVersion", "");
        r.softVersion = o.optString("softVersion", "");
        r.bleVersion = o.optString("bleVersion", "");
        r.ipAddress = o.optString("ipAddress", "0.0.0.0");
        return r;
    }
}
