package com.quant.alpharsix.common.api;

import java.util.List;

/**
 * Standard pagination container for list endpoints.
 */
public record PageResult<T>(
        List<T> items,
        int page,
        int pageSize,
        long total,
        int totalPages
) {
    public static <T> PageResult<T> of(List<T> items, int page, int pageSize, long total) {
        int safeSize = Math.max(1, pageSize);
        int safePage = Math.max(1, page);
        int pages = total <= 0 ? 0 : (int) ((total + safeSize - 1) / safeSize);
        return new PageResult<>(items == null ? List.of() : items, safePage, safeSize, Math.max(0, total), pages);
    }
}
