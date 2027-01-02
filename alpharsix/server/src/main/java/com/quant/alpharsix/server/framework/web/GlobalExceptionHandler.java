package com.quant.alpharsix.server.framework.web;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.quant.alpharsix.common.api.ApiResponse;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.AuthException;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.common.exception.ExternalServiceException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Unified global exception handler converting domain, validation, protocol, and unexpected exceptions
 * into structured {@link ApiResponse} payloads (or legacy raw error objects on MT5 bridge endpoints).
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(AuthException.class)
    public ResponseEntity<Object> handleAuthException(AuthException ex, HttpServletRequest req) {
        log.warn("Auth rejected [{} {}]: {}", req.getMethod(), req.getRequestURI(), ex.getMessage());
        return buildErrorResponse(req, ex.errorCode(), ex.getMessage(), ex.details());
    }

    @ExceptionHandler(ExternalServiceException.class)
    public ResponseEntity<Object> handleExternalException(ExternalServiceException ex, HttpServletRequest req) {
        log.error("External upstream failure [{} {}]", req.getMethod(), req.getRequestURI(), ex);
        return buildErrorResponse(req, ex.errorCode(), ex.getMessage(), ex.details());
    }

    @ExceptionHandler(BizException.class)
    public ResponseEntity<Object> handleBizException(BizException ex, HttpServletRequest req) {
        if (ex.errorCode().httpStatus() >= 500) {
            log.error("Business server error [{} {}]: {}", req.getMethod(), req.getRequestURI(), ex.getMessage(), ex);
        } else {
            log.warn("Business error [{} {}] code={}: {}", req.getMethod(), req.getRequestURI(), ex.errorCode().code(), ex.getMessage());
        }
        return buildErrorResponse(req, ex.errorCode(), ex.getMessage(), ex.details());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Object> handleIllegalArgument(IllegalArgumentException ex, HttpServletRequest req) {
        log.warn("Invalid argument [{} {}]: {}", req.getMethod(), req.getRequestURI(), ex.getMessage());
        return buildErrorResponse(req, ErrorCode.BAD_REQUEST, ex.getMessage(), null);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Object> handleValidation(MethodArgumentNotValidException ex, HttpServletRequest req) {
        Map<String, String> fieldErrors = new LinkedHashMap<>();
        for (FieldError fe : ex.getBindingResult().getFieldErrors()) {
            fieldErrors.putIfAbsent(fe.getField(), fe.getDefaultMessage() != null ? fe.getDefaultMessage() : "invalid");
        }
        String summary = fieldErrors.entrySet().stream()
                .map(e -> e.getKey() + ": " + e.getValue())
                .collect(Collectors.joining("; "));
        log.warn("Validation failed [{} {}]: {}", req.getMethod(), req.getRequestURI(), summary);
        return buildErrorResponse(req, ErrorCode.VALIDATION_FAILED, summary.isEmpty() ? ErrorCode.VALIDATION_FAILED.defaultMessage() : summary, fieldErrors);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<Object> handleConstraintViolation(ConstraintViolationException ex, HttpServletRequest req) {
        String msg = ex.getConstraintViolations().stream()
                .map(v -> v.getPropertyPath() + ": " + v.getMessage())
                .collect(Collectors.joining("; "));
        return buildErrorResponse(req, ErrorCode.VALIDATION_FAILED, msg, null);
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<Object> handleMissingParam(MissingServletRequestParameterException ex, HttpServletRequest req) {
        return buildErrorResponse(req, ErrorCode.MISSING_PARAMETER, "缺少必填参数: " + ex.getParameterName(), null);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Object> handleMalformedJson(HttpMessageNotReadableException ex, HttpServletRequest req) {
        return buildErrorResponse(req, ErrorCode.MALFORMED_JSON, null, null);
    }

    @ExceptionHandler(JsonProcessingException.class)
    public ResponseEntity<Object> handleLegacyJson(JsonProcessingException ex, HttpServletRequest req) {
        return buildErrorResponse(req, ErrorCode.MALFORMED_JSON, null, null);
    }

    @ExceptionHandler({HandlerMethodValidationException.class, MethodArgumentTypeMismatchException.class})
    public ResponseEntity<Object> handleMethodValidation(Exception ex, HttpServletRequest req) {
        return buildErrorResponse(req, ErrorCode.VALIDATION_FAILED, null, null);
    }

    @ExceptionHandler(MissingServletRequestPartException.class)
    public ResponseEntity<Object> handleMissingPart(MissingServletRequestPartException ex, HttpServletRequest req) {
        return buildErrorResponse(req, ErrorCode.MISSING_PARAMETER, "缺少必填上传项: " + ex.getRequestPartName(), null);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Object> handleMethodNotAllowed(HttpRequestMethodNotSupportedException ex, HttpServletRequest req) {
        return buildErrorResponse(req, ErrorCode.METHOD_NOT_ALLOWED, ex.getMessage(), null);
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Object> handleMaxUpload(MaxUploadSizeExceededException ex, HttpServletRequest req) {
        return buildErrorResponse(req, ErrorCode.PAYLOAD_TOO_LARGE, "上传文件超过最大限制 (128MB)", null);
    }

    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<Object> handleNotFound(NoResourceFoundException ex, HttpServletRequest req) {
        return buildErrorResponse(req, ErrorCode.NOT_FOUND, "Not found: " + req.getMethod() + " " + req.getRequestURI(), null);
    }

    @ExceptionHandler(AsyncRequestNotUsableException.class)
    public ResponseEntity<Object> handleClientDisconnect(AsyncRequestNotUsableException ex, HttpServletRequest req) {
        log.debug("Client disconnected during async response [{} {}]: {}", req.getMethod(), req.getRequestURI(), ex.getMessage());
        return null;
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Object> handleUnexpected(Exception ex, HttpServletRequest req) {
        log.error("Unhandled API error on {} {}", req.getMethod(), req.getRequestURI(), ex);
        return buildErrorResponse(req, ErrorCode.INTERNAL_ERROR, null, null);
    }

    private ResponseEntity<Object> buildErrorResponse(
            HttpServletRequest req,
            ErrorCode errorCode,
            String message,
            Object details
    ) {
        String traceId = TraceIdFilter.currentTraceId();
        String msg = (message == null || message.isBlank()) ? errorCode.defaultMessage() : message;
        if ("POST".equals(req.getMethod()) && ApiAuthFilter.isMt5BridgePath(ApiAuthFilter.normalizePath(req.getServletPath()))) {
            Map<String, Object> rawErr = new LinkedHashMap<>();
            rawErr.put("ok", false);
            rawErr.put("code", errorCode.code());
            rawErr.put("error", msg);
            if (traceId != null) rawErr.put("traceId", traceId);
            return ResponseEntity.status(errorCode.httpStatus()).header("Cache-Control", "no-store").body(rawErr);
        }
        ApiResponse<Object> body = ApiResponse.fail(errorCode, msg, details, traceId);
        return ResponseEntity.status(errorCode.httpStatus()).header("Cache-Control", "no-store").body(body);
    }
}
