package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class NewsPaginationPersistenceTest {
    @Test
    void filtersAcrossDatabaseBeforeLimitingAndResumesSameTimestampWithoutDuplicates() throws Exception {
        String url = System.getenv("ALPHARSIX_NEWS_TEST_JDBC_URL");
        assumeTrue(url != null && url.startsWith("jdbc:postgresql:"), "isolated PostgreSQL required");
        String user = Objects.toString(System.getenv("ALPHARSIX_NEWS_TEST_JDBC_USER"), "postgres");
        String pw = Objects.toString(System.getenv("ALPHARSIX_NEWS_TEST_JDBC_PASSWORD"), "");
        String schema = "page_test_" + UUID.randomUUID().toString().replace("-", "");
        var base = new DriverManagerDataSource(url, user, pw);
        try (var con = base.getConnection(); var sql = con.createStatement()) { sql.execute("CREATE SCHEMA " + schema); }
        var ds = new DriverManagerDataSource(url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema, user, pw);
        try {
            try (var con = ds.getConnection()) { ScriptUtils.executeSqlScript(con, new ClassPathResource("db/schema.sql")); }
            Flyway.configure().dataSource(ds).defaultSchema(schema).locations("classpath:db/migration")
                    .baselineOnMigrate(true).baselineVersion("1").load().migrate();
            var jdbc = JdbcClient.create(ds);
            jdbc.sql("UPDATE t_news_source SET enabled=true WHERE id IN ('fed','bls')").update();
            var now = Instant.now();
            var older = now.minusSeconds(600);
            for (int i=1; i<=12; i++) seed(jdbc, "fed", i, "无关资讯", now.minusSeconds(i));
            seed(jdbc, "fed", 13, "美国 非农 就业数据", older);
            seed(jdbc, "fed", 14, "美国 就业数据 非农", older);
            seed(jdbc, "bls", 15, "非农 就业数据 修订", older);
            seed(jdbc, "fed", 16, "就业数据 预测", older);
            var service = new NewsService(new NewsStore(jdbc, new TransactionTemplate(new DataSourceTransactionManager(ds))),
                    List.of(), false, false, Clock.fixed(now, ZoneOffset.UTC), ignore -> "");

            var first = page(service, false, "非农 就业数据", "", "", 2);
            assertEquals(2, first.items().size());
            assertNotNull(first.nextCursor());
            assertEquals("bls", first.items().getFirst().sourceId());
            var second = page(service, false, "非农 就业数据", "", first.nextCursor(), 2);
            assertEquals(1, second.items().size());
            assertNull(second.nextCursor());
            List<String> seen = new ArrayList<>();
            first.items().forEach(i -> seen.add(i.id()));
            second.items().forEach(i -> seen.add(i.id()));
            assertEquals(3, seen.stream().distinct().count());
            assertEquals(2, page(service, false, "非农", "fed", "", 50).items().size());
            assertEquals(1, page(service, false, "劳工统计局 非农", "", "", 50).items().size());
            assertEquals(List.of(), service.feed(false, "非农", "", "", "OFFICIAL", "zh",
                    now.minusSeconds(100).toString(), "", 50, "").items());
            for (var changed : List.of("q", "source", "role", "size")) {
                BizException error = assertThrows(BizException.class, () -> page(service, changed.equals("role"),
                    changed.equals("q") ? "就业数据" : "非农 就业数据", changed.equals("source") ? "fed" : "",
                    first.nextCursor(), changed.equals("size") ? 3 : 2));
                assertEquals(ErrorCode.BAD_REQUEST, error.errorCode());
            }
        } finally {
            try (var con = base.getConnection(); var sql = con.createStatement()) { sql.execute("DROP SCHEMA " + schema + " CASCADE"); }
        }
    }

    private static NewsService.Feed page(NewsService service, boolean admin, String q, String source, String cursor, int size) {
        return service.feed(admin, q, "", source, "OFFICIAL", "zh", "", "", size, cursor);
    }

    private static void seed(JdbcClient db, String source, int n, String title, Instant at) {
        String key = "%064x".formatted(n);
        db.sql("""
                INSERT INTO t_news_item (source_id, external_key, url_key, title, original_url,
                    published_at, received_at, expires_at, category, language)
                VALUES (:source,:key,:key,:title,:url,:at,:at,:expiry,'OFFICIAL','zh')
                """).param("source", source).param("key", key).param("title",title)
                .param("url", "https://example.org/article/" + n).param("at", OffsetDateTime.ofInstant(at, ZoneOffset.UTC))
                .param("expiry", OffsetDateTime.ofInstant(at.plusSeconds(3600), ZoneOffset.UTC)).update();
    }
}
