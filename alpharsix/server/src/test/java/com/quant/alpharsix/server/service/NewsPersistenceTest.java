package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Optional real PostgreSQL exercise. Creates one random schema; never makes a provider request. */
class NewsPersistenceTest {
    @Test
    void migratesRestartsReplaysAndEnforcesBudgetAndViewerIsolation() throws Exception {
        String url = System.getenv("ALPHARSIX_NEWS_TEST_JDBC_URL");
        assumeTrue(url != null && url.startsWith("jdbc:postgresql:"),
                "Set ALPHARSIX_NEWS_TEST_JDBC_URL to run against an isolated PostgreSQL database");
        String user = Objects.toString(System.getenv("ALPHARSIX_NEWS_TEST_JDBC_USER"), "postgres");
        String password = Objects.toString(System.getenv("ALPHARSIX_NEWS_TEST_JDBC_PASSWORD"), "");
        String schema = "news_test_" + UUID.randomUUID().toString().replace("-", "");
        var base = new DriverManagerDataSource(url, user, password);
        try (var conn = base.getConnection(); var stmt = conn.createStatement()) {
            stmt.execute("CREATE SCHEMA " + schema);
        }
        var data = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema, user, password);
        try {
            try (var conn = data.getConnection()) {
                ScriptUtils.executeSqlScript(conn, new ClassPathResource("db/schema.sql"));
            }
            Flyway.configure().dataSource(data).defaultSchema(schema).locations("classpath:db/migration")
                    .baselineOnMigrate(true).baselineVersion("1").target("5").load().migrate();
            var jdbc = JdbcClient.create(data);
            jdbc.sql("""
                    INSERT INTO t_news_source(id,name,kind,interval_seconds,retention_days)
                    VALUES ('already-public','old Telegram','TELEGRAM',300,1)
                    """).update();
            String legacyKey = NewsService.hash("5");
            jdbc.sql("""
                    INSERT INTO t_news_item (source_id,external_key,url_key,title,original_url,
                        published_at,received_at,expires_at,category,language)
                    VALUES ('already-public',:key,:oldKey,'old article','https://t.me/public_chat/5',
                        now(),now(),now()+interval '1 day','SOCIAL','en')
                    """).param("key", legacyKey).param("oldKey", NewsService.hash("https://t.me/public_chat/5")).update();
            var flyway = Flyway.configure().dataSource(data).defaultSchema(schema).locations("classpath:db/migration")
                    .baselineOnMigrate(true).baselineVersion("1").load();
            flyway.migrate();
            assertEquals(FlywayMigrationVersions.latestVersion(), flyway.info().current().getVersion().getVersion());
            assertEquals(NewsService.hash("telegram:url-key:v1:" + legacyKey),
                    jdbc.sql("SELECT url_key FROM t_news_item WHERE source_id='already-public'").query(String.class).single());
            jdbc.sql("DELETE FROM t_news_source WHERE id='already-public'").update();
            Instant now = Instant.now();
            List<NewsProvider.Request> requests = new ArrayList<>();
            AtomicReference<String> marketFailure = new AtomicReference<>();
            AtomicReference<Instant> marketUpdated = new AtomicReference<>(now);
            AtomicReference<Instant> oldAuthorizedSince = new AtomicReference<>();
            NewsProvider fake = new NewsProvider() {
                @Override public boolean supports(String kind) { return true; }
                @Override public Batch fetch(Request request) {
                    requests.add(request);
                    return switch (request.kind()) {
                        case "X" -> throw new Failure("ERROR");
                        case "TELEGRAM" -> {
                            Instant before = oldAuthorizedSince.updateAndGet(x -> x == null ? request.notBefore() : x);
                            yield new Batch(List.of(
                                    new Article("1", "first private", null, before, "SOCIAL", "en"),
                                    new Article("2", "second private", null, before, "SOCIAL", "en"),
                                    new Article("3", "prior unauthorized", null, before.minusSeconds(1), "SOCIAL", "en")), "4");
                        }
                        case "POLYMARKET" -> {
                            if (!request.probe() && marketFailure.get() != null) throw new Failure(marketFailure.get());
                            yield new Batch(List.of(new Article("4", "Gold Up/Down", "https://polymarket.com/event/gold-up-down",
                                    now.minusSeconds(86_401), "PREDICTION", "en",
                                    new MarketQuote(.42, .58, now.plusSeconds(3 * 86_400), marketUpdated.get(), "OPEN"))), "");
                        }
                        default -> new Batch(List.of(new Article("fed-1", "Fed release", "https://federalreserve.gov/new",
                                now, "OFFICIAL", "en")), "next");
                    };
                }
            };
            Function<String, String> env = ref -> ref.equals("ALPHARSIX_NEWS_CREDENTIAL_TEST") ? "one-strong-test-token" : "";
            var first = service(data, fake, now.plusSeconds(2), env);
            assertTrue(first.sources().stream().anyMatch(s -> s.kind().equals("CN_NBS_RSS") && !s.enabled()));
            var fed = first.save("fed", input("FED_RSS", "", "", 0, 0, 1));
            assertTrue(fed.enabled());
            assertEquals(2L, fed.version());
            assertEquals(ErrorCode.CONFLICT, assertThrows(BizException.class,
                    () -> first.save("fed", input("FED_RSS", "", "", 0, 0, 1))).errorCode());
            assertEquals("TEST_OK", first.run("fed", true).status());
            assertTrue(feed(first, true).items().isEmpty());
            assertEquals("COOLDOWN", first.run("fed", false).status());
            var second = service(data, fake, now.plusSeconds(20), env);
            assertEquals(2, second.sources().stream().filter(s -> s.id().equals("fed")).findFirst().orElseThrow().version());
            assertEquals("OK", second.run("fed", false).status());
            var third = service(data, fake, now.plusSeconds(40), env);
            assertEquals("OK", third.run("fed", false).status());
            assertEquals("next", requests.getLast().cursor());
            assertEquals(1, feed(third, true).items().size());
            assertEquals(1, feed(third, false).items().size());
            third.save("x-source", input("X", "100", "ALPHARSIX_NEWS_CREDENTIAL_TEST", 1, 1, 0));
            assertEquals("ERROR", third.run("x-source", true).status());
            var fourth = service(data, fake, now.plusSeconds(60), env);
            int outbound = requests.size();
            assertEquals("BUDGET_LIMIT", fourth.run("x-source", false).status());
            assertEquals(outbound, requests.size());
            fourth.save("tg-one", input("TELEGRAM", "-1001", "ALPHARSIX_NEWS_CREDENTIAL_TEST", 0, 0, 0));
            assertThrows(BizException.class,
                    () -> fourth.save("tg-two", input("TELEGRAM", "-1002", "ALPHARSIX_NEWS_CREDENTIAL_TEST", 0, 0, 0)));
            assertEquals("OK", fourth.run("tg-one", false).status());
            var privateItems = feed(fourth, true).items().stream().filter(i -> i.kind().equals("TELEGRAM")).toList();
            assertEquals(2, privateItems.size());
            assertTrue(privateItems.stream().allMatch(i -> i.url() == null));
            assertNotEquals(privateItems.getFirst().id(), privateItems.getLast().id());
            assertEquals(1, feed(fourth, false).items().size());
            var fifth = service(data, fake, now.plusSeconds(80), env);
            assertEquals("OK", fifth.run("tg-one", false).status());
            assertEquals("4", requests.getLast().cursor());
            assertEquals(3, feed(fifth, true).items().size());
            var changeAuth = new NewsService.SourceInput("Telegram", "TELEGRAM", "", "-1001", true, 60, List.of(), List.of(),
                    0, 0, 1, "new-review-ref", "ALPHARSIX_NEWS_CREDENTIAL_TEST", 1);
            fifth.save("tg-one", changeAuth);
            assertEquals(1, feed(fifth, true).items().size());
            var later = service(data, fake, now.plusSeconds(100), env);
            assertEquals("NO_ITEMS", later.run("tg-one", false).status());
            assertEquals("", requests.getLast().cursor());
            assertTrue(requests.getLast().notBefore().isAfter(oldAuthorizedSince.get()));
            assertEquals(1, feed(later, true).items().size());
            fourth.save("market", input("POLYMARKET", "gold-up-down", "", 0, 0, 0));
            assertEquals("OK", fourth.run("market", false).status());
            assertEquals(1, feed(fourth, false).predictions().size());
            assertEquals(.42d, feed(fourth, true).predictions().getFirst().market().up());
            assertEquals(1, feed(fourth, true).items().size());
            assertEquals("FRESH", feed(fourth, true).predictions().getFirst().market().quoteState());
            var stale = service(data, fake, now.plusSeconds(241), env);
            assertEquals("STALE", feed(stale, false).predictions().getFirst().market().quoteState());
            assertNull(feed(stale, false).predictions().getFirst().market().up());
            marketFailure.set("AUTH_REQUIRED");
            assertEquals("AUTH_REQUIRED", later.run("market", false).status());
            var failed = feed(later, false).predictions().getFirst().market();
            assertEquals("OPEN", failed.state());
            assertEquals("UNAVAILABLE", failed.quoteState());
            assertNull(failed.up());
            var probe = service(data, fake, now.plusSeconds(120), env);
            assertEquals("TEST_OK", probe.run("market", true).status());
            assertNull(feed(probe, false).predictions().getFirst().market().up());
            marketFailure.set(null);
            Instant nextDay = now.plusSeconds(86_500);
            marketUpdated.set(nextDay);
            var afterOriginalExpiry = service(data, fake, nextDay, env);
            assertEquals("OK", afterOriginalExpiry.run("market", false).status());
            var renewed = feed(afterOriginalExpiry, false).predictions().getFirst();
            assertEquals("FRESH", renewed.market().quoteState());
            assertEquals(nextDay.getEpochSecond(), renewed.receivedAt().getEpochSecond());
            assertEquals(1, jdbc.sql("SELECT count(*) FROM t_news_item WHERE source_id='market'").query(Integer.class).single());
            var farExpiry = jdbc.sql("SELECT expires_at FROM t_news_item WHERE source_id='market'")
                    .query((rs, i) -> rs.getObject(1, java.time.OffsetDateTime.class).toInstant()).single();
            assertEquals(nextDay.plusSeconds(86_400).getEpochSecond(), farExpiry.getEpochSecond());
            fourth.remove("tg-one", 2);
            assertEquals(1, feed(fourth, true).items().size());
        } finally {
            try (var conn = base.getConnection(); var stmt = conn.createStatement()) {
                stmt.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    private static NewsService service(DriverManagerDataSource ds, NewsProvider fake, Instant now, Function<String, String> env) {
        return new NewsService(new NewsStore(JdbcClient.create(ds), new TransactionTemplate(new DataSourceTransactionManager(ds))),
                List.of(fake), false, true, Clock.fixed(now, ZoneOffset.UTC), env);
    }

    private static NewsService.Feed feed(NewsService service, boolean admin) {
        return service.feed(admin, "", "", "", "", "", "", "", 10);
    }

    private static NewsService.SourceInput input(String kind, String account, String credential, int day, int month, long version) {
        return new NewsService.SourceInput(kind, kind, "", account, true, 60, List.of(), List.of(), day, month, null,
                credential.isBlank() ? "" : "approval-ref", credential, version);
    }
}
