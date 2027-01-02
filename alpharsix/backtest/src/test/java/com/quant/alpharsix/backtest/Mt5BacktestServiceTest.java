package com.quant.alpharsix.backtest;

import com.quant.alpharsix.ai.config.AiAdvisorConfig;
import com.quant.alpharsix.ai.service.Mt5BacktestAiService;
import com.quant.alpharsix.backtest.admin.AdminEventBus;
import com.quant.alpharsix.backtest.admin.Mt5BacktestReportParser;
import com.quant.alpharsix.backtest.admin.Mt5ArchiveAnalytics;
import com.quant.alpharsix.backtest.admin.Mt5BacktestService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.*;

class Mt5BacktestServiceTest {

    private static final String SAMPLE_EN_HTML = """
            <html><body>
            <table>
              <tr><td>Expert:</td><td>GoldBreakoutEA</td><td>Symbol:</td><td>XAUUSD (Gold vs US Dollar)</td></tr>
              <tr><td>Period:</td><td>H1 (2025.01.01 - 2025.06.30)</td><td>Currency:</td><td>USD</td></tr>
              <tr><td>Initial Deposit:</td><td>10 000.00</td><td>Total Net Profit:</td><td>1 850.50</td></tr>
              <tr><td>Gross Profit:</td><td>4 250.50</td><td>Gross Loss:</td><td>-2 400.00</td></tr>
              <tr><td>Profit Factor:</td><td>1.77</td><td>Expected Payoff:</td><td>37.01</td></tr>
              <tr><td>Recovery Factor:</td><td>2.64</td><td>Sharpe Ratio:</td><td>1.68</td></tr>
              <tr><td>Balance Drawdown Maximal:</td><td>700.00 (6.50%)</td><td>Equity Drawdown Maximal:</td><td>780.00 (7.20%)</td></tr>
              <tr><td>Total Trades:</td><td>50</td><td>Profit Trades (% of total):</td><td>29 (58.00%)</td></tr>
              <tr><td>Inputs:</td><td>InpLots=0.10</td></tr>
              <tr><td>InpStopLossPts=320</td></tr>
              <tr><td>InpTakeProfitPts=520</td></tr>
              <tr><td colspan="13">Deals</td></tr>
              <tr><th>Time</th><th>Deal</th><th>Symbol</th><th>Type</th><th>Direction</th><th>Volume</th><th>Price</th><th>Order</th><th>Commission</th><th>Swap</th><th>Profit</th><th>Balance</th><th>Comment</th></tr>
              <tr><td>2025.01.05 08:00:00</td><td>1</td><td>XAUUSD</td><td>buy</td><td>in</td><td>0.10</td><td>2650.00</td><td>101</td><td>-0.70</td><td>0.00</td><td>0.00</td><td>9999.30</td><td>entry</td></tr>
              <tr><td>2025.01.05 11:00:00</td><td>2</td><td>XAUUSD</td><td>sell</td><td>out</td><td>0.10</td><td>2668.00</td><td>101</td><td>-0.70</td><td>0.00</td><td>180.00</td><td>10178.60</td><td>tp</td></tr>
              <tr><td>2025.01.06 14:00:00</td><td>3</td><td>XAUUSD</td><td>sell</td><td>in</td><td>0.10</td><td>2670.00</td><td>102</td><td>-0.70</td><td>0.00</td><td>0.00</td><td>10177.90</td><td>entry</td></tr>
              <tr><td>2025.01.06 18:00:00</td><td>4</td><td>XAUUSD</td><td>buy</td><td>out</td><td>0.10</td><td>2682.00</td><td>102</td><td>-0.70</td><td>-1.00</td><td>-120.00</td><td>10056.20</td><td>sl</td></tr>
            </table>
            </body></html>
            """;

    private static final String SAMPLE_SET = """
            ; MT5 Strategy Tester Set File
            InpLots=0.10||0.05||0.05||0.30||N
            InpStopLossPts=320||200||40||480||Y
            InpTakeProfitPts=520||320||50||800||Y
            InpMaxSpreadPts=40
            """;

    @Test
    void parserHandlesUtf16HtmlChineseAndEnglishPlusSetAndOptXml() {
        // UTF-16LE with BOM decoding
        byte[] utf16Body = SAMPLE_EN_HTML.getBytes(StandardCharsets.UTF_16LE);
        byte[] withBom = new byte[utf16Body.length + 2];
        withBom[0] = (byte) 0xFF;
        withBom[1] = (byte) 0xFE;
        System.arraycopy(utf16Body, 0, withBom, 2, utf16Body.length);

        String decoded = Mt5BacktestReportParser.decodeSmartText(withBom);
        Mt5BacktestReportParser.ParsedReport parsed = Mt5BacktestReportParser.parseReport(decoded, SAMPLE_SET, "", "", "");

        assertEquals("GoldBreakoutEA", parsed.eaName());
        assertEquals("XAUUSD", parsed.symbol());
        assertEquals("H1", parsed.timeframe());
        assertEquals(1850.50, parsed.metrics().netProfit(), 0.01);
        assertEquals(1.77, parsed.metrics().profitFactor(), 0.01);
        assertEquals(7.20, parsed.metrics().maxEquityDrawdownPct(), 0.01);
        assertEquals(2, parsed.trades().size());
        assertEquals("BUY", parsed.trades().get(0).side());
        assertEquals("SELL", parsed.trades().get(1).side());
        assertEquals(4, parsed.parameters().size());

        // Round-trip .set serialization
        String serialized = Mt5BacktestReportParser.serializeSetContent(parsed.parameters());
        List<Mt5BacktestReportParser.SetParamItem> reparsed = Mt5BacktestReportParser.parseSetContent(serialized);
        assertEquals(4, reparsed.size());
        assertTrue(reparsed.stream().anyMatch(p -> "InpStopLossPts".equals(p.name()) && p.optimize()));

        // Simplified Chinese MT5 HTML
        String cnHtml = "<table><tr><td>EA交易:</td><td>黄金突破</td><td>交易品种:</td><td>XAUUSD</td></tr>"
                + "<tr><td>周期:</td><td>M15 (2025.02.01 - 2025.04.01)</td><td>初始入金:</td><td>10000</td></tr>"
                + "<tr><td>总净利润:</td><td>920.00</td><td>盈利因子:</td><td>1.52</td></tr>"
                + "<tr><td>最大净值回撤:</td><td>510.00 (4.90%)</td><td>总交易:</td><td>64</td></tr></table>";
        Mt5BacktestReportParser.ParsedReport cnParsed = Mt5BacktestReportParser.parseReport(cnHtml, "", "", "", "");
        assertEquals("黄金突破", cnParsed.eaName());
        assertEquals("M15", cnParsed.timeframe());
        assertEquals(920.0, cnParsed.metrics().netProfit(), 0.01);
        assertEquals(4.90, cnParsed.metrics().maxEquityDrawdownPct(), 0.01);

        // MT5 Optimizer XML
        String optXml = """
                <?xml version="1.0"?>
                <Workbook><Worksheet><Table>
                  <Row><Cell><Data>Pass</Data></Cell><Cell><Data>Result</Data></Cell><Cell><Data>Profit</Data></Cell><Cell><Data>Profit Factor</Data></Cell><Cell><Data>Equity DD %</Data></Cell><Cell><Data>Trades</Data></Cell><Cell><Data>InpSL</Data></Cell></Row>
                  <Row><Cell><Data>1</Data></Cell><Cell><Data>120.5</Data></Cell><Cell><Data>1400</Data></Cell><Cell><Data>1.65</Data></Cell><Cell><Data>8.4</Data></Cell><Cell><Data>80</Data></Cell><Cell><Data>280</Data></Cell></Row>
                  <Row><Cell><Data>2</Data></Cell><Cell><Data>180.2</Data></Cell><Cell><Data>2100</Data></Cell><Cell><Data>1.92</Data></Cell><Cell><Data>6.2</Data></Cell><Cell><Data>84</Data></Cell><Cell><Data>240</Data></Cell></Row>
                </Table></Worksheet></Workbook>
                """;
        Mt5BacktestReportParser.ParsedReport optParsed = Mt5BacktestReportParser.parseReport(optXml, "", "OptEA", "EURUSD", "H1");
        assertEquals("MT5_OPT_XML", optParsed.formatDetected());
        assertEquals(2, optParsed.optimizationPasses().size());
        assertEquals(2100.0, optParsed.metrics().netProfit(), 0.01);
    }

    @Test
    @SuppressWarnings("unchecked")
    void manualAutoArchiveAlpharsixAttributionAiReviewAndCompareWorkEndToEnd(@TempDir Path tempDir) throws Exception {
        Path cfgPath = tempDir.resolve("mt5-backtest.yaml");
        Path outDir = Files.createDirectories(tempDir.resolve("output"));
        Path dashDir = Files.createDirectories(outDir.resolve("dashboard_data"));

        // Seed read-only platform chart alpharsix history matching the 2 trades in SAMPLE_EN_HTML
        long t1 = Mt5BacktestReportParser.parseMt5Timestamp("2025.01.05 08:00:00");
        long t2 = Mt5BacktestReportParser.parseMt5Timestamp("2025.01.06 14:00:00");
        String chartJson = "{\"bars\":["
                + "{\"t\":" + t1 + ",\"alpharsix\":\"HIGH_VOL_TREND\"},"
                + "{\"t\":" + t2 + ",\"alpharsix\":\"HIGH_VOL_CHOP\"}"
                + "]}";
        Files.writeString(dashDir.resolve("chart_data_XAUUSD_H1.json"), chartJson, StandardCharsets.UTF_8);

        try (AdminEventBus bus = new AdminEventBus();
             Mt5BacktestService svc = new Mt5BacktestService(cfgPath, outDir, bus, AiAdvisorConfig::defaults)) {

            assertTrue(Files.exists(cfgPath), "Default mt5-backtest.yaml should be initialized");

            // 1. Manual upload archive
            Map<String, Object> imp = new LinkedHashMap<>();
            imp.put("name", "黄金突破基线 v1.0");
            imp.put("reportBase64", Base64.getEncoder().encodeToString(SAMPLE_EN_HTML.getBytes(StandardCharsets.UTF_8)));
            imp.put("setContent", SAMPLE_SET);
            imp.put("starred", true);
            Map<String, Object> manualRes = svc.importManualArchive(imp);
            String manualId = String.valueOf(manualRes.get("archiveId"));
            assertNotNull(manualId);

            // Check alpharsix attribution alignment
            Map<String, Object> detail = svc.getArchiveDetail(manualId);
            Map<String, Object> regAttr = (Map<String, Object>) detail.get("alpharsixAttribution");
            assertEquals(true, regAttr.get("available"));
            assertEquals(2, regAttr.get("matchedTrades"));

            // 2. Auto-ingest & deduplication
            Map<String, Object> autoReq = new LinkedHashMap<>();
            autoReq.put("reportContent", SAMPLE_EN_HTML);
            autoReq.put("setContent", SAMPLE_SET);
            autoReq.put("source", "WATCHER_AUTO");
            Map<String, Object> auto1 = svc.autoIngestReport(autoReq);
            assertEquals(true, auto1.get("deduplicated"), "Exact same report should deduplicate on auto-ingest");

            // Distinct auto report with low trades -> STAGING, then promote
            String smallHtml = SAMPLE_EN_HTML.replace("Total Trades:</td><td>50", "Total Trades:</td><td>4")
                    .replace("1 850.50", "120.00");
            Map<String, Object> autoReq2 = new LinkedHashMap<>();
            autoReq2.put("reportContent", smallHtml);
            autoReq2.put("setContent", SAMPLE_SET.replace("320", "260"));
            autoReq2.put("source", "WATCHER_AUTO");
            Map<String, Object> auto2 = svc.autoIngestReport(autoReq2);
            assertEquals(false, auto2.get("deduplicated"));
            String auto2Id = String.valueOf(auto2.get("archiveId"));
            Mt5BacktestService.ArchiveSummary s2 = (Mt5BacktestService.ArchiveSummary) auto2.get("archive");
            assertEquals("STAGING", s2.status);

            Mt5BacktestService.ArchiveSummary promoted = svc.promoteToManualArchive(auto2Id, Map.of("name", "黄金突破 v1.1 调优", "starred", true));
            assertEquals("ARCHIVED", promoted.status);
            assertEquals("MANUAL", promoted.archiveMode);

            // 3. AI review + deterministic cache hit + apply suggested params
            Mt5BacktestAiService.ReviewExecutionResult rev1 = svc.runAiReview(manualId, "降低高波洗盘回撤", "", false, AiAdvisorConfig.defaults());
            assertNotNull(rev1.review());
            assertFalse(rev1.fromCache());
            assertFalse(rev1.review().parameterSuggestions().isEmpty());
            assertNotNull(rev1.review().alpharsixFilterSuggestion());

            Mt5BacktestAiService.ReviewExecutionResult rev2 = svc.runAiReview(manualId, "降低高波洗盘回撤", "", false, AiAdvisorConfig.defaults());
            assertTrue(rev2.fromCache(), "Identical AI review request should hit SHA-256 cache");

            Map<String, Object> applied = svc.applyAiParamSuggestions(manualId, List.of());
            assertTrue(String.valueOf(applied.get("setContent")).contains("Inp"));

            // 4. Multi-archive comparison & AI compare
            Map<String, Object> cmp = svc.compareArchives(List.of(manualId, auto2Id));
            List<Map<String, Object>> diffs = (List<Map<String, Object>>) cmp.get("paramDiffs");
            assertTrue(diffs.stream().anyMatch(d -> "InpStopLossPts".equals(d.get("paramName")) && Boolean.TRUE.equals(d.get("changed"))));

            Mt5BacktestAiService.CompareExecutionResult aiCmp = svc.runAiCompare(List.of(manualId, auto2Id), "", AiAdvisorConfig.defaults());
            assertNotNull(aiCmp.comparison().verdictCn());

            // 5. ZIP export & starred delete guard
            byte[] zip = svc.exportArchiveZip(manualId);
            assertTrue(zip.length > 200);
            assertThrows(IllegalArgumentException.class, () -> svc.deleteArchive(manualId, false));
            svc.deleteArchive(manualId, true);
            assertEquals(1, svc.listArchives(Map.of()).size());
        }
    }

    @Test
    void whatIfAndPortfolioReadOnlyUseExplicitSettledUsdUtc(@TempDir Path dir) throws Exception {
        Path output = dir.resolve("output");
        try (var service = new Mt5BacktestService(dir.resolve("mt5.yaml"), output, null, null)) {
            var job = service.submitJobs(Map.of("mockRun", false)).getFirst();
            assertThrows(IllegalArgumentException.class, () -> service.simulateWhatIf(job.jobId, null));
            service.pollNextJobForAgent("scenario-agent");
            String report = scenarioReport("USD", 10);
            var complete = service.completeJobFromAgent(job.jobId, Map.of("agentId", "scenario-agent",
                    "files", List.of(original("REPORT", "scenarios.json", report.getBytes(StandardCharsets.UTF_8)))));
            assertEquals(true, complete.get("ok"));
            var baseline = service.simulateWhatIf(job.jobId, null);
            assertEquals("HUMAN_REVIEW_ONLY", baseline.disposition());
            assertEquals(baseline.baseline(), baseline.scenario());
            assertEquals(20.0, baseline.scenario().netProfitUsd(), .001);
            var result = service.simulateWhatIf(job.jobId,
                    new Mt5ArchiveAnalytics.WhatIfFilter(List.of("NY"), null, null, null, null));
            assertEquals(50.0, result.scenario().netProfitUsd(), .001);
            assertEquals(2, result.excludedTradeCount());
            assertEquals("COMPLETED", job.status);
            assertThrows(IllegalArgumentException.class, () -> service.simulateWhatIf(job.jobId,
                    new Mt5ArchiveAnalytics.WhatIfFilter(null, null, List.of("HALT"), null, null)));
            String otherId = (String) service.importManualArchive(Map.of(
                    "reportFilename", "other.json", "reportContent", scenarioReport("USD", 14))).get("archiveId");
            var portfolio = service.analyzePortfolio(List.of(job.archiveId, otherId));
            assertEquals("HUMAN_REVIEW_ONLY", portfolio.disposition());
            assertTrue(portfolio.alignedDays() >= 4);
            assertEquals(portfolio.correlationMatrix().get(0).get(1), portfolio.correlationMatrix().get(1).get(0));
            String eurId = (String) service.importManualArchive(Map.of(
                    "reportFilename", "other-eur.json", "reportContent", scenarioReport("EUR", 14))).get("archiveId");
            assertThrows(IllegalArgumentException.class, () -> service.analyzePortfolio(List.of(job.archiveId, eurId)));
            assertThrows(IllegalArgumentException.class, () -> service.analyzePortfolio(List.of(job.archiveId, job.archiveId)));
            assertEquals(3, service.listArchives(Map.of()).size());
        }
    }

    private static String scenarioReport(String currency, int thirdPnl) throws Exception {
        var start = java.time.Instant.parse("2025-01-06T00:00:00Z").toEpochMilli();
        var values = List.of(40, -20, thirdPnl, -10);
        var trades = new java.util.ArrayList<Map<String, Object>>();
        for (int i = 0; i < values.size(); i++) {
            long entry = start + (24L * i + (i % 2 == 0 ? 9 : 14)) * 3_600_000L;
            trades.add(Map.of("ticket", i + 10, "symbol", "XAUUSD", "volume", .1,
                    "openTimeUtcMs", entry, "closeTimeUtcMs", entry + 120_000L, "netProfit", values.get(i)));
        }
        return com.quant.alpharsix.ai.util.JsonYamlMappers.json().writeValueAsString(Map.of(
                "currency", currency, "symbol", "XAUUSD", "timeframe", "H1",
                "periodRange", "2025-01-06 ~ 2025-01-13", "trades", trades,
                "metrics", Map.of("netProfit", 10 + thirdPnl, "totalTrades", 4)));
    }

    @Test
    void agentCurveResumesAndOriginalFilesRemainByteExact(@TempDir Path dir) throws Exception {
        Path config = dir.resolve("mt5.yaml");
        Path output = dir.resolve("output");
        String jobId;
        byte[] primary = SAMPLE_EN_HTML.getBytes(StandardCharsets.UTF_16);
        byte[] forward = SAMPLE_EN_HTML.replace("1850.50", "900.00").getBytes(StandardCharsets.UTF_16);
        byte[] preset = SAMPLE_SET.getBytes(StandardCharsets.UTF_16);
        var reportFiles = List.of(
                original("REPORT", "sample.htm", primary),
                original("FORWARD", "sample.forward.htm", forward),
                original("SET", "sample.set", preset));
        try (var service = new Mt5BacktestService(config, output, null, null)) {
            var job = service.submitJobs(Map.of("liveCurve", true)).getFirst();
            jobId = job.jobId;
            service.pollNextJobForAgent("agent-a");
            List<?> first = List.of(List.of(1_767_261_600L, 10_000, 9_900));
            Map<String, Object> batch = Map.of("agentId", "agent-a", "firstSeq", 1, "points", first);
            assertEquals(1L, service.appendJobCurve(jobId, batch).get("nextSeq"));
            assertEquals(1L, service.appendJobCurve(jobId, batch).get("nextSeq"));
            assertEquals(1L, service.appendJobCurve(jobId, Map.of(
                    "agentId", "agent-a", "firstSeq", 3, "points", first)).get("nextSeq"));
            assertThrows(IllegalArgumentException.class, () -> service.appendJobCurve(jobId,
                    Map.of("agentId", "agent-b", "firstSeq", 2, "points", first)));
        }
        try (var service = new Mt5BacktestService(config, output, null, null)) {
            assertEquals(1L, service.jobCurve(jobId, 0, 1).get("total"));
            assertEquals(2L, service.appendJobCurve(jobId, Map.of(
                    "agentId", "agent-a", "firstSeq", 2,
                    "points", List.of(List.of(1_767_261_660L, 10_000, 9_950)))).get("nextSeq"));
            Map<String, Object> payload = Map.of("agentId", "agent-a", "files", reportFiles);
            var completed = (Mt5BacktestService.BacktestJob) service.completeJobFromAgent(jobId, payload).get("job");
            assertEquals("COMPLETED", completed.status);
            assertEquals(3, service.listJobOriginals(jobId).size());
            assertArrayEquals(primary, Files.readAllBytes(service.jobOriginal(jobId, "0").path()));
            assertArrayEquals(forward, Files.readAllBytes(service.jobOriginal(jobId, "1").path()));
            assertArrayEquals(preset, Files.readAllBytes(service.jobOriginal(jobId, "2").path()));
            assertEquals(completed.archiveId, ((Mt5BacktestService.BacktestJob)
                    service.completeJobFromAgent(jobId, payload).get("job")).archiveId);

            var entries = new LinkedHashMap<String, byte[]>();
            try (var zip = new ZipInputStream(new ByteArrayInputStream(service.exportArchiveZip(completed.archiveId)))) {
                for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                    entries.put(entry.getName(), zip.readAllBytes());
                }
            }
            assertArrayEquals(primary, entries.get("originals/sample.htm"));
            String curve = new String(entries.get("sampled_equity.csv"), StandardCharsets.UTF_8);
            assertTrue(curve.contains("1767254400000,10000.0,9900.0"));
            assertTrue(curve.contains(",10000.0,9950.0"));

            var cancelled = service.submitJobs(Map.of("liveCurve", true)).getFirst();
            service.pollNextJobForAgent("agent-a");
            service.cancelJob(cancelled.jobId);
            assertEquals("CANCELLED", service.updateJobProgress(cancelled.jobId,
                    Map.of("agentId", "agent-a", "status", "RUNNING")).status);
            assertEquals(false, service.completeJobFromAgent(cancelled.jobId, payload).get("ok"));
            assertTrue(service.listJobOriginals(cancelled.jobId).isEmpty());

            var unreadable = service.submitJobs(Map.of()).getFirst();
            service.pollNextJobForAgent("agent-a");
            byte[] malformed = "{broken JSON".getBytes(StandardCharsets.UTF_8);
            assertThrows(IllegalArgumentException.class, () -> service.completeJobFromAgent(unreadable.jobId,
                    Map.of("agentId", "agent-a", "files", List.of(original("REPORT", "bad.json", malformed)))));
            assertEquals("FAILED", service.listJobs().getFirst().status);
            assertArrayEquals(malformed, Files.readAllBytes(service.jobOriginal(unreadable.jobId, "0").path()));
        }
    }

    private static Map<String, String> original(String kind, String filename, byte[] bytes) {
        return Map.of("kind", kind, "filename", filename, "base64", Base64.getEncoder().encodeToString(bytes));
    }

    @Test
    void alphaRsiEvolutionAcceptsCompletedProgressAndHoldoutPreservesTimeframe(@TempDir Path dir) throws Exception {
        try (var service = new Mt5BacktestService(dir.resolve("mt5.yaml"), dir.resolve("output"), null, null)) {
            var evo = service.enqueueAlphaRsiJob(
                    "camp_1", "TestEA", "AlphaRsi/Core/AlphaRsiMain.mq5", "XAUUSD",
                    1_750_000_000_000L, 1_755_000_000_000L, 2, 3600,
                    List.of("Core/FeatureExtractor.mqh"), "", "", "InpA=1\n", 1);
            service.pollNextJobForAgent("agent-evo");
            var done = service.updateJobProgress(evo.jobId, Map.of(
                    "agentId", "agent-evo", "status", "COMPLETED", "progressPct", 100));
            assertEquals("COMPLETED", done.status);
            assertTrue(done.finishedAtUtcMs > 0L);

            var ho = service.enqueueAlphaRsiHoldoutJob(
                    "promo_1", "slot_1", "TestEA", "AlphaRsi/Core/AlphaRsiMain.mq5", "XAUUSD",
                    1_756_000_000_000L, 1_759_000_000_000L, List.of("Core/FeatureExtractor.mqh"),
                    "InpA=1\n", "", "", "H1");
            assertEquals("H1", ho.timeframe);
            assertTrue(ho.name.contains("H1"));
            assertTrue(ho.jobId.startsWith("mt5ho_"));

            service.pollNextJobForAgent("agent-ho");
            var hoComplete = service.completeJobFromAgent(ho.jobId, Map.of(
                    "agentId", "agent-ho",
                    "files", List.of(original("REPORT", "holdout.htm", SAMPLE_EN_HTML.getBytes(StandardCharsets.UTF_8)))));
            assertEquals(true, hoComplete.get("ok"));
            assertEquals("COMPLETED", ho.status);
            assertNotNull(ho.archiveId);
            assertFalse(ho.archiveId.isBlank());
        }
    }
}

