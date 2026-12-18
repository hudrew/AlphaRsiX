package com.quant.alpharsix.server.service;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionOperations;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/** Ordinary control-plane PostgreSQL only; no research database tables or flat-file fallbacks. */
final class NewsStore {
    record Config(String id, String name, String kind, String endpoint, String account, boolean enabled,
                  int intervalSeconds, List<String> includeKeywords, List<String> excludeKeywords,
                  int dailyLimit, int monthlyLimit, int retentionDays,
                  String authorizationRef, String credentialRef, String telegramIdentity) {}
    record Source(Config config, long version, Instant authorizedSince, String cursor, String status,
                  Instant lastSuccess, Instant lastAttempt, Instant nextAttempt, Instant blockedUntil,
                  String leaseId, Instant leaseUntil) {}
    record Item(String id, String sourceId, String sourceName, String kind, String title, String url,
                Instant publishedAt, Instant receivedAt, String category, String language, NewsProvider.MarketQuote market,
                String sourceStatus, Instant sourceLastSuccess, int sourceIntervalSeconds) {}
    record Article(String key, String urlKey, String title, String url, Instant published, String category, String language, NewsProvider.MarketQuote market) {}

    private static final RowMapper<Source> SOURCE = (r, i) -> new Source(
            new Config(r.getString("id"), r.getString("name"), r.getString("kind"),
                    r.getString("endpoint"), r.getString("account"), r.getBoolean("enabled"),
                    r.getInt("interval_seconds"), words(r.getString("include_keywords")),
                    words(r.getString("exclude_keywords")), r.getInt("daily_limit"), r.getInt("monthly_limit"),
                    r.getInt("retention_days"), r.getString("authorization_ref"), r.getString("credential_ref"),
                    r.getString("telegram_identity")),
            r.getLong("version"), instant(r, "authorized_since"), r.getString("cursor_value"),
            r.getString("status"), instant(r, "last_success_at"), instant(r, "last_attempt_at"),
            instant(r, "next_attempt_at"), instant(r, "blocked_until"), r.getString("lease_id"),
            instant(r, "lease_until"));

    private final JdbcClient jdbc;
    private final TransactionOperations tx;

    NewsStore(JdbcClient jdbc, TransactionOperations tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    <T> T transaction(Supplier<T> action) {
        return tx.execute(status -> action.get());
    }

    List<Source> list() {
        return jdbc.sql("SELECT * FROM t_news_source ORDER BY name, id").query(SOURCE).list();
    }

    Optional<Source> find(String id, boolean lock) {
        return jdbc.sql("SELECT * FROM t_news_source WHERE id=:id" + (lock ? " FOR UPDATE" : ""))
                .param("id", id).query(SOURCE).optional();
    }

    int insert(Config c) {
        return configParams(jdbc.sql("""
                INSERT INTO t_news_source (id,name,kind,endpoint,account,enabled,interval_seconds,
                    include_keywords,exclude_keywords,daily_limit,monthly_limit,retention_days,
                    authorization_ref,credential_ref,telegram_identity)
                VALUES (:id,:name,:kind,:endpoint,:account,:enabled,:interval,:includes,:excludes,
                    :daily,:monthly,:retention,:approval,:credential,:tg) ON CONFLICT (id) DO NOTHING
                """), c).update();
    }

    void update(Config c, boolean reset) {
        configParams(jdbc.sql("""
                UPDATE t_news_source SET name=:name,kind=:kind,endpoint=:endpoint,account=:account,
                    enabled=:enabled,interval_seconds=:interval,include_keywords=:includes,exclude_keywords=:excludes,
                    daily_limit=:daily,monthly_limit=:monthly,retention_days=:retention,
                    authorization_ref=:approval,credential_ref=:credential,telegram_identity=:tg,version=version+1,
                    authorized_since=CASE WHEN :reset THEN now() ELSE authorized_since END,
                    cursor_value=CASE WHEN :reset THEN '' ELSE cursor_value END,
                    last_success_at=CASE WHEN :reset THEN NULL ELSE last_success_at END,
                    status='NOT_CHECKED',next_attempt_at=now()
                WHERE id=:id
                """), c).param("reset", reset).update();
        if (reset || !c.enabled()) {
            jdbc.sql("DELETE FROM t_news_item WHERE source_id=:id").param("id", c.id()).update();
        } else {
            jdbc.sql("""
                    UPDATE t_news_item SET expires_at=LEAST(expires_at, received_at + make_interval(days => :retention))
                    WHERE source_id=:id
                    """).param("id", c.id()).param("retention", c.retentionDays()).update();
        }
    }

    int remove(String id, long version) {
        return jdbc.sql("DELETE FROM t_news_source WHERE id=:id AND version=:version")
                .param("id", id).param("version", version).update();
    }

    List<String> due(Instant now) {
        return jdbc.sql("""
                SELECT id FROM t_news_source WHERE enabled AND next_attempt_at <= :now
                  AND (lease_until IS NULL OR lease_until <= :now)
                  AND (blocked_until IS NULL OR blocked_until <= :now)
                  AND status NOT IN ('AUTH_REQUIRED','UNSUPPORTED','INVALID_SOURCE')
                ORDER BY next_attempt_at,id LIMIT 32
                """).param("now", offset(now)).query(String.class).list();
    }

    void audit(String id, String action, Long version, String status) {
        jdbc.sql("""
                INSERT INTO t_news_audit (source_id,action,config_version,outcome)
                VALUES (:id,:action,:version,:status)
                """).param("id", id).param("action", action).param("version", version).param("status", status).update();
    }

    void prune() {
        jdbc.sql("DELETE FROM t_news_item WHERE expires_at <= now()").update();
        jdbc.sql("DELETE FROM t_news_audit WHERE recorded_at <= now() - interval '180 days'").update();
        jdbc.sql("DELETE FROM t_news_request_budget WHERE usage_day < (now() AT TIME ZONE 'UTC')::date - 90").update();
    }

    /** Called inside the source-lock transaction; the budget row also serializes competing sources. */
    boolean reserve(String id, LocalDate day, LocalDate month, int dailyLimit, int monthlyLimit) {
        jdbc.sql("""
                INSERT INTO t_news_request_budget (identity,usage_day,day_count,usage_month,month_count)
                VALUES (:id,:day,0,:month,0) ON CONFLICT DO NOTHING
                """).param("id", id).param("day", day).param("month", month).update();
        return jdbc.sql("""
                UPDATE t_news_request_budget
                   SET day_count = CASE WHEN usage_day < :day THEN 1 ELSE day_count+1 END,
                       month_count = CASE WHEN usage_month < :month THEN 1 ELSE month_count+1 END,
                       usage_day=:day, usage_month=:month
                 WHERE identity=:id AND usage_day <= :day AND usage_month <= :month
                   AND (usage_day < :day OR day_count < :daily)
                   AND (usage_month < :month OR month_count < :monthly)
                """).param("id", id).param("day", day).param("month", month)
                .param("daily", dailyLimit).param("monthly", monthlyLimit).update() == 1;
    }

    void lease(String id, String lease, Instant now, Instant deadline) {
        jdbc.sql("""
                UPDATE t_news_source SET lease_id=:lease,lease_until=:deadline,last_attempt_at=:now WHERE id=:id
                """).param("id", id).param("lease", lease).param("now", offset(now))
                .param("deadline", offset(deadline)).update();
    }

    void clearLease(String id, String lease) {
        jdbc.sql("UPDATE t_news_source SET lease_id=NULL,lease_until=NULL WHERE id=:id AND lease_id=:lease")
                .param("id", id).param("lease", lease).update();
    }

    void state(String id, String state, Instant next, Instant blocked) {
        jdbc.sql("UPDATE t_news_source SET status=:state,next_attempt_at=:next,blocked_until=:blocked WHERE id=:id")
                .param("id", id).param("state", state).param("next", offset(next))
                .param("blocked", offset(blocked)).update();
    }

    void finish(Source source, String lease, String status, Instant next, Instant blocked,
                Instant success, String cursor, List<Article> articles) {
        String id = source.config().id();
        if ("AUTH_REQUIRED".equals(status) && ("X".equals(source.config().kind()) || "TELEGRAM".equals(source.config().kind()))) {
            jdbc.sql("DELETE FROM t_news_item WHERE source_id=:id").param("id", id).update();
        }
        if (success != null) {
            boolean prediction = List.of("POLYMARKET", "KALSHI").contains(source.config().kind());
            if (prediction) {
                // Atomically replace the one latest market snapshot. It is not a historical price stream,
                // so renewed successful reads refresh its receipt time/TTL without extending social retention.
                jdbc.sql("DELETE FROM t_news_item WHERE source_id=:id").param("id", id).update();
            } else if ("X".equals(source.config().kind())) {
                // Link-only rolling snapshot: remove entries no longer returned, preserving original retention.
                if (articles.isEmpty()) {
                    jdbc.sql("DELETE FROM t_news_item WHERE source_id=:id").param("id", id).update();
                } else {
                    jdbc.sql("DELETE FROM t_news_item WHERE source_id=:id AND external_key NOT IN (:keys)")
                            .param("id", id).param("keys", articles.stream().map(Article::key).distinct().toList()).update();
                }
            }
            Instant expiry = success.plusSeconds(source.config().retentionDays() * 86_400L);
            for (Article a : articles) {
                NewsProvider.MarketQuote market = a.market();
                marketParams(jdbc.sql("""
                        INSERT INTO t_news_item (source_id,external_key,url_key,title,original_url,
                            published_at,received_at,expires_at,category,language,
                            market_up,market_down,market_deadline,market_updated_at,market_state,market_label_a,market_label_b,market_quote_type)
                        VALUES (:source,:key,:urlKey,:title,:url,:published,:received,:expires,:category,:language,
                            :up,:down,:deadline,:updated,:state,:labelA,:labelB,:quoteType)
                        ON CONFLICT DO NOTHING
                        """).param("source", id).param("key", a.key()).param("urlKey", a.urlKey())
                        .param("title", a.title()).param("url", a.url()).param("published", offset(a.published()))
                        .param("received", offset(success)).param("expires", offset(expiry))
                        .param("category", a.category()).param("language", a.language()), market).update();
                // Provider revisions update the presented fields but do not prolong retention.
                marketParams(jdbc.sql("""
                        UPDATE t_news_item SET title=:title,original_url=:url,category=:category,language=:language,
                            market_up=:up,market_down=:down,market_deadline=:deadline,market_updated_at=:updated,market_state=:state,
                            market_label_a=:labelA,market_label_b=:labelB,market_quote_type=:quoteType
                        WHERE source_id=:source AND external_key=:key AND url_key=:urlKey
                        """).param("source", id).param("key", a.key()).param("urlKey", a.urlKey())
                        .param("title", a.title()).param("url", a.url()).param("category", a.category()).param("language", a.language()),
                        market).update();
            }
        }
        jdbc.sql("""
                UPDATE t_news_source SET status=:status,next_attempt_at=:next,blocked_until=:blocked,
                    last_success_at=COALESCE(:success,last_success_at),
                    cursor_value=COALESCE(:cursor,cursor_value),lease_id=NULL,lease_until=NULL
                 WHERE id=:id AND lease_id=:lease
                """).param("status", status).param("next", offset(next)).param("blocked", offset(blocked))
                .param("success", offset(success)).param("cursor", cursor).param("id", id).param("lease", lease).update();
    }

    List<Item> items(boolean admin, boolean social, String q, String kind, String source, String category,
                     String language, Instant after, Instant before, int limit, boolean predictions) {
        return items(admin, social, q, kind, source, category, language, after, before, limit, predictions,
                java.util.Set.of(), null);
    }

    List<Item> items(boolean admin, boolean social, String q, String kind, String source, String category,
                     String language, Instant after, Instant before, int limit, boolean predictions,
                     java.util.Set<String> hiddenSources, NewsPageCursor position) {
        return jdbc.sql("""
                SELECT i.*,s.name,s.kind,s.status AS source_status,s.last_success_at AS source_last_success,
                    s.interval_seconds AS source_interval_seconds
                FROM t_news_item i JOIN t_news_source s ON s.id=i.source_id
                WHERE s.enabled AND i.expires_at > now()
                  AND (:predictions = (s.kind IN ('POLYMARKET','KALSHI')))
                  AND (:admin OR s.kind <> 'TELEGRAM')
                  AND (:social OR s.kind NOT IN ('X','TELEGRAM'))
                   AND i.source_id NOT IN (:hidden)
                   AND (s.kind NOT IN ('X','TELEGRAM') OR s.status <> 'AUTH_REQUIRED')
                  AND (:q = '' OR NOT EXISTS (
                          SELECT 1 FROM regexp_split_to_table(lower(:q), '[[:space:]]+') AS terms(term)
                          WHERE term <> '' AND position(term in lower(i.title || ' ' || s.name || ' ' || i.category)) = 0
                       ))
                  AND (:kind = '' OR s.kind = :kind)
                  AND (:source = '' OR i.source_id = :source)
                  AND (:category = '' OR upper(i.category) = :category)
                  AND (:language = '' OR lower(i.language) = :language)
                  AND COALESCE(i.published_at,i.received_at) >= :after
                  AND COALESCE(i.published_at,i.received_at) < :before
                   AND (:firstPage OR COALESCE(i.published_at,i.received_at) < :cursorTime
                        OR (COALESCE(i.published_at,i.received_at) = :cursorTime
                            AND (i.source_id, i.external_key) > (:cursorSource, :cursorKey)))
                ORDER BY COALESCE(i.published_at,i.received_at) DESC, i.source_id, i.external_key
                LIMIT :limit
                """).param("admin", admin).param("predictions", predictions).param("social", social).param("q", q).param("kind", kind)
                .param("source", source).param("category", category).param("language", language)
                .param("after", offset(after)).param("before", offset(before)).param("limit", limit)
                .param("hidden", hiddenSources.isEmpty() ? java.util.List.of("") : hiddenSources.stream().sorted().toList())
                .param("firstPage", position == null).param("cursorTime", offset(position == null ? after : position.time()))
                .param("cursorSource", position == null ? "" : position.sourceId())
                .param("cursorKey", position == null ? "" : position.externalKey())
                .query((r, i) -> new Item(r.getString("source_id") + ":" + r.getString("external_key"),
                        r.getString("source_id"), r.getString("name"), r.getString("kind"),
                        r.getString("title"), r.getString("original_url"), instant(r, "published_at"),
                        instant(r, "received_at"), r.getString("category"), r.getString("language"),
                        market(r),r.getString("source_status"),instant(r, "source_last_success"),
                        r.getInt("source_interval_seconds"))).list();
    }

    private static JdbcClient.StatementSpec marketParams(JdbcClient.StatementSpec s, NewsProvider.MarketQuote m) {
        return s.param("up", m == null ? null : m.up()).param("down", m == null ? null : m.down())
                .param("deadline", m == null ? null : offset(m.deadline())).param("updated", m == null ? null : offset(m.updatedAt()))
                .param("state", m == null ? null : m.state()).param("labelA", m == null ? null : m.labelA())
                .param("labelB", m == null ? null : m.labelB()).param("quoteType", m == null ? null : m.quoteType());
    }

    private static NewsProvider.MarketQuote market(ResultSet r) throws SQLException {
        String state = r.getString("market_state");
        if (state == null) return null;
        double up = r.getDouble("market_up");
        Double u = r.wasNull() ? null : up;
        double down = r.getDouble("market_down");
        Double d = r.wasNull() ? null : down;
        return new NewsProvider.MarketQuote(u, d, instant(r, "market_deadline"), instant(r, "market_updated_at"), state,
                r.getString("market_label_a"), r.getString("market_label_b"), r.getString("market_quote_type"));
    }

    private static JdbcClient.StatementSpec configParams(JdbcClient.StatementSpec s, Config c) {
        return s.param("id", c.id()).param("name", c.name()).param("kind", c.kind()).param("endpoint", c.endpoint())
                .param("account", c.account()).param("enabled", c.enabled()).param("interval", c.intervalSeconds())
                .param("includes", String.join("\n", c.includeKeywords())).param("excludes", String.join("\n", c.excludeKeywords()))
                .param("daily", c.dailyLimit()).param("monthly", c.monthlyLimit()).param("retention", c.retentionDays())
                .param("approval", c.authorizationRef()).param("credential", c.credentialRef()).param("tg", c.telegramIdentity());
    }

    private static List<String> words(String s) {
        return s.isBlank() ? List.of() : s.lines().toList();
    }

    private static OffsetDateTime offset(Instant i) {
        return i == null ? null : i.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet r, String name) throws SQLException {
        OffsetDateTime v = r.getObject(name, OffsetDateTime.class);
        return v == null ? null : v.toInstant();
    }
}
