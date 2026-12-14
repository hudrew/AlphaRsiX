package com.quant.alpharsix.common;

import com.quant.alpharsix.common.api.ApiResponse;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.api.PageResult;
import com.quant.alpharsix.common.exception.BizAssert;
import com.quant.alpharsix.common.exception.BizException;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ApiAndAssertContractTest {

    @Test
    void errorCodesAreUniqueAndHaveValidHttpStatuses() {
        Set<Integer> seenCodes = new HashSet<>();
        for (ErrorCode ec : ErrorCode.values()) {
            assertTrue(seenCodes.add(ec.code()), "Duplicate ErrorCode numeric code: " + ec.code());
            assertTrue(ec.httpStatus() >= 200 && ec.httpStatus() <= 599, "Invalid HTTP status for " + ec);
            assertNotNull(ec.defaultMessage());
            assertFalse(ec.defaultMessage().isBlank(), "Blank defaultMessage for " + ec);
        }
        assertEquals(0, ErrorCode.SUCCESS.code());
    }

    @Test
    void apiResponseFactoriesPopulateEnvelopeCorrectly() {
        ApiResponse<String> ok = ApiResponse.ok("payload", "trace-123");
        assertTrue(ok.successful());
        assertEquals(0, ok.code());
        assertEquals("payload", ok.data());
        assertEquals("trace-123", ok.traceId());
        assertTrue(ok.timestamp() > 0L);

        ApiResponse<Void> emptyOk = ApiResponse.ok();
        assertTrue(emptyOk.successful());
        assertNull(emptyOk.data());

        ApiResponse<Void> failFallback = ApiResponse.fail(ErrorCode.NOT_FOUND, "   ", "trace-404");
        assertFalse(failFallback.successful());
        assertEquals(ErrorCode.NOT_FOUND.code(), failFallback.code());
        assertEquals(ErrorCode.NOT_FOUND.defaultMessage(), failFallback.message());
        assertEquals("trace-404", failFallback.traceId());

        ApiResponse<String> failCustom = ApiResponse.fail(ErrorCode.VALIDATION_FAILED, "bad field", "detail", "trace-400");
        assertFalse(failCustom.successful());
        assertEquals("bad field", failCustom.message());
        assertEquals("detail", failCustom.data());
    }

    @Test
    void pageResultClampsBoundsAndComputesTotalPages() {
        PageResult<String> empty = PageResult.of(null, 0, 0, -5);
        assertTrue(empty.items().isEmpty());
        assertEquals(1, empty.page());
        assertEquals(1, empty.pageSize());
        assertEquals(0L, empty.total());
        assertEquals(0, empty.totalPages());

        PageResult<Integer> exact = PageResult.of(List.of(1, 2, 3), 2, 10, 20);
        assertEquals(2, exact.totalPages());

        PageResult<Integer> remainder = PageResult.of(List.of(1, 2, 3), 1, 10, 21);
        assertEquals(3, remainder.totalPages());
    }

    @Test
    void bizAssertValidatesInputsAndThrowsStructuredBizException() {
        assertDoesNotThrow(() -> BizAssert.isTrue(true, "ok"));
        assertEquals("XAUUSD", BizAssert.notBlank("  XAUUSD  ", "symbol required"));
        assertEquals(List.of("a"), BizAssert.notEmpty(List.of("a"), "list required"));
        assertEquals(42, BizAssert.notNull(42, "value required"));

        BizException ex1 = assertThrows(BizException.class,
                () -> BizAssert.isTrue(false, ErrorCode.CONFIG_INVALID, "invalid threshold"));
        assertEquals(ErrorCode.CONFIG_INVALID, ex1.errorCode());
        assertEquals("invalid threshold", ex1.getMessage());

        BizException ex2 = assertThrows(BizException.class,
                () -> BizAssert.notBlank("   ", ErrorCode.MISSING_PARAMETER, ""));
        assertEquals(ErrorCode.MISSING_PARAMETER, ex2.errorCode());
        assertEquals(ErrorCode.MISSING_PARAMETER.defaultMessage(), ex2.getMessage());

        BizException ex3 = assertThrows(BizException.class,
                () -> BizAssert.notEmpty(List.of(), "items cannot be empty"));
        assertEquals(ErrorCode.BAD_REQUEST, ex3.errorCode());

        BizException ex4 = assertThrows(BizException.class,
                () -> BizAssert.notNull(null, "missing object"));
        assertEquals(ErrorCode.BAD_REQUEST, ex4.errorCode());
    }
}
