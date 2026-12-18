package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.exception.BizException;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class NewsServiceTest {
    private static final Instant NOW = Instant.parse("2026-12-18T11:00:00Z");

    @Test
    void databaseUnavailableFailsClosedInsteadOfServingDefaultConfig() {
        var news = new NewsService(null, List.of(), false, false, Clock.systemUTC(), ref -> "");
        assertThrows(BizException.class, news::sources);
        assertThrows(BizException.class, () -> news.run("fed", false));
    }

    @Test
    void rejectsUnsafeUrisAndStripsTrackingFromPublicOriginalLink() {
        assertNull(NewsService.safeUri("https://admin:secret@example.org/"));
        assertNull(NewsService.safeUri("https://127.0.0.1/health"));
        assertNull(NewsService.safeUri("file:///etc/hosts"));
        assertNull(NewsService.safeUri("https://host.internal/"));
        assertNull(NewsService.safeUri("javascript:void(0)"));
        assertEquals("https://gold.org/path?id=2", NewsService.safeUri(
                "https://GOLD.ORG/path?id=2&utm_source=tracker#section").toASCIIString());
    }

    @Test
    void telegramPrivateMessagesUseIndependentKeysAndPreserveNoLink() {
        var batch = new NewsProvider.Batch(List.of(
                new NewsProvider.Article("40", "旧消息", null, NOW.minusSeconds(31), "NEWS", "zh"),
                new NewsProvider.Article("41", "黄金一", null, NOW.minusSeconds(30), "NEWS", "zh"),
                new NewsProvider.Article("42", "黄金二", "", NOW.minusSeconds(20), "NEWS", "zh"),
                new NewsProvider.Article("43", "未知时间", null, null, "NEWS", "zh"),
                new NewsProvider.Article("44", "错误链接", "https://example.com/message/44", NOW, "NEWS", "zh")), "45");
        var articles = NewsService.sanitize(config("TELEGRAM"), batch, NOW.minusSeconds(30), NOW);
        assertEquals(2, articles.size());
        assertEquals("SOCIAL", articles.getFirst().category());
        assertNull(articles.getFirst().url());
        assertNull(articles.getLast().url());
        assertNotEquals(articles.getFirst().urlKey(), articles.getLast().urlKey());
        var publicVersion = new NewsProvider.Batch(List.of(new NewsProvider.Article("41", "黄金一",
                "https://t.me/public_chat/41", NOW.minusSeconds(30), "NEWS", "zh")), "46");
        var publicArticle = NewsService.sanitize(config("TELEGRAM"), publicVersion, NOW.minusSeconds(30), NOW).getFirst();
        assertEquals(articles.getFirst().urlKey(), publicArticle.urlKey());
        assertEquals("https://t.me/public_chat/41", publicArticle.url());
        assertTrue(NewsService.sanitize(config("FED_RSS"), batch, NOW.minusSeconds(30), NOW).stream()
                .allMatch(row -> row.url() != null));
    }

    @Test
    void xOnlyStoresGenericTitleAndProviderErrorCannotLeakSensitiveInput() {
        var item = new NewsProvider.Article("a", "raw text not for persistence", "https://x.com/name/status/123", NOW, "NEWS", "en");
        var batch = new NewsProvider.Batch(List.of(item), "");
        assertEquals("X 博主新帖", NewsService.sanitize(config("X"), batch, NOW, NOW).getFirst().title());
        var req = new NewsProvider.Request("X", "", "123", "sensitive token", "", true, NOW, List.of(), List.of());
        assertFalse(req.toString().contains("sensitive token"));
        assertEquals(NOW.plusSeconds(180), NewsService.retryTime(NOW, 60, Duration.ofSeconds(180)));
    }

    @Test
    void predictionDoesNotExposeClosedStaleOrInvalidPrices() {
        assertEquals("OPEN", NewsService.guardedMarket(new NewsProvider.MarketQuote(.47, .53,
                NOW.plusSeconds(600), NOW.minusSeconds(20), "OPEN"), NOW).state());
        var stale = NewsService.guardedMarket(new NewsProvider.MarketQuote(.1, .9,
                NOW.plusSeconds(600), NOW.minusSeconds(901), "OPEN"), NOW);
        assertEquals("OPEN", stale.state());
        assertEquals("STALE", stale.quoteState());
        assertNull(stale.up());
        var closed = NewsService.guardedMarket(new NewsProvider.MarketQuote(.1, .9, NOW, NOW, "OPEN"), NOW);
        assertEquals("CLOSED", closed.state());
        assertNull(closed.down());
        assertEquals("UNAVAILABLE", closed.quoteState());
        var invalid = NewsService.guardedMarket(new NewsProvider.MarketQuote(Double.NaN, .2, null, NOW, "ACTIVE"), NOW);
        assertEquals("OPEN", invalid.state());
        assertEquals("UNAVAILABLE", invalid.quoteState());
        assertNull(invalid.up());
        var undated = NewsService.guardedMarket(new NewsProvider.MarketQuote(.5, .5, NOW.plusSeconds(600), null, "OPEN"), NOW);
        assertEquals("OPEN", undated.state());
        assertEquals("UNAVAILABLE", undated.quoteState());
        assertNull(undated.down());
    }

    @Test
    void kalshiOfficialMarketLinkAndYesNoLabelsStayDistinctFromPolymarket() {
        var config = new NewsStore.Config("k", "Kalshi", "KALSHI", "", "GOLD-ABC", true, 300,
                List.of(), List.of(), 0, 0, 1, "", "", null);
        var quote = new NewsProvider.MarketQuote(.64, .36, NOW.plusSeconds(350), NOW, "OPEN",
                "Yes", "No", "BID_ASK_MIDPOINT");
        var right = new NewsProvider.Article("GOLD-ABC", "Will gold be above a level?",
                "https://external-api.kalshi.com/trade-api/v2/markets/GOLD-ABC", null, "PREDICTION", "en", quote);
        var mismatched = new NewsProvider.Article("GOLD-DEF", "Will gold be above a level?",
                "https://external-api.kalshi.com/trade-api/v2/markets/GOLD-DEF", null, "PREDICTION", "en", quote);
        var rows = NewsService.sanitize(config, new NewsProvider.Batch(List.of(right, mismatched), ""), NOW, NOW);
        assertEquals(1, rows.size());
        assertEquals("Yes", rows.getFirst().market().labelA());
        assertEquals("BID_ASK_MIDPOINT", rows.getFirst().market().quoteType());
    }

    @Test
    void predictionGatesLatestFetchStatusAndConfiguredCadenceSeparatelyFromContract() {
        var quote = new NewsProvider.MarketQuote(.47, .53, NOW.plusSeconds(600), NOW.minusSeconds(20), "OPEN");
        var ok = NewsService.guardedSourceMarket(item(quote, "OK", NOW.minusSeconds(30)), NOW);
        assertEquals("FRESH", ok.quoteState());
        assertEquals(.47, ok.up());
        for (String state : List.of("ERROR", "AUTH_REQUIRED", "RATE_LIMITED", "NOT_CHECKED")) {
            var failed = NewsService.guardedSourceMarket(item(quote, state, NOW.minusSeconds(30)), NOW);
            assertEquals("OPEN", failed.state());
            assertEquals("UNAVAILABLE", failed.quoteState());
            assertNull(failed.up());
            assertNull(failed.down());
        }
        var outOfCadence = NewsService.guardedSourceMarket(item(quote, "OK", NOW.minusSeconds(181)), NOW);
        assertEquals("OPEN", outOfCadence.state());
        assertEquals("STALE", outOfCadence.quoteState());
        assertNull(outOfCadence.down());
    }

    private static NewsStore.Item item(NewsProvider.MarketQuote quote, String status, Instant lastSuccess) {
        return new NewsStore.Item("id", "source", "Source", "POLYMARKET", "Gold", "https://polymarket.com/event/gold",
                null, NOW, "PREDICTION", "en", quote, status, lastSuccess, 60);
    }

    private static NewsStore.Config config(String kind) {
        return new NewsStore.Config("test", "test", kind, "", "", true, 60,
                List.of(), List.of(), 10, 100, 1, "approved", "", null);
    }
}
