package com.quant.alpharsix.backtest.research;

import com.quant.alpharsix.common.model.TradingSession;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import static java.math.BigDecimal.*;
import static org.junit.jupiter.api.Assertions.*;

class AlphaSettlementTest {
    @Test void roundTrip() {
        for (int d : new int[]{1,-1}) {
            var row = AlphaSettlement.settle("test","FIXED","NORMAL",d,valueOf(100.10),
                    valueOf(d == 1 ? 100.60 : 99.60),TWO,TEN,ONE,ONE,valueOf(0.01),valueOf(0.60));
            assertEquals("8.40",row.net());
        }
        assertThrows(IllegalArgumentException.class, () -> AlphaSettlement.settle("","FIXED","",1,
                ONE,TWO,ONE,ONE,null,ONE,ZERO,ZERO));
    }

    @Test void closedBarDay() {
        for (var date : new String[]{"2026-01-07T22:00:00Z","2026-07-07T21:00:00Z"}) {
            var t = Instant.parse(date).toEpochMilli();
            var session = TradingSession.NY_17_V2;
            assertEquals(t,session.open(t).toInstant().toEpochMilli());
            assertEquals(session.barDay(t)+1,session.barDay(t+1));
        }
    }
}
