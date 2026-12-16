package com.quant.alpharsix.common.model;

public record EngineRunMeta(
        String runId,
        String mode,
        String engineVersion,
        String configHash,
        String configJson,
        long createdAtUtcMs, TickProvenance tickProvenance
) {
    public EngineRunMeta(String id, String mode, String version, String hash, String json, long created) {
        this(id, mode, version, hash, json, created, TickProvenance.UNKNOWN);
    }

    public EngineRunMeta {
        if (tickProvenance == null) tickProvenance = TickProvenance.UNKNOWN;
    }

    public EngineRunMeta withTickProvenance(TickProvenance provenance) {
        return new EngineRunMeta(runId, mode, engineVersion, configHash, configJson, createdAtUtcMs, provenance);
    }
}
