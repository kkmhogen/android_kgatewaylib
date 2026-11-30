# android_kgatewaylib

Android BLE library for configuring **KGateway** devices (Wi-Fi / Ethernet provisioning, MQTT/HTTP parameters, certificates, reboot, OTA URL).

Encrypted LocalSec (AES-128-GCM) is **required**. Legacy plaintext firmware is not supported.

- GitHub: https://github.com/kkmhogen/android_kgatewaylib
- License: MIT

## Requirements

- Android Studio / AGP 8.x
- JDK 17 (for Gradle; Android Studio’s embedded JBR is fine)
- minSdk 26, compileSdk/targetSdk 35
- AndroidX

## Installation (source module)

```text
android_kgatewaylib/
  kgatewaylib/   # library
  app/           # demo
```

In your app `build.gradle`:

```gradle
dependencies {
    implementation project(':kgatewaylib')
}
```

Or clone this repository and open it in Android Studio, then run the `app` demo.

## Permissions

```xml
<uses-feature android:name="android.hardware.bluetooth_le" android:required="true" />
<uses-permission android:name="android.permission.BLUETOOTH" android:maxSdkVersion="30" />
<uses-permission android:name="android.permission.BLUETOOTH_ADMIN" android:maxSdkVersion="30" />
<uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
<uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" />
<uses-permission android:name="android.permission.BLUETOOTH_SCAN" />
<uses-permission android:name="android.permission.BLUETOOTH_CONNECT" />
```

Request runtime location + Bluetooth permissions before scanning (Android 12+).

## Main classes

| Class | Role |
| --- | --- |
| `KGatewayMgr` | BLE scan / adapter state |
| `KGatewayDevice` | GATT connect, LocalSec auth, JSON config |
| `LocalSecCrypto` / `LocalSecSession` | AES-GCM session (used internally) |

Typical flow:

```text
scan → connectEnhanced → setLocalPassword → authenticate → startConfig(json) → disconnect
```

## Quick start

### 1. Scan

```java
KGatewayMgr mgr = KGatewayMgr.sharedBeaconManager(context);
mgr.delegate = new KGatewayMgr.KGatewayMgrDelegate() {
    @Override
    public void onBeaconDiscovered(KGatewayDevice[] beacons) {
        // beacons[i].getName(), getWifiMac(), getWifiIpAddress(), getRssi()
    }
    @Override public void onRawDataDiscovered(ScanResult r) {}
    @Override public void onCentralBleStateChang(int state) {}
    @Override public void onScanFailed(int errorCode) {}
};

// Scan all gateways (null) or filter by Wi-Fi MAC regex
mgr.startScanning(null, -100);
// ...
mgr.stopScanning();
```

### 2. Connect and authenticate

```java
KGatewayDevice device = beacons[0];
device.setLocalPassword("0000000000000000"); // label / user password
device.connectEnhanced(20, (beacon, state, reason) -> {
    if (state == KGConnState.Connected) {
        beacon.authenticate((ok, data, error) -> {
            if (!ok) {
                beacon.disconnect(); // wrong password → error 131
                return;
            }
            // ready for startConfig(...)
        });
    }
});
```

### 3. Send JSON commands

`startConfig` encrypts the JSON automatically after auth.

**Sequence numbers:** do **not** hard-code `seq` in app JSON. `LocalSecSession` assigns a strictly increasing `seq` for hello, auth, and every subsequent command in the window.

**Provision Wi-Fi**

```json
{
  "msg": "config",
  "reboot": 1,
  "common": { "network_type": 1 },
  "wifi": {
    "type": 0,
    "ssid": "WiFi_2G_Test",
    "password": "741852963",
    "dhcp": 1
  }
}
```

**Provision Ethernet**

```json
{
  "msg": "config",
  "reboot": 1,
  "common": { "network_type": 0 }
}
```

**Read parameters**

```json
{ "msg": "getPara" }
```

**MQTT / HTTP / cert / reboot / upgrade** examples are in the demo (`DeviceConfigActivity`).

```java
JSONObject req = new JSONObject();
req.put("msg", "getPara");
device.startConfig(req, (ok, data, error) -> {
    if (ok && data != null) {
        String json = new String(data, StandardCharsets.UTF_8);
    }
});
```

## Security notes

- Default factory password (when none programmed): `0000000000000000`
- Key derivation: `PBKDF2-HMAC-SHA256(password UTF-8, salt, 10000)` → 16-byte AES key
- Do **not** store only the derived key; salt comes from each `hello` response. Persist the password string (encrypt it in production apps).
- This demo stores the password in plain SharedPreferences for simplicity.

## Demo app

The `app` module shows:

1. **Main** – saved device list, periodic BLE presence scan  
2. **Add device** – Wi-Fi / Ethernet provisioning for unconfigured gateways (`IP = 0.0.0.0`)  
3. **Device configuration** – MQTT / HTTP / certificate / reboot / OTA URL samples  
4. For the complete KGateway JSON parameter configuration command set, please contact our sales team  

UI language is English.

## Scope (v1)

| Included | Not included |
| --- | --- |
| BLE encrypted config | HTTP / LAN LocalSec |
| Wi-Fi / Ethernet provision | LTE (UI reserved only) |
| MQTT / HTTP / cert / reboot / OTA URL | Batch config, QR scan, password change, EspTouch, Nordic DFU |

## Author

hogen, hogen@kkmcn.com
