package com.quant.alpharsix.common.exception;

import com.quant.alpharsix.common.api.ErrorCode;

import java.util.Collection;

/**
 * Zero-dependency business assertion helper that throws {@link BizException}.
 */
public final class BizAssert {

    private BizAssert() {}

    public static void isTrue(boolean expression, ErrorCode errorCode, String message) {
        if (!expression) {
            throw new BizException(errorCode, message);
        }
    }

    public static void isTrue(boolean expression, String message) {
        isTrue(expression, ErrorCode.BAD_REQUEST, message);
    }

    public static <T> T notNull(T value, ErrorCode errorCode, String message) {
        if (value == null) {
            throw new BizException(errorCode, message);
        }
        return value;
    }

    public static <T> T notNull(T value, String message) {
        return notNull(value, ErrorCode.BAD_REQUEST, message);
    }

    public static String notBlank(String value, ErrorCode errorCode, String message) {
        if (value == null || value.isBlank()) {
            throw new BizException(errorCode, message);
        }
        return value.trim();
    }

    public static String notBlank(String value, String message) {
        return notBlank(value, ErrorCode.BAD_REQUEST, message);
    }

    public static <C extends Collection<?>> C notEmpty(C collection, ErrorCode errorCode, String message) {
        if (collection == null || collection.isEmpty()) {
            throw new BizException(errorCode, message);
        }
        return collection;
    }

    public static <C extends Collection<?>> C notEmpty(C collection, String message) {
        return notEmpty(collection, ErrorCode.BAD_REQUEST, message);
    }
}
