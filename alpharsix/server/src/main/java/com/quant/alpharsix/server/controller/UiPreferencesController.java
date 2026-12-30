package com.quant.alpharsix.server.controller;

import com.quant.alpharsix.backtest.admin.AdminEventBus;
import com.quant.alpharsix.server.framework.aop.AuditLog;
import com.quant.alpharsix.server.service.UiPreferencesService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Map;

@Tag(name = "UI Preferences")
@RestController
@RequestMapping("/api/ui/preferences")
@RequiredArgsConstructor
public class UiPreferencesController {
    private final UiPreferencesService preferences;
    private final AdminEventBus eventBus;

    @Operation(summary = "Read UI preferences")
    @GetMapping
    public Map<String, Object> getPreferences() throws IOException {
        return preferences.read();
    }

    @AuditLog(module = "CONFIG", action = "UPDATE_UI_PREFERENCES")
    @Operation(summary = "Update UI preferences")
    @PutMapping
    public Map<String, Object> putPreferences(@RequestBody(required = false) Object body) throws IOException {
        var response = preferences.update(body);
        if (eventBus != null) {
            eventBus.publish("CONFIG_CHANGED", Map.of("configKey", "ui_preferences"));
        }
        return response;
    }
}
