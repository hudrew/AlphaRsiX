package com.quant.alpharsix.common.exception;

import com.quant.alpharsix.common.api.ErrorCode;

/**
 * Upstream external dependency failure exception (HTTP 502/504).
 */
public class ExternalServiceException extends BizException {

    public ExternalServiceException(String message) {
        super(ErrorCode.EXTERNAL_UPSTREAM_ERROR, message);
    }

    public ExternalServiceException(String message, Throwable cause) {
        super(ErrorCode.EXTERNAL_UPSTREAM_ERROR, message, cause);
    }

    public ExternalServiceException(ErrorCode errorCode, String message, Throwable cause) {
        super(errorCode, message, cause);
    }
}
