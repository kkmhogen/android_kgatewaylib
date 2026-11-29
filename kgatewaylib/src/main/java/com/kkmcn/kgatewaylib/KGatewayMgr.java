package com.kkmcn.kgatewaylib;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Message;
import android.util.Log;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.regex.Pattern;


public class KGatewayMgr {
    private final static String TAG = "beacon.KGatewayMgr";

    public static final int SCAN_MODE_BALANCED = 1;
    public static final int SCAN_MODE_LOW_LATENCY = 2;
    public static final int SCAN_MODE_LOW_POWER = 0;
    public static final int SCAN_MODE_OPPORTUNISTIC = -1;

    public final static int SCAN_ERROR_NO_PERMISSION = 0x1;
    public final static int SCAN_ERROR_BLE_NOT_ENABLE = 0x2;
    public final static int SCAN_ERROR_UNKNOWN = 0x3;

    public final static int BLEStatePowerOn = 0;
    public final static int BLEStatePowerOff = 1;
    public final static int BLEStateUnknown = 2;

    public KGatewayMgrDelegate delegate;

    private ScanSettings.Builder scanSetting = null;

    private final int MSG_NEW_DEVICE_FOUND = 201;
    private final int MSG_DELAY_ADV_REPORT = 202;
    private final int MAX_DELAY_TIMEOUT_INTERVAL = 300;


    private String scanNameFilter;

    private String scanMACFilter;

    private Integer scanRssiFilter;

    private final Context mContext;

    private BluetoothManager mBluetoothManager;
    private BluetoothAdapter mBluetoothAdapter;

    private NPhoneScancallback mNPhoneCallback;

    private boolean mIsScanning;

    //自动查询所有
    private boolean isRawDataScan = false;

    //all scaned beacons, include kkm beacon and other beacons
    private HashMap<String, KGatewayDevice> mCbAllBeacons;

    //all kkm beacons
    private HashMap<String, KGatewayDevice> mCbKGatewayDevices;

    //the beacons that need notify to UI
    private HashMap<String, KGatewayDevice> mCBNtfBeacons;

    @SuppressLint("StaticFieldLeak")
    private static KGatewayMgr sharedStaticBeaconMgr = null;

    public interface KGatewayMgrDelegate {
        void onRawDataDiscovered(ScanResult beacon);

        void onBeaconDiscovered(KGatewayDevice[] beacons);

        void onCentralBleStateChang(int nNewState);

        void onScanFailed(int errorCode);
    }

    public static KGatewayMgr sharedBeaconManager(Context ctx)
    {
        if (sharedStaticBeaconMgr == null)
        {
            sharedStaticBeaconMgr = new KGatewayMgr(ctx);
            if (!sharedStaticBeaconMgr.initialize()){
                sharedStaticBeaconMgr = null;
            }
        }

        return sharedStaticBeaconMgr;
    }

    //remove the single beacon manager instance
    public static void clearBeaconManager() {
        if (sharedStaticBeaconMgr != null)
        {
            if (sharedStaticBeaconMgr.mReceiver != null) {
                sharedStaticBeaconMgr.mContext.unregisterReceiver(sharedStaticBeaconMgr.mReceiver);
                sharedStaticBeaconMgr.mReceiver = null;
            }
            sharedStaticBeaconMgr.delegate = null;
            sharedStaticBeaconMgr = null;
        }
    }

    private KGatewayMgr(Context c){
        mContext = c;
    }

    private boolean initialize() {
        // For API level 18 and above, get a reference to BluetoothAdapter through
        // BluetoothManager.
        if (mBluetoothManager == null) {
            mBluetoothManager = (BluetoothManager) mContext.getSystemService(Context.BLUETOOTH_SERVICE);
            if (mBluetoothManager == null) {
                Log.e(TAG, "Unable to initialize BluetoothManager.");
                return false;
            }
        }

        mBluetoothAdapter = mBluetoothManager.getAdapter();
        if (mBluetoothAdapter == null) {
            Log.e(TAG, "Unable to obtain a BluetoothAdapter.");
            return false;
        }

        IntentFilter mIntentFilter = makeGattUpdateIntentFilter();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            mContext.registerReceiver(mReceiver, mIntentFilter, Context.RECEIVER_EXPORTED);
        }else {
            mContext.registerReceiver(mReceiver, mIntentFilter);
        }
        mCbAllBeacons = new HashMap<>(100);

        mCbKGatewayDevices = new HashMap<>(50);

        mCBNtfBeacons = new HashMap<>(10);

        mNPhoneCallback = new NPhoneScancallback();

        return true;
    }

    public BluetoothManager getBluetoothManager()
    {
        return mBluetoothManager;
    }

    public BluetoothAdapter getBluetoothAdapter()
    {
        return mBluetoothAdapter;
    }

    public KGatewayDevice getBeacon(String strMac)
    {
        if (strMac == null) {
            return null;
        }
        KGatewayDevice beacon = mCbKGatewayDevices.get(strMac);
        if (beacon != null) {
            return beacon;
        }
        for (KGatewayDevice b : mCbKGatewayDevices.values()) {
            if (strMac.equalsIgnoreCase(b.getMac())) {
                return b;
            }
        }
        return null;
    }

    /** Find a currently connected beacon by gateway WiFi MAC (BSSID). */
    public KGatewayDevice getConnectedBeaconByWifiMac(String wifiMac) {
        if (wifiMac == null) {
            return null;
        }
        for (KGatewayDevice b : mCbKGatewayDevices.values()) {
            if (b != null && b.isConnected()
                    && b.getWifiMac() != null
                    && wifiMac.equalsIgnoreCase(b.getWifiMac())) {
                return b;
            }
        }
        return null;
    }
    public boolean isBluetoothEnable()
    {
        if (mBluetoothAdapter == null){
            return false;
        }
        return mBluetoothAdapter.isEnabled();
    }
    public void clearFilter() {
        this.scanNameFilter = null;
        this.scanRssiFilter = null;
        this.scanMACFilter = null;
    }

    public void setScanMode(int nScanMode)
    {
        int scanMode = SCAN_MODE_BALANCED;
        if (nScanMode == SCAN_MODE_BALANCED || nScanMode == SCAN_MODE_LOW_LATENCY
        || nScanMode == SCAN_MODE_LOW_POWER || nScanMode == SCAN_MODE_OPPORTUNISTIC) {
            scanMode = nScanMode;
        }

        if (scanSetting == null) {
            scanSetting = new ScanSettings.Builder().setScanMode(scanMode);
        }
    }

    //default is legacy scan mode
    @TargetApi(Build.VERSION_CODES.O)
    public void setScanLegacyMode(boolean isLegacyMode)
    {
        if (!KGUtility.isMOhone()){
            return;
        }

        if (scanSetting == null) {
            scanSetting = new ScanSettings.Builder();
        }
        scanSetting.setLegacy(isLegacyMode);
        if (!isLegacyMode){
            scanSetting.setPhy(ScanSettings.PHY_LE_ALL_SUPPORTED);
        }
    }

    @TargetApi(Build.VERSION_CODES.O)
    public boolean isLe2MPhySupported()
    {
        if (KGUtility.isMOhone()) {
            return mBluetoothAdapter.isLe2MPhySupported() && mBluetoothAdapter.isLeExtendedAdvertisingSupported();
        }else{
            return false;
        }
    }

    @TargetApi(Build.VERSION_CODES.O)
    public boolean isLeCodedPhySupported()
    {
        if (KGUtility.isMOhone()) {
            return mBluetoothAdapter.isLeCodedPhySupported();
        }else{
            return false;
        }
    }

    public void setScanSetting(ScanSettings.Builder scanSetting)
    {
        this.scanSetting = scanSetting;
    }

    @SuppressLint("MissingPermission")
    public int startScanning(String advMacAddress, int min_rssi)
    {
        if (!mBluetoothAdapter.isEnabled())
        {
            Log.e(TAG, "No location permission for scanning.");
            return SCAN_ERROR_BLE_NOT_ENABLE;
        }

        clearFilter();
        scanRssiFilter = min_rssi;
        scanMACFilter = advMacAddress;
        if (scanMACFilter != null){
            scanMACFilter = scanMACFilter.toUpperCase();
        }

        try {
            BluetoothLeScanner scaner = mBluetoothAdapter.getBluetoothLeScanner();

            if (mIsScanning) {
                Log.e(TAG, "current is scan, now start scan again");
                scaner.stopScan(mNPhoneCallback);
                mIsScanning = false;
            }

            if (this.scanSetting == null){
                scanSetting = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED);
            }

            //scan filter
            List<ScanFilter> filterList = new ArrayList<>(1);
            ScanFilter.Builder filter1 = new ScanFilter.Builder().setServiceUuid(KGUtility.KG_ADV_SERVICE_UUID);
            filterList.add(filter1.build());

            scaner.startScan(filterList, scanSetting.build(), mNPhoneCallback);
            mIsScanning = true;
            isRawDataScan = false;

            Log.e(TAG, "ble start scan success fully");
        }catch (RuntimeException excp)
        {
            Log.e(TAG, "start scan error" + excp.getCause());
            return SCAN_ERROR_UNKNOWN;
        }

        return 0;
    }
    @SuppressLint("MissingPermission")
    public int startRawDataScanning(String strFilterName)
    {
        if (!mBluetoothAdapter.isEnabled())
        {
            Log.e(TAG, "No location permission for scanning.");
            return SCAN_ERROR_BLE_NOT_ENABLE;
        }

        try {
            BluetoothLeScanner scanner = mBluetoothAdapter.getBluetoothLeScanner();

            if (mIsScanning) {
                Log.e(TAG, "current is scan, now start scan again");
                scanner.stopScan(mNPhoneCallback);
                mIsScanning = false;
            }

            //scan filter
            this.clearFilter();
            this.scanNameFilter = strFilterName;
            isRawDataScan = true;
            scanner.startScan(mNPhoneCallback);
            mIsScanning = true;

            Log.e(TAG, "ble start scan success fully");
        }catch (RuntimeException excp)
        {
            Log.e(TAG, "start scan error" + excp.getCause());
            return SCAN_ERROR_UNKNOWN;
        }

        return 0;
    }

    public boolean isScanning()
    {
        return mIsScanning;
    }

    @SuppressLint("MissingPermission")
    public void stopScanning()
    {
        BluetoothLeScanner scanner = mBluetoothAdapter.getBluetoothLeScanner();
        if (mIsScanning) {
            Log.e(TAG, "current is scan, now stop scanning");
            scanner.stopScan(mNPhoneCallback);
            mIsScanning = false;
        }
    }

    BluetoothManager getBleCentralMgr()
    {
        return mBluetoothManager;
    }

    private static IntentFilter makeGattUpdateIntentFilter() {
        final IntentFilter intentFilter = new IntentFilter();
        intentFilter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        return intentFilter;
    }

    private BroadcastReceiver mReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(intent.getAction())) {
                if (delegate == null){
                    return;
                }
                int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF);
                if (state == BluetoothAdapter.STATE_ON || state == BluetoothAdapter.STATE_TURNING_ON) {
                    delegate.onCentralBleStateChang(BLEStatePowerOn);
                }
                else if (state == BluetoothAdapter.STATE_OFF || state == BluetoothAdapter.STATE_TURNING_OFF) {
                    delegate.onCentralBleStateChang(BLEStatePowerOff);
                }
                else
                {
                    delegate.onCentralBleStateChang(BLEStateUnknown);
                }
            }
        }
    };

    private class NPhoneScancallback extends ScanCallback
    {
        public void onScanResult(int callbackType, ScanResult result) {
            if (result != null) {
                onDeviceFound(result);
            }
        }

        public void onBatchScanResults(List< ScanResult > results) {
            if (!results.isEmpty()){
                for(ScanResult rslt: results) {
                    onScanResult(10, rslt);
                }
            }else{
                Log.e(TAG, "Start N scan found 0 result");
            }
        }

        public void onScanFailed(int errorCode) {
            Log.e(TAG, "Start N scan failed:" + errorCode);
            if (delegate != null){
                delegate.onScanFailed(errorCode);
            }
        }
    }

    @SuppressLint("MissingPermission")
    private void onDeviceFound(final ScanResult result) {
        //filter rssi
        if (scanRssiFilter != null) {
            int rssi = result.getRssi();
            if (rssi > 20) {
                rssi = -100;
            }
            if (rssi < scanRssiFilter) {
                return;
            }
        }

        //filter scan name
        ScanRecord record = result.getScanRecord();
        if (record != null) {
            String strDevName = record.getDeviceName();
            if (scanNameFilter != null && !scanNameFilter.isEmpty()) {
                if (strDevName == null){
                    return;
                }

                if (!Pattern.matches(scanNameFilter, strDevName)) {
                    return;
                }
            }
        }

        if (this.delegate != null && mIsScanning) {
            if(isRawDataScan) {
                stopScanning();
                if (this.delegate != null) {
                    this.delegate.onRawDataDiscovered(result);
                }
            }else{
                Message msg = mMsgHandler.obtainMessage(MSG_NEW_DEVICE_FOUND);
                msg.obj = result;
                mMsgHandler.sendMessage(msg);
            }
        }
    }

    private void handleBleScanRslt(final ScanResult rslt) {
        BluetoothDevice device = rslt.getDevice();
        String strMacAddress = device.getAddress();
        int rssi = rslt.getRssi();
        if (rssi > 20){
            rssi = -100;
        }

        ScanRecord record = rslt.getScanRecord();
        if (record == null) {
            return;
        }

        KGatewayDevice pUnknownBeacon = null;
        boolean bParseAdvData = false;
        if (record.getBytes() != null && record.getBytes().length > 0) {
            pUnknownBeacon = mCbAllBeacons.get(strMacAddress);
            if (pUnknownBeacon == null) {
                pUnknownBeacon = new KGatewayDevice(strMacAddress, mContext);
                mCbAllBeacons.put(strMacAddress, pUnknownBeacon);
            }
            pUnknownBeacon.connectable = rslt.isConnectable();
            bParseAdvData = pUnknownBeacon.parseAdvPacket(record, rssi);
        }

        if (bParseAdvData) {
            //filter mac
            if (scanMACFilter != null)
            {
                String strFilterWiFiMac = pUnknownBeacon.getWifiMac();
                if (!Pattern.matches(scanMACFilter, strFilterWiFiMac))
                {
                    return;
                }
            }

            if (mCbKGatewayDevices.get(strMacAddress) == null) {
                pUnknownBeacon.attach2Device(device);
                mCbKGatewayDevices.put(strMacAddress, pUnknownBeacon);
            }

            //add to notify list
            mCBNtfBeacons.put(strMacAddress, pUnknownBeacon);

            if (!mMsgHandler.hasMessages(MSG_DELAY_ADV_REPORT)) {
                mMsgHandler.sendEmptyMessageDelayed(MSG_DELAY_ADV_REPORT, MAX_DELAY_TIMEOUT_INTERVAL);
            }
        }
    }

    private final Handler mMsgHandler = new Handler(new Handler.Callback() {
        @Override
        public boolean handleMessage(Message msg) {
            switch (msg.what) {
                //start pair scan
                case MSG_NEW_DEVICE_FOUND: {
                    ScanResult result = (ScanResult)msg.obj;
                    if (result != null) {
                        handleBleScanRslt(result);
                    }
                    break;
                }

                case MSG_DELAY_ADV_REPORT:{
                    delayReportAdvTimer();
                    break;
                }

                default:
                    break;
            }

            return true;
        }
    });

    private void delayReportAdvTimer()
    {
        if (!mCBNtfBeacons.isEmpty())
        {
            KGatewayDevice[] beacons = new KGatewayDevice[mCBNtfBeacons.size()];
            mCBNtfBeacons.values().toArray(beacons);
            if (this.delegate != null) {
                this.delegate.onBeaconDiscovered(beacons);
            }
            mCBNtfBeacons.clear();
        }
    }

}
