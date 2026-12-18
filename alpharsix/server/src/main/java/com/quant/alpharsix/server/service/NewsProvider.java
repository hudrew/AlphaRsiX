package com.quant.alpharsix.server.service;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/** A bounded, read-only request to one independently authorized provider. */
public interface NewsProvider {
    boolean supports(String kind);
    Batch fetch(Request request) throws Failure;

    record Request(String kind, String endpoint, String account, String credential, String cursor,
                   boolean probe, Instant notBefore, List<String> includeKeywords, List<String> excludeKeywords) {
        @Override
        public String toString() {
            return "NewsRequest[kind=" + kind + ", probe=" + probe + "]";
        }
    }

    record MarketQuote(Double up, Double down, Instant deadline, Instant updatedAt, String state,
                       String labelA, String labelB, String quoteType, String quoteState) {
        public MarketQuote(Double up, Double down, Instant deadline, Instant updatedAt, String state,
                           String labelA, String labelB, String quoteType) {
            this(up, down, deadline, updatedAt, state, labelA, labelB, quoteType, null);
        }
        public MarketQuote(Double up, Double down, Instant deadline, Instant updatedAt, String state) {
            this(up, down, deadline, updatedAt, state, "Up", "Down", "OUTCOME_PRICE");
        }
    }

    record Article(String externalId, String title, String url, Instant publishedAt, String category, String language,
                   MarketQuote market) {
        public Article(String externalId, String title, String url, Instant publishedAt, String category, String language) {
            this(externalId, title, url, publishedAt, category, language, null);
        }
    }

    record Batch(List<Article> articles, String cursor) {}

    final class Failure extends RuntimeException {
        private final String status;
        private final Duration retryAfter;

        public Failure(String status) {
            this(status, null);
        }

        public Failure(String status, Duration retryAfter) {
            super("News provider failed");
            this.status = status;
            this.retryAfter = retryAfter;
        }

        public String status() { return status; }
        public Duration retryAfter() { return retryAfter; }
    }
}
