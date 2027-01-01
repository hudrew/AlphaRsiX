package com.quant.alpharsix.server.framework.config;

import com.quant.alpharsix.backtest.datasource.ExternalDataSourceHub;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;

@Slf4j
@Configuration(proxyBeanMethods = false)
class RestClientConfig {

    @Bean
    RestClient alphaRsiLoopbackClient(RestClient.Builder builder) {
        var client = HttpClient.newBuilder()
                // Python uvicorn/h11 rejects cleartext HTTP/2 (h2c) Upgrade headers on POST requests
                .version(HttpClient.Version.HTTP_1_1)
                .proxy(HttpClient.Builder.NO_PROXY)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(2))
                .build();
        var factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(20));
        return builder.requestFactory(factory).build();
    }

    @Bean
    RestClient defaultRestClient(RestClient.Builder builder, ExternalDataSourceHub sources) {
        return builder.requestFactory((uri, method) -> {
                    var factory = new JdkClientHttpRequestFactory(sources.httpFactory().clientFor(uri));
                    factory.setReadTimeout(Duration.ofSeconds(20));
                    return factory.createRequest(uri, method);
                })
                .requestInterceptor((request, body, execution) -> {
                    long start = System.nanoTime();
                    try {
                        return execution.execute(request, body);
                    } finally {
                        log.debug("Outbound {} {} took {} ms", request.getMethod(), request.getURI().getHost(),
                                Duration.ofNanos(System.nanoTime() - start).toMillis());
                    }
                })
                .build();
    }
}
