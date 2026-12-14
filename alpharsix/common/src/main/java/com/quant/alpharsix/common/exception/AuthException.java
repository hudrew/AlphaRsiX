package com.quant.alpharsix.common.exception;

import com.quant.alpharsix.common.api.ErrorCode;

/**
 * Authentication / authorization failure exception (HTTP 401/403).
 */
public class AuthException extends BizException {

    public AuthException(ErrorCode errorCode) {
        super(errorCode);
    }

    public AuthException(ErrorCode errorCode, String message) {
        super(errorCode, message);
    }
}
