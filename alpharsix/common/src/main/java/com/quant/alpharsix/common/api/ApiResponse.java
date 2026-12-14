package com.quant.alpharsix.common.api;

/**
 * Standard API response envelope shared across the backend control plane.
 *
 * @param code      0 for success, non-zero segmented ErrorCode for failures
 * @param message   Human-readable status or error message
 * @param data      Payload object (nullable)
 * @param traceId   Per-request correlation trace ID
 * @param timestamp UTC epoch milliseconds
 */
public record ApiResponse<T>(
        int code,
        String message,
        T data,
        String traceId,
        long timestamp
) {
    public static <T> ApiResponse<T> ok(T data) {
        return ok(data, null);
    }

    public static <T> ApiResponse<T> ok(T data, String traceId) {
        return new ApiResponse<>(
                ErrorCode.SUCCESS.code(),
                ErrorCode.SUCCESS.defaultMessage(),
                data,
                traceId,
                System.currentTimeMillis()
        );
    }

    public static ApiResponse<Void> ok() {
        return ok(null, null);
    }

    public static <T> ApiResponse<T> fail(ErrorCode errorCode) {
        return fail(errorCode, errorCode.defaultMessage(), null, null);
    }

    public static <T> ApiResponse<T> fail(ErrorCode errorCode, String message) {
        return fail(errorCode, message, null, null);
    }

    public static <T> ApiResponse<T> fail(ErrorCode errorCode, String message, String traceId) {
        return fail(errorCode, message, null, traceId);
    }

    public static <T> ApiResponse<T> fail(ErrorCode errorCode, String message, T details, String traceId) {
        String msg = (message == null || message.isBlank()) ? errorCode.defaultMessage() : message;
        return new ApiResponse<>(
                errorCode.code(),
                msg,
                details,
                traceId,
                System.currentTimeMillis()
        );
    }

    public boolean successful() {
        return code == ErrorCode.SUCCESS.code();
    }
}
