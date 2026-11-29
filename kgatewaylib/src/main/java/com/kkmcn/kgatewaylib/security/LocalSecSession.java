package com.kkmcn.kgatewaylib.security;

import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;

import javax.crypto.AEADBadTagException;

/**
 * 一台网关的本地安全会话，负责 hello → auth → 加密命令的握手与序号管理。
 *
 * <p>对上层暴露「发一段明文 JSON，收一段明文 JSON」的接口，加解密都在内部完成，
 * 因此各配置页面无需改动业务逻辑。
 *
 * <p>Requires encrypted firmware ({@code proto=1}). Legacy plaintext firmware is not supported.
 */
public class LocalSecSession {

    private static final String TAG = "LocalSecSession";

    /** 会话状态。 */
    public enum State {
        /** 尚未握手，首次发送时先做 hello。 */
        NEW,
        /** hello 进行中。 */
        HELLO_SENT,
        /** auth 进行中。 */
        AUTH_SENT,
        /** Ready for AES-GCM commands. */
        SECURED,
        /** Handshake failed; reconnect required. */
        FAILED
    }

    /** 向上层回传结果的接口。实现方需保证回调在主线程或自身约定的线程。 */
    public interface Response {
        void onResponse(boolean success, JSONObject plainJson, LocalSecError error);
    }

    /** 把一段（明文或密文外壳）JSON 交给设备并取回应答。由 KGatewayDevice 实现。 */
    public interface Transport {
        /**
         * @param payload      待发送的 JSON 文本（已由其上层决定是否需要加密）
         * @param callback     收到应答后回调，responseBody 是设备返回的原始文本
         */
        void send(String payload, TransportCallback callback);
    }

    public interface TransportCallback {
        void onTransportResult(boolean success, String responseBody, LocalSecError error);
    }

    private final Transport mTransport;
    private final String mChannel;
    private String mPassword;

    private State mState = State.NEW;
    private byte[] mKey;
    private byte[] mSalt;
    private String mWin;
    private int mSeq = 1;
    /** hello 应答里的外置蓝牙版本，例如 v01.05。没有该字段时保持 null。 */
    private String mBleVersion;

    /** 握手期间暂存的业务请求。 */
    private JSONObject mPendingMsg;
    private Response mPendingResponse;
    /** 握手或上一条命令还没结束时暂存的一条业务命令。空闲后自动发出。 */
    private JSONObject mQueuedMsg;
    private Response mQueuedResponse;
    /** 已有业务命令在收发中。串行化，避免多条命令交叠。 */
    private boolean mBusy;
    /** 本条用户命令已经因 133 自动重握手过一次。 */
    private boolean mWindowRetry;

    public LocalSecSession(Transport transport) {
        this(transport, "ble");
    }

    public LocalSecSession(Transport transport, String channel) {
        mTransport = transport;
        mChannel = channel == null || channel.isEmpty() ? "ble" : channel;
    }

    public String getChannel() {
        return mChannel;
    }

    /** 最近一次 hello 应答中的 ble_ver。未携带时返回 null。 */
    public String getBleVersion() {
        return mBleVersion;
    }

    public State getState() {
        return mState;
    }

    /**
     * 设置口令。传 null 表示回退到「按 MAC 查询凭据库」。
     *
     * <p>只有口令真的变化时才重置会话，避免同一连接内每条命令都重新握手。
     */
    public void setPassword(String password) {
        if (password == null ? mPassword == null : password.equals(mPassword)) {
            return;
        }
        mPassword = password;
        if (mState != State.NEW) {
            Log.i(TAG, "password changed, session reset");
            reset();
        }
    }

    public String getPassword() {
        return mPassword;
    }

    public byte[] getSalt() {
        return mSalt;
    }

    /**
     * After successful {@code setUserKey}: switch AES key to
     * PBKDF2(newPassword, current salt) without dropping win/seq.
     * Required so the following {@code confirmUserKey} is encrypted with the pending key.
     */
    public boolean switchKeyKeepingSession(String newPassword) {
        if (mState != State.SECURED || mSalt == null
                || newPassword == null || newPassword.isEmpty()) {
            return false;
        }
        try {
            mKey = LocalSecCrypto.deriveKey(newPassword, mSalt);
            mPassword = newPassword;
            Log.i(TAG, "session key switched for confirmUserKey, pwdLen=" + newPassword.length());
            return true;
        } catch (GeneralSecurityException e) {
            Log.e(TAG, "switchKeyKeepingSession failed: " + e.getMessage());
            return false;
        }
    }

    /**
     * 结束命令已经加密发出后调用：丢掉窗号，下次业务命令重新握手。
     * 密钥先留着，让还在路上的应答能解密。
     */
    public void releaseWindow() {
        mWin = null;
        if (mState == State.SECURED) {
            mState = State.NEW;
        }
    }

    /** 断开连接后调用：窗号作废，下次需重新 hello。 */
    public void reset() {
        Response queued = mQueuedResponse;
        mQueuedMsg = null;
        mQueuedResponse = null;
        clearCrypto();
        if (queued != null) {
            queued.onResponse(false, null,
                    new LocalSecError(LocalSecError.ERR_LOCAL, "session reset"));
        }
    }

    /** 清密钥和在途标记，保留已经排队的下一条命令。 */
    private void clearCrypto() {
        mState = State.NEW;
        mKey = null;
        mSalt = null;
        mWin = null;
        mSeq = 1;
        mBusy = false;
        mPendingMsg = null;
        mPendingResponse = null;
        mBleVersion = null;
    }

    /** 握手中，或上一条命令还没回来。此时再 submit 会排队，而不是立刻失败。 */
    public boolean isBusy() {
        return mBusy
                || mState == State.HELLO_SENT
                || mState == State.AUTH_SENT
                || mQueuedMsg != null;
    }

    public boolean isSecured() {
        return mState == State.SECURED;
    }

    /**
     * 发送一条业务命令。必要时先自动完成握手。
     *
     * @param msg      明文业务 JSON（seq 字段会被会话统一改写，调用方无需维护）
     * @param response 结果回调，plainJson 为解密后的业务应答
     */
    public void submit(JSONObject msg, Response response) {
        mWindowRetry = false;
        if (mState == State.FAILED) {
            response.onResponse(false, null,
                    new LocalSecError(LocalSecCrypto.ERR_AUTH_FAIL, "session failed, reconnect required"));
            return;
        }
        if (mPassword == null || mPassword.isEmpty()) {
            response.onResponse(false, null,
                    new LocalSecError(LocalSecCrypto.ERR_AUTH_FAIL, "no password for this device"));
            return;
        }
        // 握手或上一条命令还没结束：只保留最新的一条，空闲后自动发出。
        if (mState == State.HELLO_SENT || mState == State.AUTH_SENT || mBusy) {
            enqueue(msg, response);
            return;
        }
        if (mState == State.SECURED) {
            sendEncrypted(msg, response);
            return;
        }

        // NEW：先握手。
        mPendingMsg = msg;
        mPendingResponse = response;
        startHello();
    }

    /**
     * 只做 hello → auth，不发送业务命令。
     * On success the session stays SECURED.
     * Used after GATT connect to detect wrong passwords early.
     */
    public void handshake(Response response) {
        if (mPassword == null || mPassword.isEmpty()) {
            response.onResponse(false, null,
                    new LocalSecError(LocalSecCrypto.ERR_AUTH_FAIL, "no password for this device"));
            return;
        }
        if (mState == State.SECURED) {
            response.onResponse(true, null, null);
            return;
        }
        if (mState == State.FAILED) {
            String pwd = mPassword;
            reset();
            mPassword = pwd;
        }
        if (mState == State.HELLO_SENT || mState == State.AUTH_SENT || mBusy) {
            response.onResponse(false, null,
                    new LocalSecError(LocalSecError.ERR_BUSY_LOCAL, "handshake in progress"));
            return;
        }
        mPendingMsg = null;
        mPendingResponse = response;
        startHello();
    }

    // ---------------------------------------------------------------- 握手

    private void startHello() {
        mState = State.HELLO_SENT;
        JSONObject hello = new JSONObject();
        try {
            hello.put("msg", "hello");
            hello.put("seq", mSeq++);
        } catch (JSONException e) {
            failPending("build hello failed");
            return;
        }
        mTransport.send(hello.toString(), (success, body, error) -> {
            if (!success) {
                int code = error != null ? error.code : LocalSecError.ERR_TIMEOUT;
                failPending(error != null ? error.message : "hello failed", code);
                return;
            }
            onHelloResponse(body);
        });
    }

    private void onHelloResponse(String body) {
        JSONObject rsp;
        try {
            rsp = JsonUtil.firstObject(body);
        } catch (JSONException e) {
            failPending("hello response not json");
            return;
        }
        if (rsp == null) {
            failPending("hello response empty");
            return;
        }
        captureBleVersion(rsp);
        Log.i(TAG, "hello rsp: code=" + rsp.optInt("code", -1)
                + ", proto=" + (rsp.has("proto") ? rsp.optInt("proto") : "none")
                + ", salt=" + rsp.optString("salt", "")
                + ", nonceLen=" + rsp.optString("nonce", "").length()
                + ", ble_ver=" + (mBleVersion == null ? "none" : mBleVersion));
        int code = rsp.optInt("code", 0);
        if (!rsp.has("proto")) {
            failPending("encrypted firmware required (no proto)", code != 0 ? code : LocalSecError.ERR_LOCAL);
            return;
        }
        int proto = rsp.optInt("proto", 0);
        if (proto != LocalSecCrypto.PROTO_VERSION) {
            failPending("unsupported proto:" + proto);
            return;
        }
        if (code != 0) {
            failPending("hello rejected, code:" + code, code);
            return;
        }
        String saltB64 = rsp.optString("salt", "");
        String nonce = rsp.optString("nonce", "");
        if (saltB64.isEmpty() || nonce.isEmpty()) {
            failPending("hello missing salt/nonce");
            return;
        }
        try {
            long t0 = System.currentTimeMillis();
            mSalt = LocalSecCrypto.unb64(saltB64);
            mKey = LocalSecCrypto.deriveKey(mPassword, mSalt);
            Log.i(TAG, "key derived: pwdLen=" + mPassword.length()
                    + ", cost=" + (System.currentTimeMillis() - t0) + "ms"
                    + ", fp=" + LocalSecCrypto.keyFingerprint(mKey));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            failPending("derive key failed:" + e.getMessage());
            return;
        }
        sendAuth(nonce);
    }

    /** 外置蓝牙版本只在 hello 里出现。空字符串表示固件未带该字段，不覆盖已有值。 */
    private void captureBleVersion(JSONObject rsp) {
        String ver = rsp.optString("ble_ver", "");
        if (!ver.isEmpty()) {
            mBleVersion = ver;
        }
    }

    private void sendAuth(String nonce) {
        mState = State.AUTH_SENT;
        JSONObject auth = new JSONObject();
        try {
            auth.put("msg", "auth");
            auth.put("nonce", nonce);
            auth.put("seq", mSeq++);
        } catch (JSONException e) {
            failPending("build auth failed");
            return;
        }
        String envelope;
        try {
            envelope = LocalSecCrypto
                    .encrypt(mKey, auth.toString(), LocalSecCrypto.aad(true, mChannel))
                    .toString();
        } catch (GeneralSecurityException | JSONException e) {
            failPending("encrypt auth failed:" + e.getMessage());
            return;
        }
        Log.i(TAG, "auth sent: seq=" + auth.optInt("seq") + ", envLen=" + envelope.length());
        mTransport.send(envelope, (success, body, error) -> {
            if (!success) {
                // Transport timeout/link error — not the same as wrong password.
                int code = error != null ? error.code : LocalSecError.ERR_TIMEOUT;
                failPending(error != null ? error.message : "auth failed", code);
                return;
            }
            onAuthResponse(body);
        });
    }

    private void onAuthResponse(String body) {
        JSONObject plain;
        logIfPlaintext("auth", body);
        // Firmware may reply plaintext {"msg":"auth","code":131} before lockout.
        try {
            JSONObject maybePlain = JsonUtil.firstObject(body);
            if (maybePlain != null && !maybePlain.has("iv") && maybePlain.has("code")) {
                int code = maybePlain.optInt("code", -1);
                if (code == LocalSecCrypto.ERR_AUTH_FAIL) {
                    failPending("auth rejected, wrong password", LocalSecCrypto.ERR_AUTH_FAIL);
                    return;
                }
                if (code != 0) {
                    failPending("auth rejected, code:" + code, code);
                    return;
                }
            }
        } catch (JSONException ignored) {
        }
        try {
            plain = decryptResponse(body);
        } catch (AEADBadTagException e) {
            // 口令错误会走这里。
            failPending("auth tag mismatch, wrong password?", LocalSecCrypto.ERR_AUTH_FAIL);
            return;
        } catch (GeneralSecurityException | JSONException e) {
            failPending("auth decrypt failed:" + e.getMessage(), LocalSecCrypto.ERR_AUTH_FAIL);
            return;
        }
        int code = plain.optInt("code", -1);
        if (code != 0) {
            failPending("auth rejected, code:" + code,
                    code > 0 ? code : LocalSecCrypto.ERR_AUTH_FAIL);
            return;
        }
        String win = plain.optString("win", "");
        if (win.isEmpty()) {
            failPending("auth response missing win");
            return;
        }
        mWin = win;
        mState = State.SECURED;
        Log.i(TAG, "secure session established");
        flushPending();
    }

    // ------------------------------------------------------------ 业务命令

    private void flushPending() {
        JSONObject msg = mPendingMsg;
        Response cb = mPendingResponse;
        mPendingMsg = null;
        mPendingResponse = null;
        if (cb == null) {
            pumpQueue();
            return;
        }
        if (msg == null) {
            if (mState == State.SECURED) {
                cb.onResponse(true, null, null);
            }
            pumpQueue();
            return;
        }
        sendEncrypted(msg, cb);
    }

    private void sendEncrypted(JSONObject msg, Response response) {
        int seq = mSeq++;
        JSONObject inner = new JSONObject();
        try {
            // 复制业务字段，写入本窗口的 win 与递增 seq。
            java.util.Iterator<String> keys = msg.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                inner.put(k, msg.get(k));
            }
            inner.put("win", mWin);
            inner.put("seq", seq);
        } catch (JSONException e) {
            response.onResponse(false, null, new LocalSecError(LocalSecError.ERR_LOCAL, "build cmd failed"));
            pumpQueue();
            return;
        }
        String envelope;
        try {
            envelope = LocalSecCrypto
                    .encrypt(mKey, inner.toString(), LocalSecCrypto.aad(true, mChannel))
                    .toString();
        } catch (GeneralSecurityException | JSONException e) {
            response.onResponse(false, null, new LocalSecError(LocalSecError.ERR_LOCAL, "encrypt failed"));
            pumpQueue();
            return;
        }
        mBusy = true;
        Log.i(TAG, "cmd sent: msg=" + msg.optString("msg") + ", seq=" + seq + ", envLen=" + envelope.length());
        mTransport.send(envelope, (success, body, error) -> {
            mBusy = false;
            if (!success) {
                Log.e(TAG, "cmd seq=" + seq + " transport failed: " + (error != null ? error.message : "?"));
                response.onResponse(false, null, error);
                pumpQueue();
                return;
            }
            logIfPlaintext("cmd seq=" + seq, body);
            JSONObject plain;
            try {
                plain = decryptResponse(body);
            } catch (AEADBadTagException e) {
                response.onResponse(false, null,
                        new LocalSecError(LocalSecCrypto.ERR_AUTH_FAIL, "response tag mismatch"));
                pumpQueue();
                return;
            } catch (GeneralSecurityException | JSONException e) {
                response.onResponse(false, null,
                        new LocalSecError(LocalSecError.ERR_LOCAL, "decrypt failed:" + e.getMessage()));
                pumpQueue();
                return;
            }
            if (plain.optInt("code", 0) == LocalSecCrypto.ERR_WIN_CLOSED && !mWindowRetry) {
                Log.i(TAG, "window closed, re-auth and resend " + msg.optString("msg"));
                Response origin = response;
                clearCrypto();
                mWindowRetry = true;
                mPendingMsg = msg;
                mPendingResponse = (ok, plainAgain, retryErr) -> {
                    if (!ok || (plainAgain != null
                            && plainAgain.optInt("code", 0) == LocalSecCrypto.ERR_WIN_CLOSED)) {
                        origin.onResponse(false, null,
                                new LocalSecError(LocalSecCrypto.ERR_WIN_CLOSED, "window closed"));
                        return;
                    }
                    origin.onResponse(ok, plainAgain, retryErr);
                };
                startHello();
                return;
            }
            if (plain.optInt("code", 0) == LocalSecCrypto.ERR_WIN_CLOSED) {
                response.onResponse(false, null,
                        new LocalSecError(LocalSecCrypto.ERR_WIN_CLOSED, "window closed"));
                pumpQueue();
                return;
            }
            response.onResponse(true, plain, null);
            pumpQueue();
        });
    }

    private JSONObject decryptResponse(String body)
            throws GeneralSecurityException, JSONException {
        JSONObject env = JsonUtil.firstObject(body);
        if (env == null) {
            throw new JSONException("empty response");
        }
        String plain = LocalSecCrypto.decrypt(mKey, env, LocalSecCrypto.aad(false, mChannel));
        JSONObject out = JsonUtil.firstObject(plain);
        if (out == null) {
            throw new JSONException("decrypted payload not json");
        }
        return out;
    }

    /** 设备的明文应答（忙、错误码）只含 msg/code/seq，可以打印；密文外壳只打印长度。 */
    private static void logIfPlaintext(String what, String body) {
        if (body == null) {
            Log.w(TAG, what + " rsp: null");
            return;
        }
        String text = toText(body.getBytes(StandardCharsets.UTF_8));
        if (text.contains("\"iv\"")) {
            Log.i(TAG, what + " rsp: envelope, len=" + text.length());
        } else {
            Log.w(TAG, what + " rsp: plaintext " + text);
        }
    }

    private void failPending(String reason) {
        failPending(reason, LocalSecCrypto.ERR_AUTH_FAIL);
    }

    private void failPending(String reason, int errCode) {
        Log.e(TAG, "handshake failed: " + reason + ", code=" + errCode);
        mState = State.FAILED;
        JSONObject msg = mPendingMsg;
        Response cb = mPendingResponse;
        mPendingMsg = null;
        mPendingResponse = null;
        if (cb != null) {
            cb.onResponse(false, null, new LocalSecError(errCode, reason));
        }
        if (msg != null) {
            Log.w(TAG, "pending message dropped: " + msg.optString("msg"));
        }
        failQueued(errCode, reason);
    }

    /** 会话正忙时只保留最新一条，被替换的那条立刻回调，避免按钮一直停着。 */
    private void enqueue(JSONObject msg, Response response) {
        Response prev = mQueuedResponse;
        mQueuedMsg = msg;
        mQueuedResponse = response;
        Log.i(TAG, "queue " + msg.optString("msg") + " until session idle, state=" + mState);
        if (prev != null) {
            prev.onResponse(false, null,
                    new LocalSecError(LocalSecError.ERR_BUSY_LOCAL, "previous command in flight"));
        }
    }

    private void pumpQueue() {
        if (mBusy || mState == State.HELLO_SENT || mState == State.AUTH_SENT || mQueuedMsg == null) {
            return;
        }
        JSONObject msg = mQueuedMsg;
        Response cb = mQueuedResponse;
        mQueuedMsg = null;
        mQueuedResponse = null;
        Log.i(TAG, "send queued " + msg.optString("msg"));
        submit(msg, cb);
    }

    private void failQueued(int code, String reason) {
        Response cb = mQueuedResponse;
        mQueuedMsg = null;
        mQueuedResponse = null;
        if (cb != null) {
            cb.onResponse(false, null, new LocalSecError(code, reason));
        }
    }

    static String toText(byte[] raw) {
        if (raw == null) {
            return "";
        }
        String s = new String(raw, StandardCharsets.UTF_8);
        int end = s.indexOf('\n');
        return end >= 0 ? s.substring(0, end) : s;
    }
}
