package com.quant.alpharsix.ai.rag;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.quant.alpharsix.common.enums.MarketAlpharsix;
import com.quant.alpharsix.common.model.TimeframeAlpharsixState;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Lightweight cosine-similarity RAG store of dimensionless historical market alpharsix archetypes.
 * Provides empirical continuation / mean-reversion win-rate reference without exposing dates or prices.
 */
public final class HistoricalPatternMemoryStore {

    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record PatternArchetype(
            String id,
            String labelCn,
            MarketAlpharsix dominantOutcome,
            double continuationWinRate,
            double reversionWinRate,
            double[] featureVector, // [atrRatio, volPct, er, pos, adxNorm, chopNorm]
            int sampleCount,
            String source           // PRIOR | EMPIRICAL_IS
    ) {
        public PatternArchetype(
                String id,
                String labelCn,
                MarketAlpharsix dominantOutcome,
                double continuationWinRate,
                double reversionWinRate,
                double[] featureVector
        ) {
            this(id, labelCn, dominantOutcome, continuationWinRate, reversionWinRate, featureVector, 0, "PRIOR");
        }
    }

    public record RagMatch(PatternArchetype archetype, double similarity) {}

    private final List<PatternArchetype> archetypes = new CopyOnWriteArrayList<>();

    public HistoricalPatternMemoryStore() {
        // Seed canonical FX/Metals structural archetypes (zero future leakage, pure structural priors)
        archetypes.add(new PatternArchetype(
                "PAT_CLEAN_BREAKOUT", "放量区间外沿干净突破", MarketAlpharsix.HIGH_VOL_TREND,
                0.71, 0.29, new double[]{1.65, 0.88, 0.68, 0.92, 0.36, 0.32}
        ));
        archetypes.add(new PatternArchetype(
                "PAT_BULLDOZER_TREND", "低噪声强有序推土机单边", MarketAlpharsix.HIGH_VOL_TREND,
                0.74, 0.26, new double[]{1.12, 0.72, 0.72, 0.90, 0.32, 0.28}
        ));
        archetypes.add(new PatternArchetype(
                "PAT_LIQUIDITY_SWEEP_TRAP", "流动性扫损假突破(高波低效)", MarketAlpharsix.HIGH_VOL_CHOP,
                0.31, 0.69, new double[]{1.70, 0.86, 0.20, 0.84, 0.19, 0.66}
        ));
        archetypes.add(new PatternArchetype(
                "PAT_WHIPSAW_CHOP", "双向长影线剧烈洗盘", MarketAlpharsix.HIGH_VOL_CHOP,
                0.28, 0.72, new double[]{1.55, 0.82, 0.18, 0.50, 0.16, 0.70}
        ));
        archetypes.add(new PatternArchetype(
                "PAT_QUIET_COMPRESSION", "亚盘低波窄幅压缩", MarketAlpharsix.LOW_VOL_RANGE,
                0.42, 0.58, new double[]{0.62, 0.15, 0.22, 0.50, 0.14, 0.62}
        ));
        archetypes.add(new PatternArchetype(
                "PAT_NORMAL_DRIFT", "常规有序缓步推进", MarketAlpharsix.NORMAL_MOMENTUM,
                0.56, 0.44, new double[]{1.00, 0.50, 0.42, 0.68, 0.22, 0.46}
        ));
    }

    public void addArchetype(PatternArchetype archetype) {
        if (archetype != null) {
            archetypes.removeIf(a -> a.id().equals(archetype.id()));
            archetypes.add(archetype);
        }
    }

    public List<PatternArchetype> listArchetypes() {
        return List.copyOf(archetypes);
    }

    public int loadEmpiricalFromJson(Path path) {
        if (path == null || !Files.exists(path)) {
            return 0;
        }
        try {
            List<PatternArchetype> loaded = JSON.readValue(path.toFile(), new TypeReference<>() {});
            if (loaded == null || loaded.isEmpty()) {
                return 0;
            }
            int added = 0;
            for (PatternArchetype a : loaded) {
                if (a != null && a.id() != null && a.featureVector() != null && a.featureVector().length == 6) {
                    addArchetype(a);
                    added++;
                }
            }
            return added;
        } catch (Exception ignored) {
            return 0;
        }
    }

    public static void saveEmpiricalToJson(Path path, List<PatternArchetype> list) throws IOException {
        if (path == null) return;
        if (path.getParent() != null) {
            Files.createDirectories(path.getParent());
        }
        Path tmp = path.getParent().resolve("." + path.getFileName() + ".tmp_" + System.nanoTime());
        Files.writeString(tmp, JSON.writeValueAsString(list == null ? List.of() : list), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public List<RagMatch> findTopSimilar(TimeframeAlpharsixState state, int topK) {
        double[] query = toVector(state);
        return archetypes.stream()
                .map(a -> new RagMatch(a, cosineSimilarity(query, a.featureVector())))
                .sorted(Comparator.comparingDouble(RagMatch::similarity).reversed())
                .limit(Math.max(1, topK))
                .toList();
    }

    public String formatRagSummary(List<RagMatch> matches) {
        StringBuilder sb = new StringBuilder();
        for (RagMatch m : matches) {
            PatternArchetype a = m.archetype();
            sb.append(String.format(Locale.ROOT,
                    "- %s (%s): sim=%.3f, outcome=%s, contWin=%.0f%%, revWin=%.0f%%\n",
                    a.labelCn(), a.id(), m.similarity(), a.dominantOutcome(),
                    a.continuationWinRate() * 100.0, a.reversionWinRate() * 100.0));
        }
        return sb.toString();
    }

    private static double[] toVector(TimeframeAlpharsixState st) {
        double adxNorm = Double.isNaN(st.adx()) ? 0.25 : Math.min(1.0, st.adx() / 100.0);
        double chopNorm = Double.isNaN(st.choppinessIndex()) ? 0.50 : Math.min(1.0, st.choppinessIndex() / 100.0);
        double posExtreme = Math.max(st.rangePosition(), 1.0 - st.rangePosition());
        return new double[]{
                Math.min(3.0, st.atrRatio()),
                st.volPercentile(),
                st.efficiencyRatio(),
                posExtreme,
                adxNorm,
                chopNorm
        };
    }

    private static double cosineSimilarity(double[] a, double[] b) {
        double dot = 0.0;
        double normA = 0.0;
        double normB = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            normA += a[i] * a[i];
            normB += b[i] * b[i];
        }
        double denom = Math.sqrt(normA) * Math.sqrt(normB);
        return denom < 1e-12 ? 0.0 : dot / denom;
    }
}
