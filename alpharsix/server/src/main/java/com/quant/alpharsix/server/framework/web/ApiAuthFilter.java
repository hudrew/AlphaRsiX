package com.quant.alpharsix.server.framework.web;

import com.quant.alpharsix.backtest.admin.Mt5BacktestService;
import com.quant.alpharsix.backtest.admin.Mt5StrategyControlService;
import com.quant.alpharsix.common.api.ApiResponse;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Same-origin dashboard authentication and separate MT5 client authentication.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
@RequiredArgsConstructor
public class ApiAuthFilter extends OncePerRequestFilter {

    public static final String DASHBOARD_VIEWER_ATTRIBUTE = "alpharsix.dashboard.viewer";

    private static final String DASHBOARD_AUTH = "/internal/dashboard-auth";
    private static final Set<String> VIEWER_PATHS = Set.of(DASHBOARD_AUTH, "/api/research", "/api/research/plan",
            "/api/research/offline", "/api/stream/events",
            "/api/system/status", "/api/mt5/overview", "/api/mt5/backtest/overview",
            "/api/instruments", "/api/alerts", "/api/alerts/quality", "/api/runs",
            "/api/analytics/cross-symbol", "/api/calendar/events", "/api/calendar/outlook",
            "/api/macro/context", "/api/briefings", "/api/ui/preferences", "/api/forecast/accuracy", "/api/news/items", "/api/cross-assets/snapshot");

    private static final java.util.regex.Pattern VIEWER_REPLAY_PATH =
            java.util.regex.Pattern.compile("/api/runs/[a-zA-Z0-9._-]+/replay");

    @org.springframework.beans.factory.annotation.Value("${alpharsix.research.enabled:false}")
    private boolean researchEnabled;
    private final AlpharsixServerProperties properties;
    private final JsonMapper jsonMapper;
    private final Mt5StrategyControlService mt5Control;
    private final Mt5BacktestService mt5Backtest;

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String path = normalizePath(request.getServletPath());
        String method = request.getMethod();
        boolean read = "GET".equals(method) || "HEAD".equals(method);
        if (read && "/actuator/health".equals(path)) {
            filterChain.doFilter(request, response);
            return;
        }
        boolean remote = properties.isRemoteAccess();
        String admin = Objects.toString(properties.getApiToken(), "").trim();
        String viewer = Objects.toString(properties.getViewerToken(), "").trim();
        if ((!remote && (!isLoopbackHost(request.getServerName()) || !isLoopbackPeer(request.getRemoteAddr())))
                || (remote && (admin.isEmpty() || viewer.isEmpty() || equalToken(admin, viewer)))) {
            deny(response, 403, "Dashboard access is disabled for this request");
            return;
        }
        if (path.startsWith("/api/") && "OPTIONS".equals(method)) {
            response.setStatus(HttpServletResponse.SC_NO_CONTENT);
            return;
        }
        if (!read && isCrossOriginBrowserRequest(request)) {
            deny(response, 403, "Cross-origin changes are disabled");
            return;
        }
        if ("POST".equals(method) && isMt5BridgePath(path)) {
            String token = request.getHeader("X-MT5-Bridge-Token");
            boolean agent = path.startsWith("/api/mt5/backtest/");
            String expected = agent ? mt5Backtest.expectedAgentToken() : mt5Control.expectedBridgeToken();
            if ((expected.isEmpty() && remote) || (!expected.isEmpty()
                    && (equalToken(admin, expected) || equalToken(viewer, expected) || !equalToken(token, expected)))) {
                writeDenied(response, 401, Map.of("error", "Unauthorized: invalid X-MT5-Bridge-Token",
                        "code", ErrorCode.MT5_BRIDGE_UNAUTHORIZED.code(), "traceId", TraceIdFilter.currentTraceId()));
                return;
            }
            filterChain.doFilter(request, response);
            return;
        }

        // Only the dedicated handler accepts machine credentials. Never use a dashboard or bridge token.
        if (researchEnabled && "POST".equals(method) && "/api/research/worker".equals(request.getRequestURI())
                && path.equals(request.getRequestURI())) {
            String key = request.getHeader("X-Research-Key");
            if (key == null || key.length() < 32 || key.length() > 256 || equalToken(key, admin)
                    || equalToken(key, viewer) || isBridgeCredential(key)) {
                deny(response, 403, "Research credential required");
                return;
            }
            request.setAttribute("research.key", key);
            filterChain.doFilter(request, response);
            return;
        }
        if (properties.isAuthEnabled()) {
            String auth = request.getHeader("Authorization");
            String basic = decodeBasic(auth);
            if (!matchesRole(auth, basic, "admin", admin) || isBridgeCredential(admin)) {
                if (!matchesRole(auth, basic, "viewer", viewer) || isBridgeCredential(viewer)) {
                    response.setHeader("WWW-Authenticate", "Basic realm=\"Market Alpharsix\", charset=\"UTF-8\"");
                    deny(response, 401, "Unauthorized: missing or invalid credentials");
                    return;
                }
                request.setAttribute("research.key", viewer);
                request.setAttribute(DASHBOARD_VIEWER_ATTRIBUTE, Boolean.TRUE);
                if (!read || !(VIEWER_PATHS.contains(path) || VIEWER_REPLAY_PATH.matcher(path).matches())) {
                    deny(response, 403, "Administrator credentials required");
                    return;
                }
            } else {
                request.setAttribute("research.key", admin);
            }
        }

        if (read && DASHBOARD_AUTH.equals(path)) {
            response.setStatus(HttpServletResponse.SC_NO_CONTENT);
        } else {
            filterChain.doFilter(request, response);
        }
    }

    private void deny(HttpServletResponse response, int status, String message) throws IOException {
        writeDenied(response, status, ApiResponse.fail(ErrorCode.UNAUTHORIZED, message, TraceIdFilter.currentTraceId()));
    }

    private void writeDenied(HttpServletResponse response, int status, Object body) throws IOException {
        response.setStatus(status);
        response.setHeader("Cache-Control", "no-store");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(jsonMapper.writeValueAsString(body));
    }

    private static boolean equalToken(String supplied, String expected) {
        return supplied != null && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                supplied.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean matchesRole(String auth, String basic, String user, String token) {
        return !token.isEmpty() && (equalToken(auth, "Bearer " + token) || equalToken(basic, user + ":" + token));
    }

    private boolean isBridgeCredential(String token) {
        return equalToken(token, mt5Control.expectedBridgeToken()) || equalToken(token, mt5Backtest.expectedAgentToken());
    }

    private static String decodeBasic(String auth) {
        if (auth == null || !auth.regionMatches(true, 0, "Basic ", 0, 6)) return null;
        try {
            return new String(Base64.getDecoder().decode(auth.substring(6)), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static boolean isLoopbackPeer(String address) {
        return "127.0.0.1".equals(address) || "::1".equals(address) || "0:0:0:0:0:0:0:1".equals(address);
    }

    private static boolean isLoopbackHost(String host) {
        return "localhost".equalsIgnoreCase(host) || "[::1]".equals(host) || isLoopbackPeer(host);
    }

    private static boolean isCrossOriginBrowserRequest(HttpServletRequest request) {
        String site = request.getHeader("Sec-Fetch-Site");
        return site != null ? !"same-origin".equals(site) : request.getHeader("Origin") != null;
    }

    public static boolean isMt5BridgePath(String path) {
        return "/api/mt5/bridge/heartbeat".equals(path)
                || "/api/mt5/backtest/agent/heartbeat".equals(path)
                || "/api/mt5/backtest/agent/poll".equals(path)
                || path.matches("/api/mt5/backtest/agent/jobs/[^/]+/(progress|report|curve)")
                || "/api/mt5/backtest/archives/auto-ingest".equals(path)
                || "/api/kline/mt5-ingest".equals(path);
    }

    static String normalizePath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) return "/";
        return rawPath.endsWith("/") && rawPath.length() > 1
                ? rawPath.substring(0, rawPath.length() - 1)
                : rawPath;
    }
}
