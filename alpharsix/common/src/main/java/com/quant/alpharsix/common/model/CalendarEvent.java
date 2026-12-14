package com.quant.alpharsix.common.model;

public record CalendarEvent(
        String eventId,
        String currency,
        String country,
        String importance,
        String eventName,
        long eventUtcMs,
        long blackoutStartUtcMs,
        long blackoutEndUtcMs,
        String actual,
        String forecast,
        String previous
) {
    public boolean isInBlackout(long utcMs) {
        return utcMs >= blackoutStartUtcMs && utcMs <= blackoutEndUtcMs;
    }

    public boolean isHighImportance() {
        return "HIGH".equalsIgnoreCase(importance) || "3".equals(importance);
    }
}
