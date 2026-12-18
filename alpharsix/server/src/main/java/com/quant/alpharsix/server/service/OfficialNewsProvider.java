package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.ai.util.JsonYamlMappers;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

@Component
public final class OfficialNewsProvider implements NewsProvider {
    static final int MAX_BYTES = 1024 * 1024;
    private static final int NBS_MAX_BYTES = 12 * MAX_BYTES;
    private static final int MAX_ENTRIES = 100;
    private static final String FED = "www.federalreserve.gov";
    private static final String BLS = "www.bls.gov";
    private static final String NBS = "www.stats.gov.cn";
    private static final String FED_DEFAULT = "https://www.federalreserve.gov/feeds/press_monetary.xml";
    private static final String BLS_DEFAULT = "https://www.bls.gov/feed/empsit.rss";
    private static final String NBS_DEFAULT = "https://www.stats.gov.cn/sj/zxfb/rss.xml";
    private static final Set<String> NBS_PATHS = Set.of("/sj/zxfb/rss.xml", "/sj/sjjd/rss.xml");
    private static final Set<String> KINDS = Set.of("FED_RSS", "BLS_RSS", "CN_NBS_RSS", "RSS", "X", "TELEGRAM", "POLYMARKET", "KALSHI");
    private static final Set<String> FED_PATHS = Set.of("/feeds/press_monetary.xml", "/feeds/press_all.xml", "/feeds/speeches.xml");
    private static final Set<String> BLS_PATHS = Set.of("/feed/empsit.rss", "/feed/cpi.rss", "/feed/ppi.rss");
    private final Set<String> customHosts;
    private final Transport transport;
    private final ObjectMapper mapper = JsonYamlMappers.json();

    @org.springframework.beans.factory.annotation.Autowired
    public OfficialNewsProvider(@Value("${alpharsix.news.rss-hosts:${ALPHARSIX_NEWS_RSS_HOSTS:}}") String customHosts) {
        this(customHosts, new HttpTransport());
    }

    OfficialNewsProvider(String customHosts, Transport transport) {
        this.customHosts = Arrays.stream(customHosts.split(",")).map(String::strip)
            .filter(s -> s.matches("(?i)[a-z0-9-]+(?:\\.[a-z][a-z0-9-]*)+"))
            .map(s -> s.toLowerCase(Locale.ROOT)).collect(Collectors.toUnmodifiableSet());
        this.transport = transport;
    }

    @Override
    public boolean supports(String kind) {
        return kind != null && KINDS.contains(kind);
    }

    @Override
    public Batch fetch(Request source) {
        try {
            return switch (source.kind()) {
                case "FED_RSS", "BLS_RSS", "CN_NBS_RSS", "RSS" -> readFeed(source);
                case "X" -> readX(source);
                case "TELEGRAM" -> readTelegram(source);
                case "POLYMARKET" -> readMarket(source);
                case "KALSHI" -> readKalshi(source);
                default -> throw new Failure("UNSUPPORTED");
            };
        } catch (Failure safe) {
            throw safe;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new Failure("ERROR");
        } catch (Exception ex) {
            // No endpoint, request URL or provider payload in any propagated exception.
            throw new Failure("ERROR");
        }
    }

    private Batch readFeed(Request source) throws Exception {
        URI uri = feedUri(source.kind(), source.endpoint());
        byte[] xml = get(uri, "", "application/rss+xml, application/atom+xml, application/xml, text/xml");
        if ("CN_NBS_RSS".equals(source.kind())) return readNbs(xml, uri, source.cursor());
        var factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        factory.setExpandEntityReferences(false);
        factory.setXIncludeAware(false);
        var builder = factory.newDocumentBuilder();
        builder.setErrorHandler(new org.xml.sax.helpers.DefaultHandler() {
            @Override public void error(org.xml.sax.SAXParseException e) throws org.xml.sax.SAXException { throw e; }
            @Override public void fatalError(org.xml.sax.SAXParseException e) throws org.xml.sax.SAXException { throw e; }
        });
        Element root = builder.parse(new ByteArrayInputStream(xml)).getDocumentElement();
        boolean atom = "feed".equals(root.getLocalName());
        boolean rdf = "RDF".equals(root.getLocalName());
        if (!atom && !rdf && !"rss".equals(root.getLocalName())) throw new Failure("ERROR");
        Element feed = atom || rdf ? root : child(root, "channel");
        if (feed == null) throw new Failure("ERROR");
        List<Article> entries = new ArrayList<>();
        int scanned = 0;
        for (Node n = feed.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (!(n instanceof Element item) || !(atom ? "entry" : "item").equals(item.getLocalName())) continue;
            if (++scanned > MAX_ENTRIES) break;
            String title = cleanTitle(value(item, "title"));
            Element link = child(item, "link");
            String rawLink = link == null ? "" : atom ? link.getAttribute("href") : link.getTextContent();
            if (atom) {
                for (Node ln = item.getFirstChild(); ln != null; ln = ln.getNextSibling()) {
                    if (ln instanceof Element e && "link".equals(e.getLocalName())
                        && (e.getAttribute("rel").isBlank() || e.getAttribute("rel").equals("alternate"))) {
                        rawLink = e.getAttribute("href");
                        break;
                    }
                }
            }
            String url = articleUrl(rawLink, uri);
            if (title.isBlank() || url.isBlank()) continue;
            String raw = atom ? value(item, "published") : first(value(item, "pubDate"), value(item, "date"));
            String lang = first(item.getAttributeNS(XMLConstants.XML_NS_URI, "lang"), first(feed.getAttributeNS(XMLConstants.XML_NS_URI, "lang"), value(feed, "language")));
            String category = "RSS".equals(source.kind()) ? "NEWS" : "OFFICIAL";
            // Link is the stable RSS/Atom key so tracking-parameter changes do not repeat items.
            entries.add(new Article(url, title, url, time(raw), category, language(lang, "CN_NBS_RSS".equals(source.kind()) ? "zh" : category.equals("OFFICIAL") ? "en" : "")));
        }
        return new Batch(List.copyOf(entries), source.cursor());
    }

    // NBS's official feeds may include hundreds of entire articles. Retain only bounded
    // metadata and do not build a DOM or keep the article contents.
    private Batch readNbs(byte[] bytes, URI uri, String cursor) throws Exception {
        var factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        var xml = factory.createXMLStreamReader(new ByteArrayInputStream(bytes));
        try {
            int depth = 0, items = 0;
            boolean channel = false;
            List<Article> entries = new ArrayList<>();
            String title = "", url = "", published = "";
            while (xml.hasNext()) {
                int event = xml.next();
                if (event == XMLStreamConstants.DTD) throw new Failure("ERROR");
                if (event == XMLStreamConstants.START_ELEMENT) {
                    depth++;
                    String tag = xml.getLocalName();
                    if (depth == 1 && !"rss".equals(tag)) throw new Failure("ERROR");
                    if (depth == 2 && "channel".equals(tag)) channel = true;
                    if (channel && depth == 3 && "item".equals(tag)) {
                        if (++items > MAX_ENTRIES) break;
                        title = ""; url = ""; published = "";
                    }
                    if (channel && depth == 4 && items > 0 && Set.of("title", "link", "pubDate").contains(tag)) {
                        String value = xml.getElementText();
                        switch (tag) {
                            case "title" -> title = cleanTitle(value);
                            case "link" -> url = articleUrl(value, uri);
                            case "pubDate" -> published = value;
                            default -> { }
                        }
                        depth--; // getElementText already consumed the closing element.
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    if (channel && depth == 3 && "item".equals(xml.getLocalName()) && !title.isBlank() && !url.isBlank())
                        entries.add(new Article(url, title, url, time(published.strip()), "OFFICIAL", "zh"));
                    if (depth == 2 && "channel".equals(xml.getLocalName())) break;
                    depth--;
                }
            }
            if (!channel) throw new Failure("ERROR");
            return new Batch(List.copyOf(entries), cursor);
        } finally {
            xml.close();
        }
    }

    private Batch readX(Request source) throws Exception {
        String id = source.account();
        if (!digits(id)) throw new Failure("INVALID_SOURCE");
        String token = credential(source.credential(), "[A-Za-z0-9._~%+=/\\-]{12,512}");
        String suffix = "?max_results=" + (source.probe() ? 5 : 100) + "&tweet.fields=created_at,lang&exclude=retweets,replies";
        // Keep a limited snapshot rather than an accumulating archive of third-party posts.
        // Rescan the current window so removals and edits are visible on later successful polls.
        JsonNode json = mapper.readTree(get(URI.create("https://api.x.com/2/users/" + id + "/tweets" + suffix), token, "application/json"));
        if (json.has("errors")) {
            int status = json.path("errors").path(0).path("status").asInt(0);
            throw new Failure(status == 401 || status == 403 || status == 404 ? "AUTH_REQUIRED" : "ERROR");
        }
        if (!json.path("meta").has("result_count") || (json.has("data") && !json.get("data").isArray())) throw new Failure("ERROR");
        List<Article> entries = new ArrayList<>();
        for (JsonNode item : json.path("data")) {
            if (entries.size() >= MAX_ENTRIES) break;
            String post = item.path("id").asText("");
            Instant published = time(item.path("created_at").asText(""));
            String title = cleanTitle(item.path("text").asText(""));
            if (!digits(post) || title.isBlank() || published == null || predates(source, published)
                || !matchesKeywords(title, source.includeKeywords(), source.excludeKeywords())) continue;
            entries.add(new Article(post, "X 博主新帖", "https://x.com/i/web/status/" + post,
                published, "SOCIAL", language(item.path("lang").asText(""), "")));
        }
        return new Batch(List.copyOf(entries), null);
    }

    private Batch readTelegram(Request source) throws Exception {
        String chatId = source.account();
        if (chatId == null || !chatId.matches("-[1-9][0-9]{0,18}")) throw new Failure("INVALID_SOURCE");
        String token = credential(source.credential(), "[0-9]{5,20}:[A-Za-z0-9_\\-]{16,128}");
        String request = "https://api.telegram.org/bot" + token;
        if (source.probe()) {
            var me = telegram(request + "/getMe");
            if (!me.isObject() || !me.path("is_bot").asBoolean(false)) throw new Failure("ERROR");
            return new Batch(List.of(), source.cursor());
        }
        long offset = 0;
        String cursor = source.cursor();
        if (cursor != null && !cursor.isBlank()) {
            if (!digits(cursor)) throw new Failure("INVALID_SOURCE");
            offset = Long.parseLong(cursor);
        }
        // Dedicated polling bot, only these event types. Ignore all other chats.
        String allowed = "%5B%22message%22,%22edited_message%22,%22channel_post%22,%22edited_channel_post%22%5D";
        JsonNode updates = telegram(request + "/getUpdates?timeout=0&limit=50&allowed_updates=" + allowed
            + (offset > 0 ? "&offset=" + offset : ""));
        if (!updates.isArray()) throw new Failure("ERROR");
        List<Article> entries = new ArrayList<>();
        for (JsonNode update : updates) {
            long u = update.path("update_id").asLong(-1);
            if (u < 0 || u == Long.MAX_VALUE) throw new Failure("ERROR");
            offset = Math.max(offset, u + 1);
            JsonNode msg = update.path("channel_post");
            for (String key : List.of("edited_channel_post", "message", "edited_message"))
                if (msg.isMissingNode()) msg = update.path(key);
            JsonNode chat = msg.path("chat");
            String type = chat.path("type").asText("");
            if (!(type.equals("channel") || type.equals("group") || type.equals("supergroup"))
                || !chatId.equals(chat.path("id").asText(""))) continue;
            long time = msg.path("date").asLong(0);
            if (time <= 0 || time > 253402300799L) continue;
            Instant published = Instant.ofEpochSecond(time);
            if (predates(source, published) || msg.path("has_protected_content").asBoolean(false)
                || chat.path("has_protected_content").asBoolean(false)
                || msg.has("forward_origin") || msg.has("forward_from") || msg.has("forward_from_chat")
                || msg.has("forward_sender_name") || msg.has("forward_date")
                || msg.path("is_automatic_forward").asBoolean(false) || msg.has("via_bot")) continue;
            String mid = msg.path("message_id").asText("");
            String title = cleanTitle(first(msg.path("text").asText(""), msg.path("caption").asText("")));
            if (!mid.matches("[1-9][0-9]{0,19}") || title.isBlank()) continue;
            String username = chat.path("username").asText("");
            String url = username.matches("[A-Za-z0-9_]{4,64}") ? "https://t.me/" + username + "/" + mid : null;
            entries.add(new Article(mid, title, url, published, "SOCIAL", ""));
        }
        return new Batch(List.copyOf(entries), offset == 0 ? null : Long.toString(offset));
    }

    private Batch readMarket(Request source) throws Exception {
        String slug = source.account();
        if (!marketSlug(slug)) throw new Failure("INVALID_SOURCE");
        var doc = mapper.readTree(get(URI.create("https://gamma-api.polymarket.com/markets/slug/" + slug), "", "application/json"));
        String name = cleanTitle(doc.path("question").asText(""));
        if (!slug.equals(doc.path("slug").asText("")) || name.isBlank()
            || !name.matches("(?is).*\\b(gold|xauusd)\\b.*") || !doc.path("closed").isBoolean()
            || !doc.path("active").isBoolean()) throw new Failure("INVALID_SOURCE");
        var outcomes = nestedArray(doc.path("outcomes"));
        var prices = nestedArray(doc.path("outcomePrices"));
        if (outcomes.size() != 2) throw new Failure("INVALID_SOURCE");
        String left = outcomes.path(0).asText("").strip();
        String right = outcomes.path(1).asText("").strip();
        boolean upFirst = "Up".equalsIgnoreCase(left) && "Down".equalsIgnoreCase(right);
        if (!upFirst && !("Down".equalsIgnoreCase(left) && "Up".equalsIgnoreCase(right)))
            throw new Failure("INVALID_SOURCE");
        Instant deadline = time(doc.path("endDate").asText(""));
        Instant updated = time(doc.path("updatedAt").asText(""));
        String state = doc.path("closed").asBoolean() ? "CLOSED"
            : !doc.path("active").asBoolean() || !doc.path("acceptingOrders").asBoolean(false) ? "UNKNOWN" : "OPEN";
        Double a = prices.size() == 2 ? quote(prices.path(0)) : null;
        Double b = prices.size() == 2 ? quote(prices.path(1)) : null;
        if (a == null || b == null || !"OPEN".equals(state)) { a = null; b = null; }
        String event = doc.path("events").path(0).path("slug").asText("");
        String link = "https://polymarket.com/event/" + (marketSlug(event) ? event : slug);
        var quote = new MarketQuote(upFirst ? a : b, upFirst ? b : a, deadline, updated, state, "Up", "Down", "OUTCOME_PRICE");
        return new Batch(List.of(new Article(slug, name, link, null, "PREDICTION", "en", quote)), null);
    }

    private Batch readKalshi(Request source) throws Exception {
        String ticker = source.account();
        if (ticker == null || ticker.length() > 160 || !ticker.matches("[A-Z0-9]+(?:-[A-Z0-9]+)*"))
            throw new Failure("INVALID_SOURCE");
        URI url = URI.create("https://external-api.kalshi.com/trade-api/v2/markets/" + ticker);
        var data = mapper.readTree(get(url, "", "application/json")).path("market");
        String title = cleanTitle(data.path("title").asText(""));
        String details = cleanTitle(data.path("yes_sub_title").asText(""));
        if (details.isBlank()) details = cleanTitle(data.path("subtitle").asText(""));
        if (!ticker.equals(data.path("ticker").asText("")) || !"binary".equalsIgnoreCase(data.path("market_type").asText(""))
            || !isGoldTitle(title)) throw new Failure("INVALID_SOURCE");
        if (!details.isBlank() && details.length() < 140 && !title.contains(details))
            title = cleanTitle(title + " · Yes: " + details);
        String state = switch (data.path("status").asText("")) {
            case "active", "open" -> "OPEN";
            case "closed", "settled", "finalized", "determined" -> "CLOSED";
            default -> "UNKNOWN";
        };
        Instant deadline = time(data.path("close_time").asText(""));
        Instant updated = time(data.path("updated_time").asText(""));
        Double yes = midpoint(data, "yes");
        Double no = midpoint(data, "no");
        if (yes == null || no == null || !"OPEN".equals(state)) { yes = null; no = null; }
        var quote = new MarketQuote(yes, no, deadline, updated, state, "Yes", "No", "BID_ASK_MIDPOINT");
        // Use the official per-market document containing rules, rather than guessing a human page slug.
        return new Batch(List.of(new Article(ticker, title, url.toString(), null, "PREDICTION", "en", quote)), null);
    }

    private static boolean isGoldTitle(String title) {
        return title.matches("(?is).*\\bxauusd\\b.*")
            || title.matches("(?is).*\\bgold\\b.*") && title.matches("(?is).*(price|ounce|futures|above|below|up or down|\\$[0-9]).*");
    }

    private static Double midpoint(JsonNode data, String side) {
        Double bid = quote(data.path(side + "_bid_dollars"));
        Double ask = quote(data.path(side + "_ask_dollars"));
        // Zero bid and a maximal ask can be empty placeholders rather than two tradable quotes.
        return bid == null || ask == null || bid <= 0 || ask >= 1 || bid > ask ? null : (bid + ask) / 2;
    }

    private JsonNode nestedArray(JsonNode value) throws Exception {
        if (value.isTextual() && value.textValue().length() <= 400) value = mapper.readTree(value.textValue());
        return value == null || !value.isArray() ? mapper.createArrayNode() : value;
    }

    private static boolean marketSlug(String s) {
        return s != null && s.length() <= 160 && s.matches("[a-z0-9]+(?:-[a-z0-9]+)*");
    }

    private static Double quote(JsonNode price) {
        String text = price.asText("");
        if (!text.matches("(?:0(?:\\.[0-9]{1,10})?|1(?:\\.0{1,10})?)")) return null;
        return Double.valueOf(text);
    }

    private JsonNode telegram(String url) throws Exception {
        var doc = mapper.readTree(get(URI.create(url), "", "application/json"));
        if (!doc.path("ok").asBoolean(false)) throw new Failure("ERROR");
        return doc.path("result");
    }

    URI feedUri(String kind, String endpoint) {
        String value = endpoint == null || endpoint.isBlank()
            ? switch (kind) { case "FED_RSS" -> FED_DEFAULT; case "BLS_RSS" -> BLS_DEFAULT; case "CN_NBS_RSS" -> NBS_DEFAULT; default -> ""; }
            : endpoint.strip();
        try {
            URI uri = URI.create(value);
            if (!https(uri) || uri.getRawFragment() != null || uri.getRawQuery() != null
                || uri.getRawPath().length() > 500 || !uri.normalize().equals(uri)) throw new Failure("INVALID_SOURCE");
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            boolean accepted = switch (kind) {
                case "FED_RSS" -> host.equals(FED) && FED_PATHS.contains(uri.getRawPath());
                case "BLS_RSS" -> host.equals(BLS) && BLS_PATHS.contains(uri.getRawPath());
                case "CN_NBS_RSS" -> host.equals(NBS) && NBS_PATHS.contains(uri.getRawPath());
                case "RSS" -> customHosts.contains(host) && !uri.getRawPath().isBlank()
                    && !host.endsWith(".internal") && !host.endsWith(".local")
                    && !host.equals("api.x.com") && !host.equals("api.telegram.org");
                default -> false;
            };
            if (!accepted) throw new Failure("INVALID_SOURCE");
            return uri;
        } catch (IllegalArgumentException ex) {
            throw new Failure("INVALID_SOURCE");
        }
    }

    private byte[] get(URI uri, String bearer, String accept) throws Exception {
        Response result = transport.get(uri, bearer, accept);
        int status = result.status();
        if (status == 401 || status == 403 || status == 404) throw new Failure("AUTH_REQUIRED");
        if (status == 429) throw new Failure("RATE_LIMITED", retryAfter(result.headers()));
        if (status == 409 && "api.telegram.org".equals(uri.getHost())) throw new Failure("DATA_GAP");
        if (status != 200 || result.body().length > byteLimit(uri)) throw new Failure("ERROR");
        return result.body();
    }

    private static int byteLimit(URI uri) { return NBS.equals(uri.getHost()) ? NBS_MAX_BYTES : MAX_BYTES; }

    private static Duration retryAfter(HttpHeaders headers) {
        try {
            String value = headers.firstValue("Retry-After").orElse("60");
            long seconds = value.matches("[0-9]{1,9}") ? Long.parseLong(value) :
                Duration.between(Instant.now(), ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()).toSeconds();
            return Duration.ofSeconds(Math.clamp(seconds, 1, 86_400));
        } catch (RuntimeException e) {
            return Duration.ofMinutes(1);
        }
    }

    private static String credential(String value, String format) {
        if (value == null || !value.matches(format)) throw new Failure("AUTH_REQUIRED");
        return value;
    }

    private static boolean matchesKeywords(String input, List<String> includes, List<String> excludes) {
        String lower = input.toLowerCase(Locale.ROOT);
        if (excludes != null && excludes.stream().anyMatch(word -> lower.contains(word.toLowerCase(Locale.ROOT)))) return false;
        return includes == null || includes.isEmpty()
            || includes.stream().anyMatch(word -> lower.contains(word.toLowerCase(Locale.ROOT)));
    }

    private static boolean digits(String value) { return value != null && value.matches("[1-9][0-9]{0,18}"); }
    private static boolean predates(Request source, Instant published) { return source.notBefore() != null && published.isBefore(source.notBefore()); }
    private static Element child(Element parent, String name) {
        for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element e && name.equals(e.getLocalName())) return e;
        }
        return null;
    }
    private static String value(Element root, String name) {
        Element el = child(root, name);
        return el == null ? "" : el.getTextContent().strip();
    }
    private static String first(String a, String b) { return a.isBlank() ? b : a; }

    static String cleanTitle(String value) {
        String cleaned = value.replaceAll("[\\p{Cntrl}\\p{Cf}\\s]+", " ").strip();
        int count = cleaned.codePointCount(0, cleaned.length());
        return count > 280 ? cleaned.substring(0, cleaned.offsetByCodePoints(0, 280)) : cleaned;
    }

    private static String language(String candidate, String fallback) {
        return candidate.matches("(?i)[a-z]{2,8}(?:-[a-z0-9]{1,8})?") ? candidate.toLowerCase(Locale.ROOT) : fallback;
    }

    private static Instant time(String value) {
        if (value.isBlank()) return null;
        try { return Instant.parse(value); }
        catch (RuntimeException first) {
            try { return ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant(); }
            catch (RuntimeException second) { return null; }
        }
    }

    private static boolean https(URI uri) {
        return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
            && uri.getRawUserInfo() == null && (uri.getPort() == -1 || uri.getPort() == 443);
    }

    static String articleUrl(String raw, URI base) {
        if (raw == null || raw.isBlank() || raw.length() > 1800) return "";
        try {
            URI uri = base.resolve(raw.strip());
            if (!https(uri) || uri.getHost().endsWith(".local") || uri.getHost().indexOf('.') < 0) return "";
            String query = uri.getRawQuery();
            String filtered = query == null ? "" : Arrays.stream(query.split("&"))
                .filter(p -> !p.toLowerCase(Locale.ROOT).matches("(utm_[^=]*|fbclid|gclid)(=.*)?"))
                .collect(Collectors.joining("&"));
            return "https://" + uri.getHost().toLowerCase(Locale.ROOT)
                + (uri.getRawPath().isEmpty() ? "/" : uri.getRawPath())
                + (filtered.isEmpty() ? "" : "?" + filtered);
        } catch (IllegalArgumentException ex) {
            return "";
        }
    }

    record Response(int status, HttpHeaders headers, byte[] body) {}
    interface Transport { Response get(URI target, String bearer, String accept) throws Exception; }

    private static final class HttpTransport implements Transport {
        private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(Duration.ofSeconds(4)).build();

        @Override
        public Response get(URI target, String bearer, String accept) throws Exception {
            int seconds = NBS.equals(target.getHost()) ? 18 : 8;
            HttpRequest.Builder b = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(seconds)).GET()
                .header("Accept", accept).header("Accept-Encoding", "identity")
                .header("User-Agent", "AlphaRsiX-News/1.0 (read-only feed)");
            if (!bearer.isEmpty()) b.header("Authorization", "Bearer " + bearer);
            var future = http.sendAsync(b.build(), ignored -> new LimitedBody(byteLimit(target)));
            try {
                var result = future.get(seconds + 1, TimeUnit.SECONDS);
                return new Response(result.statusCode(), result.headers(), result.body());
            } finally {
                if (!future.isDone()) future.cancel(true);
            }
        }
    }

    static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private final int maxBytes;
        private Flow.Subscription subscription;
        LimitedBody() { this(MAX_BYTES); }
        LimitedBody(int maxBytes) { this.maxBytes = maxBytes; }
        @Override public CompletionStage<byte[]> getBody() { return body; }
        @Override public void onSubscribe(Flow.Subscription s) { subscription = s; s.request(1); }
        @Override public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer chunk : buffers) {
                int n = chunk.remaining();
                if (n > maxBytes - buffer.size()) {
                    subscription.cancel();
                    body.completeExceptionally(new IllegalStateException("news response exceeds limit"));
                    return;
                }
                byte[] bytes = new byte[n];
                chunk.get(bytes);
                buffer.writeBytes(bytes);
            }
            subscription.request(1);
        }
        @Override public void onError(Throwable error) { body.completeExceptionally(error); }
        @Override public void onComplete() { body.complete(buffer.toByteArray()); }
    }
}
