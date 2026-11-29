package com.kkmcn.kgatewaylib;

public class KGException extends Exception {
    public int errorCode;
    public int subErrorCode;

    public KGException(int nErrorCode, String strErrorDesc) {
        super(strErrorDesc);
        errorCode = nErrorCode;
        subErrorCode = 0;
    }

    public KGException(int nErrorCode, int nSubErrorCode, String strErrorDesc) {
        super(strErrorDesc);
        errorCode = nErrorCode;
        subErrorCode = 0;
        subErrorCode = nSubErrorCode;
    }
}