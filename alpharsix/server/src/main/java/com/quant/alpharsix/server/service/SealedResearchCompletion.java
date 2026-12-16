package com.quant.alpharsix.server.service;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.regex.Pattern;
import javax.sql.DataSource;

import com.quant.alpharsix.server.service.IndependentResearchArtifactVerifier.Attempt;

/** Internal DEV completion path. Do not register as an HTTP endpoint or provide worker-controlled seal metadata. */
public final class SealedResearchCompletion {
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private final IndependentResearchArtifactVerifier files;
    private final LeaseStore leases;
    private final Clock clock;
    private final Semaphore capacity;

    /**
     * Create once per verifier process, with a dedicated least-privilege datasource and a sealed read-only mount.
     * No component is created in the default server configuration.
     */
    public static SealedResearchCompletion open(Path sealedStore, long maxBytes, int concurrency,
                                                 DataSource verifierDataSource) throws IOException {
        return new SealedResearchCompletion(IndependentResearchArtifactVerifier.openReadOnlyStore(sealedStore, maxBytes),
                new PostgresLeases(verifierDataSource), Clock.systemUTC(), concurrency);
    }

    SealedResearchCompletion(IndependentResearchArtifactVerifier files, LeaseStore leases, Clock clock, int concurrency) {
        if (concurrency < 1) throw new IllegalArgumentException("positive concurrency required");
        this.files = Objects.requireNonNull(files);
        this.leases = Objects.requireNonNull(leases);
        this.clock = Objects.requireNonNull(clock);
        this.capacity = new Semaphore(concurrency);
    }

    /** Supply only from an independent registrar that actually sealed this attempt's storage version. */
    public record TrustedSeal(Attempt attempt, UUID version, String planHash, String inputHash,
                              List<String> symbols, Map<String, String> inventory) {
        public TrustedSeal {
            Objects.requireNonNull(attempt);
            Objects.requireNonNull(version);
            requireHash(planHash);
            requireHash(inputHash);
            symbols = symbols.stream().sorted().toList();
            inventory = Map.copyOf(inventory);
            if (!IndependentResearchArtifactVerifier.validInventory(inventory)
                    || (inventory.containsKey("manifest.json") && !inputHash.equals(inventory.get("manifest.json")))) {
                throw new IllegalArgumentException("invalid sealed inventory");
            }
        }
    }

    /** Authentication ID and seal must be resolved by the trusted caller, not passed through from an HTTP body. */
    public UUID complete(String workerFingerprint, TrustedSeal seal) throws IOException, SQLException {
        requireHash(workerFingerprint);
        Objects.requireNonNull(seal);
        if (!capacity.tryAcquire()) throw new Rejected(503, "verification capacity reached");
        try {
            Ticket ticket = leases.prepare(workerFingerprint, seal);
            if (!seal.attempt().workspaceId().equals(ticket.workspace())
                    || !seal.planHash().equals(ticket.planHash()) || !seal.inputHash().equals(ticket.inputHash())
                    || !seal.symbols().equals(ticket.symbols())) {
                throw new Rejected(409, "sealed metadata no longer matches the registered experiment");
            }
            var verified = files.verify(seal.attempt(), seal.inventory(), () -> checkDeadline(ticket));
            checkDeadline(ticket);
            UUID id = leases.finish(workerFingerprint, ticket.id(), seal.version(), verified.exactSummary());
            if (!seal.attempt().taskId().equals(id)) throw new Rejected(409, "completion has unexpected task identity");
            return id;
        } finally {
            capacity.release();
        }
    }

    private void checkDeadline(Ticket ticket) throws Rejected {
        if (!clock.instant().isBefore(ticket.expiresAt())) throw new Rejected(409, "verification ticket expired");
    }

    private static void requireHash(String value) {
        if (value == null || !SHA256.matcher(value).matches()) throw new IllegalArgumentException("invalid digest");
    }

    public static final class Rejected extends IOException {
        private static final long serialVersionUID = 1L;
        private final int status;
        Rejected(int status, String message) { super(message); this.status = status; }
        public int status() { return status; }
    }

    interface LeaseStore {
        Ticket prepare(String fingerprint, TrustedSeal seal) throws SQLException, Rejected;
        UUID finish(String fingerprint, UUID ticket, UUID version, byte[] exactSummary) throws SQLException, Rejected;
    }

    record Ticket(UUID id, UUID workspace, Instant expiresAt, String planHash, String inputHash, List<String> symbols) {
        Ticket {
            Objects.requireNonNull(id);
            Objects.requireNonNull(workspace);
            Objects.requireNonNull(expiresAt);
            symbols = List.copyOf(symbols);
        }
    }

    static final class PostgresLeases implements LeaseStore {
        private final DataSource source;

        PostgresLeases(DataSource source) { this.source = Objects.requireNonNull(source); }

        @Override
        public Ticket prepare(String fingerprint, TrustedSeal seal) throws SQLException, Rejected {
            // Both statements use one fresh autocommit connection each. No transaction spans file verification.
            try (var conn = openConnection();
                 var stmt = conn.prepareStatement("""
                     SELECT (r->>'error')::int, (r->>'ticket')::uuid, (r->>'workspace')::uuid,
                            (r->>'expires_at')::timestamptz, r->>'plan', r->>'input',
                            ARRAY(SELECT jsonb_array_elements_text(r->'symbols'))
                     FROM ah.prepare_sealed_receipt(?,?,?,?,jsonb_object(?,?)) r
                     """)) {
                var names = seal.inventory().keySet().stream().sorted().toList();
                var keys = conn.createArrayOf("text", names.toArray(String[]::new));
                var values = conn.createArrayOf("text", names.stream().map(seal.inventory()::get).toArray(String[]::new));
                try {
                    stmt.setQueryTimeout(5);
                    stmt.setString(1, fingerprint);
                    stmt.setObject(2, seal.attempt().taskId());
                    stmt.setInt(3, seal.attempt().leaseEpoch());
                    stmt.setObject(4, seal.version());
                    stmt.setArray(5, keys);
                    stmt.setArray(6, values);
                    try (var rows = stmt.executeQuery()) {
                        if (!rows.next()) throw new SQLException("missing verifier ticket row");
                        int error = rows.getInt(1);
                        if (error != 0) throw new Rejected(error, "database refused verifier ticket");
                        var symbols = rows.getArray(7);
                        try {
                            return new Ticket(rows.getObject(2, UUID.class), rows.getObject(3, UUID.class),
                                    rows.getObject(4, OffsetDateTime.class).toInstant(), rows.getString(5),
                                    rows.getString(6), Arrays.asList((String[]) symbols.getArray()));
                        } finally {
                            symbols.free();
                        }
                    }
                } finally {
                    try { values.free(); } finally { keys.free(); }
                }
            } catch (SQLException failure) {
                if ("P0409".equals(failure.getSQLState())) {
                    throw new Rejected(409, "sealed manifest differs from the registered input");
                }
                throw failure;
            }
        }

        @Override
        public UUID finish(String fingerprint, UUID ticket, UUID version, byte[] exactSummary)
                throws SQLException, Rejected {
            try (var conn = openConnection();
                 var stmt = conn.prepareStatement("""
                     SELECT (r->>'error')::int, (r->>'id')::uuid FROM ah.finalize_sealed_receipt(?,?,?,?) r
                     """)) {
                stmt.setQueryTimeout(5);
                stmt.setString(1, fingerprint);
                stmt.setObject(2, ticket);
                stmt.setObject(3, version);
                stmt.setBytes(4, exactSummary);
                try (var rows = stmt.executeQuery()) {
                    if (!rows.next()) throw new SQLException("missing verifier completion row");
                    int error = rows.getInt(1);
                    if (error != 0) throw new Rejected(error, "database refused verified receipt");
                    UUID result = rows.getObject(2, UUID.class);
                    if (result == null) throw new SQLException("missing verifier completion identity");
                    return result;
                }
            }
        }

        private Connection openConnection() throws SQLException {
            Connection conn = source.getConnection();
            try {
                if (!conn.getAutoCommit()) throw new SQLException("verifier datasource must use autocommit");
                return conn;
            } catch (SQLException | RuntimeException failure) {
                try { conn.close(); } catch (SQLException closeFailure) { failure.addSuppressed(closeFailure); }
                throw failure;
            }
        }
    }
}
