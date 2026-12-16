package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** Private, opt-in registry claim for an exact BLIND task. Never opens a dataset or publishes a result. */
public final class BlindValidationClaimCli {
    private static final String PREFIX = "ALPHARSIX_BLIND_";
    private static final Pattern SHA = Pattern.compile("[0-9a-f]{64}");
    private static final Set<String> FIELDS = Set.of("schema", "kind", "workspace", "task", "plan_sha256", "input_sha256");

    private BlindValidationClaimCli() {}

    record Approval(UUID workspace, UUID task, String planSha, String inputSha, String approvalSha) {}
    record Custody(UUID familyId, long start, long end) {
        Custody {
            if (familyId == null || start <= 0 || start >= end) throw new IllegalArgumentException("Invalid custody window");
        }
    }
    record Receipt(String kind, String classification, String queue, UUID workspace, UUID task, int epoch,
                   String plan_sha256, String input_sha256, String approval_sha256) {}

    public static void main(String[] args) {
        try {
            Map<String, String> env = System.getenv();
            Approval approval = readApproval(args, env);
            String url = required(env, PREFIX + "JDBC_URL");
            if (!url.startsWith("jdbc:postgresql://") || url.contains("&") || url.contains("?")) {
                throw new IllegalArgumentException("Use a plain private PostgreSQL endpoint");
            }
            var source = new DriverManagerDataSource(url + "?sslmode=verify-full&connectTimeout=5&socketTimeout=10",
                    required(env, PREFIX + "DB_USER"), required(env, PREFIX + "DB_PASSWORD"));
            var custody = new Custody(UUID.fromString(required(env, PREFIX + "CUSTODY_FAMILY_ID")),
                    Long.parseLong(required(env, PREFIX + "CUSTODY_START_MS")),
                    Long.parseLong(required(env, PREFIX + "CUSTODY_END_MS")));
            Receipt result = claim(source, required(env, PREFIX + "VALIDATOR_FINGERPRINT"), approval, custody);
            System.out.println(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(result));
        } catch (Exception refused) {
            // Never log credentials, paths, database errors, or dataset information.
            System.err.println("Private BLIND claim refused (" + refused.getClass().getSimpleName() + ")");
            System.exit(2);
        }
    }

    static Approval readApproval(String[] args, Map<String, String> env) throws IOException {
        if (!"true".equals(env.get(PREFIX + "EXECUTION_ENABLED"))) {
            throw new IllegalStateException("Private BLIND execution is disabled");
        }
        if (args.length != 1) throw new IllegalArgumentException("Expected one private approval document path");
        String pinned = requireSha(required(env, PREFIX + "APPROVAL_SHA256"));
        Path path = Path.of(args[0]);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Invalid approval file");
        try (var in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] raw = in.readNBytes(16385);
            if (raw.length == 0 || raw.length > 16384 || !CryptoHashUtils.sha256Hex(raw).equals(pinned)) {
                throw new IOException("Approval digest does not match trusted pin");
            }
            return parseApproval(JsonYamlUtils.strictJsonReader().readTree(raw), pinned);
        }
    }

    static Approval parseApproval(JsonNode node, String pinned) {
        if (node == null || !node.isObject() || node.size() != FIELDS.size() || !FIELDS.stream().allMatch(node::has)
                || !node.path("schema").isIntegralNumber() || !node.path("schema").canConvertToInt()
                || node.path("schema").intValue() != 1 || !"BLIND_FROZEN_SWEEP_APPROVAL".equals(node.path("kind").textValue())) {
            throw new IllegalArgumentException("Invalid private BLIND approval");
        }
        return new Approval(uuid(node, "workspace"), uuid(node, "task"), requireSha(node.path("plan_sha256").textValue()),
                requireSha(node.path("input_sha256").textValue()), requireSha(pinned));
    }

    static Receipt claim(DataSource source, String fingerprint, Approval approval, Custody custody) throws Exception {
        requireSha(fingerprint);
        try (Connection cx = source.getConnection()) {
            cx.setAutoCommit(false);
            try {
                requireRestrictedRole(cx);
                try (var query = cx.prepareStatement("""
                        select ah.claim_bound_blind(?,?,?,?,?,?,?,?)::text
                        """)) {
                    query.setString(1, fingerprint);
                    query.setObject(2, approval.workspace());
                    query.setObject(3, approval.task());
                    query.setObject(4, custody.familyId());
                    query.setLong(5, custody.start());
                    query.setLong(6, custody.end());
                    query.setString(7, approval.planSha());
                    query.setString(8, approval.inputSha());
                    query.setQueryTimeout(8);
                    try (var rows = query.executeQuery()) {
                        if (!rows.next()) throw new SQLException("Missing BLIND response");
                        var response = JsonYamlUtils.strictJsonReader().readTree(rows.getString(1));
                        Receipt receipt = checkedReceipt(response, approval);
                        if (!custody.familyId().equals(uuid(response, "family_id"))
                                || response.path("start_ms").asLong() != custody.start()
                                || response.path("end_ms").asLong() != custody.end()) {
                            throw new SQLException("Registry custody window did not match");
                        }
                        if (rows.next()) throw new SQLException("Multiple BLIND responses");
                        cx.commit(); // No claimed receipt is returned before an authoritative commit.
                        return receipt;
                    }
                }
            } catch (Exception error) {
                try { cx.rollback(); } catch (SQLException rollback) { error.addSuppressed(rollback); }
                throw error;
            }
        }
    }

    private static void requireRestrictedRole(Connection cx) throws SQLException {
        try (var query = cx.prepareStatement("""
                select not (r.rolsuper or r.rolcreaterole or r.rolcreatedb or r.rolreplication or r.rolbypassrls)
                   and has_function_privilege(current_user, 'ah.claim_bound_blind(text,uuid,uuid,uuid,bigint,bigint,text,text)', 'EXECUTE')
                   and not has_table_privilege(current_user, 'ah.holdout_use', 'SELECT,INSERT,UPDATE,DELETE')
                   and not has_table_privilege(current_user, 'ah.task', 'SELECT,INSERT,UPDATE,DELETE')
                   and not has_table_privilege(current_user, 'ah.credential', 'SELECT,INSERT,UPDATE,DELETE')
                   and not has_table_privilege(current_user, 'ah.dataset_version', 'SELECT,INSERT,UPDATE,DELETE')
                   and not has_table_privilege(current_user, 'ah.experiment', 'SELECT,INSERT,UPDATE,DELETE')
                   and not has_schema_privilege(current_user, 'ah', 'CREATE')
                from pg_catalog.pg_roles r where r.rolname = current_user
                """)) {
            query.setQueryTimeout(5);
            try (var rows = query.executeQuery()) {
                if (!rows.next() || !rows.getBoolean(1)) throw new SQLException("Expected restricted validator service role");
            }
        }
    }

    static Receipt checkedReceipt(JsonNode result, Approval approval) {
        if (result == null || result.has("error") || !"BLIND".equals(result.path("queue").textValue())
                || !"HOLDOUT".equals(result.path("classification").textValue())
                || !approval.workspace().equals(uuid(result, "workspace")) || !approval.task().equals(uuid(result, "id"))
                || !approval.planSha().equals(result.path("plan").textValue())
                || !approval.inputSha().equals(result.path("input").textValue())
                || !result.path("epoch").isIntegralNumber() || !result.path("epoch").canConvertToInt()
                || result.path("epoch").asInt() != 1
                || !result.path("symbols").isArray() || result.path("symbols").size() != 1
                || !"XAUUSD".equals(result.path("symbols").path(0).textValue())) {
            throw new IllegalArgumentException("Registry did not claim the authorized single-use BLIND task");
        }
        return new Receipt("DB_BLIND_FROZEN_SWEEP_CLAIM", "HOLDOUT", "BLIND", approval.workspace(), approval.task(),
                1, approval.planSha(), approval.inputSha(), approval.approvalSha());
    }

    private static UUID uuid(JsonNode node, String name) {
        String raw = node.path(name).textValue();
        if (raw == null || !UUID.fromString(raw).toString().equals(raw)) throw new IllegalArgumentException("Invalid UUID");
        return UUID.fromString(raw);
    }

    private static String requireSha(String raw) {
        if (raw == null || !SHA.matcher(raw).matches()) throw new IllegalArgumentException("Invalid SHA-256");
        return raw;
    }

    private static String required(Map<String, String> env, String key) {
        String value = env.get(key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing private process settings");
        return value;
    }
}
