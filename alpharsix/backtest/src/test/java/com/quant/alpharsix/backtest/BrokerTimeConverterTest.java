package com.quant.alpharsix.backtest;

import com.quant.alpharsix.backtest.loader.BrokerTimeConverter;
import com.quant.alpharsix.common.enums.BrokerTimeZoneMode;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;

class BrokerTimeConverterTest {

    @Test
    void usDstEetSwitchesBetweenUtcPlus2AndUtcPlus3() {
        BrokerTimeConverter conv = BrokerTimeConverter.defaultUsDstEet();

        // Winter: 2026-01-15 15:00:00 EET (UTC+2) -> 2026-01-15T13:00:00Z
        LocalDateTime winter = BrokerTimeConverter.parseBrokerDateTime("2026.01.15", "15:00:00.250");
        assertEquals(Instant.parse("2026-01-15T13:00:00.250Z").toEpochMilli(), conv.toUtcMillis(winter));

        // US Summer DST: 2026-06-15 15:00:00 EEST (UTC+3) -> 2026-06-15T12:00:00Z
        LocalDateTime summer = BrokerTimeConverter.parseBrokerDateTime("2026.06.15", "15:00:00.000");
        assertEquals(Instant.parse("2026-06-15T12:00:00Z").toEpochMilli(), conv.toUtcMillis(summer));
    }

    @Test
    void fixedOffsetAndUtcModesWork() {
        BrokerTimeConverter utcConv = new BrokerTimeConverter(BrokerTimeZoneMode.UTC, 0, null);
        LocalDateTime dt = BrokerTimeConverter.parseBrokerDateTime("2026-02-01", "10:30:00");
        assertEquals(Instant.parse("2026-02-01T10:30:00Z").toEpochMilli(), utcConv.toUtcMillis(dt));
    }
}
