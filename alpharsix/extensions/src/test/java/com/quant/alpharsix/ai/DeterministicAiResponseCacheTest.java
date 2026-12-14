package com.quant.alpharsix.ai;

import com.quant.alpharsix.ai.cache.DeterministicAiResponseCache;
import com.quant.alpharsix.common.enums.MarketDirection;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.enums.Timeframe;
import com.quant.alpharsix.common.model.AiAlpharsixAssessment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class DeterministicAiResponseCacheTest {

    @Test
    void sha256CachePersistsAndReplaysDeterministically(@TempDir Path tempDir) {
        Path cacheFile = tempDir.resolve("ai_cache.jsonl");
        String hash = DeterministicAiResponseCache.sha256Key("dashscope", "qwen-plus", "v1.8", "masked-payload-1");

        DeterministicAiResponseCache cache1 = new DeterministicAiResponseCache(cacheFile);
        assertTrue(cache1.get(hash).isEmpty());

        AiAlpharsixAssessment stored = new AiAlpharsixAssessment(
                "XAUUSD", Timeframe.M15, 1_767_571_200_000L,
                "dashscope", "qwen-plus", hash,
                MarketAlpharsix.HIGH_VOL_TREND, MarketDirection.BULLISH, 0.82,
                true, false, List.of("放量区间外沿干净突破"), "多周期共振确认突破", 320L, false
        );
        cache1.put(stored);

        // Reload in new instance -> must hit with fromCache=true and 0ms latency
        DeterministicAiResponseCache cache2 = new DeterministicAiResponseCache(cacheFile);
        Optional<AiAlpharsixAssessment> hit = cache2.get(hash);
        assertTrue(hit.isPresent());
        assertTrue(hit.get().fromCache());
        assertEquals(0L, hit.get().latencyMs());
        assertEquals(MarketAlpharsix.HIGH_VOL_TREND, hit.get().aiAlpharsix());
        assertEquals("多周期共振确认突破", hit.get().reasoningSummary());
    }
}
