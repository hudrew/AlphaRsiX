package com.quant.alpharsix.server.framework.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import com.quant.alpharsix.server.framework.web.ApiAuthFilter;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * SpringDoc OpenAPI 3.1 metadata and security schema definitions for Swagger UI (/swagger-ui.html).
 */
@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI alpharsixControlPlaneOpenApi() {
        return new OpenAPI()
                .info(new Info()
                        .title("Market Alpharsix Control Plane API")
                        .version("2.2.0")
                        .description("FX & Precious Metals Multi-Timeframe Alpharsix Detection, Streaming Indicators, AI Cognitive Advisor, Backtest Lab & Local MT5 Control Plane (Spring Boot 4.2.0 + Java 25)"))
                .components(new Components()
                        .addSecuritySchemes("BearerAuth", new SecurityScheme()
                                .type(SecurityScheme.Type.HTTP)
                                .scheme("bearer")
                                .bearerFormat("Token")
                                .description("Optional ADMIN_API_TOKEN bearer authentication"))
                        .addSecuritySchemes("Mt5BridgeToken", new SecurityScheme()
                                .type(SecurityScheme.Type.APIKEY)
                                .in(SecurityScheme.In.HEADER)
                                .name("X-MT5-Bridge-Token")
                                .description("Optional MT5_BRIDGE_TOKEN for local EA & Tester Agent callbacks")));
    }

    @Bean
    OpenApiCustomizer credentialSchemes() {
        return document -> document.getPaths().forEach((path, item) -> {
            if (!path.startsWith("/api/") || path.equals("/api/system/status")) return;
            item.readOperationsMap().forEach((method, operation) -> {
                boolean bridge = "POST".equals(method.name()) && ApiAuthFilter.isMt5BridgePath(path);
                operation.addSecurityItem(new SecurityRequirement().addList(bridge ? "Mt5BridgeToken" : "BearerAuth"));
            });
        });
    }
}
