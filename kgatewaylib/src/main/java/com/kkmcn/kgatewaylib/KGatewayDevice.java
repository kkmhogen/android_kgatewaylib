package com.kkmcn.kgatewaylib;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.ScanRecord;
import android.content.Context;
import android.os.Handler;
import android.os.Message;
import android.util.Log;

import androidx.annotation.NonNull;


import com.kkmcn.kgatewaylib.KGAdvPacket.KGAdvPacketBase;
import com.kkmcn.kgatewaylib.KGAdvPacket.KGAdvPacketHandler;
import com.kkmcn.kgatewaylib.KGAdvPacket.KGAdvPacketSystem;
import com.kkmcn.kgatewaylib.KGAdvPacket.KGAdvType;
import com.kkmcn.kgatewaylib.security.LocalSecError;
import com.kkmcn.kgatewaylib.security.LocalSecSession;

import org.json.JSONException;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.UUID;

public class KGatewayDevice {
    private static final String LOG_TAG = "KGatewayDevice";

    private ConnStateDelegate delegate;

    private final static int CENT_PERP_TX_JSON_DATA =  2;

    boolean connectable;

    //advertisement
    final String mac;
    int rssi;
    String name;

    String wifiMac;

    String wifiIpAddress;

    int wifiModel;

    String wifiFirmwareVersion;

    String wifiHardwareVersion;

    KGConnState state; //connection state

    private boolean mActionDoing;

    private final static int RETURN_ESCAPE = 10;

    //adv and config manager
    private final static int MSG_CONNECT_TIMEOUT = 201;
    private final static int MSG_ACTION_TIME_OUT = 202;
    private final static int MSG_SYS_CONNECTION_EVT = 203;
    private final static int MSG_SERVICES_DISCOVERD = 204;
    private final static int MSG_BEACON_DATA_RECEIVED = 206;
    private final static int MSG_CLOSE_CONNECTION_TIMEOUT = 207;
    private final static int MSG_START_REQUST_MAX_MTU = 208;
    private final static int MSG_NTF_CONNECT_SUCCESS = 209;
    private final static int  MSG_START_EXECUTE_NEXT_MSG = 213;

    private final static int  MSG_START_WRITE_NEXT_FRAME = 214;
    private final static int MAX_MTU_SIZE = 251;
    /**
     * 单条命令的收发缓冲。
     *
     * <p>加密应答经 Base64 膨胀约 1/3（固件侧 SEC_BUF_LEN=16384、SEC_ENV_LEN=24576），
     * 证书类命令的明文上限为 4096，加外壳后约 5.9KB，因此这里必须放大到 16KB，
     * 否则大包会被静默丢弃。
     */
    private final static int MAX_BUFFER_DATA_SIZE = 16 * 1024;

    private final static int DEFAULT_ACTION_TIME_MS = 15 * 1000;
    /** 旧 master 的 BLE 不回 hello。探测短一点，无应答就改走明文。 */
    private final static int HELLO_PROBE_TIME_MS = 3 * 1000;

    private int mCloseReason;

    private int mMtuSize = 20;

    private final KGAdvPacketHandler mAdvPacketMgr;

    private BluetoothDevice mBleDevice;
    private final Context mContext;
    private final BluetoothGattCallback mGattCallback;
    private BluetoothGatt mGattConnection;

    /** 本地配置安全会话。首次 startConfig 时按需创建。 */
    private LocalSecSession mSecSession;
    /** 本次连接显式指定的口令；为空则按网关 MAC 查凭据库。 */
    private String mLocalPassword;

    public static int nextMsgSequence = 1;

    private static class ActionCommand
    {
        ActionCommandCallback actionCallback;
        byte[] txDataBuff;

        int txDataLen;

        int lastTxFrameSize;

        int txDataType;

        boolean isActive;

        int timeout;
        int receiveDataLen;
        private final byte[] receiveData;

        public ActionCommand(int maxTime)
        {
            timeout = maxTime;

            actionCallback = null;
            txDataBuff = null;
            txDataLen = 0;
            txDataType = 0;
            isActive = false;

            receiveDataLen = 0;
            receiveData = new byte[MAX_BUFFER_DATA_SIZE];
        }
    }
    //command msg buffer list
    ArrayList<ActionCommand> mActionList = new ArrayList<>(5);

    public interface ConnStateDelegate {
        void onConnStateChange(KGatewayDevice beacon, KGConnState state, int nReason);
    }

    public interface ActionCommandCallback {
        void onCommandComplete(boolean bReadResult, byte[] responseData,KGException error);
    }

    public KGatewayDevice(String strMacAddress, Context ctx)
    {
        mac = strMacAddress;
        state = KGConnState.Disconnected;
        mAdvPacketMgr = new KGAdvPacketHandler();
        mContext = ctx;
        mGattCallback = new KGatewayDeviceGattCallback();
    }

    public boolean isConnectable()
    {
        return connectable;
    }

    public int getWifiModel() {
        return wifiModel;
    }

    public String getWifiFirmwareVersion() {
        return wifiFirmwareVersion;
    }

    public String getWifiMac() {
        return wifiMac;
    }

    public String getWifiHardwareVersion() {
        return wifiHardwareVersion;
    }

    public String getWifiIpAddress() {
        return wifiIpAddress;
    }

    public void attach2Device(BluetoothDevice bleDevice)
    {
        mBleDevice = bleDevice;
    }
    public BluetoothDevice getBLEDevice() {
        return mBleDevice;
    }

    //get mac address
    public String getMac()
    {
        return mac;
    }

    //get rssi
    public int getRssi()
    {
        return rssi;
    }

    public String getName()
    {
        return name;
    }

    public Integer getBatteryPercent(){
        return  mAdvPacketMgr.getBatteryPercent();
    }

    //get specified advertisement packet that scanned
    public KGAdvPacketBase getAdvPacketByType(int nAdvType)
    {
        return mAdvPacketMgr.getAdvPacket(nAdvType);
    }

    //remove all scanned packet
    public void removeAdvPacket()
    {
        this.mAdvPacketMgr.removeAdvPacket();
    }


    //check if device was connected
    public boolean isConnected()
    {
        return state == KGConnState.Connected;
    }


    //connect to device with specified parameters
    //When the app is connected to the KGatewayDevice device, the app can specify which the configuration parameters to be read,
    //The parameter that can be read include: common parameters, advertisement parameters, trigger parameters, and sensor parameters
    @SuppressLint("MissingPermission")
    public boolean connectEnhanced(int timeout, ConnStateDelegate connectCallback)
    {
        if (state == KGConnState.Disconnected)
        {
            // 上一次连接丢掉的报文不能把会话留在忙状态，否则下一次配网会直接报 1793。
            resetLocalSecurity();
            delegate = connectCallback;
            state = KGConnState.Connecting;

            mGattConnection = mBleDevice.connectGatt(mContext, false, mGattCallback, BluetoothDevice.TRANSPORT_LE);
            Log.v(LOG_TAG, "start connect to device " + mac);
            mActionDoing = false;

            //cancel action timer
            mMsgHandler.removeMessages(MSG_ACTION_TIME_OUT);
            mActionList.clear();
            mMsgHandler.removeMessages(MSG_CONNECT_TIMEOUT);
            mMsgHandler.sendEmptyMessageDelayed(MSG_CONNECT_TIMEOUT, timeout * 1000);

            //notify connecting
            if (delegate != null) {
                this.delegate.onConnStateChange(this, KGConnState.Connecting, 0);
            }
            return true;
        }
        else
        {
            //notify connecting
            Log.e(LOG_TAG, "input parameters false");
            return false;
        }
    }

    public void disconnect()
    {
        if (state != KGConnState.Disconnected
                && state != KGConnState.Disconnecting) {
            this.closeBeacon(KGConnectionEvent.ConnManualDisconnecting);
        }
    }

    //update connection event delegation
    public void setConnStateDelegate(ConnStateDelegate connectCallback)
    {
        delegate = connectCallback;
    }

    public ConnStateDelegate getConnStateDelegate()
    {
        return delegate;
    }

    public void checkClearGattBuffer(int status)
    {
        if (status == 133 || status == BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED)
        {
            Log.e(LOG_TAG, "remove device gatt catch:" + mac);

            try {
                Method localMethod = mGattConnection.getClass().getMethod("refresh", new Class[0]);
                localMethod.invoke(mGattConnection);
            } catch (Exception localException) {
                Log.e(LOG_TAG, "An exception occurred while refreshing device");
            }
        }
    }

    @SuppressLint("MissingPermission")
    private void handleCentralBLEEvent(int status, int nNewState)
    {
        if (status == BluetoothGatt.GATT_SUCCESS)
        {
            if (state == KGConnState.Connecting && nNewState == BluetoothGatt.STATE_CONNECTED)
            {
                mGattConnection.discoverServices();
            }
        }
        else
        {
            if (state == KGConnState.Disconnecting)
            {
                clearGattResource(mCloseReason);

                checkClearGattBuffer(status);
            }
            else if (state == KGConnState.Connecting || state == KGConnState.Connected)
            {
                if (nNewState == BluetoothGatt.STATE_DISCONNECTED)
                {
                    state = KGConnState.Disconnecting;
                    clearGattResource(KGConnectionEvent.ConnException);
                    checkClearGattBuffer(status);
                }
                this.closeBeacon(KGConnectionEvent.ConnException);
            }
        }
    }

    private void connectingTimeout()
    {
        this.closeBeacon(KGConnectionEvent.ConnTimeout);
    }

    //connect device timeout
    private void actionTimeout() {
        ActionCommand action = cancelActionTimer();
        if (action.actionCallback != null) {
            action.actionCallback.onCommandComplete(false, null, new KGException(KGErrorCode.CfgTimeout,
                    "Read parameters from device timeout"));
        }
    }

    private ActionCommand cancelActionTimer()
    {
        ActionCommand action = null;
        mMsgHandler.removeMessages(MSG_ACTION_TIME_OUT);
        if (!mActionList.isEmpty()) {
            action = mActionList.remove(0);
        }
        mActionDoing = false;
        return action;
    }

    @SuppressLint("MissingPermission")
    private void clearGattResource(int nReason)
    {
        if (state == KGConnState.Disconnecting)
        {
            Log.v(LOG_TAG, "clear gatt connection resource");
            state = KGConnState.Disconnected;
            //设备侧已关闭配置窗，窗号作废；下次连接需重新握手。
            resetLocalSecurity();
            mGattConnection.close();
            if (delegate != null) {
                delegate.onConnStateChange(this, state, nReason);
            }
        }
    }

    @SuppressLint("MissingPermission")
    private void closeBeacon(int nReason)
    {
        mCloseReason = nReason;

        this.cancelActionTimer();
        mMsgHandler.removeMessages(MSG_CONNECT_TIMEOUT);
        mMsgHandler.removeMessages(MSG_CLOSE_CONNECTION_TIMEOUT);

        if (state == KGConnState.Connected || state == KGConnState.Connecting)
        {
            state = KGConnState.Disconnecting;
            //cancel connection
            mGattConnection.disconnect();

            mMsgHandler.sendEmptyMessageDelayed(MSG_CLOSE_CONNECTION_TIMEOUT, 10*1000);

            if (delegate != null) {
                delegate.onConnStateChange(this, state, mCloseReason);
            }
        }
        else
        {
            if (state != KGConnState.Disconnected)
            {
                Log.e(LOG_TAG, "disconnected kbeacon for reason");
                state = KGConnState.Disconnected;
                if (delegate != null){
                    delegate.onConnStateChange(this, state, mCloseReason);
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private void startEnableNotification(UUID srvUUID, UUID charUUID)
    {
        BluetoothGattCharacteristic characteristic = getCharacteristicByID(srvUUID,
                charUUID);
        if (characteristic == null) {
            Log.e(LOG_TAG, "find notification characteristic failed." + charUUID);
            Message msgCentralEvt = mMsgHandler.obtainMessage(MSG_SYS_CONNECTION_EVT, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, BluetoothGatt.STATE_DISCONNECTING);
            mMsgHandler.sendMessage(msgCentralEvt);
            return;
        }

        //set enable
        if (!mGattConnection.setCharacteristicNotification(characteristic, true)) {
            Message msgCentralEvt = mMsgHandler.obtainMessage(MSG_SYS_CONNECTION_EVT, BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, BluetoothGatt.STATE_DISCONNECTING);
            mMsgHandler.sendMessage(msgCentralEvt);
            return;
        }

        BluetoothGattDescriptor descriptor = characteristic.getDescriptor(KGUtility.CHARACTERISTIC_NOTIFICATION_DESCRIPTOR_UUID);
        descriptor.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
        mGattConnection.writeDescriptor(descriptor);
        Log.e(LOG_TAG, "enable notification complete");
    }

    boolean parseAdvPacket(ScanRecord data, int nRssi)
    {
        name = data.getDeviceName();
        rssi = nRssi;
        if (rssi > 20){
            rssi = -100;
        }
        if (mAdvPacketMgr.parseAdvPacket(data, rssi)) {
            KGAdvPacketSystem system = (KGAdvPacketSystem) getAdvPacketByType(KGAdvType.System);
            if (system != null){
                wifiMac = system.getMacAddress();
                wifiIpAddress = system.getIPAddress();
                wifiModel = system.getModel();
                wifiFirmwareVersion = system.getFirmwareVersion();
                wifiHardwareVersion = system.getHardwareVersion();
            }
            return  true;
        }
        return  false;
    }

    public int getNextSequence()
    {
        return nextMsgSequence;
    }

    /**
     * Send a configuration / control JSON command over the encrypted BLE LocalSec channel.
     *
     * <p>Requires encrypted firmware ({@code proto=1}). The library completes hello → auth
     * when needed, encrypts the request, and decrypts the response.
     *
     * <p>Call {@link #setLocalPassword(String)} before authenticate/startConfig.
     */
    public void startConfig(JSONObject msg,
                            final ActionCommandCallback callback)
    {
        if (mSecSession == null) {
            mSecSession = new LocalSecSession(this::sendSecurePayload);
        }
        mSecSession.setPassword(mLocalPassword);
        if (mSecSession.getPassword() == null || mSecSession.getPassword().isEmpty()) {
            Log.e(LOG_TAG, "no local password for " + wifiMac);
            if (callback != null) {
                callback.onCommandComplete(false, null,
                        new KGException(KGErrorCode.CfgLocalPasswordMissing,
                                "call setLocalPassword before startConfig"));
            }
            return;
        }
        Log.v(LOG_TAG, "submit config msg:" + msg.optString("msg") + ", len:" + msg.length());

        mSecSession.submit(msg, (success, plainJson, error) -> {
            if (callback == null) {
                return;
            }
            if (!success || plainJson == null) {
                callback.onCommandComplete(false, null,
                        new KGException(error != null ? error.code : KGErrorCode.CfgLocalSecurityFailed,
                                error != null ? error.message : "security error"));
                return;
            }
            callback.onCommandComplete(true,
                    plainJson.toString().getBytes(StandardCharsets.UTF_8), null);
        });
    }

    /**
     * After GATT is connected, run hello → auth immediately.
     * On success no business payload is returned; auth failure uses firmware code 131.
     */
    public void authenticate(final ActionCommandCallback callback) {
        if (mSecSession == null) {
            mSecSession = new LocalSecSession(this::sendSecurePayload);
        }
        mSecSession.setPassword(mLocalPassword);
        if (mSecSession.getPassword() == null || mSecSession.getPassword().isEmpty()) {
            if (callback != null) {
                callback.onCommandComplete(false, null,
                        new KGException(KGErrorCode.CfgLocalPasswordMissing,
                                "call setLocalPassword before authenticate"));
            }
            return;
        }
        mSecSession.handshake((success, plainJson, error) -> {
            if (callback == null) {
                return;
            }
            if (!success) {
                callback.onCommandComplete(false, null,
                        new KGException(error != null ? error.code : KGErrorCode.CfgLocalSecurityFailed,
                                error != null ? error.message : "security error"));
                return;
            }
            callback.onCommandComplete(true, null, null);
        });
    }

    /** Password for LocalSec (label / user password). Required before authenticate/startConfig. */
    public void setLocalPassword(String password) {
        mLocalPassword = password;
        if (mSecSession != null) {
            mSecSession.setPassword(password);
        }
    }

    /**
     * After {@code setUserKey} succeeds: switch session AES key without dropping the window.
     */
    public boolean switchLocalSecKey(String newPassword) {
        if (mSecSession == null) {
            return false;
        }
        if (!mSecSession.switchKeyKeepingSession(newPassword)) {
            return false;
        }
        mLocalPassword = newPassword;
        return true;
    }

    /** BLE software version from the last hello response, if present. */
    public String getBleSoftwareVersion() {
        return mSecSession != null ? mSecSession.getBleVersion() : null;
    }

    /**
     * 安全会话的收发通道：把一段待发送文本交给既有分帧逻辑，
     * 并把设备的整体应答回传给会话。
     */
    private void sendSecurePayload(String payload, LocalSecSession.TransportCallback cb) {
        boolean helloProbe = payload != null && payload.contains("\"msg\":\"hello\"");
        ActionCommand command = new ActionCommand(helloProbe ? HELLO_PROBE_TIME_MS : DEFAULT_ACTION_TIME_MS);
        command.txDataBuff = payload.getBytes(StandardCharsets.UTF_8);
        command.txDataType = CENT_PERP_TX_JSON_DATA;
        command.actionCallback = (bReadResult, responseData, error) -> {
            if (bReadResult && responseData != null) {
                cb.onTransportResult(true,
                        new String(responseData, StandardCharsets.UTF_8), null);
            } else {
                cb.onTransportResult(false, null,
                        new LocalSecError(LocalSecError.ERR_TIMEOUT,
                                error != null ? error.getMessage() : "no response"));
            }
        };
        mActionList.add(command);
        executeNextAction();
    }

    /**
     * 会话仍在时发送 {@code endCfg}，让设备关掉配置窗口。
     * 没有已建立的会话时返回 false，调用方改走断开连接。
     */
    public boolean endConfigWindow(ActionCommandCallback callback) {
        if (!isConnected() || mSecSession == null || !mSecSession.isSecured()
                || mSecSession.isBusy()) {
            return false;
        }
        JSONObject msg = new JSONObject();
        try {
            msg.put("msg", "endCfg");
        } catch (JSONException e) {
            return false;
        }
        boolean[] queued = {true};
        startConfig(msg, (ok, data, error) -> {
            if (!ok && error != null && error.errorCode == LocalSecError.ERR_BUSY_LOCAL) {
                queued[0] = false;
                return;
            }
            resetLocalSecurity();
            if (callback != null) {
                callback.onCommandComplete(ok, data, error);
            }
        });
        if (!queued[0]) {
            return false;
        }
        mSecSession.releaseWindow();
        return true;
    }

    /** 断开连接时作废安全会话：窗号与序号都需要重新握手。 */
    public void resetLocalSecurity() {
        if (mSecSession != null) {
            mSecSession.reset();
        }
    }

    private void executeNextAction()
    {
        if (mActionDoing){
            Log.v(LOG_TAG, "action busy, now wait device enter idle");
            return;
        }
        mActionDoing = true;

        // 上一条命令写完成后排队的"发下一帧"消息已经过期，若在新命令开始后才被处理，
        // 会把新命令的首帧重复写出。
        mMsgHandler.removeMessages(MSG_START_WRITE_NEXT_FRAME);
        ActionCommand action = mActionList.get(0);
        sendNextFrameData();
        action.isActive = true;
        mMsgHandler.sendEmptyMessageDelayed(MSG_ACTION_TIME_OUT, action.timeout);
    }

    private void sendNextFrameData()
    {
        if (mActionList.isEmpty())
        {
            return;
        }

        ActionCommand action = mActionList.get(0);
        if (action == null)
        {
            return;
        }

        if (action.txDataLen >= action.txDataBuff.length)
        {
            Log.v(LOG_TAG, "tx config data complete");
            return;
        }

        //add 1 for last \n
        int remainSize = action.txDataBuff.length - action.txDataLen + 1;
        byte[] txData;
        if (remainSize > mMtuSize)
        {
            action.lastTxFrameSize = mMtuSize;
            txData = new byte[action.lastTxFrameSize];
            System.arraycopy(action.txDataBuff, action.txDataLen, txData, 0, action.lastTxFrameSize);
        } else {
            action.lastTxFrameSize = remainSize;
            txData = new byte[action.lastTxFrameSize];
            System.arraycopy(action.txDataBuff, action.txDataLen, txData, 0, remainSize -1);
            txData[remainSize-1] = RETURN_ESCAPE; //add \n
        }

        //send to device，旧固件下帧内是明文配置（含 Wi-Fi 口令），只打印长度
        Log.v(LOG_TAG, "Tx message to device, seq:" + action.txDataLen + ", len:" + action.lastTxFrameSize);
        startWriteCfgValue(action, txData);
    }

    //write configuration to beacon
    @SuppressLint("MissingPermission")
    private void startWriteCfgValue(ActionCommand action, byte[] data)
    {
        BluetoothGattCharacteristic characteristic = getCharacteristicByID(KGUtility.KG_CFG_SERVICE_UUID, KGUtility.KG_WRITE_CHAR_UUID);
        if (characteristic == null) {
            Log.e(LOG_TAG, ":startWriteCfgValue get CharacteristicByID failed.");
            return;
        }

        characteristic.setValue(data);
        if (!mGattConnection.writeCharacteristic(characteristic)) {
            Log.e(LOG_TAG, ":startWriteCfgValue failed, data len:" + data.length);
            return;
        }

        action.lastTxFrameSize = data.length;
    }

    private BluetoothGattCharacteristic getCharacteristicByID(UUID srvUUID, UUID charaID) {
        if (mGattConnection == null) {
            Log.e(LOG_TAG, ":mBleGatt is null");
            return null;
        }

        BluetoothGattService service = mGattConnection.getService(srvUUID);
        if (service == null) {
            Log.e(LOG_TAG, ":getCharacteristicByID get services failed." + srvUUID);
            return null;
        }

        BluetoothGattCharacteristic characteristic = service.getCharacteristic(charaID);
        if (characteristic == null) {
            Log.e(LOG_TAG, ":getCharacteristicByID get characteristic failed." + charaID);
            return null;
        }

        return characteristic;
    }

    private final Handler mMsgHandler = new Handler(new Handler.Callback() {
        @SuppressLint("MissingPermission")
        @Override
        public boolean handleMessage(@NonNull Message msg) {
            switch (msg.what) {
                //start pair scan
                case MSG_CONNECT_TIMEOUT: {
                    connectingTimeout();
                    break;
                }

                case MSG_ACTION_TIME_OUT: {
                    actionTimeout();
                    mMsgHandler.sendEmptyMessageDelayed(MSG_START_EXECUTE_NEXT_MSG, 10);
                    break;
                }

                case MSG_SYS_CONNECTION_EVT: {
                    handleCentralBLEEvent(msg.arg1, msg.arg2);
                    break;
                }

                case MSG_START_WRITE_NEXT_FRAME:{
                    sendNextFrameData();
                    break;
                }

                case MSG_SERVICES_DISCOVERD: {
                    startEnableNotification(KGUtility.KG_CFG_SERVICE_UUID, KGUtility.KG_NTF_CHAR_UUID);
                    break;
                }

                case MSG_BEACON_DATA_RECEIVED: {
                    handleBeaconNtfData((byte[]) msg.obj);
                    break;
                }

                case MSG_CLOSE_CONNECTION_TIMEOUT:{
                    clearGattResource(mCloseReason);
                    break;
                }

                case MSG_START_EXECUTE_NEXT_MSG:{
                    if (!mActionList.isEmpty()){
                        executeNextAction();
                    }
                    break;
                }

                case MSG_START_REQUST_MAX_MTU:{
                    mGattConnection.requestMtu(MAX_MTU_SIZE);
                    break;
                }

                case MSG_NTF_CONNECT_SUCCESS:
                {
                    if (delegate != null){
                        if (KGatewayDevice.this.isConnected()) {
                            delegate.onConnStateChange(KGatewayDevice.this, KGConnState.Connected, KGConnectionEvent.ConnSuccess);
                        }
                    }
                    break;
                }
                default: {
                    break;
                }
            }

            return true;
        }
    });


    private void handleBeaconNtfData(byte[] data)
    {
        if (data.length < 1)
        {
            return;
        }

        if (mActionList.isEmpty() || !mActionDoing){
            Log.e(LOG_TAG, "action state error");
            return;
        }

        ActionCommand actionCommand = mActionList.get(0);
        if (actionCommand.receiveDataLen + data.length <= MAX_BUFFER_DATA_SIZE) {
            System.arraycopy(data, 0, actionCommand.receiveData, actionCommand.receiveDataLen, data.length);
            actionCommand.receiveDataLen += data.length;

            //command execute complete
            if (data[data.length-1] == RETURN_ESCAPE)
            {
                actionCommand = cancelActionTimer();
                if (actionCommand.actionCallback != null) {
                    byte[] totalData = new byte[actionCommand.receiveDataLen];
                    System.arraycopy(actionCommand.receiveData,
                            0,
                            totalData,
                            0,
                            actionCommand.receiveDataLen);
                    actionCommand.actionCallback.onCommandComplete(true,
                            totalData,
                            null);
                }

                mMsgHandler.sendEmptyMessageDelayed(MSG_START_EXECUTE_NEXT_MSG, 10);
            }
        }
    }


    public class KGatewayDeviceGattCallback extends BluetoothGattCallback {
        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            BluetoothDevice tmpBlePerp = gatt.getDevice();
            if (!mac.equals(tmpBlePerp.getAddress())) {
                return;
            }

            //update connection handle
            mGattConnection = gatt;

            //check if result is success
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(LOG_TAG, mac + "onConnectionStateChange connection fail, error code:" + status);
                Message msgCentralEvt = mMsgHandler.obtainMessage(MSG_SYS_CONNECTION_EVT, status, newState);
                mMsgHandler.sendMessage(msgCentralEvt);
            } else {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    Log.e(LOG_TAG, mac + " onConnectionStateChange success");
                    mMsgHandler.sendEmptyMessageDelayed(MSG_START_REQUST_MAX_MTU, 100);
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED){
                    Log.e(LOG_TAG, mac + " onConnectionStateChange detected other gatt fail:" + newState );
                    Message msgCentralEvt = mMsgHandler.obtainMessage(MSG_SYS_CONNECTION_EVT, -1, newState);
                    mMsgHandler.sendMessage(msgCentralEvt);
                }else{
                    Log.e(LOG_TAG, mac + " onConnectionStateChange detected unknown state:" + newState );
                }
            }
        }

        @Override
        public void onMtuChanged(BluetoothGatt gatt, int mtu, int status) {
            super.onMtuChanged(gatt, mtu, status);

            mMtuSize = mtu - 3;
            if (status == BluetoothGatt.GATT_SUCCESS) {
                Log.v(LOG_TAG, "The max mtu size is:" + mtu);
            }

            if (state == KGConnState.Connecting) {
                Message msgCentralEvt = mMsgHandler.obtainMessage(MSG_SYS_CONNECTION_EVT, BluetoothGatt.GATT_SUCCESS, BluetoothProfile.STATE_CONNECTED);
                mMsgHandler.sendMessageDelayed(msgCentralEvt, 200);  //delay 200ms for next action
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            BluetoothDevice tmpBlePerp = gatt.getDevice();
            if (!mac.equals(tmpBlePerp.getAddress())) {
                return;
            }

            mGattConnection = gatt;
            if (status == BluetoothGatt.GATT_SUCCESS) {
                mMsgHandler.sendEmptyMessageDelayed(MSG_SERVICES_DISCOVERD, 100);
            } else {
                //error
                Message msgCentralEvt = mMsgHandler.obtainMessage(MSG_SYS_CONNECTION_EVT, BluetoothGatt.GATT_FAILURE,
                        BluetoothGatt.STATE_DISCONNECTING);
                mMsgHandler.sendMessage(msgCentralEvt);
            }
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
            //check if success
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Message msgCentralEvt = mMsgHandler.obtainMessage(MSG_SYS_CONNECTION_EVT, BluetoothGatt.GATT_FAILURE,
                        BluetoothGatt.STATE_DISCONNECTING);
                mMsgHandler.sendMessage(msgCentralEvt);
            }else{
                UUID uuid = descriptor.getCharacteristic().getUuid();
                if (uuid.equals(KGUtility.KG_NTF_CHAR_UUID))
                {
                    if (state == KGConnState.Connecting)
                    {
                        Log.v(LOG_TAG, "enable indication success, connection setup complete");
                        mMsgHandler.removeMessages(MSG_CONNECT_TIMEOUT);
                        state = KGConnState.Connected;
                        mMsgHandler.sendEmptyMessageDelayed(MSG_NTF_CONNECT_SUCCESS, 300);
                    }
                    else
                    {
                        Log.v(LOG_TAG, "unknown enable notification cmplete");
                    }
                }
            }
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status) {
            //check if success
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Message msgCentralEvt = mMsgHandler.obtainMessage(MSG_SYS_CONNECTION_EVT, BluetoothGatt.GATT_FAILURE,
                        BluetoothGatt.STATE_DISCONNECTING);
                mMsgHandler.sendMessage(msgCentralEvt);
                return;
            }

            UUID charUuid = characteristic.getUuid();
            if (charUuid.equals(KGUtility.KG_WRITE_CHAR_UUID)) {
                ActionCommand action = mActionList.get(0);
                if (action != null && action.isActive)
                {
                    action.txDataLen += action.lastTxFrameSize;
                    Log.e(LOG_TAG, "on write message success:" + action.txDataLen);
                }
                mMsgHandler.sendEmptyMessageDelayed(MSG_START_WRITE_NEXT_FRAME, 200);
            }
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt gatt,
                                            BluetoothGattCharacteristic characteristic) {
            Log.e(LOG_TAG, "onCharacteristicChanged 1.");
            String strMac = gatt.getDevice().getAddress();
            if (!strMac.equals(mac)) {
                Log.e(LOG_TAG, "on characteristic failed.");
                return;
            }

            UUID charUuid = characteristic.getUuid();
            if (charUuid.equals(KGUtility.KG_NTF_CHAR_UUID))
            {
                byte[] ntfData = characteristic.getValue();
                Message msg = mMsgHandler.obtainMessage(MSG_BEACON_DATA_RECEIVED, ntfData);
                mMsgHandler.sendMessage(msg);
            }
        }
    }
}