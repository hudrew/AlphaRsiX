package com.quant.alpharsix.server.service;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.net.http.HttpHeaders;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class OfficialNewsProviderTest {
    static final Instant CUTOFF = Instant.parse("2026-12-01T00:00:00Z");

    private static NewsProvider.Request req(String kind, String url, String who, String token, String cursor, boolean probe) {
        return new NewsProvider.Request(kind, url, who, token, cursor, probe, CUTOFF, List.of(), List.of());
    }
    private static OfficialNewsProvider.Response response(int code, String body, Map<String, List<String>> headers) {
        return new OfficialNewsProvider.Response(code, HttpHeaders.of(headers, (k, v) -> true), body.getBytes(StandardCharsets.UTF_8));
    }
    private static OfficialNewsProvider provider(String body) {
        return new OfficialNewsProvider("", (uri, bearer, accept) -> response(200, body, Map.of()));
    }

    @Test void publicRssParsesChineseAndNormalizesLinksWithoutFabricatingTime() {
        var p = new OfficialNewsProvider("", (uri, bearer, accept) -> {
            assertEquals("https://www.stats.gov.cn/sj/zxfb/rss.xml", uri.toString());
            assertEquals("", bearer);
            return response(200, """
                <rss version="2.0"><channel><title>国家统计局</title>
                  <item><title>发布　CPI</title><link>/sj/example?utm_source=a&amp;rev=2#main</link></item>
                </channel></rss>
                """, Map.of());
        });
        var a = p.fetch(req("CN_NBS_RSS", "", "", null, null, false)).articles().getFirst();
        assertEquals("发布　CPI", a.title());
        assertEquals("https://www.stats.gov.cn/sj/example?rev=2", a.url());
        assertEquals("OFFICIAL", a.category());
        assertEquals("zh", a.language());
        assertNull(a.publishedAt());
    }

    @Test void largeDomesticFeedKeepsOnlyBoundedMetadataAndDoesNotGuessServerTime() {
        String xml = """
            <rss version="2.0"><channel><title>数据解读</title><item>
               <title>宏观发布</title><link>https://www.stats.gov.cn/sj/sjjd/example.html</link>
               <pubDate>2026-12-15 05:38:00</pubDate><description>%s</description>
            </item></channel></rss>
            """.formatted("内容不保存".repeat(100_000));
        var r = provider(xml).fetch(req("CN_NBS_RSS", "https://www.stats.gov.cn/sj/sjjd/rss.xml", "", null, null, false));
        assertEquals(1, r.articles().size());
        assertEquals("宏观发布", r.articles().getFirst().title());
        assertNull(r.articles().getFirst().publishedAt());
        assertThrows(NewsProvider.Failure.class, () -> provider(xml).fetch(req("FED_RSS", "", "", null, null, false)));
    }

    @Test void onlyOfficialPathsOrExactConfiguredCustomHostAndNoCredentialsOrNonHttps() {
        var p = new OfficialNewsProvider("example.org", (uri, bearer, accept) -> fail("must not call"));
        assertEquals("www.federalreserve.gov", p.feedUri("FED_RSS", "").getHost());
        assertEquals("/feed/cpi.rss", p.feedUri("BLS_RSS", "https://www.bls.gov/feed/cpi.rss").getPath());
        assertEquals("example.org", p.feedUri("RSS", "https://example.org/f.xml").getHost());
        for (String bad : List.of("http://example.org/a", "https://example.org.evil.test/a",
            "https://example.org@evil.test/a", "https://example.org:8443/feed.xml", "https://127.0.0.1/a",
            "https://example.org/path?token=x", "https://example.org/test/../a")) {
            assertEquals("INVALID_SOURCE", assertThrows(NewsProvider.Failure.class, () -> p.feedUri("RSS", bad)).status());
        }
        assertEquals("INVALID_SOURCE", assertThrows(NewsProvider.Failure.class,
            () -> p.feedUri("CN_NBS_RSS", "https://www.stats.gov.cn/anything")).status());
    }

    @Test void rejectsDtdAndRedirectWithGenericError() {
        var p = provider("""
            <!DOCTYPE rss [<!ENTITY ext SYSTEM "file:///cannot-read">]>
            <rss><channel><item><title>&ext;</title></item></channel></rss>
            """);
        assertEquals("ERROR", assertThrows(NewsProvider.Failure.class,
            () -> p.fetch(req("FED_RSS", "", "", null, null, false))).status());
        var redirected = new OfficialNewsProvider("", (url, token, accept) ->
            response(302, "", Map.of("Location", List.of("https://example.org/"))));
        assertEquals("ERROR", assertThrows(NewsProvider.Failure.class,
            () -> redirected.fetch(req("FED_RSS", "", "", null, null, false))).status());
        assertEquals("", OfficialNewsProvider.articleUrl("javascript:alert(1)", URI.create("https://example.org")));
    }

    @Test void atomUsesAlternateLinksAndPreservesFeedTime() {
        var p = provider("""
            <feed xmlns="http://www.w3.org/2005/Atom" xml:lang="en">
              <entry><title>Policy</title><link rel="self" href="https://example.org/no"/>
              <link rel="alternate" href="https://example.org/yes"/><published>2026-12-10T15:12:00Z</published></entry>
            </feed>
            """);
        var art = p.fetch(req("FED_RSS", "", "", null, null, false)).articles().getFirst();
        assertEquals("https://example.org/yes", art.url());
        assertEquals(Instant.parse("2026-12-10T15:12:00Z"), art.publishedAt());
    }

    @Test void xUsesOneOfficialCallAndDoesNotExposeTextThroughThePersistentArticleContract() {
        var p = new OfficialNewsProvider("", (uri, bearer, accept) -> {
            assertEquals("api.x.com", uri.getHost());
            assertEquals("/2/users/111/tweets", uri.getPath());
            assertEquals("bearer-for-tests", bearer);
            return response(200, """
                {"meta":{"result_count":2},"data":[
                  {"id":"12","text":"gold content should not be stored","created_at":"2026-12-02T00:00:00Z","lang":"en"},
                  {"id":"13","text":"other asset","created_at":"2026-12-03T00:00:00Z","lang":"en"}
                ]}
                """, Map.of());
        });
        var batch = p.fetch(new NewsProvider.Request("X", "", "111", "bearer-for-tests", null, false,
            CUTOFF, List.of("GOLD"), List.of()));
        assertEquals(1, batch.articles().size());
        assertEquals("X 博主新帖", batch.articles().getFirst().title());
        assertEquals("https://x.com/i/web/status/12", batch.articles().getFirst().url());
        assertNull(batch.cursor());
    }

    @Test void telegramDropsWrongChatPrivateForwardedProtectedAndPreauthorizationUpdates() {
        var p = provider("""
            {"ok":true,"result":[
            {"update_id":1,"channel_post":{"message_id":1,"date":1760000000,"chat":{"id":-10099,"type":"channel"},"text":"preauthorization"}},
            {"update_id":2,"message":{"message_id":2,"date":1796340000,"chat":{"id":-133,"type":"group"},"text":"other chat"}},
            {"update_id":3,"message":{"message_id":3,"date":1796340000,"chat":{"id":-10099,"type":"private"},"text":"private type"}},
            {"update_id":4,"message":{"message_id":4,"date":1796340000,"chat":{"id":-10099,"type":"supergroup"},"forward_origin":{},"text":"forward"}},
            {"update_id":5,"channel_post":{"message_id":5,"date":1796340000,"chat":{"id":-10099,"type":"channel"},"has_protected_content":true,"text":"protected"}},
            {"update_id":6,"edited_channel_post":{"message_id":6,"date":1796340000,"chat":{"id":-10099,"type":"channel"},"text":"approved"}},
            {"update_id":7,"message":{"message_id":7,"date":1796340000,"chat":{"id":-10099,"type":"group"},"forward_from_chat":{},"text":"old-format forward"}},
            {"update_id":8,"message":{"message_id":8,"date":1796340000,"chat":{"id":-10099,"type":"supergroup"},"is_automatic_forward":true,"text":"automatic forward"}}
            ]}
            """);
        var batch = p.fetch(req("TELEGRAM", "", "-10099", "12345:only-fixture-not-a-secret", "1", false));
        assertEquals("9", batch.cursor());
        assertEquals(1, batch.articles().size());
        assertEquals("approved", batch.articles().getFirst().title());
        assertNull(batch.articles().getFirst().url());
    }

    @Test void telegramProbeDoesNotConsumeUpdatesAndRateLimitRetainsDelay() {
        var p = new OfficialNewsProvider("", (uri, bearer, accept) -> {
            assertTrue(uri.getPath().endsWith("/getMe"));
            return response(429, "", Map.of("Retry-After", List.of("125")));
        });
        var e = assertThrows(NewsProvider.Failure.class,
            () -> p.fetch(req("TELEGRAM", "", "-10099", "12345:only-fixture-not-a-secret", null, true)));
        assertEquals("RATE_LIMITED", e.status());
        assertEquals(Duration.ofSeconds(125), e.retryAfter());
        assertFalse(e.getMessage().contains("fixture"));
    }

    @Test void goldMarketQuoteUsesOutcomeLabelsAndExactMarketSlug() {
        var p = new OfficialNewsProvider("", (uri, bearer, accept) -> {
            assertEquals("https://gamma-api.polymarket.com/markets/slug/xauusd-up-or-down", uri.toString());
            assertTrue(bearer.isEmpty());
            return response(200, """
                {"slug":"xauusd-up-or-down","question":"Gold (XAUUSD) Up or Down?",
                 "active":true,"closed":false,"acceptingOrders":true,
                 "outcomes":["Down","Up"],"outcomePrices":["0.47","0.53"],
                 "endDate":"2026-12-31T21:00:00Z","updatedAt":"2026-12-18T11:05:00Z"}
                """, Map.of());
        });
        var r = p.fetch(req("POLYMARKET", "", "xauusd-up-or-down", null, null, false)).articles().getFirst();
        assertEquals(0.53, r.market().up());
        assertEquals(0.47, r.market().down());
        assertEquals("OPEN", r.market().state());
        assertEquals(Instant.parse("2026-12-31T21:00:00Z"), r.market().deadline());
        assertEquals("https://polymarket.com/event/xauusd-up-or-down", r.url());
        assertNull(r.publishedAt());
    }

    @Test void deniesNonGoldWrongSlugAmbiguousOutcomesAndClosedHasNoLiveQuote() {
        String sample = """
            {"slug":"gold-example","question":"Gold Up or Down?","active":true,"closed":true,"acceptingOrders":true,
             "outcomes":["Up","Down"],"outcomePrices":["0.6","0.4"]}
            """;
        var r = req("POLYMARKET", "", "gold-example", null, null, false);
        var closed = provider(sample).fetch(r).articles().getFirst();
        assertEquals("CLOSED", closed.market().state());
        assertNull(closed.market().up());
        assertNull(closed.market().down());
        for (String wrong : List.of(sample.replace("Gold Up", "Bitcoin Up"),
                sample.replace("gold-example","other"), sample.replace("Down", "Yes"))) {
            assertEquals("INVALID_SOURCE", assertThrows(NewsProvider.Failure.class, () -> provider(wrong).fetch(r)).status());
        }
    }

    @Test void kalshiPreservesThresholdAndRequiresIndependentValidBidAndAsk() {
        String body = """
            {"market":{"ticker":"GOLD-EXAMPLE-3700","market_type":"binary","title":"Gold price tomorrow?",
              "yes_sub_title":"Above $3,700","status":"active","close_time":"2026-12-31T21:00:00Z",
              "updated_time":"2026-12-18T11:05:00Z",
              "yes_bid_dollars":"0.51","yes_ask_dollars":"0.55","no_bid_dollars":"0.45","no_ask_dollars":"0.49"}}
            """;
        var request = req("KALSHI", "", "GOLD-EXAMPLE-3700", "", null, false);
        var result = new OfficialNewsProvider("", (uri, bearer, accept) -> {
            assertEquals("https://external-api.kalshi.com/trade-api/v2/markets/GOLD-EXAMPLE-3700", uri.toString());
            assertTrue(bearer.isEmpty());
            return response(200, body, Map.of());
        }).fetch(request).articles().getFirst();
        assertTrue(result.title().contains("Above $3,700"));
        assertEquals("Yes", result.market().labelA());
        assertEquals("No", result.market().labelB());
        assertEquals("BID_ASK_MIDPOINT", result.market().quoteType());
        assertEquals(0.53, result.market().up(), 0.00001);
        assertEquals(0.47, result.market().down(), 0.00001);
        var thin = provider(body.replace("0.51", "0")).fetch(request).articles().getFirst().market();
        assertNull(thin.up());
        assertNull(thin.down());
        assertThrows(NewsProvider.Failure.class,
            () -> provider(body.replace("Gold price", "Silver price")).fetch(request));
    }

    @Test void bodySubscriberAbortsAfterHardByteLimit() {
        var body = new OfficialNewsProvider.LimitedBody();
        var cancelled = new AtomicBoolean();
        body.onSubscribe(new Flow.Subscription() {
            public void request(long n) { }
            public void cancel() { cancelled.set(true); }
        });
        body.onNext(List.of(ByteBuffer.allocate(OfficialNewsProvider.MAX_BYTES + 1)));
        assertTrue(cancelled.get());
        assertTrue(body.getBody().toCompletableFuture().isCompletedExceptionally());
    }
}
