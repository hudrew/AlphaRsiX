package com.quant.alpharsix.server;

import com.quant.alpharsix.server.controller.ResearchController;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.service.ResearchTaskService;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Map;
import java.util.UUID;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class ResearchFactorTrainControllerTest {
    @Test
    void submitsOnlyTheRequestedBuiltinAndRegisteredExperiment() throws Exception {
        var service = mock(ResearchTaskService.class);
        var mvc = MockMvcBuilders.standaloneSetup(new ResearchController(service)).build();
        UUID id = UUID.randomUUID();
        var result = JsonYamlUtils.jsonMapper().createObjectNode().put("id", id.toString()).put("factor", "rev_01");
        when(service.execute("fixture", "factor_submit", Map.of("experiment", id, "factor", "rev_01"))).thenReturn(result);
        mvc.perform(post("/api/research/factor-train").requestAttr("research.key", "fixture")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"experiment\":\"" + id + "\",\"factor\":\"rev_01\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.factor").value("rev_01"));
        mvc.perform(post("/api/research/factor-train").requestAttr("research.key", "fixture")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"experiment\":\"" + id + "\",\"factor\":\"custom\"}"))
                .andExpect(status().isBadRequest());
        verify(service).execute("fixture", "factor_submit", Map.of("experiment", id, "factor", "rev_01"));
        verifyNoMoreInteractions(service);
    }
}
