package com.quant.alpharsix.common.model;

import java.util.*;

/** Immutable as-of resolver. Contracts with different expiries get different keys. */
public final class InstrumentCatalog {
    public record Key(String venue, String source, String code, String type, String contract) {
        public Key {
            if (venue.isBlank() || source.isBlank() || code.isBlank() || type.isBlank() || contract.isBlank())
                throw new IllegalArgumentException("Incomplete market identity");
        }
    }
    public record Version(Key key, String revision, long fromMs, long untilMs, InstrumentSpec spec) {
        public Version {
            Objects.requireNonNull(key);
            Objects.requireNonNull(spec);
            if (revision.isBlank() || fromMs >= untilMs) throw new IllegalArgumentException("Invalid specification interval");
        }
    }

    private final Map<Key,NavigableMap<Long,Version>> catalog = new HashMap<>();

    public InstrumentCatalog(Collection<Version> versions) {
        for (var v : versions) {
            var index = catalog.computeIfAbsent(v.key(), ignored -> new TreeMap<>());
            var prior = index.lowerEntry(v.untilMs());
            if (prior != null && prior.getValue().untilMs() > v.fromMs())
                throw new IllegalArgumentException("Ambiguous specification " + v.key());
            index.put(v.fromMs(), v);
        }
    }

    public Version resolve(Key key, long utcMs) {
        var index = catalog.get(key);
        var found = index == null ? null : index.floorEntry(utcMs);
        if (found == null || found.getValue().untilMs() <= utcMs)
            throw new IllegalArgumentException("Missing specification " + key);
        return found.getValue();
    }
}
