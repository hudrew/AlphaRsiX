package com.quant.alpharsix.server;

import com.quant.alpharsix.server.controller.ResearchController;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.OngoingStubbing;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;

import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ResearchPublicationControllerTest {
    private final JdbcClient jdbc = mock(JdbcClient.class, RETURNS_DEEP_STUBS);
    private final ResearchController controller = new ResearchController(true,
            new StaticListableBeanFactory(Map.of("researchDb", jdbc)).getBeanProvider(JdbcClient.class));
    private final UUID task = UUID.randomUUID();

    @Test
    void publicationRequiresAnApprovedIndependentReceipt() throws Exception {
        publicationQuery().thenThrow(sqlFailure("P0409"));
        var response = controller.change(authorizedRequest(), task, "publish");
        assertEquals(409, response.getStatusCode().value());
        assertEquals(Map.of("error", "发布需要已批准且独立核验的制品回执"), response.getBody());
    }

    @Test
    void unrelatedDatabaseFailuresPropagate() {
        publicationQuery().thenThrow(sqlFailure("08006"));
        assertThrows(UncategorizedSQLException.class,
                () -> controller.change(authorizedRequest(), task, "publish"));
    }

    private OngoingStubbing<String> publicationQuery() {
        return when(jdbc.sql(anyString()).params(anyString(), eq("publish"), anyString())
                .query(String.class).single());
    }

    private static UncategorizedSQLException sqlFailure(String state) {
        return new UncategorizedSQLException("publish", null, new SQLException("database rejected publication", state));
    }

    private static MockHttpServletRequest authorizedRequest() {
        var request = new MockHttpServletRequest();
        request.setAttribute("research.key", "synthetic-test-key");
        return request;
    }
}
