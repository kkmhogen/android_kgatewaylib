package com.kkmcn.kgatewaylib.demo;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Simple SharedPreferences JSON store for demo devices. */
public class DeviceStore {
    private static final String PREF = "kgateway_demo_devices";
    private static final String KEY = "devices";

    private final SharedPreferences prefs;

    public DeviceStore(Context context) {
        prefs = context.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public List<DeviceRecord> loadAll() {
        List<DeviceRecord> list = new ArrayList<>();
        String raw = prefs.getString(KEY, "[]");
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                list.add(DeviceRecord.fromJson(arr.getJSONObject(i)));
            }
        } catch (JSONException ignored) {
        }
        return list;
    }

    public void saveAll(List<DeviceRecord> list) {
        JSONArray arr = new JSONArray();
        try {
            for (DeviceRecord r : list) {
                arr.put(r.toJson());
            }
        } catch (JSONException ignored) {
        }
        prefs.edit().putString(KEY, arr.toString()).apply();
    }

    public void upsert(DeviceRecord record) {
        List<DeviceRecord> list = loadAll();
        boolean found = false;
        for (int i = 0; i < list.size(); i++) {
            if (normalize(list.get(i).wifiMac).equals(normalize(record.wifiMac))) {
                list.set(i, record);
                found = true;
                break;
            }
        }
        if (!found) {
            list.add(record);
        }
        saveAll(list);
    }

    public DeviceRecord findByWifiMac(String wifiMac) {
        String key = normalize(wifiMac);
        for (DeviceRecord r : loadAll()) {
            if (normalize(r.wifiMac).equals(key)) {
                return r;
            }
        }
        return null;
    }

    /** Remove a device from local storage by Wi-Fi MAC. */
    public void removeByWifiMac(String wifiMac) {
        String key = normalize(wifiMac);
        List<DeviceRecord> list = loadAll();
        for (int i = list.size() - 1; i >= 0; i--) {
            if (normalize(list.get(i).wifiMac).equals(key)) {
                list.remove(i);
            }
        }
        saveAll(list);
    }

    public static String normalize(String mac) {
        if (mac == null) {
            return "";
        }
        return mac.replace(":", "").replace("-", "").toUpperCase();
    }
}
