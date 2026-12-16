package com.quant.alpharsix.server.controller;

import com.quant.alpharsix.backtest.admin.ForecastAccuracyTracker;
import com.quant.alpharsix.server.service.AlpharsixPortalContext;
import io.swagger.v3.oas.annotations.Operation;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

@RestController
@RequiredArgsConstructor
public class ForecastAccuracyController {
    private final AlpharsixPortalContext ctx;

    @GetMapping("/api/forecast/accuracy")
    @Operation(summary = "Read aggregate forecast outcomes; unverified observations remain pending")
    public ForecastAccuracyTracker.Summary read() throws IOException {
        return ctx.forecastAccuracySummary();
    }
}
