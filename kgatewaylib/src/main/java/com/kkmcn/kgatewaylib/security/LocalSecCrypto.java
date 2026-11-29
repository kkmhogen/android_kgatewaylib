package com.kkmcn.kgatewaylib.security;

import android.util.Base64;

import org.json.JSONException;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 本地配置通道的密码学原语，与固件 main/local_sec.c 对齐。
 *
 * <pre>
 * AES_KEY = PBKDF2-HMAC-SHA256(口令文本的 UTF-8 字节, salt, 10000)[0..15]
 * 外壳     = {"iv":..,"ct":..,"tag":..}   标准 Base64，无换行
 * AAD      = "req|ble|1" 或 "resp|ble|1"
 * </pre>
 *
 * 注意：口令是二维码上那串 Base64 <b>文本本身</b>，不是它解码后的 16 字节。
 */
public final class LocalSecCrypto {

    /** 与固件 SEC_PBKDF2_ITERS 一致。 */
    public static final int PBKDF2_ITERATIONS = 10000;
    /** 与固件 SEC_PROTO 一致。 */
    public static final int PROTO_VERSION = 1;

    public static final int KEY_LEN = 16;
    public static final int SALT_LEN = 16;
    public static final int IV_LEN = 12;
    public static final int TAG_BITS = 128;
    public static final int TAG_LEN = 16;

    /** fkey 分区未烧录时设备使用的默认出厂口令（16 个 ASCII 字符 '0'）。 */
    public static final String DEFAULT_PASSWORD = "0000000000000000";

    /** 固件 SEC_ERR_FAIL。鉴权或口令失败。 */
    public static final int ERR_AUTH_FAIL = 131;
    /** 固件 SEC_ERR_BUSY。已有其它对端占用配置窗。 */
    public static final int ERR_BUSY = 132;
    /** 固件 SEC_ERR_WIN_CLOSED。配置窗口已关闭或已超时，命令未执行。 */
    public static final int ERR_WIN_CLOSED = 133;

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private LocalSecCrypto() {
    }

    /** 口令字符串 → AES-128 密钥。失败抛 GeneralSecurityException。 */
    public static byte[] deriveKey(String password, byte[] salt) throws GeneralSecurityException {
        if (password == null || password.isEmpty()) {
            throw new GeneralSecurityException("password empty");
        }
        if (salt == null || salt.length != SALT_LEN) {
            throw new GeneralSecurityException("bad salt length");
        }
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, PBKDF2_ITERATIONS, KEY_LEN * 8);
        try {
            SecretKeyFactory factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            return factory.generateSecret(spec).getEncoded();
        } finally {
            spec.clearPassword();
        }
    }

    public static byte[] randomBytes(int len) {
        byte[] out = new byte[len];
        SECURE_RANDOM.nextBytes(out);
        return out;
    }

    /**
     * 加密并封装成外壳 JSON。
     *
     * @param aad 附加认证数据，请求为 "req|ble|1"，应答为 "resp|ble|1"
     */
    public static JSONObject encrypt(byte[] key, String plain, String aad)
            throws GeneralSecurityException, JSONException {
        byte[] iv = randomBytes(IV_LEN);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(TAG_BITS, iv));
        cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
        byte[] sealed = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));

        // JCE 把 tag 附在密文尾部，固件要求分离传输。
        int ctLen = sealed.length - TAG_LEN;
        if (ctLen < 0) {
            throw new GeneralSecurityException("sealed too short");
        }
        byte[] ct = new byte[ctLen];
        byte[] tag = new byte[TAG_LEN];
        System.arraycopy(sealed, 0, ct, 0, ctLen);
        System.arraycopy(sealed, ctLen, tag, 0, TAG_LEN);

        JSONObject env = new JSONObject();
        env.put("iv", b64(iv));
        env.put("ct", b64(ct));
        env.put("tag", b64(tag));
        return env;
    }

    /** 解开外壳 JSON，返回明文字符串。tag 不匹配抛 AEADBadTagException。 */
    public static String decrypt(byte[] key, JSONObject env, String aad)
            throws GeneralSecurityException, JSONException {
        byte[] iv = unb64(env.getString("iv"));
        byte[] ct = unb64(env.getString("ct"));
        byte[] tag = unb64(env.getString("tag"));
        if (iv.length != IV_LEN || tag.length != TAG_LEN) {
            throw new GeneralSecurityException("bad iv/tag length");
        }
        byte[] sealed = new byte[ct.length + tag.length];
        System.arraycopy(ct, 0, sealed, 0, ct.length);
        System.arraycopy(tag, 0, sealed, ct.length, tag.length);

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(TAG_BITS, iv));
        cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
        return new String(cipher.doFinal(sealed), StandardCharsets.UTF_8);
    }

    public static boolean isEnvelope(JSONObject obj) {
        return obj != null
                && obj.has("iv") && obj.has("ct") && obj.has("tag")
                && !obj.isNull("iv") && !obj.isNull("ct") && !obj.isNull("tag");
    }

    public static String b64(byte[] raw) {
        return Base64.encodeToString(raw, Base64.NO_WRAP);
    }

    public static byte[] unb64(String text) {
        return Base64.decode(text, Base64.NO_WRAP);
    }

    public static String aad(boolean request, String channel) {
        return (request ? "req" : "resp") + "|" + channel + "|" + PROTO_VERSION;
    }

    /** 密钥指纹：SHA-256(key) 前 4 字节的十六进制，与固件日志 "fp:" 比对。不得打印密钥本身。 */
    public static String keyFingerprint(byte[] key) {
        if (key == null) {
            return "null";
        }
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(key);
            return String.format("%02x%02x%02x%02x", h[0], h[1], h[2], h[3]);
        } catch (java.security.NoSuchAlgorithmException e) {
            return "na";
        }
    }
}
