package com.quant.alpharsix.server.service;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.quant.alpharsix.ai.util.JsonYamlMappers;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CrossAssetSnapshotServiceTest {
    private static final long NOW = 1_800_000_000_000L;
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC);
    @TempDir Path temp;

    private CrossAssetSnapshotService.Snapshot read(ObjectNode doc, boolean realtime) throws IOException {
        Path file = temp.resolve("snapshot.json");
        Files.write(file, JsonYamlMappers.json().writeValueAsBytes(doc));
        return new CrossAssetSnapshotService(file.toString(), realtime, Map::of, CLOCK).read();
    }

    private static ObjectNode schema(long asOf) {
        var doc = JsonYamlMappers.json().createObjectNode();
        doc.put("schema", "alpharsix.cross-assets.v1");
        doc.put("generation", "fixture-001");
        doc.put("asOfUtcMs", asOf);
        doc.putArray("quotes");
        return doc;
    }

    private static ObjectNode point(String kind, String contract, String session, double value, long quote) {
        var p = JsonYamlMappers.json().createObjectNode();
        p.put("kind", kind).put("contract", contract).put("sessionId", session).put("source", "fixture")
                .put("value", value).put("quoteTimeUtcMs", quote).put("receivedAtUtcMs", quote + 10)
                .put("availableAtUtcMs", quote + 50);
        return p;
    }

    private static ObjectNode quote(String id, String kind, String contract, double value, long quote) {
        return point(kind, contract, "2027-01-15", value, quote)
                .put("id", id).put("session", "OPEN").put("latency", "REALTIME");
    }

    private static CrossAssetSnapshotService.Quote find(CrossAssetSnapshotService.Snapshot s, String id) {
        return s.quotes().stream().filter(q -> id.equals(q.id())).findFirst().orElseThrow();
    }

    @Test void ratesUseBasisPointsFuturesReportTheirOwnPrice() throws Exception {
        var doc = schema(NOW);
        var u = quote("US10Y", "NOMINAL_YIELD", "US10Y", 4.22, NOW - 500);
        u.putObject("reference").put("basis", "PREVIOUS_SESSION_CLOSE").put("sessionId", "2027-01-14")
                .set("point", point("NOMINAL_YIELD", "US10Y", "2027-01-14", 4.25, NOW - 3_600_000));
        doc.withArray("quotes").add(u);
        var s = read(doc, true);
        var rate = find(s, "US10Y");
        assertEquals("LIVE", rate.state());
        assertEquals("%", rate.unit());
        assertEquals("bp", rate.changeUnit());
        assertEquals(-3.0, rate.change(), 1e-9);
        assertEquals("PREVIOUS_SESSION_CLOSE", rate.reference());
        assertEquals("fixture-001", s.generation());
        assertEquals("INSUFFICIENT_DATA", s.predictions().getFirst().state());
        assertNull(s.predictions().getFirst().issuedAtUtcMs());

        var f = quote("US10Y", "ZN_FUTURES", "ZNH7", 110.5, NOW - 500);
        f.putObject("reference").put("basis", "PREVIOUS_SETTLEMENT").put("sessionId", "2027-01-14")
                .set("point", point("ZN_FUTURES", "ZNH7", "2027-01-14", 110, NOW - 3_600_000));
        doc.withArray("quotes").removeAll().add(f);
        var zn = find(read(doc, true), "US10Y");
        assertEquals("points", zn.unit());
        assertEquals("pct", zn.changeUnit());
        assertTrue(zn.change() > 0, "Do not infer a change in Treasury yield from ZN prices");
    }

    @Test void requiresExplicitRealtimeAdmissionAndRemovesStaleWindowSignal() throws Exception {
        var doc = schema(NOW);
        var d = quote("DXY", "CASH_INDEX", "DXY", 100, NOW - 500);
        long t = NOW - 500 - 300_000;
        var hist = d.putArray("history");
        hist.add(point("CASH_INDEX", "DXY", "2027-01-15", 99, t - 1_000));
        hist.add(point("CASH_INDEX", "DXY", "2027-01-15", 97, t - 25)); // Available after the anchor.
        doc.withArray("quotes").add(d);
        assertEquals("DELAYED", find(read(doc, false), "DXY").state());
        var w = find(read(doc, true), "DXY").windows().get("5");
        assertEquals("LIVE", w.state());
        assertEquals((100.0 / 99.0 - 1) * 100, w.change(), 1e-9);
        assertNull(find(read(doc, true), "DXY").windows().get("15").change());

        d.put("quoteTimeUtcMs", NOW - 30_000);
        assertEquals("STALE", find(read(doc, true), "DXY").state());
        assertNull(find(read(doc, true), "DXY").windows().get("5").change());
    }

    @Test void refusesCrossSessionWindowsAndRolloverReference() throws Exception {
        var doc = schema(NOW);
        var w = quote("WTI", "CL_FUTURES", "CLG7", 70, NOW - 500);
        w.putObject("reference").put("basis", "PREVIOUS_SETTLEMENT").put("sessionId", "2027-01-14")
                .set("point", point("CL_FUTURES", "CLF7", "2027-01-14", 69, NOW - 3_600_000));
        w.putArray("history").add(point("CL_FUTURES", "CLG7", "2027-01-14", 68, NOW - 301_000));
        doc.withArray("quotes").add(w);
        var o = find(read(doc, true), "WTI");
        assertNull(o.change());
        assertNull(o.windows().get("5").change());
    }

    @Test void rejectsFutureTimestampDuplicateAssetsAndInvalidOrdering() throws Exception {
        var doc = schema(NOW + 1);
        doc.withArray("quotes").add(quote("DXY", "CASH_INDEX", "DXY", 100, NOW - 500));
        assertNull(read(doc, true).generation());
        doc.put("asOfUtcMs", NOW);
        doc.withArray("quotes").add(quote("DXY", "DX_FUTURES", "DXH7", 100, NOW - 500));
        assertNull(read(doc, true).generation());
        doc.withArray("quotes").remove(1);
        ((ObjectNode) doc.path("quotes").get(0)).put("receivedAtUtcMs", NOW - 1_000);
        assertEquals("UNKNOWN", find(read(doc, true), "DXY").state());
    }

    @Test void duplicateJsonKeyDoesNotSelectOneOfConflictingPublications() throws IOException {
        Path file = temp.resolve("ambiguous.json");
        Files.writeString(file, """
                {"schema":"alpharsix.cross-assets.v1","generation":"a","generation":"b","asOfUtcMs":1800000000000,"quotes":[]}
                """);
        var snapshot = new CrossAssetSnapshotService(file.toString(), true, Map::of, CLOCK).read();
        assertNull(snapshot.generation());
        assertTrue(snapshot.predictions().stream().allMatch(p -> "INSUFFICIENT_DATA".equals(p.state())));
    }

    @Test void cachedContextNeverLooksLiveOrInventsReferenceOrMarketTime() {
        var data = Map.<String,Object>of("updatedAtUtcMs", NOW - 20_000,
                "factors", List.of(Map.of("code", "DXY", "price", 100.0, "ok", true, "changePct", 3.0)));
        var s = new CrossAssetSnapshotService("", true, () -> data, CLOCK).read();
        var d = find(s, "DXY");
        assertEquals("DELAYED", d.state());
        assertNull(d.change());
        assertNull(d.quoteTimeUtcMs());
        assertNull(d.availableAtUtcMs());
        assertEquals(5, s.quotes().size());
        assertEquals(List.of(5, 15, 60), s.predictions().stream().map(CrossAssetSnapshotService.Prediction::horizonMinutes).toList());
    }

    @Test void onlyAllCoreAssetsFreshUnlockPendingNotForecast() throws Exception {
        var doc = schema(NOW);
        doc.withArray("quotes").add(quote("DXY", "CASH_INDEX", "DXY", 100, NOW - 500))
                .add(quote("US10Y", "NOMINAL_YIELD", "US10Y", 4.25, NOW - 500))
                .add(quote("XAGUSD", "XAGUSD_CFD", "XAGUSD.s", 29.0, NOW - 500));
        var s = read(doc, true);
        assertTrue(s.predictions().stream().allMatch(p -> "SHADOW_PENDING".equals(p.state()) && "NEUTRAL".equals(p.bias())));
        ((ObjectNode) doc.path("quotes").get(0)).put("kind", "USD_PROXY");
        assertTrue(read(doc, true).predictions().stream().allMatch(p -> "INSUFFICIENT_DATA".equals(p.state())));
    }
}
