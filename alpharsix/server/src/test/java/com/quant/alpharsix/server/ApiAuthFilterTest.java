package com.quant.alpharsix.server;

import com.quant.alpharsix.backtest.admin.Mt5BacktestService;
import com.quant.alpharsix.backtest.admin.Mt5StrategyControlService;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import com.quant.alpharsix.server.framework.web.ApiAuthFilter;
import com.quant.alpharsix.server.framework.web.TraceIdFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ApiAuthFilterTest {
    private final AlpharsixServerProperties properties = new AlpharsixServerProperties();
    private Mt5StrategyControlService control;
    private Mt5BacktestService tester;
    private ApiAuthFilter filter;

    @BeforeEach
    void createFixture(@TempDir Path temp) {
        control = new Mt5StrategyControlService(temp.resolve("mt5-strategies.yaml"), temp, null);
        tester = new Mt5BacktestService(temp.resolve("mt5-backtest.yaml"), temp, null, null);
        filter = new ApiAuthFilter(properties, JsonMapper.builder().build(), control, tester);
    }

    @AfterEach
    void closeFixture() {
        tester.close();
        control.close();
    }

    @Test
    void localModeRequiresLoopbackAndRemoteModeRequiresDistinctConfiguredCredentials() throws Exception {
        assertEquals(200, request(filter, "localhost", "127.0.0.1", "GET", "/api/mt5/overview", null, null, null));
        assertEquals(403, request(filter, "dashboard.example", "127.0.0.1", "GET", "/internal/dashboard-auth", null, null, null));
        assertEquals(403, request(filter, "localhost", "192.0.2.10", "GET", "/api/mt5/overview", null, null, null));

        properties.setRemoteAccess(true);
        properties.setApiToken("fixture-admin");
        assertEquals(403, remote(filter, "GET", "/api/mt5/overview", "Bearer fixture-admin", null, null));
        properties.setViewerToken("fixture-admin");
        assertEquals(403, remote(filter, "GET", "/api/mt5/overview", "Bearer fixture-admin", null, null));
        assertEquals(200, remote(filter, "GET", "/actuator/health", null, null, null));
    }

    @Test
    void headerAuthenticationSeparatesViewerAndManagementIncludingSse() throws Exception {
        enableRemote();
        String viewer = basic("viewer:fixture-viewer");
        assertEquals(204, remote(filter, "GET", "/internal/dashboard-auth", viewer, null, null));
        assertEquals(200, remote(filter, "GET", "/api/cross-assets/snapshot", viewer, null, null));
        assertEquals(401, remote(filter, "GET", "/api/cross-assets/snapshot", null, null, null));
        assertEquals(403, remote(filter, "POST", "/api/cross-assets/snapshot", viewer, null, "same-origin"));
        assertEquals(200, remote(filter, "GET", "/api/stream/events", viewer, null, null));
        assertEquals(401, remote(filter, "GET", "/api/stream/events", null, null, null));
        assertEquals(200, remote(filter, "GET", "/api/runs/history-one/replay", viewer, null, null));
        assertEquals(403, remote(filter, "GET", "/api/runs/history-one/report/summary", viewer, null, null));
        assertEquals(403, remote(filter, "POST", "/api/runs/history-one/activate", viewer, null, "same-origin"));
        assertEquals(403, remote(filter, "PUT", "/api/mt5/global", viewer, null, "same-origin"));
        assertEquals(403, remote(filter, "GET", "/api/system/config-history/diff", viewer, null, null));
        assertEquals(403, remote(filter, "PUT", "/api/mt5/global", basic("admin:fixture-admin"), null, "cross-site"));
        assertEquals(200, remote(filter, "PUT", "/api/mt5/global", basic("admin:fixture-admin"), null, "same-origin"));
        assertEquals(200, remote(filter, "GET", "/api/ui/preferences", viewer, null, null));
        assertEquals(403, remote(filter, "PUT", "/api/ui/preferences", viewer, null, "same-origin"));
        assertEquals(200, remote(filter, "PUT", "/api/ui/preferences", basic("admin:fixture-admin"), null, "same-origin"));
    }

    @Test
    void newsFeedAllowsViewerButSourceAndOutboundOperationsRequireAdmin() throws Exception {
        enableRemote();
        String viewer = basic("viewer:fixture-viewer");
        String admin = basic("admin:fixture-admin");
        assertEquals(200, remote(filter, "GET", "/api/news/items", viewer, null, null));
        assertEquals(401, remote(filter, "GET", "/api/news/items", null, null, null));
        assertEquals(403, remote(filter, "GET", "/api/news/sources", viewer, null, null));
        assertEquals(403, remote(filter, "POST", "/api/news/sources/fed/test", viewer, null, "same-origin"));
        assertEquals(403, remote(filter, "PUT", "/api/news/sources/fed", admin, null, "cross-site"));
        assertEquals(200, remote(filter, "PUT", "/api/news/sources/fed", admin, null, "same-origin"));
    }

    @Test
    void bridgeRequiresItsOwnCredentialInRemoteMode() throws Exception {
        enableRemote();
        String heartbeat = "/api/mt5/bridge/heartbeat";
        assertEquals(401, remote(filter, "POST", heartbeat, null, null, null));
        control.updateGlobalSettings(Map.of("bridgeToken", "fixture-bridge"));
        assertEquals(401, remote(filter, "POST", heartbeat, "Bearer fixture-admin", null, null));
        assertEquals(200, remote(filter, "POST", heartbeat, null, "fixture-bridge", null));
        assertEquals(401, remote(filter, "PUT", "/api/mt5/global", null, "fixture-bridge", null));
        properties.setApiToken("fixture-bridge");
        assertEquals(401, remote(filter, "POST", heartbeat, null, "fixture-bridge", null));
        assertEquals(401, remote(filter, "PUT", "/api/mt5/global", "Bearer fixture-bridge", null, null));
    }

    @Test
    void loopbackAgentPollRejectsEmptyMissingOrCorruptConfigTokens(@TempDir Path temp) throws Exception {
        String poll = "/api/mt5/backtest/agent/poll";
        assertEquals("", tester.expectedAgentToken(), "Fixture starts with the default empty agent token");
        assertEquals(401, request(filter, "localhost", "127.0.0.1", "POST", poll, null, null, null),
                "Missing agent token must not reach poll");
        assertEquals(401, request(filter, "localhost", "127.0.0.1", "POST", poll, null, "", null),
                "Empty agent token must not reach poll");

        var btCfg = new Mt5BacktestService.Mt5BacktestConfig();
        btCfg.setAgentToken("fixture-agent-token");
        tester.updateConfig(btCfg);
        assertEquals(401, request(filter, "localhost", "127.0.0.1", "POST", poll, null, null, null));
        assertEquals(401, request(filter, "localhost", "127.0.0.1", "POST", poll, null, "", null));
        assertEquals(401, request(filter, "localhost", "127.0.0.1", "POST", poll, null, "wrong-token", null));
        assertEquals(200, request(filter, "localhost", "127.0.0.1", "POST", poll, null, "fixture-agent-token", null));

        Path corruptYaml = temp.resolve("mt5-backtest-corrupt.yaml");
        java.nio.file.Files.writeString(corruptYaml, """
                agentToken: fixture-agent-token
                : : broken
                """);
        try (Mt5BacktestService corrupt = new Mt5BacktestService(corruptYaml, temp.resolve("corrupt-out"), null, null)) {
            ApiAuthFilter corruptFilter = new ApiAuthFilter(properties, JsonMapper.builder().build(), control, corrupt);
            assertEquals(401, request(corruptFilter, "localhost", "127.0.0.1", "POST", poll, null, null, null),
                    "Corrupt backtest config must not let a missing token reach poll");
            assertEquals(401, request(corruptFilter, "localhost", "127.0.0.1", "POST", poll, null, "fixture-agent-token", null),
                    "Corrupt backtest config must fail the agent token check on the HTTP poll path");
        }
    }

    @Test
    void alphaRsiReceiptRequiresBridgeTokenWhenAuthEnabledAndMonteCarloAllowsViewer() throws Exception {
        enableRemote();
        String viewer = basic("viewer:fixture-viewer");
        String admin = basic("admin:fixture-admin");
        String receiptPath = "/api/mt5/alpha-rsi/campaigns/camp_1/receipt";
        String mcPath = "/api/mt5/alpha-rsi/verification/monte-carlo";

        // Monte Carlo is read-only POST: VIEWER allowed, unauthenticated rejected
        assertEquals(200, remote(filter, "POST", mcPath, viewer, null, "same-origin"));
        assertEquals(401, remote(filter, "POST", mcPath, null, null, "same-origin"));
        // Write paths stay forbidden for VIEWER
        assertEquals(403, remote(filter, "POST", "/api/mt5/alpha-rsi/campaigns", viewer, null, "same-origin"));
        assertEquals(200, remote(filter, "POST", "/api/mt5/alpha-rsi/campaigns", admin, null, "same-origin"));

        // Receipt requires dedicated agent token even on loopback when auth is enabled
        assertEquals(401, request(filter, "localhost", "127.0.0.1", "POST", receiptPath, null, null, null));
        assertEquals(401, remote(filter, "POST", receiptPath, admin, null, "same-origin"));
        var btCfg = new Mt5BacktestService.Mt5BacktestConfig();
        btCfg.setAgentToken("fixture-agent-token");
        tester.updateConfig(btCfg);
        assertEquals(401, request(filter, "localhost", "127.0.0.1", "POST", receiptPath, null, "wrong-token", null));
        assertEquals(200, request(filter, "localhost", "127.0.0.1", "POST", receiptPath, null, "fixture-agent-token", null));
        assertEquals(200, remote(filter, "POST", receiptPath, null, "fixture-agent-token", null));
    }

    private void enableRemote() {
        properties.setRemoteAccess(true);
        properties.setApiToken("fixture-admin");
        properties.setViewerToken("fixture-viewer");
    }

    private int remote(ApiAuthFilter filter, String method, String path, String auth, String bridge, String site)
            throws Exception {
        return request(filter, "dashboard.example", "127.0.0.1", method, path, auth, bridge, site);
    }

    private static int request(ApiAuthFilter filter, String host, String peer, String method, String path,
                               String auth, String bridge, String site) throws Exception {
        var request = new MockHttpServletRequest(method, path);
        request.setServletPath(path);
        request.setServerName(host);
        request.setRemoteAddr(peer);
        if (auth != null) request.addHeader("Authorization", auth);
        if (bridge != null) request.addHeader("X-MT5-Bridge-Token", bridge);
        if (site != null) request.addHeader("Sec-Fetch-Site", site);
        if ("/api/stream/events".equals(path)) request.addParameter("token", "fixture-admin");
        var response = new MockHttpServletResponse();
        new TraceIdFilter().doFilter(request, response,
                (req, res) -> filter.doFilter(req, res, (authenticatedRequest, authenticatedResponse) -> {}));
        return response.getStatus();
    }

    private static String basic(String value) {
        return "Basic " + Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }
}
