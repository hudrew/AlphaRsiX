package com.quant.alpharsix.server.framework.web;

import com.quant.alpharsix.common.api.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.core.MethodParameter;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.json.JsonMapper;

/**
 * Automatically wraps controller return values in {@link ApiResponse} while preserving raw protocol
 * responses for {@link RawResponse}-annotated endpoints (MT5 EA, Windows Tester Agent), binary downloads,
 * SSE emitters, OpenAPI docs, and Spring Boot Actuator endpoints.
 */
@RestControllerAdvice(basePackages = "com.quant.alpharsix.server.controller")
@RequiredArgsConstructor
public class ApiResponseBodyAdvice implements ResponseBodyAdvice<Object> {

    private final JsonMapper jsonMapper;

    @Override
    public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
        if (returnType.hasMethodAnnotation(RawResponse.class)
                || returnType.getContainingClass().isAnnotationPresent(RawResponse.class)) {
            return false;
        }
        Class<?> paramType = returnType.getParameterType();
        if (ApiResponse.class.isAssignableFrom(paramType)
                || SseEmitter.class.isAssignableFrom(paramType)
                || Resource.class.isAssignableFrom(paramType)
                || byte[].class.equals(paramType)) {
            return false;
        }
        return true;
    }

    @Override
    public Object beforeBodyWrite(
            Object body,
            MethodParameter returnType,
            MediaType selectedContentType,
            Class<? extends HttpMessageConverter<?>> selectedConverterType,
            ServerHttpRequest request,
            ServerHttpResponse response
    ) {
        if (body instanceof ApiResponse<?> || body instanceof byte[] || body instanceof Resource) {
            return body;
        }
        response.getHeaders().setCacheControl("no-store");
        ApiResponse<Object> wrapped = ApiResponse.ok(body, TraceIdFilter.currentTraceId());
        if (body instanceof String) {
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            return jsonMapper.writeValueAsString(wrapped);
        }
        return wrapped;
    }
}
