package com.kkmcn.kgatewaylib.demo;

import com.kkmcn.kgatewaylib.KGatewayDevice;

import org.json.JSONObject;

/** Holds the active BLE session for config screens. */
public final class DemoSession {
    public static KGatewayDevice device;
    public static JSONObject lastGetPara;
    public static DeviceRecord record;

    private DemoSession() {
    }

    public static void clear() {
        if (device != null) {
            try {
                device.disconnect();
            } catch (Exception ignored) {
            }
        }
        device = null;
        lastGetPara = null;
        record = null;
    }
}
