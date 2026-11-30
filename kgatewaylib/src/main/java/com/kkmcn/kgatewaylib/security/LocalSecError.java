package com.kkmcn.kgatewaylib.security;

/** Error from a local-security session, carrying a firmware or local error code. */
public class LocalSecError {

    /** Local error: JSON build or parse failure. */
    public static final int ERR_LOCAL = 0x700;
    /** Local error: another request is still in flight on this session. */
    public static final int ERR_BUSY_LOCAL = 0x701;
    /** Local error: empty response or timeout. */
    public static final int ERR_TIMEOUT = 0x702;

    public final int code;
    public final String message;

    public LocalSecError(int code, String message) {
        this.code = code;
        this.message = message;
    }

    /** Password / auth failure; prompt the user to re-enter the password. */
    public boolean isAuthFailure() {
        return code == LocalSecCrypto.ERR_AUTH_FAIL;
    }

    /** Config window is held by another peer. */
    public boolean isBusy() {
        return code == LocalSecCrypto.ERR_BUSY;
    }

    @Override
    public String toString() {
        return "LocalSecError{code=" + code + ", message='" + message + "'}";
    }
}
