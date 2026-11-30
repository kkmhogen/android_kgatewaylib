package com.kkmcn.kgatewaylib.security;

import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;

import javax.crypto.AEADBadTagException;

/**
 * Per-gateway local-security session: hello → auth → encrypted commands,
 * including sequence / window management.
 *
 * <p>Exposes a plaintext-JSON in / plaintext-JSON out API; encryption is handled
 * internally so callers do not need to change business logic.
 *
 * <p>Requires encrypted firmware ({@code proto=1}). Legacy plaintext firmware is not supported.
 */
public class LocalSecSession {

    private static final String TAG = "LocalSecSession";

    /** Session state. */
    public enum State {
        /** Not handshake yet; first send starts hello. */
        NEW,
        /** hello in progress. */
        HELLO_SENT,
        /** auth in progress. */
        AUTH_SENT,
        /** Ready for AES-GCM commands. */
        SECURED,
        /** Handshake failed; reconnect required. */
        FAILED
    }

    /** Result callback. Implementations should dispatch on the main thread or their own contract. */
    public interface Response {
        void onResponse(boolean success, JSONObject plainJson, LocalSecError error);
    }

    /** Send a plaintext or envelope JSON to the device and return the raw response. Implemented by KGatewayDevice. */
    public interface Transport {
        /**
         * @param payload  JSON text to send (caller decides whether it is already encrypted)
         * @param callback invoked with the raw response body from the device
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
    /** External BLE version from hello (e.g. v01.05). Remains null if absent. */
    private String mBleVersion;

    /** Business request held during handshake. */
    private JSONObject mPendingMsg;
    private Response mPendingResponse;
    /** One queued business command while handshake / previous command is busy; sent when idle. */
    private JSONObject mQueuedMsg;
    private Response mQueuedResponse;
    /** A business command is in flight. Serialized to avoid overlapping commands. */
    private boolean mBusy;
    /** This user command already retried handshake once after error 133. */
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

    /** ble_ver from the last hello response, or null if not present. */
    public String getBleVersion() {
        return mBleVersion;
    }

    public State getState() {
        return mState;
    }

    /**
     * Set the password. Pass null to clear (callers should supply a password before use).
     *
     * <p>The session resets only when the password actually changes, so repeated
     * commands on the same connection do not re-handshake.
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
     * Call after an endCfg command has been encrypted and sent: drop the window
     * so the next business command re-handshakes. Keep the key briefly so an
     * in-flight response can still be decrypted.
     */
    public void releaseWindow() {
        mWin = null;
        if (mState == State.SECURED) {
            mState = State.NEW;
        }
    }

    /** Call after disconnect: invalidate the window; next use needs hello again. */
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

    /** Clear crypto state and in-flight markers; keep any already-queued next command. */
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

    /** True while handshaking or waiting for a response; further submit() calls are queued. */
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
     * Send a business command. Completes handshake automatically when needed.
     *
     * @param msg      plaintext business JSON ({@code seq} is rewritten by the session)
     * @param response callback with the decrypted business response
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
        // Handshake or previous command still busy: keep only the latest and send when idle.
        if (mState == State.HELLO_SENT || mState == State.AUTH_SENT || mBusy) {
            enqueue(msg, response);
            return;
        }
        if (mState == State.SECURED) {
            sendEncrypted(msg, response);
            return;
        }

        // NEW: handshake first.
        mPendingMsg = msg;
        mPendingResponse = response;
        startHello();
    }

    /**
     * Run hello → auth only, without sending a business command.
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

    // ---------------------------------------------------------------- handshake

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

    /** External BLE version appears only in hello. Empty string means absent; do not overwrite. */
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
            // Wrong password typically lands here.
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

    // ------------------------------------------------------------ business commands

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
            // Copy business fields, then set this window win and increasing seq.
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

    /** Plaintext device replies (busy/error) may be logged; envelopes log length only. */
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

    /** While busy keep only the newest queued command; the replaced one fails immediately. */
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
