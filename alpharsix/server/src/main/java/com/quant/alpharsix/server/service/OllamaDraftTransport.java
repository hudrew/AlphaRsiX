package com.quant.alpharsix.server.service;

import com.quant.alpharsix.server.framework.util.JsonYamlUtils;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.util.Map;

@FunctionalInterface
interface OllamaDraftTransport {
    int MAX_RESPONSE = 12 * 1024;

    String generate(Map<String, Object> payload) throws IOException;

    static OllamaDraftTransport loopback() {
        return local(URI.create("http://127.0.0.1:11434/api/generate"));
    }

    // Only production loopback and loopback test fixtures are supported; no user-supplied endpoint.
    static OllamaDraftTransport local(URI endpoint) {
        if (!"http".equals(endpoint.getScheme()) || !"127.0.0.1".equals(endpoint.getHost())
                || !"/api/generate".equals(endpoint.getRawPath()) || endpoint.getRawUserInfo() != null
                || endpoint.getRawQuery() != null || endpoint.getRawFragment() != null || endpoint.getPort() < 1) {
            throw new IllegalArgumentException("Expected a local Ollama endpoint");
        }
        return payload -> send(endpoint, payload);
    }

    private static String send(URI endpoint, Map<String, Object> payload) throws IOException {
        byte[] input = JsonYamlUtils.jsonMapper().writeValueAsBytes(payload);
        var connection = (HttpURLConnection) endpoint.toURL().openConnection(Proxy.NO_PROXY);
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(1000);
            connection.setReadTimeout(5500);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(input.length);
            try (var out = connection.getOutputStream()) {
                out.write(input);
            }
            if (connection.getResponseCode() != 200) throw new IOException("Non-success model response");
            try (var body = connection.getInputStream()) {
                byte[] bytes = body.readNBytes(MAX_RESPONSE + 1);
                if (bytes.length > MAX_RESPONSE) throw new IOException("Model response too large");
                var doc = JsonYamlUtils.jsonMapper().readTree(bytes);
                if (doc == null || !doc.path("done").isBoolean() || !doc.path("done").booleanValue()
                        || !doc.path("response").isTextual()) throw new IOException("Incomplete model response");
                return doc.path("response").textValue();
            }
        } finally {
            connection.disconnect();
        }
    }
}
