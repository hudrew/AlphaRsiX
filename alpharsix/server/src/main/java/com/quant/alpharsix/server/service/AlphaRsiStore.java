package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.server.dto.AlphaRsiDtos;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;

import java.util.List;
import java.util.function.Supplier;

/**
 * Persistence facade and single transaction owner for α-Rsi: uses PostgreSQL (V7–V12 tables) when enabled,
 * with a clean in-memory fallback when ALPHARSIX_DB_ENABLED=false.
 *
 * <p>Delegates aggregate SQL & in-memory persistence to cohesive collaborators:
 * <ul>
 *   <li>{@link AlphaRsiSnapshotStore} — signal/deal feature snapshots & shadow outcomes</li>
 *   <li>{@link AlphaRsiProfileVersionStore} — EA profiles, immutable V12 strategy versions & diagnosis reports</li>
 *   <li>{@link AlphaRsiCampaignTrialStore} — evolution campaigns, append-only trials, memories & pending dispatches</li>
 *   <li>{@link AlphaRsiPromotionStore} — promotions, single-use HOLDOUT slots & live/demo drift snapshots</li>
 * </ul>
 */
@Component
public class AlphaRsiStore {

    private final JdbcClient jdbc;
    private final TransactionOperations tx;
    private final ObjectMapper mapper = JsonYamlUtils.jsonMapper();
    private final AlphaRsiSnapshotStore snapshotStore;
    private final AlphaRsiProfileVersionStore profileVersionStore;
    private final AlphaRsiCampaignTrialStore campaignTrialStore;
    private final AlphaRsiPromotionStore promotionStore;

    public AlphaRsiStore(ObjectProvider<JdbcClient> jdbcProvider) {
        this.jdbc = jdbcProvider.getIfAvailable();
        this.tx = null;
        this.snapshotStore = new AlphaRsiSnapshotStore(this.jdbc, this.mapper);
        this.profileVersionStore = new AlphaRsiProfileVersionStore(this.jdbc, this.mapper);
        this.campaignTrialStore = new AlphaRsiCampaignTrialStore(this.jdbc, this.mapper);
        this.promotionStore = new AlphaRsiPromotionStore(this.jdbc, this.mapper);
    }

    @Autowired
    public AlphaRsiStore(
            ObjectProvider<JdbcClient> jdbcProvider,
            ObjectProvider<TransactionOperations> txProvider) {
        this.jdbc = jdbcProvider.getIfAvailable();
        this.tx = txProvider.getIfAvailable();
        this.snapshotStore = new AlphaRsiSnapshotStore(this.jdbc, this.mapper);
        this.profileVersionStore = new AlphaRsiProfileVersionStore(this.jdbc, this.mapper);
        this.campaignTrialStore = new AlphaRsiCampaignTrialStore(this.jdbc, this.mapper);
        this.promotionStore = new AlphaRsiPromotionStore(this.jdbc, this.mapper);
    }

    public <T> T inTransaction(Supplier<T> action) {
        if (jdbc != null && tx != null) {
            return tx.execute(status -> action.get());
        }
        return action.get();
    }

    public boolean isDatabaseEnabled() {
        return jdbc != null;
    }

    // ==================== Snapshots ====================

    public int countSnapshots() {
        return snapshotStore.countSnapshots();
    }

    public int[] insertSnapshots(List<AlphaRsiDtos.SnapshotRecord> records, long nowMs) {
        return snapshotStore.insertSnapshots(records, nowMs, this::inTransaction);
    }

    public boolean updateShadowOutcome(
            String runMode, String sourceRefId, String signalUid,
            double shadowR, double shadowMfeAtr, double shadowMaeAtr) {
        return snapshotStore.updateShadowOutcome(runMode, sourceRefId, signalUid, shadowR, shadowMfeAtr, shadowMaeAtr);
    }

    public List<AlphaRsiDtos.SnapshotRecord> querySnapshots(
            String symbol, String runMode, Long magicNumber, String signalAction, Long fromUtcMs, Long toUtcMs) {
        return snapshotStore.querySnapshots(symbol, runMode, magicNumber, signalAction, fromUtcMs, toUtcMs);
    }

    // ==================== Profiles, Strategy Versions & Diagnoses ====================

    public int countProfiles() {
        return profileVersionStore.countProfiles();
    }

    public AlphaRsiDtos.EaProfileRecord getProfile(String profileId) {
        return profileVersionStore.getProfile(profileId);
    }

    public AlphaRsiDtos.EaProfileRecord upsertProfile(AlphaRsiDtos.EaProfileRecord rec) {
        return profileVersionStore.upsertProfile(rec);
    }

    public List<AlphaRsiDtos.EaProfileRecord> listProfiles() {
        return profileVersionStore.listProfiles();
    }

    public void updateProfileActiveVersion(String profileId, String versionId, long nowMs) {
        profileVersionStore.updateProfileActiveVersion(profileId, versionId, nowMs);
    }

    public void incrementProfileCumulativeTrials(String profileId, long nowMs) {
        profileVersionStore.incrementProfileCumulativeTrials(profileId, nowMs);
    }

    public int countProfileCumulativeTrials(String profileId) {
        return profileVersionStore.countProfileCumulativeTrials(profileId);
    }

    public AlphaRsiDtos.StrategyVersionRecord findStrategyVersionByFingerprint(String profileId, String contentFingerprint) {
        return profileVersionStore.findStrategyVersionByFingerprint(profileId, contentFingerprint);
    }

    public AlphaRsiDtos.StrategyVersionRecord getStrategyVersion(String versionId) {
        return profileVersionStore.getStrategyVersion(versionId);
    }

    public List<AlphaRsiDtos.StrategyVersionRecord> listStrategyVersions(String profileId) {
        return profileVersionStore.listStrategyVersions(profileId);
    }

    public int nextStrategyVersionNo(String profileId) {
        return profileVersionStore.nextStrategyVersionNo(profileId);
    }

    /**
     * Inserts an immutable strategy version idempotently keyed by (profile_id, content_fingerprint).
     * Never overwrites existing version rows.
     */
    public AlphaRsiDtos.StrategyVersionRecord insertStrategyVersionIdempotent(AlphaRsiDtos.StrategyVersionRecord rec) {
        return profileVersionStore.insertStrategyVersionIdempotent(rec);
    }

    public void saveDiagnosis(AlphaRsiDtos.DiagnosisRecord rec) {
        profileVersionStore.saveDiagnosis(rec);
    }

    public AlphaRsiDtos.DiagnosisRecord getDiagnosis(String diagnosisId) {
        return profileVersionStore.getDiagnosis(diagnosisId);
    }

    public List<AlphaRsiDtos.DiagnosisRecord> listDiagnoses(String symbol, int limit) {
        return profileVersionStore.listDiagnoses(symbol, limit);
    }

    // ==================== Campaigns, Trials, Memories & Pending Dispatches ====================

    public int countRunningCampaigns() {
        return campaignTrialStore.countRunningCampaigns();
    }

    public int countCampaignsByProfile(String profileId) {
        return campaignTrialStore.countCampaignsByProfile(profileId);
    }

    public AlphaRsiDtos.CampaignRecord upsertCampaign(AlphaRsiDtos.CampaignRecord rec) {
        return campaignTrialStore.upsertCampaign(rec);
    }

    public AlphaRsiDtos.CampaignRecord getCampaign(String campaignId) {
        return campaignTrialStore.getCampaign(campaignId);
    }

    public List<AlphaRsiDtos.CampaignRecord> listCampaigns() {
        return campaignTrialStore.listCampaigns();
    }

    public List<AlphaRsiDtos.CampaignRecord> listCampaignsByVersion(String strategyVersionId) {
        return campaignTrialStore.listCampaignsByVersion(strategyVersionId);
    }

    /** Append-only immutable trials ledger (never deletes or overwrites historical trials). */
    public AlphaRsiDtos.TrialRecord appendTrial(AlphaRsiDtos.TrialRecord rec) {
        return campaignTrialStore.appendTrial(rec);
    }

    public AlphaRsiDtos.TrialRecord findTrialByMt5JobId(String campaignId, String mt5JobId) {
        return campaignTrialStore.findTrialByMt5JobId(campaignId, mt5JobId);
    }

    public AlphaRsiDtos.TrialRecord getTrial(String trialId) {
        return campaignTrialStore.getTrial(trialId);
    }

    public List<AlphaRsiDtos.TrialRecord> listTrials(String campaignId) {
        return campaignTrialStore.listTrials(campaignId);
    }

    public AlphaRsiDtos.EvolutionMemoryRecord appendMemory(AlphaRsiDtos.EvolutionMemoryRecord rec) {
        return campaignTrialStore.appendMemory(rec);
    }

    public List<AlphaRsiDtos.EvolutionMemoryRecord> listMemories(String campaignId, int limit) {
        return campaignTrialStore.listMemories(campaignId, limit);
    }

    public void savePendingDispatch(AlphaRsiDtos.PendingDispatchRecord rec) {
        campaignTrialStore.savePendingDispatch(rec);
    }

    public AlphaRsiDtos.PendingDispatchRecord getPendingDispatch(String mt5JobId) {
        return campaignTrialStore.getPendingDispatch(mt5JobId);
    }

    public AlphaRsiDtos.PendingDispatchRecord consumePendingDispatch(String mt5JobId) {
        return campaignTrialStore.consumePendingDispatch(mt5JobId);
    }

    // ==================== Promotions, HOLDOUT Slots & Drift Radar ====================

    public int countPendingApprovals() {
        return promotionStore.countPendingApprovals();
    }

    public AlphaRsiDtos.HoldoutSlotRecord insertHoldoutSlot(AlphaRsiDtos.HoldoutSlotRecord rec) {
        return promotionStore.insertHoldoutSlot(rec);
    }

    public AlphaRsiDtos.HoldoutSlotRecord getHoldoutSlot(String slotId) {
        return promotionStore.getHoldoutSlot(slotId);
    }

    public List<AlphaRsiDtos.HoldoutSlotRecord> listHoldoutSlots(String symbol) {
        return promotionStore.listHoldoutSlots(symbol);
    }

    public AlphaRsiDtos.HoldoutSlotRecord consumeHoldoutSlot(String slotId, String promotionId, long nowMs) {
        return promotionStore.consumeHoldoutSlot(slotId, promotionId, nowMs);
    }

    public AlphaRsiDtos.DriftSnapshotRecord insertDriftSnapshot(AlphaRsiDtos.DriftSnapshotRecord rec) {
        return promotionStore.insertDriftSnapshot(rec);
    }

    public List<AlphaRsiDtos.DriftSnapshotRecord> listDriftSnapshots(String promotionId, int limit) {
        return promotionStore.listDriftSnapshots(promotionId, limit);
    }

    public AlphaRsiDtos.CandidatePromotionRecord upsertPromotion(AlphaRsiDtos.CandidatePromotionRecord rec) {
        return promotionStore.upsertPromotion(rec);
    }

    public AlphaRsiDtos.CandidatePromotionRecord findPromotionByTrialId(String trialId) {
        return promotionStore.findPromotionByTrialId(trialId);
    }

    public AlphaRsiDtos.CandidatePromotionRecord getPromotion(String promotionId) {
        return promotionStore.getPromotion(promotionId);
    }

    public List<AlphaRsiDtos.CandidatePromotionRecord> listPromotions() {
        return promotionStore.listPromotions();
    }
}
