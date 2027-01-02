package com.quant.alpharsix.server.service;

import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.quant.alpharsix.server.service.AlphaRsiPolicyGuard.nullableDouble;
import static com.quant.alpharsix.server.service.AlphaRsiPolicyGuard.sha256Hex;

/**
 * Candidate parent selector (3D Pareto + crowding-distance rotation), version-compatible history collector,
 * L1 bounded mutation planner, and consecutive-failure counter extracted from
 * {@link AlphaRsiCampaignOrchestrator} (Architecture Refactoring Plan P1-A2).
 */
@Slf4j
final class CampaignCandidatePlanner {

    private final AlphaRsiStore store;
    private final AlphaRsiSidecarClient sidecarClient;

    CampaignCandidatePlanner(AlphaRsiStore store, AlphaRsiSidecarClient sidecarClient) {
        this.store = store;
        this.sidecarClient = sidecarClient;
    }

    Map<String, Object> proposeL1Mutation(
            AlphaRsiDtos.CampaignRecord campaign,
            AlphaRsiDtos.EaProfileRecord profile,
            int generation,
            int maxMutatedParams,
            Map<String, Object> hypothesis) {
        Map<String, Object> pyPayload = new LinkedHashMap<>();
        pyPayload.put("symbol", campaign.symbol());
        pyPayload.put("dataset_role", campaign.datasetRole());
        pyPayload.put("generation", generation);
        pyPayload.put("base_set_content", profile.baseSetContent());
        pyPayload.put("param_bounds", profile.paramBounds());
        pyPayload.put("max_mutated_params", maxMutatedParams);
        if (campaign.timeframe() != null && !campaign.timeframe().isBlank()) {
            pyPayload.put("timeframe", campaign.timeframe());
        }
        if (campaign.targetParamKeys() != null && !campaign.targetParamKeys().isEmpty()) {
            pyPayload.put("target_param_keys", campaign.targetParamKeys());
        }
        if (campaign.researchPrompt() != null && !campaign.researchPrompt().isBlank()) {
            pyPayload.put("research_prompt", campaign.researchPrompt());
        }
        if (hypothesis != null) pyPayload.put("hypothesis", hypothesis);

        var remote = sidecarClient != null ? sidecarClient.proposeL1(pyPayload) : java.util.Optional.<Map<String, Object>>empty();
        if (remote.isPresent()) {
            return remote.get();
        }
        log.warn("Python AI Harness unavailable for propose-l1, using deterministic Java fallback");
        String fallbackDiff = "--- base.set (" + campaign.symbol() + ")\n+++ gen_" + generation + ".set\n; java deterministic fallback";
        return Map.of(
                "mutation_diff_text", fallbackDiff,
                "artifact_sha256", sha256Hex(profile.baseSetContent() + "\n;gen=" + generation),
                "rationale", "Java deterministic L1 fallback for gen " + generation
        );
    }

    /**
     * Collects history trials for optimizer guidance strictly within the SAME immutable strategyVersionId
     * and compatible search space / baseSet / symbol / level / policy / datasetVersion (Doc 23 §4.1–§4.2).
     */
    List<AlphaRsiDtos.TrialRecord> collectCompatibleVersionHistory(
            AlphaRsiDtos.CampaignRecord current,
            List<AlphaRsiDtos.TrialRecord> currentCampaignTrials,
            int limit) {
        List<AlphaRsiDtos.TrialRecord> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (currentCampaignTrials != null) {
            for (AlphaRsiDtos.TrialRecord t : currentCampaignTrials) {
                if (out.size() >= limit) return out;
                if (seen.add(t.trialId())) {
                    out.add(t);
                }
            }
        }
        if (current == null
                || current.legacyUnverified()
                || current.strategyVersionId() == null
                || current.strategyVersionId().isBlank()
                || out.size() >= limit) {
            return out;
        }
        for (AlphaRsiDtos.CampaignRecord sibling : store.listCampaignsByVersion(current.strategyVersionId())) {
            if (sibling.campaignId().equals(current.campaignId()) || sibling.legacyUnverified()) {
                continue;
            }
            if (!isCompatibleSiblingCampaign(current, sibling)) {
                continue;
            }
            for (AlphaRsiDtos.TrialRecord tr : store.listTrials(sibling.campaignId())) {
                if (out.size() >= limit) return out;
                if (tr.strategyVersionId() != null && !current.strategyVersionId().equals(tr.strategyVersionId())) {
                    continue;
                }
                if (seen.add(tr.trialId())) {
                    out.add(tr);
                }
            }
        }
        return out;
    }

    static boolean isCompatibleSiblingCampaign(
            AlphaRsiDtos.CampaignRecord a,
            AlphaRsiDtos.CampaignRecord b) {
        if (a == null || b == null) return false;
        if (!Objects.equals(a.strategyVersionId(), b.strategyVersionId())) return false;
        if (!Objects.equals(a.symbol(), b.symbol())) return false;
        if (!Objects.equals(normTimeframe(a.timeframe()), normTimeframe(b.timeframe()))) return false;
        if (!Objects.equals(a.evolutionLevel(), b.evolutionLevel())) return false;
        if (!Objects.equals(a.baseSetSha256(), b.baseSetSha256())) return false;
        if (!Objects.equals(a.searchSpaceSha256(), b.searchSpaceSha256())) return false;
        if (!Objects.equals(a.policySha256(), b.policySha256())) return false;
        return Objects.equals(a.datasetVersionSha256(), b.datasetVersionSha256());
    }

    private static String normTimeframe(String tf) {
        return (tf == null || tf.isBlank()) ? "" : tf.trim().toUpperCase(java.util.Locale.ROOT);
    }

    /**
     * Full-identity experiment fingerprint for verified evidence deduplication (Doc 24 §4.2).
     * Any change in strategy version, manifest, Core hash, full artifact, symbol, timeframe,
     * data window/version, WFA folds/embargo, or cost/gate policy automatically invalidates cache hits.
     */
    static String computeExperimentFingerprint(
            AlphaRsiDtos.CampaignRecord campaign,
            AlphaRsiDtos.EaProfileRecord profile,
            String artifactSha256) {
        String key = String.join("|",
                String.valueOf(campaign != null ? campaign.strategyVersionId() : ""),
                String.valueOf(campaign != null ? campaign.manifestSha256() : ""),
                String.valueOf(profile != null ? profile.coreManifestSha256() : ""),
                String.valueOf(artifactSha256 != null ? artifactSha256.trim().toLowerCase(java.util.Locale.ROOT) : ""),
                String.valueOf(campaign != null ? campaign.symbol() : ""),
                normTimeframe(campaign != null ? campaign.timeframe() : null),
                String.valueOf(campaign != null ? campaign.evolutionLevel() : ""),
                String.valueOf(campaign != null ? campaign.datasetRole() : ""),
                String.valueOf(campaign != null ? campaign.datasetVersionSha256() : ""),
                String.valueOf(campaign != null ? campaign.trainStartUtcMs() : 0L),
                String.valueOf(campaign != null ? campaign.trainEndUtcMs() : 0L),
                String.valueOf(campaign != null ? campaign.validStartUtcMs() : 0L),
                String.valueOf(campaign != null ? campaign.validEndUtcMs() : 0L),
                String.valueOf(campaign != null ? campaign.wfaFolds() : 0),
                String.valueOf(campaign != null ? campaign.embargoSec() : 0),
                String.valueOf(campaign != null ? campaign.policySha256() : "")
        );
        return sha256Hex(key);
    }

    /**
     * Finds a previously verified real-MT5 trial matching the exact experiment identity (Doc 24 §4.2).
     * Strictly limited to TRAIN_VALID (never caches HOLDOUT), non-legacy frozen versions, identical
     * train/valid windows/folds/embargo/policy/dataset/version/manifest/artifact, and real MT5 evidence.
     */
    AlphaRsiDtos.TrialRecord findVerifiedCachedTrial(
            AlphaRsiDtos.CampaignRecord current,
            List<AlphaRsiDtos.TrialRecord> currentCampaignTrials,
            String artifactSha256) {
        if (current == null
                || current.legacyUnverified()
                || !"TRAIN_VALID".equalsIgnoreCase(current.datasetRole())
                || current.strategyVersionId() == null
                || current.strategyVersionId().isBlank()
                || artifactSha256 == null
                || artifactSha256.isBlank()) {
            return null;
        }
        String targetSha = artifactSha256.trim().toLowerCase(java.util.Locale.ROOT);
        List<AlphaRsiDtos.TrialRecord> candidates = new ArrayList<>();
        if (currentCampaignTrials != null) {
            candidates.addAll(currentCampaignTrials);
        }
        for (AlphaRsiDtos.CampaignRecord sibling : store.listCampaignsByVersion(current.strategyVersionId())) {
            if (sibling.campaignId().equals(current.campaignId()) || sibling.legacyUnverified()) {
                continue;
            }
            if (!isExactExperimentCompatible(current, sibling)) {
                continue;
            }
            candidates.addAll(store.listTrials(sibling.campaignId()));
        }
        for (AlphaRsiDtos.TrialRecord tr : candidates) {
            if (tr == null || !Boolean.TRUE.equals(tr.compilePassed())) {
                continue;
            }
            if (tr.guardrailReport() != null && Boolean.TRUE.equals(tr.guardrailReport().get("cache_hit"))) {
                continue;
            }
            boolean hasRealMt5Evidence = (tr.mt5JobId() != null && !tr.mt5JobId().isBlank())
                    && tr.oosMetrics() != null && !tr.oosMetrics().isEmpty();
            if (!hasRealMt5Evidence) {
                continue;
            }
            if (tr.strategyVersionId() != null && !current.strategyVersionId().equals(tr.strategyVersionId())) {
                continue;
            }
            if (current.manifestSha256() != null && tr.manifestSha256() != null
                    && !current.manifestSha256().equalsIgnoreCase(tr.manifestSha256())) {
                continue;
            }
            if (tr.artifactSha256() != null && targetSha.equalsIgnoreCase(tr.artifactSha256().trim())) {
                return tr;
            }
        }
        return null;
    }

    static boolean isExactExperimentCompatible(
            AlphaRsiDtos.CampaignRecord a,
            AlphaRsiDtos.CampaignRecord b) {
        if (!isCompatibleSiblingCampaign(a, b)) return false;
        if (!Objects.equals(a.manifestSha256(), b.manifestSha256())) return false;
        if (!"TRAIN_VALID".equalsIgnoreCase(a.datasetRole()) || !"TRAIN_VALID".equalsIgnoreCase(b.datasetRole())) {
            return false;
        }
        return a.trainStartUtcMs() == b.trainStartUtcMs()
                && a.trainEndUtcMs() == b.trainEndUtcMs()
                && a.validStartUtcMs() == b.validStartUtcMs()
                && a.validEndUtcMs() == b.validEndUtcMs()
                && a.wfaFolds() == b.wfaFolds()
                && a.embargoSec() == b.embargoSec();
    }

    static boolean isBaselineTrial(AlphaRsiDtos.TrialRecord t) {
        return t != null && t.hypothesis() != null && Boolean.TRUE.equals(t.hypothesis().get("isBaseline"));
    }

    static double extractRankingFitness(AlphaRsiDtos.TrialRecord t) {
        if (t == null) return 0.0;
        if (t.gatesVerdict() != null) {
            Double raw = nullableDouble(t.gatesVerdict(), "raw_fitness_score");
            if (raw != null && Double.isFinite(raw) && raw > 0.0) {
                return raw;
            }
        }
        return (t.fitnessScore() != null && Double.isFinite(t.fitnessScore())) ? t.fitnessScore() : 0.0;
    }

    AlphaRsiDtos.TrialRecord selectEliteParentTrial(
            AlphaRsiDtos.CampaignRecord campaign,
            List<AlphaRsiDtos.TrialRecord> historyTrials,
            int consecutiveNoImprove) {
        List<AlphaRsiDtos.TrialRecord> passed = historyTrials.stream()
                .filter(t -> "PASSED".equals(t.finalVerdict())
                        && t.artifactContent() != null && !t.artifactContent().isBlank()
                        && extractRankingFitness(t) > 0.0)
                .toList();
        if (!passed.isEmpty()) {
            List<AlphaRsiDtos.TrialRecord> paretoFront = computeParetoFront(passed);
            List<AlphaRsiDtos.TrialRecord> pool = !paretoFront.isEmpty() ? paretoFront : passed;
            if (consecutiveNoImprove >= 2 && pool.size() > 1) {
                // Escape local optima by rotating across Pareto front ordered by crowding distance (+1 step per stalled gen)
                List<AlphaRsiDtos.TrialRecord> diverse = orderByCrowdingDistanceDesc(pool);
                int idx = Math.floorMod(consecutiveNoImprove - 2, diverse.size());
                return diverse.get(idx);
            }
            return pool.stream()
                    .max(Comparator.comparingDouble(CampaignCandidatePlanner::extractRankingFitness))
                    .orElse(pool.get(0));
        }
        return (campaign.bestTrialId() != null && !campaign.bestTrialId().isBlank())
                ? store.getTrial(campaign.bestTrialId())
                : null;
    }

    static List<AlphaRsiDtos.TrialRecord> computeParetoFront(List<AlphaRsiDtos.TrialRecord> trials) {
        if (trials == null || trials.isEmpty()) return List.of();
        List<double[]> objs = new ArrayList<>(trials.size());
        for (AlphaRsiDtos.TrialRecord t : trials) {
            objs.add(extractObjectives3d(t));
        }
        List<AlphaRsiDtos.TrialRecord> front = new ArrayList<>();
        for (int i = 0; i < trials.size(); i++) {
            double[] a = objs.get(i);
            boolean dominated = false;
            for (int j = 0; j < trials.size(); j++) {
                if (i == j) continue;
                double[] b = objs.get(j);
                if (b[0] >= a[0] && b[1] >= a[1] && b[2] >= a[2]
                        && (b[0] > a[0] || b[1] > a[1] || b[2] > a[2])) {
                    dominated = true;
                    break;
                }
            }
            if (!dominated) {
                front.add(trials.get(i));
            }
        }
        return front;
    }

    static List<AlphaRsiDtos.TrialRecord> orderByCrowdingDistanceDesc(List<AlphaRsiDtos.TrialRecord> front) {
        int m = front.size();
        if (m <= 2) return front;
        double[][] objs = new double[m][3];
        for (int i = 0; i < m; i++) {
            objs[i] = extractObjectives3d(front.get(i));
        }
        double[] dist = new double[m];
        for (int dim = 0; dim < 3; dim++) {
            final int d = dim;
            List<Integer> idxOrder = new ArrayList<>(m);
            for (int i = 0; i < m; i++) idxOrder.add(i);
            idxOrder.sort(Comparator.comparingDouble(i -> objs[i][d]));
            dist[idxOrder.get(0)] = Double.POSITIVE_INFINITY;
            dist[idxOrder.get(m - 1)] = Double.POSITIVE_INFINITY;
            double span = objs[idxOrder.get(m - 1)][d] - objs[idxOrder.get(0)][d];
            if (span <= 1e-12) continue;
            for (int k = 1; k < m - 1; k++) {
                int cur = idxOrder.get(k);
                if (Double.isFinite(dist[cur])) {
                    dist[cur] += (objs[idxOrder.get(k + 1)][d] - objs[idxOrder.get(k - 1)][d]) / span;
                }
            }
        }
        List<Integer> ranked = new ArrayList<>(m);
        for (int i = 0; i < m; i++) ranked.add(i);
        ranked.sort((a, b) -> {
            int cmp = Double.compare(dist[b], dist[a]);
            return cmp != 0 ? cmp : Double.compare(objs[b][0], objs[a][0]);
        });
        List<AlphaRsiDtos.TrialRecord> out = new ArrayList<>(m);
        for (int i : ranked) out.add(front.get(i));
        return out;
    }

    private static double[] extractObjectives3d(AlphaRsiDtos.TrialRecord t) {
        double fit = extractRankingFitness(t);
        Double wfaVal = t.oosMetrics() != null ? nullableDouble(t.oosMetrics(), "wfa_profitable_fold_ratio") : null;
        double wfa = (wfaVal != null && Double.isFinite(wfaVal)) ? wfaVal : 0.0;
        Double spfVal = t.stressMetrics() != null ? nullableDouble(t.stressMetrics(), "pf") : null;
        double spf = (spfVal != null && Double.isFinite(spfVal)) ? spfVal : 0.0;
        return new double[]{fit, wfa, spf};
    }

    static int computeConsecutiveNoImprove(List<AlphaRsiDtos.TrialRecord> trialsDesc, String bestTrialId) {
        if (trialsDesc == null || trialsDesc.isEmpty()) return 0;
        int count = 0;
        for (AlphaRsiDtos.TrialRecord t : trialsDesc) {
            if (isBaselineTrial(t)) {
                continue;
            }
            if (bestTrialId != null && bestTrialId.equals(t.trialId())) {
                break;
            }
            count++;
        }
        return count;
    }

    static int computeConsecutiveCompileFailures(List<AlphaRsiDtos.TrialRecord> trialsDesc) {
        if (trialsDesc == null || trialsDesc.isEmpty()) return 0;
        int count = 0;
        for (AlphaRsiDtos.TrialRecord t : trialsDesc) {
            if ("FAILED_COMPILE".equals(t.finalVerdict())) {
                count++;
            } else {
                break;
            }
        }
        return count;
    }

    static int computeConsecutivePrescreenFailures(List<AlphaRsiDtos.TrialRecord> trialsDesc) {
        if (trialsDesc == null || trialsDesc.isEmpty()) return 0;
        int count = 0;
        for (AlphaRsiDtos.TrialRecord t : trialsDesc) {
            if (t.rejectCode() != null && t.rejectCode().startsWith("PRESCREEN_")) {
                count++;
            } else {
                break;
            }
        }
        return count;
    }
}
