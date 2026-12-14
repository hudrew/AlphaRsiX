package com.quant.alpharsix.server.framework.web;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a controller class or handler method whose response should bypass the global
 * {@code ApiResponse<T>} wrapper (e.g., MQL5 EA bridge, Windows MT5 Tester Agent,
 * binary file downloads, and SSE streams).
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface RawResponse {
}
