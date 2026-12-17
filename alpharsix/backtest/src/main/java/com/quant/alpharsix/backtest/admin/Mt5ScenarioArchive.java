package com.quant.alpharsix.backtest.admin;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.quant.alpharsix.ai.util.JsonYamlMappers;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/** Boundary for fixed-path scenarios: do not assume currency, time basis or completeness. */
final class Mt5ScenarioArchive {
    private static final long MAX_BYTES = 16L * 1024 * 1024;
    private static final int MAX_TRADES = 20_000;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,95}");
    private static final Pattern DATES = Pattern.compile("(\\d{4}[-.]\\d{2}[-.]\\d{2})\\s*(?:-|~|—|至)\\s*(\\d{4}[-.]\\d{2}[-.]\\d{2})");
    private static final TypeReference<List<Mt5BacktestReportParser.TradeRecord>> TRADES = new TypeReference<>() {};

    private Mt5ScenarioArchive() {}

    static Mt5ArchiveAnalytics.ArchiveTrades read(Path root, Mt5BacktestService.ArchiveSummary summary) throws IOException {
        Path dir = resolveDirectory(root, summary.archiveId);
        if (!"USD".equals(summary.currency)) {
            throw new IllegalArgumentException("只支持明确登记为 USD 的回测存档");
        }
        JsonNode report = readReport(dir);
        List<Mt5BacktestReportParser.TradeRecord> trades = JsonYamlMappers.json().readerFor(TRADES)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readValue(regular(dir, "trades.json").toFile());
        validateTrades(summary, report, trades);
        var dates = DATES.matcher(summary.periodRange == null ? "" : summary.periodRange);
        if (!dates.matches()) throw new IllegalArgumentException("缺少明确的 UTC 回测起止日期");
        long start = utcMidnight(dates.group(1));
        long end = utcMidnight(dates.group(2));
        if (start >= end || trades.stream().anyMatch(t -> t.openTimeUtcMs() < start || t.closeTimeUtcMs() >= end)) {
            throw new IllegalArgumentException("逐笔成交超出声明的回测覆盖区间");
        }
        return new Mt5ArchiveAnalytics.ArchiveTrades(summary.archiveId, List.copyOf(trades), start, end);
    }

    private static Path resolveDirectory(Path root, String archiveId) throws IOException {
        if (archiveId == null || !ID.matcher(archiveId).matches()) {
            throw new IllegalArgumentException("回测存档 ID 无效");
        }
        Path dir = root.resolve(archiveId);
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) || !dir.toRealPath().getParent().equals(root.toRealPath())) {
            throw new IllegalArgumentException("回测存档不可读");
        }
        return dir;
    }

    private static JsonNode readReport(Path dir) throws IOException {
        // Manual JSON imports are sometimes stored under .html by the legacy archive writer.
        String name = Files.exists(dir.resolve("raw_report.json"), LinkOption.NOFOLLOW_LINKS)
                ? "raw_report.json" : "raw_report.html";
        try (var in = Files.newBufferedReader(regular(dir, name))) {
            try {
                var node = JsonYamlMappers.json().readerFor(JsonNode.class)
                        .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .<JsonNode>readValue(in);
                if (!node.isObject() || !"USD".equals(node.path("currency").asText())
                        || !node.path("trades").isArray()) throw new IllegalArgumentException("回测报告缺少明确的 USD 或逐笔成交");
                return node;
            } catch (com.fasterxml.jackson.core.JacksonException ex) {
                throw new IllegalArgumentException("该分析需要明确的 USD 与 UTC 成交字段；旧 HTML / XML 报告请先核对券商时区并规范化");
            }
        }
    }

    private static void validateTrades(Mt5BacktestService.ArchiveSummary summary, JsonNode report,
                                       List<Mt5BacktestReportParser.TradeRecord> trades) {
        var raw = report.path("trades");
        if (summary.metrics == null || trades == null || trades.isEmpty() || trades.size() > MAX_TRADES
                || raw.size() != trades.size() || summary.metrics.totalTrades() != trades.size()) {
            throw new IllegalArgumentException("成交明细不完整或超出分析上限（20,000 笔）");
        }
        for (int i = 0; i < trades.size(); i++) {
            var input = raw.get(i);
            var trade = trades.get(i);
            if (trade == null || !input.path("openTimeUtcMs").isIntegralNumber()
                    || !input.path("closeTimeUtcMs").isIntegralNumber()
                    || input.path("openTimeUtcMs").asLong() != trade.openTimeUtcMs()
                    || input.path("closeTimeUtcMs").asLong() != trade.closeTimeUtcMs()
                    || !Objects.equals(input.path("symbol").asText(summary.symbol), trade.symbol())
                    || !sameTradeAmounts(input, trade)) {
                throw new IllegalArgumentException("成交记录缺少可核对的 UTC 时点或品种");
            }
        }
        var net = trades.stream().mapToDouble(Mt5BacktestReportParser.TradeRecord::netProfit).sum();
        if (!Double.isFinite(net) || !Double.isFinite(summary.metrics.netProfit())
                || Math.abs(net - summary.metrics.netProfit()) > .02) {
            throw new IllegalArgumentException("逐笔净收益与报告汇总不一致");
        }
    }

    private static boolean sameTradeAmounts(JsonNode input, Mt5BacktestReportParser.TradeRecord trade) {
        var reported = input.path("netProfit");
        double rawNet = reported.isMissingNode()
                ? input.path("profit").asDouble() + input.path("commission").asDouble() + input.path("swap").asDouble()
                : reported.asDouble(Double.NaN);
        return input.path("volume").isNumber() && input.path("volume").asDouble() == trade.volume()
                && Double.isFinite(rawNet) && Math.abs(rawNet - trade.netProfit()) <= 1e-8;
    }

    private static Path regular(Path dir, String name) throws IOException {
        Path path = dir.resolve(name);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > MAX_BYTES) {
            throw new IllegalArgumentException("回测归档文件缺失或过大");
        }
        return path;
    }

    private static long utcMidnight(String value) {
        try {
            return LocalDate.parse(value.replace('.', '-')).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli();
        } catch (java.time.DateTimeException ex) {
            throw new IllegalArgumentException("回测起止日期无效");
        }
    }
}
