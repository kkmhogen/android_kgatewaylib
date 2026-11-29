package com.kkmcn.kgatewaylib.security;

/** 本地安全会话的错误，携带固件错误码或本地错误码。 */
public class LocalSecError {

    /** 本地错误：JSON 构造或解析失败。 */
    public static final int ERR_LOCAL = 0x700;
    /** 本地错误：同一会话有请求尚未完成。 */
    public static final int ERR_BUSY_LOCAL = 0x701;
    /** 本地错误：响应为空或超时。 */
    public static final int ERR_TIMEOUT = 0x702;

    public final int code;
    public final String message;

    public LocalSecError(int code, String message) {
        this.code = code;
        this.message = message;
    }

    /** 口令/鉴权类失败，提示用户重新扫码或输入口令。 */
    public boolean isAuthFailure() {
        return code == LocalSecCrypto.ERR_AUTH_FAIL;
    }

    /** 设备被其它对端占用配置窗。 */
    public boolean isBusy() {
        return code == LocalSecCrypto.ERR_BUSY;
    }

    @Override
    public String toString() {
        return "LocalSecError{code=" + code + ", message='" + message + "'}";
    }
}
