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
            var flyway = Flyway.configure().dataSource(data).defaultSchema(schema).locations("classpath:db/migration")
                    .baselineOnMigrate(true).baselineVersion("1").load();
            flyway.migrate();
            assertEquals("5", flyway.info().current().getVersion().getVersion());
            Instant now = Instant.now();
            List<NewsProvider.Request> requests = new ArrayList<>();
            NewsProvider fake = new NewsProvider() {
                @Override public boolean supports(String kind) { return true; }
                @Override public Batch fetch(Request request) {
                    requests.add(request);
                    return switch (request.kind()) {
                        case "X" -> throw new Failure("ERROR");
                        case "TELEGRAM" -> new Batch(List.of(new Article("1", "private", "https://t.me/c/4/2",
                                request.notBefore().plusSeconds(1), "SOCIAL", "en")), "2");
                        case "POLYMARKET" -> new Batch(List.of(new Article("4", "Gold Up/Down", "https://polymarket.com/event/gold-up-down",
                                null, "PREDICTION", "en", new MarketQuote(.42, .58, now.plusSeconds(1200), now, "OPEN"))), "");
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
            assertEquals(2, feed(fourth, true).items().size());
            assertEquals(1, feed(fourth, false).items().size());
            fourth.save("market", input("POLYMARKET", "gold-up-down", "", 0, 0, 0));
            assertEquals("OK", fourth.run("market", false).status());
            assertEquals(1, feed(fourth, false).predictions().size());
            assertEquals(.42d, feed(fourth, true).predictions().getFirst().market().up());
            assertEquals(2, feed(fourth, true).items().size());
            fourth.remove("tg-one", 1);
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
