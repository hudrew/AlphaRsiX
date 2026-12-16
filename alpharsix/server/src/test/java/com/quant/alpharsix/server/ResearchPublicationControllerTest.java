package com.quant.alpharsix.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.quant.alpharsix.server.controller.ResearchController;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.service.ResearchTaskService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ResearchPublicationControllerTest {
    @Test
    void missingVerifiedReceiptReturnsConflict() throws Exception {
        var service = mock(ResearchTaskService.class);
        var controller = new ResearchController(service);
        var request = new MockHttpServletRequest();
        request.setAttribute("research.key", "synthetic-test-key");
        var task = UUID.randomUUID();
        JsonNode denied = JsonYamlUtils.jsonMapper().createObjectNode().put("error", 409);
        when(service.execute("synthetic-test-key", "publish", Map.of("id", task))).thenReturn(denied);
        assertEquals(409, controller.change(request, task, "publish").getStatusCode().value());
    }
}
