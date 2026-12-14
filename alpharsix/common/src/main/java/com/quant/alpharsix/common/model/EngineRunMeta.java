package com.quant.alpharsix.common.model;

public record EngineRunMeta(
        String runId,
        String mode,
        String engineVersion,
        String configHash,
        String configJson,
        long createdAtUtcMs
) {}
