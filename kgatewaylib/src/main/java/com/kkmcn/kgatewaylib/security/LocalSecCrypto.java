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
 * Cryptographic primitives for the local configuration channel,
 * aligned with firmware {@code main/local_sec.c}.
 *
 * <pre>
 * AES_KEY = PBKDF2-HMAC-SHA256(password UTF-8 bytes, salt, 10000)[0..15]
 * Envelope = {"iv":..,"ct":..,"tag":..}   standard Base64, no line wraps
 * AAD      = "req|ble|1" or "resp|ble|1"
 * </pre>
 *
 * Note: the password is the UTF-8 string itself (e.g. the label / QR text),
 * not a Base64-decoded 16-byte key.
 */
public final class LocalSecCrypto {

    /** Matches firmware {@code SEC_PBKDF2_ITERS}. */
    public static final int PBKDF2_ITERATIONS = 10000;
    /** Matches firmware {@code SEC_PROTO}. */
    public static final int PROTO_VERSION = 1;

    public static final int KEY_LEN = 16;
    public static final int SALT_LEN = 16;
    public static final int IV_LEN = 12;
    public static final int TAG_BITS = 128;
    public static final int TAG_LEN = 16;

    /** Default factory password when the fkey partition is empty (16 ASCII '0' chars). */
    public static final String DEFAULT_PASSWORD = "0000000000000000";

    /** Firmware {@code SEC_ERR_FAIL}. Auth / password failure. */
    public static final int ERR_AUTH_FAIL = 131;
    /** Firmware {@code SEC_ERR_BUSY}. Another peer holds the config window. */
    public static final int ERR_BUSY = 132;
    /** Firmware {@code SEC_ERR_WIN_CLOSED}. Config window closed or timed out; command not run. */
    public static final int ERR_WIN_CLOSED = 133;

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private LocalSecCrypto() {
    }

    /** Derive an AES-128 key from the password string. Throws on failure. */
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
     * Encrypt plaintext and wrap it as an envelope JSON object.
     *
     * @param aad additional authenticated data; request uses {@code "req|ble|1"},
     *            response uses {@code "resp|ble|1"}
     */
    public static JSONObject encrypt(byte[] key, String plain, String aad)
            throws GeneralSecurityException, JSONException {
        byte[] iv = randomBytes(IV_LEN);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"),
                new GCMParameterSpec(TAG_BITS, iv));
        cipher.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
        byte[] sealed = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));

        // JCE appends the tag to the ciphertext; firmware expects them separated.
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

    /** Unwrap an envelope JSON and return plaintext. Throws {@link javax.crypto.AEADBadTagException} on tag mismatch. */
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

    /**
     * Key fingerprint: first 4 bytes of SHA-256(key) as hex, for matching firmware
     * {@code fp:} logs. Never log the raw key.
     */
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
