package com.quant.alpharsix.backtest.admin;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class Mt5BacktestReportParserTest {

    @Test
    void parsesEnglishAndChineseHtmlReportsAndDeals() {
        String html = """
                <html><body><table>
                  <tr><td>Expert:</td><td>AlphaRsiMain</td></tr>
                  <tr><td>Symbol:</td><td>XAUUSD.s (Gold)</td></tr>
                  <tr><td>Period:</td><td>M15 (2026.12.01 - 2026.12.28)</td></tr>
                  <tr><td>Initial Deposit:</td><td>10 000.00</td></tr>
                  <tr><td>总净盈利:</td><td>320.50</td></tr>
                  <tr><td>毛利:</td><td>520.50</td></tr>
                  <tr><td>毛损:</td><td>-200.00</td></tr>
                  <tr><td>盈利因子:</td><td>2.60</td></tr>
                  <tr><td>预期收益:</td><td>160.25</td></tr>
                  <tr><td>交易总计:</td><td>2</td></tr>
                  <tr><td>Inputs:</td><td>InpFastPeriod=10</td></tr>
                  <tr><td>InpSlowPeriod=30</td></tr>
                  <tr><td>Deals</td></tr>
                  <tr><td>2026.12.10 08:00:00</td><td>2</td><td>XAUUSD.s</td><td>buy</td><td>in</td><td>0.01</td><td>3600.00</td><td>100</td><td>-0.10</td><td>0.00</td><td>0.00</td><td>10000.00</td><td>entry</td></tr>
                  <tr><td>2026.12.10 09:00:00</td><td>3</td><td>XAUUSD.s</td><td>sell</td><td>out</td><td>0.01</td><td>3620.00</td><td>100</td><td>-0.10</td><td>0.00</td><td>200.20</td><td>10200.00</td><td>tp</td></tr>
                </table></body></html>
                """;
        var parsed = Mt5BacktestReportParser.parseReport(html, null, "FallbackEA", "XAUUSD", "H1");
        assertEquals("MT5_HTML", parsed.formatDetected());
        assertEquals("AlphaRsiMain", parsed.eaName());
        assertEquals("XAUUSD.S", parsed.symbol());
        assertEquals("M15", parsed.timeframe());
        assertEquals(320.50, parsed.metrics().netProfit(), 1e-6);
        assertEquals(2.60, parsed.metrics().profitFactor(), 1e-6);
        assertEquals(2, parsed.metrics().totalTrades());
        assertEquals(List.of(
                new Mt5BacktestReportParser.SetParamItem("InpFastPeriod", "10", "", "", "", false),
                new Mt5BacktestReportParser.SetParamItem("InpSlowPeriod", "30", "", "", "", false)
        ), parsed.parameters());
        assertEquals(1, parsed.trades().size());
        assertEquals("BUY", parsed.trades().get(0).side());
        assertEquals(200.00, parsed.trades().get(0).netProfit(), 1e-6);
        assertEquals(2, parsed.equityCurve().size());
    }

    @Test
    void consumesOnlyTheParameterCellFollowingTheInputsLabel() {
        String html = """
                <html><body><table>
                  <tr><td>输入参数:</td><td>InpLabel=A:B</td><td>InpFast=8</td></tr>
                  <tr><td>InpSlow=24</td></tr>
                </table></body></html>
                """;

        var parsed = Mt5BacktestReportParser.parseReport(html, "", "SampleEA", "XAUUSD", "M15");

        assertEquals(List.of(
                new Mt5BacktestReportParser.SetParamItem("InpLabel", "A:B", "", "", "", false),
                new Mt5BacktestReportParser.SetParamItem("InpFast", "8", "", "", "", false),
                new Mt5BacktestReportParser.SetParamItem("InpSlow", "24", "", "", "", false)
        ), parsed.parameters());
    }

    @Test
    void parsesOptimizationXmlAndJsonAndSetRoundTrip() {
        String xml = """
                <?xml version="1.0"?>
                <Workbook><Worksheet><Table>
                  <Row><Cell><Data>Pass</Data></Cell><Cell><Data>Result</Data></Cell><Cell><Data>Profit</Data></Cell><Cell><Data>Expected Payoff</Data></Cell><Cell><Data>Profit Factor</Data></Cell><Cell><Data>Recovery Factor</Data></Cell><Cell><Data>Sharpe Ratio</Data></Cell><Cell><Data>Equity DD %</Data></Cell><Cell><Data>Trades</Data></Cell><Cell><Data>InpFast</Data></Cell></Row>
                  <Row><Cell><Data>1</Data></Cell><Cell><Data>1.20</Data></Cell><Cell><Data>450</Data></Cell><Cell><Data>9.0</Data></Cell><Cell><Data>1.45</Data></Cell><Cell><Data>2.1</Data></Cell><Cell><Data>1.3</Data></Cell><Cell><Data>4.5</Data></Cell><Cell><Data>50</Data></Cell><Cell><Data>8</Data></Cell></Row>
                  <Row><Cell><Data>2</Data></Cell><Cell><Data>2.40</Data></Cell><Cell><Data>920</Data></Cell><Cell><Data>15.3</Data></Cell><Cell><Data>1.85</Data></Cell><Cell><Data>3.2</Data></Cell><Cell><Data>2.1</Data></Cell><Cell><Data>3.1</Data></Cell><Cell><Data>60</Data></Cell><Cell><Data>12</Data></Cell></Row>
                </Table></Worksheet></Workbook>
                """;
        var xmlParsed = Mt5BacktestReportParser.parseReport(xml, "", "OptEA", "XAUUSD.s", "M15");
        assertEquals("MT5_OPT_XML", xmlParsed.formatDetected());
        assertEquals(2, xmlParsed.optimizationPasses().size());
        assertEquals(920.0, xmlParsed.metrics().netProfit(), 1e-6);
        assertEquals("12", xmlParsed.parameters().get(0).value());

        String json = """
                {"eaName":"JsonEA","symbol":"XAUUSD.s","timeframe":"M5","metrics":{"initialDeposit":10000,"netProfit":150},"parameters":{"InpFast":"10"},"trades":[{"ticket":1,"side":"BUY","volume":0.01,"openTime":"2026.12.10 08:00:00","closeTime":"2026.12.10 08:30:00","profit":150}]}
                """;
        var jsonParsed = Mt5BacktestReportParser.parseReport(json, "", "FB", "FB", "H1");
        assertEquals("MQL5_JSON", jsonParsed.formatDetected());
        assertEquals("JsonEA", jsonParsed.eaName());
        assertEquals(150.0, jsonParsed.metrics().netProfit(), 1e-6);
        assertEquals(1, jsonParsed.trades().size());

        List<Mt5BacktestReportParser.SetParamItem> items = List.of(
                new Mt5BacktestReportParser.SetParamItem("InpFast", "10", "6", "2", "18", true),
                new Mt5BacktestReportParser.SetParamItem("InpMagic", "2401", "", "", "", false)
        );
        String serialized = Mt5BacktestReportParser.serializeSetContent(items);
        byte[] utf16leBom = concat(new byte[]{(byte) 0xFF, (byte) 0xFE}, serialized.getBytes(StandardCharsets.UTF_16LE));
        var roundTripped = Mt5BacktestReportParser.parseSetContent(Mt5BacktestReportParser.decodeSmartText(utf16leBom));
        assertEquals(items, roundTripped);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }
}
