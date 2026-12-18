package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionOperations;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Pattern;

@Service
public class NewsService {
    private static final Logger LOG = LoggerFactory.getLogger(NewsService.class);
    private static final Set<String> KINDS = Set.of("FED_RSS", "BLS_RSS", "CN_NBS_RSS", "RSS", "X", "TELEGRAM", "POLYMARKET", "KALSHI", "JIN10", "PAID", "LINK", "PREDICTION_LINK");
    private static final Set<String> LINK = Set.of("JIN10", "PAID", "LINK", "PREDICTION_LINK");
    private static final Set<String> PREDICTION = Set.of("POLYMARKET", "KALSHI");
    private static final Set<String> SOCIAL = Set.of("X", "TELEGRAM");
    private static final Set<String> PROVIDER_ERRORS = Set.of("AUTH_REQUIRED", "RATE_LIMITED", "ERROR", "UNSUPPORTED", "INVALID_SOURCE", "DATA_GAP");
    private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9_-]{0,47}");
    private static final Pattern SECRET = Pattern.compile("ALPHARSIX_NEWS_CREDENTIAL_[A-Z0-9_]{1,50}");
    private static final Pattern ACCOUNT = Pattern.compile("-?[1-9][0-9]{0,19}");
    private static final Pattern TICKER = Pattern.compile("[A-Z0-9]+(?:-[A-Z0-9]+)*");
    private static final Pattern SLUG = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");
    private static final Pattern META = Pattern.compile("[a-zA-Z0-9_-]{1,32}");
    private static final Pattern CONTROL = Pattern.compile("[\\p{Cc}\\p{Cf}]");
    private static final long MAX_MARKET_QUOTE_AGE_SECONDS = 900;
    private static final Instant FLOOR = Instant.parse("1970-01-01T00:00:00Z");
    private static final Instant CEILING = Instant.parse("9999-01-01T00:00:00Z");

    public record SourceInput(String name, String kind, String endpoint, String account, boolean enabled,
                              Integer intervalSeconds, List<String> includeKeywords, List<String> excludeKeywords,
                              Integer dailyLimit, Integer monthlyLimit, Integer retentionDays,
                              String authorizationRef, String credentialRef, long version) {}

    public record SourceView(String id, String name, String kind, String endpoint, String account, boolean enabled,
                             int intervalSeconds, List<String> includeKeywords, List<String> excludeKeywords,
                             int dailyLimit, int monthlyLimit, int retentionDays, String authorizationRef,
                             String credentialRef, boolean credentialConfigured, String status, String detail,
                             Instant lastSuccessAt, long version) {}

    public record Item(String id, String sourceId, String sourceName, String kind, String title, String url,
                       Instant publishedAt, Instant receivedAt, String category, String language) {}
    public record Link(String id, String name, String kind, String url) {}
    public record Prediction(String id, String sourceId, String sourceName, String kind, String title, String url,
                             Instant publishedAt, Instant receivedAt, NewsProvider.MarketQuote market) {}
    public record FeedStatus(String sourceId, String sourceName, String kind, String status, Instant lastSuccessAt) {}
    public record Feed(List<Item> items, List<Link> links, List<Prediction> predictions, List<FeedStatus> statuses, String nextCursor) {}
    public record Outcome(String status, String detail) {}

    private record Permit(NewsStore.Source source, NewsProvider provider, String secret, String lease, Outcome denied) {
        @Override public String toString() { return "NewsPermit"; }
    }

    private final NewsStore store;
    private final List<NewsProvider> providers;
    private final boolean automatic;
    private final boolean social;
    private final Clock clock;
    private final Function<String, String> environment;
    private final Set<String> queued = ConcurrentHashMap.newKeySet();
    private ScheduledExecutorService timer;
    private ThreadPoolExecutor workers;

    @Autowired
    public NewsService(ObjectProvider<JdbcClient> jdbc, ObjectProvider<TransactionOperations> tx,
                       List<NewsProvider> providers,
                       @Value("${alpharsix.news.sync-enabled:${ALPHARSIX_NEWS_SYNC_ENABLED:false}}") boolean automatic,
                       @Value("${alpharsix.news.social-enabled:${ALPHARSIX_NEWS_SOCIAL_ENABLED:false}}") boolean social,
                       @Value("${alpharsix.research.enabled:false}") boolean research) {
        this(store(research, jdbc, tx), providers, automatic, social, Clock.systemUTC(), System::getenv);
    }

    NewsService(NewsStore store, List<NewsProvider> providers, boolean automatic, boolean social,
                Clock clock, Function<String, String> environment) {
        this.store = store;
        this.providers = List.copyOf(providers);
        this.automatic = automatic;
        this.social = social;
        this.clock = clock;
        this.environment = environment;
    }

    private static NewsStore store(boolean research, ObjectProvider<JdbcClient> jdbc, ObjectProvider<TransactionOperations> tx) {
        if (research) return null;
        JdbcClient j = jdbc.getIfAvailable();
        TransactionOperations t = tx.getIfAvailable();
        return j == null || t == null ? null : new NewsStore(j, t);
    }

    @PostConstruct
    void start() {
        if (store == null) return;
        timer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("news-schedule").factory());
        workers = new ThreadPoolExecutor(4, 4, 1, TimeUnit.MINUTES, new ArrayBlockingQueue<>(32),
                Thread.ofPlatform().daemon().name("news-fetch-", 0).factory());
        if (automatic) timer.scheduleWithFixedDelay(this::dispatch, 5, 10, TimeUnit.SECONDS);
        timer.scheduleWithFixedDelay(this::prune, 1, 10, TimeUnit.MINUTES);
    }

    @PreDestroy
    void stop() {
        if (timer != null) timer.shutdownNow();
        if (workers != null) workers.shutdownNow();
    }

    private void dispatch() {
        try {
            for (String id : store.due(clock.instant())) {
                if (!queued.add(id)) continue;
                try {
                    workers.execute(() -> {
                        try { run(id, false, true); }
                        catch (RuntimeException ex) { LOG.warn("Scheduled news request not completed: {}", ex.getClass().getSimpleName()); }
                        finally { queued.remove(id); }
                    });
                } catch (RejectedExecutionException ex) {
                    queued.remove(id);
                }
            }
        } catch (RuntimeException ex) {
            LOG.warn("News dispatcher unavailable: {}", ex.getClass().getSimpleName());
        }
    }

    private void prune() {
        try { store.prune(); }
        catch (RuntimeException ex) { LOG.warn("News retention maintenance unavailable: {}", ex.getClass().getSimpleName()); }
    }

    public List<SourceView> sources() {
        return database().list().stream().map(this::view).toList();
    }

    public Feed feed(boolean admin, String q, String kind, String source, String category, String language,
                     String after, String before, int limit) {
        return feed(admin, q, kind, source, category, language, after, before, limit, "");
    }

    public Feed feed(boolean admin, String q, String kind, String source, String category, String language,
                     String after, String before, int limit, String encodedCursor) {
        NewsStore db = database();
        Instant a = date(after, FLOOR);
        Instant b = date(before, CEILING);
        if (!a.isBefore(b)) bad("结束时间须晚于开始时间");
        List<NewsStore.Source> known = db.list();
        Set<String> hidden = known.stream().filter(s -> SOCIAL.contains(s.config().kind()))
                .filter(s -> !social || secret(s.config()).isBlank() || s.config().authorizationRef().isBlank()
                        || "AUTH_REQUIRED".equals(s.status()))
                .map(s -> s.config().id()).collect(java.util.stream.Collectors.toSet());
        String search = bounded(q, 160);
        String byKind = upper(kind, 32);
        String bySource = bounded(source, 48);
        String byCategory = upper(category, 32);
        String byLanguage = bounded(language, 32).toLowerCase(Locale.ROOT);
        int pageSize = Math.clamp(limit, 1, 200);
        String viewKey = NewsPageCursor.viewKey(admin, social, search, byKind, bySource, byCategory, byLanguage, a, b, pageSize);
        NewsPageCursor position;
        try {
            position = NewsPageCursor.decode(encodedCursor, viewKey);
            if (position != null && (position.time().isBefore(a) || !position.time().isBefore(b))) {
                throw new IllegalArgumentException("cursor outside date range");
            }
        } catch (IllegalArgumentException ex) {
            throw new BizException(ErrorCode.BAD_REQUEST, "资讯分页游标无效或已失效，请刷新列表");
        }
        List<NewsStore.Item> matching = db.items(admin, social, search, byKind, bySource, byCategory, byLanguage,
                a, b, pageSize + 1, false, hidden, position);
        String nextCursor = matching.size() > pageSize
                ? NewsPageCursor.from(matching.get(pageSize - 1)).encode(viewKey) : null;
        List<Item> items = matching.stream().limit(pageSize)
                .map(i -> new Item(i.id(), i.sourceId(), i.sourceName(), i.kind(), i.title(), i.url(),
                        i.publishedAt(), i.receivedAt(), i.category(), i.language()))
                .toList();
        List<Link> links = known.stream().map(NewsStore.Source::config).filter(c -> LINK.contains(c.kind()))
                .filter(c -> safeUri(c.endpoint()) != null)
                .map(c -> new Link(c.id(), c.name(), c.kind(), c.endpoint())).toList();
        Instant readAt = clock.instant();
        List<Prediction> predictions = db.items(admin, social, "", "", "", "", "", FLOOR, CEILING, 50, true)
                .stream().filter(i -> i.market() != null)
                .map(i -> new Prediction(i.id(), i.sourceId(), i.sourceName(), i.kind(), i.title(), i.url(),
                        i.publishedAt(), i.receivedAt(), guardedSourceMarket(i, readAt)))
                .toList();
        List<FeedStatus> statuses = known.stream().filter(s -> s.config().enabled())
                .filter(s -> admin || !"TELEGRAM".equals(s.config().kind()))
                .filter(s -> !LINK.contains(s.config().kind()))
                .map(this::view).map(s -> new FeedStatus(s.id(), s.name(), s.kind(), s.status(), s.lastSuccessAt())).toList();
        return new Feed(items, links, predictions, statuses, nextCursor);
    }

    public SourceView save(String id, SourceInput input) {
        NewsStore db = database();
        NewsStore.Config config = config(id, input);
        try {
            return db.transaction(() -> {
                NewsStore.Source previous = db.find(id, true).orElse(null);
                if (previous == null) {
                    if (input.version() != 0 || db.insert(config) == 0) conflict();
                } else {
                    if (input.version() != previous.version()) conflict();
                    if (!previous.config().kind().equals(config.kind())) bad("不能更改已保存来源的类型，请另建来源");
                    db.update(config, resetContent(previous.config(), config));
                }
                NewsStore.Source saved = db.find(id, false).orElseThrow();
                db.audit(id, previous == null ? "CREATE" : "UPDATE", saved.version(), "OK");
                return view(saved);
            });
        } catch (DuplicateKeyException ex) {
            throw new BizException(ErrorCode.CONFLICT, "同一 Telegram 机器人只能绑定一个获准会话");
        }
    }

    public void remove(String id, long version) {
        checkId(id);
        NewsStore db = database();
        db.transaction(() -> {
            if (db.remove(id, version) != 1) conflict();
            db.audit(id, "DELETE", version, "OK");
            return Boolean.TRUE;
        });
    }

    public Outcome run(String id, boolean probe) { return run(id, probe, false); }

    private Outcome run(String id, boolean probe, boolean scheduled) {
        checkId(id);
        NewsStore db = database();
        Permit p = db.transaction(() -> claim(db, id, probe, scheduled, clock.instant()));
        if (p.denied() != null) {
            if (!scheduled) db.audit(id, probe ? "TEST" : "SYNC", null, p.denied().status());
            return p.denied();
        }
        NewsStore.Config c = p.source().config();
        NewsProvider.Batch batch = null;
        String status;
        Duration retry = null;
        try {
            batch = Objects.requireNonNull(p.provider().fetch(new NewsProvider.Request(c.kind(), c.endpoint(),
                    c.account(), p.secret(), p.source().cursor(), probe, p.source().authorizedSince(),
                    c.includeKeywords(), c.excludeKeywords())));
            status = probe ? "TEST_OK" : "OK";
        } catch (NewsProvider.Failure ex) {
            status = ex.status() != null && PROVIDER_ERRORS.contains(ex.status()) ? ex.status() : "ERROR";
            retry = ex.retryAfter();
        } catch (RuntimeException ex) {
            // Provider exceptions may embed upstream content or credentials. Don't serialize or log them.
            status = "ERROR";
        }

        Instant now = clock.instant();
        List<NewsStore.Article> entries = probe || batch == null ? List.of() : sanitize(c, batch, p.source().authorizedSince(), now);
        String result = "OK".equals(status) && entries.isEmpty() ? "NO_ITEMS" : status;
        String cursor = !probe && batch != null && batch.cursor() != null && batch.cursor().length() <= 512
                && !CONTROL.matcher(batch.cursor()).find() ? batch.cursor() : null;
        Instant blocked = "RATE_LIMITED".equals(result) ? retryTime(now, c.intervalSeconds(), retry) : null;
        return db.transaction(() -> {
            NewsStore.Source latest = db.find(id, true).orElse(null);
            if (latest == null || !p.lease().equals(latest.leaseId())) return result("CONFIG_CHANGED");
            if (latest.version() != p.source().version() || !now.isBefore(latest.leaseUntil())) {
                db.clearLease(id, p.lease());
                return result("CONFIG_CHANGED");
            }
            Instant next = now.plusSeconds(c.intervalSeconds());
            if (blocked != null) next = blocked;
            if (probe && "TEST_OK".equals(result)) {
                // Probe success never advances the cursor, populates items, or masquerades as fresh news.
                // A successful reachability probe cannot republish a prediction invalidated by a failed sync.
                String prior = PREDICTION.contains(c.kind()) ? latest.status()
                        : latest.lastSuccess() == null ? "NOT_CHECKED" : "OK";
                // Reenable scheduler attempts after a successful probe without re-blessing old predictions.
                if (PREDICTION.contains(c.kind()) && Set.of("AUTH_REQUIRED", "INVALID_SOURCE", "UNSUPPORTED").contains(prior))
                    prior = "NOT_CHECKED";
                db.finish(latest, p.lease(), prior, now, null, null, null, List.of());
            } else {
                boolean synced = !probe && ("OK".equals(result) || "NO_ITEMS".equals(result));
                db.finish(latest, p.lease(), result, next, blocked,
                        synced ? now : null, synced ? cursor : null, entries);
            }
            if (!scheduled) db.audit(id, probe ? "TEST" : "SYNC", latest.version(), result);
            return result(result);
        });
    }

    private Permit claim(NewsStore db, String id, boolean probe, boolean scheduled, Instant now) {
        NewsStore.Source s = db.find(id, true).orElseThrow(() -> new BizException(ErrorCode.DATA_SOURCE_NOT_FOUND));
        NewsStore.Config c = s.config();
        if (LINK.contains(c.kind())) return denied("LINK_ONLY");
        if (!c.enabled() && !probe) return denied("DISABLED");
        if (s.leaseUntil() != null && now.isBefore(s.leaseUntil())) return denied("IN_PROGRESS");
        if (s.blockedUntil() != null && now.isBefore(s.blockedUntil())) return denied("RATE_LIMITED");
        if (scheduled && now.isBefore(s.nextAttempt())) return denied(s.status());
        if (!scheduled && s.lastAttempt() != null && now.isBefore(s.lastAttempt().plusSeconds(15))) return denied("COOLDOWN");
        String secret = secret(c);
        if (SOCIAL.contains(c.kind()) && (!social || c.authorizationRef().isBlank() || c.account().isBlank() || secret.isBlank())) {
            db.state(id, "AUTH_REQUIRED", now.plusSeconds(c.intervalSeconds()), null);
            return denied("AUTH_REQUIRED");
        }
        NewsProvider provider = providers.stream().filter(x -> x.supports(c.kind())).findFirst().orElse(null);
        if (provider == null) {
            db.state(id, "UNSUPPORTED", now.plusSeconds(c.intervalSeconds()), null);
            return denied("UNSUPPORTED");
        }
        if ("X".equals(c.kind())) {
            LocalDate day = LocalDate.ofInstant(now, ZoneOffset.UTC);
            if (!db.reserve(hash("X:" + secret), day, day.withDayOfMonth(1), c.dailyLimit(), c.monthlyLimit())) {
                db.state(id, "BUDGET_LIMIT", day.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC), null);
                return denied("BUDGET_LIMIT");
            }
        }
        String lease = UUID.randomUUID().toString();
        db.lease(id, lease, now, now.plusSeconds(60));
        return new Permit(s, provider, secret, lease, null);
    }

    private NewsStore.Config config(String id, SourceInput in) {
        checkId(id);
        String kind = upper(in.kind(), 32);
        if (!KINDS.contains(kind)) bad("未知新闻源类型");
        String name = bounded(in.name(), 80);
        if (name.isBlank()) bad("需要来源名称");
        String endpoint = bounded(in.endpoint(), 1000);
        String account = bounded(in.account(), 160);
        boolean socialKind = SOCIAL.contains(kind);
        if ((kind.equals("RSS") || LINK.contains(kind)) && endpoint.isBlank()) bad("需要 HTTPS 地址");
        URI uri = endpoint.isBlank() ? null : safeUri(endpoint);
        if (!endpoint.isBlank() && uri == null) bad("地址必须为公开 HTTPS 链接，不能包含凭据");
        if (socialKind && !endpoint.isBlank()) bad("社交接入只使用固定官方地址");
        if ("POLYMARKET".equals(kind) && (!endpoint.isBlank() || !SLUG.matcher(account).matches()))
            bad("Polymarket 使用固定官方接口，请填写单个市场 slug，勿填写网址");
        if ("KALSHI".equals(kind) && (!endpoint.isBlank() || !TICKER.matcher(account).matches()))
            bad("Kalshi 使用固定官方接口，请填写单个市场 ticker，勿填写网址");
        if (socialKind && !account.isBlank() && (!ACCOUNT.matcher(account).matches() || "X".equals(kind) && account.startsWith("-"))) {
            bad("请输入获准的数字账号或会话 ID");
        }
        String approval = bounded(in.authorizationRef(), 150);
        String key = bounded(in.credentialRef(), 85);
        if (!key.isEmpty() && (!socialKind || !SECRET.matcher(key).matches())) bad("凭据引用必须是专用新闻环境变量名");
        String token = env(key);
        if (in.enabled() && LINK.contains(kind)) bad("此类型只提供原站链接，不能开启抓取");
        if (in.enabled() && socialKind && (!social || approval.isEmpty() || account.isEmpty() || token.isBlank()))
            bad("启用社交来源需部署批准、授权记录、账号或会话 ID 及专用凭据");
        int interval = integer(in.intervalSeconds(), 300, 60, 86_400);
        int daily = integer(in.dailyLimit(), 0, 0, 100_000);
        int monthly = integer(in.monthlyLimit(), 0, 0, 100_000);
        if (daily > monthly || monthMissing(daily, monthly)) bad("日请求上限不可超过月上限；两项同时填写");
        if ("X".equals(kind) && in.enabled() && daily <= 0) bad("X 必须设置日与月请求上限");
        boolean shortRetention = socialKind || PREDICTION.contains(kind);
        int retention = integer(in.retentionDays(), shortRetention ? 1 : 30, 1, shortRetention ? 1 : 30);
        String tg = "TELEGRAM".equals(kind) && !token.isBlank() ? hash("TELEGRAM:" + token) : null;
        return new NewsStore.Config(id, name, kind, endpoint, account, in.enabled(), interval,
                words(in.includeKeywords()), words(in.excludeKeywords()), daily, monthly, retention, approval, key, tg);
    }

    static boolean resetContent(NewsStore.Config old, NewsStore.Config next) {
        return old.enabled() != next.enabled() || !old.endpoint().equals(next.endpoint())
                || !old.account().equals(next.account()) || !old.authorizationRef().equals(next.authorizationRef())
                || !old.credentialRef().equals(next.credentialRef()) || !Objects.equals(old.telegramIdentity(), next.telegramIdentity())
                || !old.includeKeywords().equals(next.includeKeywords()) || !old.excludeKeywords().equals(next.excludeKeywords());
    }

    private SourceView view(NewsStore.Source s) {
        NewsStore.Config c = s.config();
        boolean configured = !secret(c).isBlank();
        String status = s.status();
        Instant now = clock.instant();
        if (LINK.contains(c.kind())) status = "LINK_ONLY";
        else if (!c.enabled()) status = "DISABLED";
        else if (SOCIAL.contains(c.kind()) && (!social || !configured)) status = "AUTH_REQUIRED";
        else if (s.leaseUntil() != null && now.isBefore(s.leaseUntil())) status = "IN_PROGRESS";
        else if (("OK".equals(status) || "NO_ITEMS".equals(status)) && s.lastSuccess() != null
                && now.isAfter(s.lastSuccess().plusSeconds(syncFreshnessWindow(c.intervalSeconds())))) status = "STALE";
        return new SourceView(c.id(), c.name(), c.kind(), c.endpoint(), c.account(), c.enabled(),
                c.intervalSeconds(), c.includeKeywords(), c.excludeKeywords(), c.dailyLimit(), c.monthlyLimit(),
                c.retentionDays(), c.authorizationRef(), c.credentialRef(), configured, status, result(status).detail(),
                s.lastSuccess(), s.version());
    }

    static List<NewsStore.Article> sanitize(NewsStore.Config c, NewsProvider.Batch batch, Instant since, Instant now) {
        if (batch.articles() == null) return List.of();
        List<NewsStore.Article> out = new ArrayList<>();
        Instant cutoff = now.minus(c.retentionDays(), ChronoUnit.DAYS);
        boolean prediction = PREDICTION.contains(c.kind());
        boolean telegram = "TELEGRAM".equals(c.kind());
        for (NewsProvider.Article a : batch.articles().stream().limit(prediction ? 1 : 100).toList()) {
            if (a == null || a.title() == null || a.title().isBlank()) continue;
            URI uri = safeUri(a.url());
            if (telegram) {
                if (a.externalId() == null || !a.externalId().matches("[1-9][0-9]{0,19}")) continue;
                if (uri == null && a.url() != null && !a.url().isBlank()) continue;
                if (uri != null && (!"t.me".equals(uri.getHost()) || uri.getRawQuery() != null
                        || !uri.getRawPath().matches("/[A-Za-z0-9_]{4,64}/" + a.externalId()))) continue;
            } else if (uri == null) {
                continue;
            }
            String rawTitle = CONTROL.matcher(a.title()).replaceAll(" ").strip();
            if (rawTitle.isBlank() || !"X".equals(c.kind()) && !PREDICTION.contains(c.kind())
                    && !matches(rawTitle, c.includeKeywords(), c.excludeKeywords()))
                continue;
            Instant at = a.publishedAt();
            if (!prediction && at != null && at.isBefore(cutoff)) continue;
            if ("X".equals(c.kind()) && (at == null || at.isAfter(now.plusSeconds(90)))) continue;
            if (telegram && (at == null || since == null || at.isBefore(since) || at.isAfter(now.plusSeconds(90)))) continue;
            if (at != null && at.isAfter(now.plusSeconds(90))) at = null;
            String title = "X".equals(c.kind()) ? "X 博主新帖" : truncate(rawTitle, 280);
            if (prediction && (a.market() == null || !validMarketSource(c, uri, a.market()))) continue;
            String url = uri == null ? null : uri.toASCIIString();
            String id = a.externalId() == null || a.externalId().isBlank() ? url : a.externalId();
            String key = hash(id);
            // A private/username-less chat has no public permalink. Deduplicate by message ID,
            // not by NULL/empty links, and use the same identity if a public username later changes.
            String urlKey = telegram ? hash("telegram:url-key:v1:" + key) : hash(url);
            String category = SOCIAL.contains(c.kind()) ? "SOCIAL"
                    : KINDS.contains(c.kind()) && (c.kind().equals("FED_RSS") || c.kind().equals("BLS_RSS") || c.kind().equals("CN_NBS_RSS"))
                    ? "OFFICIAL" : "NEWS";
            String language = a.language() != null && META.matcher(a.language()).matches()
                    ? a.language().toLowerCase(Locale.ROOT) : "unknown";
            out.add(new NewsStore.Article(key, urlKey, title, url, at,
                    prediction ? "PREDICTION" : category, language, prediction ? guardedMarket(a.market(), now) : null));
        }
        return List.copyOf(out);
    }

    static NewsProvider.MarketQuote guardedMarket(NewsProvider.MarketQuote market, Instant now) {
        Instant deadline = market.deadline();
        Instant updated = market.updatedAt();
        Double up = market.up(), down = market.down();
        String state = Objects.toString(market.state(), "");
        if (updated != null && updated.isAfter(now.plusSeconds(90))) updated = null;
        if ("CLOSED".equals(state) || deadline != null && !now.isBefore(deadline)) state = "CLOSED";
        else if (!Set.of("OPEN", "ACTIVE").contains(state)) state = "UNKNOWN";
        else state = "OPEN";
        String quoteState = "UNAVAILABLE";
        if ("OPEN".equals(state) && updated != null && deadline != null) {
            if (updated.isBefore(now.minusSeconds(MAX_MARKET_QUOTE_AGE_SECONDS))) quoteState = "STALE";
            else if (validProbability(up) && validProbability(down) && Math.abs(up + down - 1d) <= 0.04d)
                quoteState = "FRESH";
        }
        if (!"FRESH".equals(quoteState)) { up = null; down = null; }
        return new NewsProvider.MarketQuote(up, down, deadline, updated, state,
                market.labelA(), market.labelB(), market.quoteType(), quoteState);
    }

    /** The status and quote share one database read snapshot; a stale success cannot overrule a failure. */
    static NewsProvider.MarketQuote guardedSourceMarket(NewsStore.Item item, Instant now) {
        var market = guardedMarket(item.market(), now);
        Instant success = item.sourceLastSuccess();
        String gate = !"OK".equals(item.sourceStatus()) || success == null || success.isAfter(now.plusSeconds(90))
                ? "UNAVAILABLE"
                : success.isBefore(now.minusSeconds(syncFreshnessWindow(item.sourceIntervalSeconds()))) ? "STALE" : null;
        if (!"OPEN".equals(market.state()) || gate == null) return market;
        return new NewsProvider.MarketQuote(null, null, market.deadline(), market.updatedAt(), market.state(),
                market.labelA(), market.labelB(), market.quoteType(), gate);
    }

    private static long syncFreshnessWindow(int intervalSeconds) {
        return Math.max(180, intervalSeconds * 3L);
    }

    private static boolean validMarketSource(NewsStore.Config config, URI uri, NewsProvider.MarketQuote market) {
        return switch (config.kind()) {
            case "POLYMARKET" -> "polymarket.com".equals(uri.getHost()) && "Up".equals(market.labelA())
                    && "Down".equals(market.labelB()) && "OUTCOME_PRICE".equals(market.quoteType());
            case "KALSHI" -> ("kalshi.com".equals(uri.getHost()) || "www.kalshi.com".equals(uri.getHost())
                    || "external-api.kalshi.com".equals(uri.getHost()) && uri.getRawQuery() == null
                    && ("/trade-api/v2/markets/" + config.account()).equals(uri.getRawPath()))
                    && "Yes".equals(market.labelA()) && "No".equals(market.labelB())
                    && "BID_ASK_MIDPOINT".equals(market.quoteType());
            default -> false;
        };
    }

    private static boolean validProbability(Double p) { return p != null && Double.isFinite(p) && p >= 0 && p <= 1; }

    static boolean matches(String title, List<String> includes, List<String> excludes) {
        String lower = title.toLowerCase(Locale.ROOT);
        return (includes.isEmpty() || includes.stream().anyMatch(lower::contains))
                && excludes.stream().noneMatch(lower::contains);
    }

    private static boolean monthMissing(int daily, int monthly) { return (daily == 0) != (monthly == 0); }
    private static String truncate(String s, int count) {
        return s.codePointCount(0, s.length()) <= count ? s : s.substring(0, s.offsetByCodePoints(0, count));
    }

    static URI safeUri(String value) {
        if (value == null || value.length() > 1000 || CONTROL.matcher(value).find()) return null;
        try {
            URI uri = URI.create(value);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                    || uri.getHost().indexOf('.') < 0 || uri.getPort() != -1 && uri.getPort() != 443) return null;
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            if (host.endsWith(".local") || host.endsWith(".internal") || host.matches("[0-9.]+")
                    || host.indexOf(':') >= 0) return null;
            // Drop references and common campaign query parameters without changing article identifiers.
            String query = uri.getRawQuery();
            if (query != null) {
                query = java.util.Arrays.stream(query.split("&"))
                        .filter(part -> !part.toLowerCase(Locale.ROOT).matches("(utm_[^=]*|fbclid|gclid)(=.*)?"))
                        .collect(java.util.stream.Collectors.joining("&"));
            }
            return URI.create("https://" + host + (uri.getRawPath().isEmpty() ? "/" : uri.getRawPath())
                    + (query == null || query.isEmpty() ? "" : "?" + query)).normalize();
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private String secret(NewsStore.Config c) {
        String token = env(c.credentialRef());
        if ("TELEGRAM".equals(c.kind()) && (!token.isBlank() && !hash("TELEGRAM:" + token).equals(c.telegramIdentity()))) return "";
        return token;
    }

    private String env(String ref) {
        if (ref == null || !SECRET.matcher(ref).matches()) return "";
        String token = Objects.toString(environment.apply(ref), "").trim();
        return token.length() > 512 || CONTROL.matcher(token).find() ? "" : token;
    }

    static Instant retryTime(Instant now, int interval, Duration supplied) {
        long seconds = supplied == null || supplied.isNegative() ? interval : Math.max(interval, supplied.toSeconds());
        return now.plusSeconds(Math.clamp(seconds, 60L, 30 * 86_400L));
    }

    static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static Instant date(String text, Instant defaultValue) {
        if (text == null || text.isBlank()) return defaultValue;
        try {
            Instant value = text.length() == 10 ? LocalDate.parse(text).atStartOfDay().toInstant(ZoneOffset.UTC) : Instant.parse(text);
            if (value.isBefore(FLOOR) || value.isAfter(CEILING)) bad("时间超出支持范围");
            return value;
        } catch (java.time.DateTimeException ex) {
            throw new BizException(ErrorCode.BAD_REQUEST, "时间须为 UTC ISO 日期或时间戳");
        }
    }

    private static Permit denied(String status) { return new Permit(null, null, "", null, result(status)); }
    private static Outcome result(String status) {
        return new Outcome(status, switch (status) {
            case "OK" -> "已完成同步";
            case "NO_ITEMS" -> "请求成功，本批次没有符合条件的新资讯";
            case "TEST_OK" -> "连接测试通过，未写入资讯；不代表来源内容完整";
            case "LINK_ONLY" -> "仅提供原站链接，未启用自动接入";
            case "DISABLED" -> "来源尚未启用";
            case "NOT_CHECKED" -> "尚无成功同步记录";
            case "AUTH_REQUIRED" -> "自动接入未获准、凭据缺失或上游拒绝授权";
            case "BUDGET_LIMIT" -> "已达该凭据的请求上限或尚未设置配额";
            case "RATE_LIMITED" -> "上游限流，退避期间暂停";
            case "INVALID_SOURCE" -> "来源地址或配置不符合已批准接口";
            case "UNSUPPORTED" -> "暂无可用的已授权连接器";
            case "STALE" -> "最近一次成功同步已超过检查窗口";
            case "IN_PROGRESS" -> "已有同步或测试正在进行";
            case "COOLDOWN" -> "请求太频繁，请稍后再试";
            case "CONFIG_CHANGED" -> "配置已变化或本次租约已失效，未发布结果";
            case "DATA_GAP" -> "来源有未恢复的采集缺口";
            default -> "本次请求未完成；请检查来源状态";
        });
    }
    private NewsStore database() {
        if (store == null) throw new BizException(ErrorCode.SCHEDULER_UNAVAILABLE, "新闻配置需要启用普通控制面的 PostgreSQL");
        return store;
    }
    private static String upper(String s, int max) { return bounded(s, max).toUpperCase(Locale.ROOT); }
    private static void checkId(String id) {
        if (id == null || !ID.matcher(id).matches()) bad("来源 ID 格式不正确");
    }
    private static String bounded(String s, int max) {
        String v = Objects.toString(s, "").trim();
        if (v.length() > max || CONTROL.matcher(v).find()) bad("字段长度或格式不正确");
        return v;
    }
    private static List<String> words(List<String> list) {
        if (list == null) return List.of();
        if (list.size() > 32) bad("最多 32 个关键词");
        return list.stream().map(s -> bounded(s, 100).toLowerCase(Locale.ROOT)).filter(s -> !s.isBlank()).distinct().toList();
    }
    private static int integer(Integer input, int fallback, int min, int max) {
        int i = input == null ? fallback : input;
        if (i < min || i > max) bad("数字配置超出范围");
        return i;
    }
    private static void bad(String message) { throw new BizException(ErrorCode.BAD_REQUEST, message); }
    private static void conflict() { throw new BizException(ErrorCode.CONFLICT, "来源配置已变化，请重新加载"); }
}
