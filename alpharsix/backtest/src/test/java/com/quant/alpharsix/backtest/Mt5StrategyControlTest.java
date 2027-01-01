package com.quant.alpharsix.backtest;

import com.quant.alpharsix.backtest.admin.AdminEventBus;
import com.quant.alpharsix.backtest.admin.Mt5StrategyControlService;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.StrategyBias;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.MultiTimeframeSnapshot;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class Mt5StrategyControlTest {

    @Test
    @SuppressWarnings("unchecked")
    void corruptStrategyConfigIsBackedUpWithoutOverwriteAndForcesCloseOnly(@TempDir Path tempDir) throws Exception {
        Path yamlPath = tempDir.resolve("mt5-strategies.yaml");
        Path outDir = Files.createDirectories(tempDir.resolve("output"));
        String original = """
                globalMode: ON
                strategies:
                  - strategyId: xau-trend-1001
                    name: 黄金趋势突破 EA
                    magicNumber: 1001
                    symbol: XAUUSD
                    desiredMode: OFF
                  - strategyId: usdjpy-swing-2001
                    name: 美日波段策略 EA
                    magicNumber: 2001
                    symbol: USDJPY
                    desiredMode: OFF
                : : broken
                """;
        Files.writeString(yamlPath, original);
        List<String> alerts = new ArrayList<>();

        try (AdminEventBus bus = new AdminEventBus();
             Mt5StrategyControlService svc = new Mt5StrategyControlService(yamlPath, outDir, bus, alerts::add)) {
            assertEquals(original, Files.readString(yamlPath), "Corrupt strategy config must stay unchanged");
            assertEquals(1, countCorruptBackups(tempDir, "mt5-strategies.yaml"));
            assertFalse(alerts.isEmpty(), "Corrupt strategy config must raise an alert");
            assertTrue(alerts.getFirst().contains("只平不开"));

            Map<String, Object> overview = svc.getOverview(null);
            Map<String, Object> cfg = (Map<String, Object>) overview.get("config");
            assertNotEquals("ON", cfg.get("globalMode"));
            assertNotEquals("ON", findStrategyRow(overview, 1001L).get("desiredMode"));
            assertNotEquals("ON", findStrategyRow(overview, 1001L).get("effectiveMode"));
            assertNotEquals("ON", findStrategyRow(overview, 2001L).get("desiredMode"));
            assertNotEquals("ON", findStrategyRow(overview, 2001L).get("effectiveMode"));

            assertThrows(Exception.class, () -> svc.updateGlobalSettings(Map.of("globalMode", "ON")));
            assertEquals(original, Files.readString(yamlPath), "A later save must not overwrite the corrupt file");
        }

        try (AdminEventBus bus = new AdminEventBus();
             Mt5StrategyControlService ignored = new Mt5StrategyControlService(yamlPath, outDir, bus)) {
            assertEquals(original, Files.readString(yamlPath));
            assertEquals(1, countCorruptBackups(tempDir, "mt5-strategies.yaml"),
                    "The same corrupt file must be backed up only once");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void strategySwitchSyncHaltGuardAndDailyLossWorkEndToEnd(@TempDir Path tempDir) throws Exception {
        Path yamlPath = tempDir.resolve("mt5-strategies.yaml");
        Path outDir = Files.createDirectories(tempDir.resolve("output"));

        try (AdminEventBus bus = new AdminEventBus();
             Mt5StrategyControlService svc = new Mt5StrategyControlService(yamlPath, outDir, bus)) {

            assertTrue(Files.exists(yamlPath), "Default mt5-strategies.yaml should be created");

            // 1. First heartbeat before MT5 reports actual modes -> effective modes returned, status UNBOUND
            Mt5StrategyControlService.HeartbeatPayload hb = new Mt5StrategyControlService.HeartbeatPayload();
            hb.setAccountId("DEMO_12345");
            hb.setLogin(12345L);
            hb.setAccountMode("DEMO");
            hb.setCurrency("USD");
            hb.setBalance(10000.0);
            hb.setEquity(10120.0);
            hb.setMargin(300.0);
            hb.setFreeMargin(9820.0);
            hb.setMarginLevel(3373.3);
            Mt5StrategyControlService.PositionSnapshot pos = new Mt5StrategyControlService.PositionSnapshot();
            pos.setTicket(5001L);
            pos.setMagicNumber(1001L);
            pos.setSymbol("XAUUSD");
            pos.setSide("BUY");
            pos.setVolume(0.20);
            pos.setOpenPrice(2650.0);
            pos.setCurrentPrice(2656.0);
            pos.setProfit(120.0);
            pos.setSwap(-1.5);
            pos.setCommission(-1.4);
            pos.setOpenTimeUtcMs(System.currentTimeMillis() - 600_000L);
            hb.setPositions(List.of(pos));

            Map<String, Object> resp1 = svc.processHeartbeat(hb);
            assertEquals(true, resp1.get("ok"));
            Map<String, Integer> eff1 = (Map<String, Integer>) resp1.get("effectiveModes");
            assertEquals(1, eff1.get("1001"), "First contact must not authorize new positions");
            assertEquals(1, eff1.get("1002"), "Magic 1002 default PAUSE_NEW -> code 1");
            assertTrue(String.valueOf(resp1.get("effectiveModesCsv")).contains("1001=1"));
            acknowledge(hb, resp1);
            Map<String, Object> pending = svc.processHeartbeat(hb);
            svc.updateGlobalSettings(Map.of("globalMode", "ON"));

            // 2. Switch Magic 1001 to PAUSE_NEW, report old actual=2 -> SYNCING, then actual=1 -> SYNCED
            acknowledge(hb, pending);
            Map<String, Object> opened = svc.processHeartbeat(hb);
            assertEquals(2, ((Map<?, ?>) opened.get("effectiveModes")).get("1001"));
            svc.updateStrategyMode("xau-trend-1001", "PAUSE_NEW", "unit test pause");
            acknowledge(hb, opened);
            Map<String, Object> paused = svc.processHeartbeat(hb);
            Map<String, Object> ovSyncing = svc.getOverview("DEMO_12345");
            Map<String, Object> row1001Syncing = findStrategyRow(ovSyncing, 1001L);
            assertEquals("PAUSE_NEW", row1001Syncing.get("effectiveMode"));
            assertEquals("SYNCING", row1001Syncing.get("syncStatus"));

            acknowledge(hb, paused);
            Map<String, Object> confirmed = svc.processHeartbeat(hb);
            Map<String, Object> ovSynced = svc.getOverview("DEMO_12345");
            Map<String, Object> row1001Synced = findStrategyRow(ovSynced, 1001L);
            assertEquals("SYNCED", row1001Synced.get("syncStatus"));

            // 3. Switch Magic 1001 back to ON, then inject HALT snapshot via StrategyRouter SPI -> auto PAUSE_NEW
            svc.updateStrategyMode("xau-trend-1001", "ON", "re-enable");
            svc.onMultiTimeframeUpdate(buildSnapshot("XAUUSD", MarketAlpharsix.HALT, MarketAlpharsix.HIGH_VOL_TREND, true), List.of());
            acknowledge(hb, confirmed);
            Map<String, Object> respHalt = svc.processHeartbeat(hb);
            Map<String, Integer> effHalt = (Map<String, Integer>) respHalt.get("effectiveModes");
            assertEquals(1, effHalt.get("1001"), "HALT auto-pause must cap ON to PAUSE_NEW (1)");

            // Clear HALT -> AUTO_ALPHARSIX matches H1 HIGH_VOL_TREND -> ON (2), rejects LOW_VOL_RANGE -> PAUSE_NEW (1)
            svc.updateStrategyMode("xau-trend-1001", "AUTO_ALPHARSIX", "auto test");
            var trending = buildSnapshot("XAUUSD", MarketAlpharsix.NORMAL_MOMENTUM, MarketAlpharsix.HIGH_VOL_TREND, false);
            svc.updateSyncedSnapshots(List.of("XAUUSD"), Map.of("XAUUSD", trending), Map.of("XAUUSD", trending.utcTimestampMs()));
            acknowledge(hb, respHalt);
            Map<String, Object> autoOn = svc.processHeartbeat(hb);
            Map<String, Integer> effAutoOn = (Map<String, Integer>) autoOn.get("effectiveModes");
            assertEquals(2, effAutoOn.get("1001"));

            var ranging = buildSnapshot("XAUUSD", MarketAlpharsix.LOW_VOL_RANGE, MarketAlpharsix.LOW_VOL_RANGE, false);
            svc.updateSyncedSnapshots(List.of("XAUUSD"), Map.of("XAUUSD", ranging), Map.of("XAUUSD", ranging.utcTimestampMs()));
            acknowledge(hb, autoOn);
            Map<String, Object> autoPause = svc.processHeartbeat(hb);
            Map<String, Integer> effAutoPause = (Map<String, Integer>) autoPause.get("effectiveModes");
            assertEquals(1, effAutoPause.get("1001"));

            // 4. Daily loss limit guard: exceed -500 USD -> automatic PAUSE_NEW on all ON strategies
            svc.updateStrategyMode("xau-trend-1001", "ON", "enable for daily loss check");
            pos.setProfit(-620.0);
            acknowledge(hb, autoPause);
            Map<String, Integer> effLoss = (Map<String, Integer>) svc.processHeartbeat(hb).get("effectiveModes");
            assertEquals(1, effLoss.get("1001"), "Daily loss breach must cap ON to PAUSE_NEW");
            assertEquals(1, effLoss.get("2001"), "Daily loss breach must cap all ON strategies to PAUSE_NEW");
        }
    }

    @Test
    void lostOrIncompleteConfirmationRequiresAnotherOnlineAuthorization(@TempDir Path tempDir) throws Exception {
        try (AdminEventBus bus = new AdminEventBus();
             Mt5StrategyControlService svc = new Mt5StrategyControlService(tempDir.resolve("mt5-strategies.yaml"), tempDir, bus)) {
            var hb = new Mt5StrategyControlService.HeartbeatPayload();
            hb.setAccountId("DEMO_FIXTURE");
            var first = svc.processHeartbeat(hb);
            acknowledge(hb, first);
            var confirmed = svc.processHeartbeat(hb);
            svc.updateGlobalSettings(Map.of("globalMode", "ON"));
            acknowledge(hb, confirmed);
            var opened = svc.processHeartbeat(hb);
            assertEquals(2, opened.get("globalModeCode"));

            // A matching command id and global mode do not confirm a truncated strategy table.
            acknowledge(hb, opened);
            hb.setReportedModes(Map.of("1001", 2));
            var recovered = svc.processHeartbeat(hb);
            assertEquals(1, recovered.get("globalModeCode"));
            assertNotEquals("SYNCED", findStrategyRow(svc.getOverview("DEMO_FIXTURE"), 1001).get("syncStatus"));
            svc.updateGlobalSettings(Map.of("globalMode", "ON"));
            acknowledge(hb, recovered);
            assertEquals(1, svc.processHeartbeat(hb).get("globalModeCode"));
        }
    }

    @Test
    void expiredHeartbeatCannotReplayAnOpening(@TempDir Path tempDir) throws Exception {
        try (AdminEventBus bus = new AdminEventBus();
             Mt5StrategyControlService svc = new Mt5StrategyControlService(tempDir.resolve("mt5-strategies.yaml"), tempDir, bus)) {
            svc.updateGlobalSettings(Map.of("heartbeatTimeoutSec", 4));
            var hb = new Mt5StrategyControlService.HeartbeatPayload();
            hb.setAccountId("DEMO_TIMEOUT_FIXTURE");
            acknowledge(hb, svc.processHeartbeat(hb));
            var paused = svc.processHeartbeat(hb);
            svc.updateGlobalSettings(Map.of("globalMode", "ON"));
            acknowledge(hb, paused);
            var opening = svc.processHeartbeat(hb);
            assertEquals(2, opening.get("globalModeCode"));

            Thread.sleep(4100);
            assertEquals("OFFLINE", findStrategyRow(svc.getOverview("DEMO_TIMEOUT_FIXTURE"), 1001).get("syncStatus"));
            svc.updateStrategyMode("xau-range-1002", "ON", "offline fixture");
            svc.updateGlobalSettings(Map.of("globalMode", "ON"));
            acknowledge(hb, opening);
            assertEquals(1, svc.processHeartbeat(hb).get("globalModeCode"));
            assertNotEquals("SYNCED", findStrategyRow(svc.getOverview("DEMO_TIMEOUT_FIXTURE"), 1001).get("syncStatus"));
        }
    }

    @Test
    void autoUsesSourceBarTimeForEachSymbolAndRejectsUnverifiedSnapshots(@TempDir Path tempDir) throws Exception {
        try (AdminEventBus bus = new AdminEventBus();
             Mt5StrategyControlService svc = new Mt5StrategyControlService(tempDir.resolve("mt5-strategies.yaml"), tempDir, bus)) {
            var hb = new Mt5StrategyControlService.HeartbeatPayload();
            hb.setAccountId("DEMO_QUOTE_FRESHNESS");
            svc.updateStrategyMode("xau-trend-1001", "AUTO_ALPHARSIX", "test");
            svc.updateStrategyMode("usdjpy-swing-2001", "AUTO_ALPHARSIX", "test");
            acknowledge(hb, svc.processHeartbeat(hb));
            var paused = svc.processHeartbeat(hb);
            svc.updateGlobalSettings(Map.of("globalMode", "ON", "staleMarketDataSec", 60));
            acknowledge(hb, paused);
            svc.updateMarketDataFreshness(false, 0L, "另一品种有新行情");
            var gold = buildSnapshot("XAUUSD", MarketAlpharsix.NORMAL_MOMENTUM, MarketAlpharsix.HIGH_VOL_TREND, false);
            var yen = buildSnapshot("USDJPY", MarketAlpharsix.NORMAL_MOMENTUM, MarketAlpharsix.HIGH_VOL_TREND, false);
            long now = System.currentTimeMillis();
            svc.updateSyncedSnapshots(List.of("XAUUSD", "USDJPY"), Map.of("XAUUSD", gold, "USDJPY", yen),
                    Map.of("XAUUSD", now - 120_000L, "USDJPY", now - 1_000L));
            var mixed = svc.processHeartbeat(hb);
            assertEquals("PAUSE_NEW", ((Map<?, ?>) mixed.get("effectiveModeNames")).get("1001"));
            assertEquals("ON", ((Map<?, ?>) mixed.get("effectiveModeNames")).get("2001"));
            acknowledge(hb, mixed);

            svc.updateSyncedSnapshots(List.of("XAUUSD"), Map.of("XAUUSD", gold), Map.of("XAUUSD", now + 120_000L));
            var future = svc.processHeartbeat(hb);
            assertEquals("PAUSE_NEW", ((Map<?, ?>) future.get("effectiveModeNames")).get("1001"));
            acknowledge(hb, future);

            svc.updateSyncedSnapshots(List.of("XAUUSD"), Map.of("XAUUSD", gold), Map.of("XAUUSD", now));
            var recovered = svc.processHeartbeat(hb);
            assertEquals("ON", ((Map<?, ?>) recovered.get("effectiveModeNames")).get("1001"));
            acknowledge(hb, recovered);

            svc.updateSyncedSnapshots(List.of("XAUUSD"), Map.of(), Map.of());
            svc.updateSnapshots(Map.of("XAUUSD", gold)); // CSV/manual dashboard refresh cannot reauthorize.
            var offline = svc.processHeartbeat(hb);
            assertEquals("PAUSE_NEW", ((Map<?, ?>) offline.get("effectiveModeNames")).get("1001"));
            assertEquals("ON", ((Map<?, ?>) offline.get("effectiveModeNames")).get("2001"));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void protocolV3RiskPackScalesByVolatilityDrawdownAndDirectionBiasAndZerosOnPause(@TempDir Path tempDir) throws Exception {
        try (AdminEventBus bus = new AdminEventBus();
             Mt5StrategyControlService svc = new Mt5StrategyControlService(tempDir.resolve("mt5-strategies.yaml"), tempDir, bus)) {
            var hb = new Mt5StrategyControlService.HeartbeatPayload();
            hb.setAccountId("DEMO_V3");
            hb.setBalance(10000.0);
            hb.setEquity(10000.0);
            var first = svc.processHeartbeat(hb);
            acknowledge(hb, first);
            var second = svc.processHeartbeat(hb);
            svc.updateGlobalSettings(Map.of("globalMode", "ON"));
            acknowledge(hb, second);

            // Inject bullish H1 HIGH_VOL_TREND with atrRatio = 1.3 -> mult ~ 0.77, dirBias = 1 (LONG_ONLY)
            svc.onMultiTimeframeUpdate(buildSnapshot("XAUUSD", MarketAlpharsix.NORMAL_MOMENTUM, MarketAlpharsix.HIGH_VOL_TREND, false), List.of());
            var open = svc.processHeartbeat(hb);
            Map<String, Double> mults = (Map<String, Double>) open.get("effectiveRiskMultipliers");
            Map<String, Integer> biases = (Map<String, Integer>) open.get("effectiveDirectionBiases");
            assertTrue(mults.get("1001") > 0.70 && mults.get("1001") < 0.85, "Volatility targeting should scale down atrRatio=1.3");
            assertEquals(1, biases.get("1001"), "Bullish H1 HIGH_VOL_TREND should set LONG_ONLY (1)");
            assertEquals(0.0, mults.get("1002"), "Paused strategy 1002 must have zero risk multiplier");
            assertTrue(String.valueOf(open.get("effectiveRiskPackCsv")).contains("1001=2:"));
            assertTrue(String.valueOf(open.get("effectiveRiskPackCsv")).contains("1002=1:0:0"));

            // Trigger HALT -> mode degrades to PAUSE_NEW and risk multiplier MUST drop to 0.0
            svc.onMultiTimeframeUpdate(buildSnapshot("XAUUSD", MarketAlpharsix.HALT, MarketAlpharsix.HIGH_VOL_TREND, true), List.of());
            acknowledge(hb, open);
            var halted = svc.processHeartbeat(hb);
            Map<String, Double> haltedMults = (Map<String, Double>) halted.get("effectiveRiskMultipliers");
            assertEquals(0.0, haltedMults.get("1001"), "HALT must zero out risk multiplier");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void globalOffOverridesAllAndUnknownModesFailClosed(@TempDir Path tempDir) throws Exception {
        try (AdminEventBus bus = new AdminEventBus();
             Mt5StrategyControlService svc = new Mt5StrategyControlService(tempDir.resolve("mt5-strategies.yaml"), tempDir, bus)) {
            assertThrows(IllegalArgumentException.class, () -> svc.updateGlobalSettings(Map.of("globalMode", "UNKNOWN_MODE")));
            assertThrows(IllegalArgumentException.class, () -> svc.updateStrategyMode("xau-trend-1001", "FORCE_OPEN", "invalid"));

            var hb = new Mt5StrategyControlService.HeartbeatPayload();
            hb.setAccountId("DEMO_PRIORITY");
            acknowledge(hb, svc.processHeartbeat(hb));
            var paused = svc.processHeartbeat(hb);
            svc.updateGlobalSettings(Map.of("globalMode", "OFF"));
            acknowledge(hb, paused);
            var respOff = svc.processHeartbeat(hb);
            assertEquals(0, respOff.get("globalModeCode"));
            Map<String, Integer> effOff = (Map<String, Integer>) respOff.get("effectiveModes");
            assertEquals(0, effOff.get("1001"), "Global OFF must override strategy ON");
            assertEquals(0, effOff.get("2001"), "Global OFF must override all strategies");
        }
    }

    @SuppressWarnings("unchecked")
    static void acknowledge(Mt5StrategyControlService.HeartbeatPayload hb, Map<String, Object> response) {
        hb.setControlAck((Long) response.get("controlId"));
        hb.setReportedGlobalMode(response.get("globalModeCode"));
        hb.setReportedModes((Map<String, Object>) response.get("effectiveModes"));
    }
    @SuppressWarnings("unchecked")
    private static Map<String, Object> findStrategyRow(Map<String, Object> overview, long magic) {
        List<Map<String, Object>> rows = (List<Map<String, Object>>) overview.get("strategies");
        for (Map<String, Object> r : rows) {
            if (((Number) r.get("magicNumber")).longValue() == magic) {
                return r;
            }
        }
        fail("Strategy magic " + magic + " not found");
        return Map.of();
    }

    static long countCorruptBackups(Path dir, String fileName) throws Exception {
        try (var listing = Files.list(dir)) {
            return listing.filter(path -> path.getFileName().toString().startsWith(fileName + ".corrupt.")).count();
        }
    }

    private static MultiTimeframeSnapshot buildSnapshot(
            String symbol, MarketAlpharsix microAlpharsix, MarketAlpharsix h1Alpharsix, boolean haltActive
    ) {
        Map<Timeframe, TimeframeAlpharsixState> map = new EnumMap<>(Timeframe.class);
        long now = System.currentTimeMillis();
        map.put(Timeframe.MICRO, new TimeframeAlpharsixState(
                Timeframe.MICRO, microAlpharsix, MarketDirection.BULLISH, StrategyBias.TREND_FOLLOWING,
                0.85, true, true, now, 1.2, 0.7, 0.6, 0.8, 28.0, 38.0, 0.2, "TEST"));
        map.put(Timeframe.H1, new TimeframeAlpharsixState(
                Timeframe.H1, h1Alpharsix, MarketDirection.BULLISH, StrategyBias.TREND_FOLLOWING,
                0.88, true, true, now, 1.3, 0.75, 0.65, 0.82, 31.0, 35.0, 0.25, "TEST"));
        return new MultiTimeframeSnapshot(
                symbol, now, 2660.0, 1.5, haltActive, haltActive ? "NEWS_HALT" : "",
                map, 60, 70, 65, 66, "TEST"
        );
    }
}
