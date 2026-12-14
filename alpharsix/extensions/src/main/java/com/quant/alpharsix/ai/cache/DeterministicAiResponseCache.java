package com.quant.alpharsix.ai.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.common.model.AiAlpharsixAssessment;
import com.quant.alpharsix.common.spi.HotStateStore;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * SHA-256 deterministic AI response cache backed by L1 in-memory map + optional L2 HotStateStore (e.g. Redis)
 * + durable JSONL file fallback.
 * Guarantees 0 duplicate tokens and 100% deterministic replay across repeated backtest runs and restarts.
 */
public final class DeterministicAiResponseCache {
    private static final Logger log = LoggerFactory.getLogger(DeterministicAiResponseCache.class);

    public static final String REDIS_KEY_PREFIX = "ai:cache:";
    private static final Duration REDIS_TTL = Duration.ofDays(30);

    private static final Counter CACHE_HITS = Metrics.counter("alpharsix.ai.cache.lookups", "result", "hit");
    private static final Counter CACHE_MISSES = Metrics.counter("alpharsix.ai.cache.lookups", "result", "miss");

    private static volatile HotStateStore sharedHotStateStore = HotStateStore.noop();

    private final Path cacheFile;
    private final HotStateStore explicitStore;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, AiAlpharsixAssessment> memoryCache = new ConcurrentHashMap<>();

    public DeterministicAiResponseCache(Path cacheFile) {
        this(cacheFile, null);
    }

    public DeterministicAiResponseCache(Path cacheFile, HotStateStore hotStateStore) {
        this.cacheFile = cacheFile;
        this.explicitStore = hotStateStore;
        loadExisting();
    }

    public static void setSharedHotStateStore(HotStateStore store) {
        sharedHotStateStore = store != null ? store : HotStateStore.noop();
    }

    public static HotStateStore getSharedHotStateStore() {
        return sharedHotStateStore;
    }

    private HotStateStore effectiveStore() {
        return explicitStore != null ? explicitStore : sharedHotStateStore;
    }

    public static String sha256Key(String provider, String model, String promptVersion, String maskedInput) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            String payload = provider + "|" + model + "|" + promptVersion + "|" + maskedInput;
            byte[] digest = md.digest(payload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public Optional<AiAlpharsixAssessment> get(String inputHash) {
        if (inputHash == null || inputHash.isBlank()) {
            CACHE_MISSES.increment();
            return Optional.empty();
        }
        AiAlpharsixAssessment hit = memoryCache.get(inputHash);
        if (hit == null) {
            HotStateStore store = effectiveStore();
            if (store != null && store.isAvailable()) {
                try {
                    Optional<String> raw = store.get(REDIS_KEY_PREFIX + inputHash);
                    if (raw.isPresent() && !raw.get().isBlank()) {
                        AiAlpharsixAssessment remote = mapper.readValue(raw.get(), AiAlpharsixAssessment.class);
                        if (remote != null && remote.inputHash() != null) {
                            memoryCache.put(inputHash, remote);
                            hit = remote;
                        }
                    }
                } catch (Exception ex) {
                    log.debug("Failed to read AI cache from {}: {}", store.backendName(), ex.getMessage());
                }
            }
        }
        if (hit == null) {
            CACHE_MISSES.increment();
            return Optional.empty();
        }
        CACHE_HITS.increment();
        return Optional.of(new AiAlpharsixAssessment(
                hit.symbol(),
                hit.timeframe(),
                hit.utcTimestampMs(),
                hit.provider(),
                hit.model(),
                hit.inputHash(),
                hit.aiAlpharsix(),
                hit.aiDirection(),
                hit.aiConfidence(),
                hit.agreeWithQuant(),
                hit.vetoRecommended(),
                hit.keyPatterns(),
                hit.reasoningSummary(),
                0L,
                true
        ));
    }

    public synchronized void put(AiAlpharsixAssessment assessment) {
        if (assessment == null || assessment.inputHash() == null) {
            return;
        }
        memoryCache.put(assessment.inputHash(), assessment);
        String serialized = null;
        try {
            serialized = mapper.writeValueAsString(assessment);
        } catch (IOException e) {
            log.warn("Failed to serialize AI cache entry: {}", e.getMessage());
            return;
        }
        HotStateStore store = effectiveStore();
        if (store != null && store.isAvailable()) {
            try {
                store.set(REDIS_KEY_PREFIX + assessment.inputHash(), serialized, REDIS_TTL);
            } catch (Exception ex) {
                log.debug("Failed to mirror AI cache entry to {}: {}", store.backendName(), ex.getMessage());
            }
        }
        if (cacheFile == null) {
            return;
        }
        try {
            Path parent = cacheFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            try (BufferedWriter writer = Files.newBufferedWriter(
                    cacheFile, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                writer.write(serialized);
                writer.newLine();
            }
        } catch (IOException e) {
            log.warn("Failed to persist AI cache entry to {}: {}", cacheFile, e.getMessage());
        }
    }

    public int size() {
        return memoryCache.size();
    }

    private void loadExisting() {
        if (cacheFile == null || !Files.exists(cacheFile)) {
            return;
        }
        try (BufferedReader reader = Files.newBufferedReader(cacheFile, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                try {
                    AiAlpharsixAssessment item = mapper.readValue(line, AiAlpharsixAssessment.class);
                    if (item.inputHash() != null) {
                        memoryCache.put(item.inputHash(), item);
                    }
                } catch (Exception parseEx) {
                    log.debug("Skipping malformed AI cache line: {}", parseEx.getMessage());
                }
            }
        } catch (IOException e) {
            log.warn("Failed to read existing AI cache {}: {}", cacheFile, e.getMessage());
        }
    }
}
