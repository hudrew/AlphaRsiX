package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.sql.DataSource;

/** Separate, explicitly invoked verifier process; not a Spring bean or HTTP endpoint. */
public final class SealedResearchReceiptCli {
    static final byte[] DOMAIN = "ALPHARSIX-DEV-SEALED-RECEIPT-V1\0".getBytes(StandardCharsets.US_ASCII);
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern SYMBOL = Pattern.compile("[A-Z0-9._-]{2,24}");
    private static final Set<String> FIELDS = Set.of("workspace", "task", "epoch", "seal", "plan", "input",
            "symbols", "inventory");

    private SealedResearchReceiptCli() {}

    public static void main(String[] args) {
        try {
            UUID id = run(args, System.getenv(), (root, bytes, url, user, password) -> {
                // This private process must not use the web server or migration credentials.
                var datasource = new DriverManagerDataSource(url, user, password);
                requireVerifierRole(datasource, user);
                return SealedResearchCompletion.open(root, bytes, 1, datasource)::complete;
            });
            System.out.println(id);
        } catch (SealedResearchCompletion.Rejected failure) {
            System.err.println("Independent DEV receipt rejected (" + failure.status() + ")");
            System.exit(2);
        } catch (Exception failure) {
            // No connection details, secrets, filenames or input document content in logs.
            System.err.println("Independent DEV receipt could not be verified (" + failure.getClass().getSimpleName() + ")");
            System.exit(2);
        }
    }

    @FunctionalInterface
    interface Completion {
        UUID complete(String workerFingerprint, SealedResearchCompletion.TrustedSeal seal) throws Exception;
    }

    @FunctionalInterface
    interface OpenCompletion {
        Completion open(Path root, long bytes, String url, String user, String password) throws Exception;
    }

    static UUID run(String[] args, Map<String, String> env, OpenCompletion factory) throws Exception {
        if (!"true".equals(env.get("ALPHARSIX_SEALED_RECEIPT_ENABLED"))) {
            throw new IllegalStateException("independent DEV receipt CLI is disabled");
        }
        if (args.length != 2) throw new IllegalArgumentException("expected sealed manifest and detached signature paths");
        byte[] envelope = readRegular(Path.of(args[0]), 32_768);
        byte[] signature = readRegular(Path.of(args[1]), 64);
        byte[] publicKey = readRegular(Path.of(required(env, "ALPHARSIX_SEALED_REGISTRAR_PUBLIC_KEY")), 512);
        var seal = verifyEnvelope(envelope, signature, publicKey);
        String fingerprint = required(env, "ALPHARSIX_SEALED_WORKER_FINGERPRINT");
        if (!HASH.matcher(fingerprint).matches()) throw new IllegalArgumentException("invalid worker fingerprint");
        long bytes = Long.parseLong(env.getOrDefault("ALPHARSIX_SEALED_MAX_BYTES", "67108864"));
        if (bytes < 1 || bytes > 1_073_741_824L) throw new IllegalArgumentException("invalid verification byte budget");
        String url = required(env, "ALPHARSIX_SEALED_JDBC_URL");
        if (!url.startsWith("jdbc:postgresql://")) throw new IllegalArgumentException("expected PostgreSQL JDBC URL");
        return factory.open(Path.of(required(env, "ALPHARSIX_SEALED_STORE")), bytes, url,
                required(env, "ALPHARSIX_SEALED_DB_USER"), required(env, "ALPHARSIX_SEALED_DB_PASSWORD"))
                .complete(fingerprint, seal);
    }

    static SealedResearchCompletion.TrustedSeal verifyEnvelope(byte[] envelope, byte[] signature, byte[] key)
            throws Exception {
        if (envelope.length == 0 || envelope.length > 32_768 || signature.length != 64 || key.length > 512) {
            throw new IOException("invalid registrar signature size");
        }
        var verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(key)));
        verifier.update(DOMAIN);
        verifier.update(envelope);
        if (!verifier.verify(signature)) throw new IOException("independent registrar signature does not match");

        JsonNode doc = JsonYamlUtils.strictJsonReader().readTree(envelope);
        if (doc == null || !doc.isObject() || doc.size() != FIELDS.size() || !FIELDS.stream().allMatch(doc::has)) {
            throw new IOException("invalid registrar manifest fields");
        }
        JsonNode epoch = doc.path("epoch");
        if (!epoch.isIntegralNumber() || !epoch.canConvertToInt() || epoch.intValue() <= 0) {
            throw new IOException("invalid registrar lease epoch");
        }
        var attempt = new IndependentResearchArtifactVerifier.Attempt(uuid(doc, "workspace"),
                uuid(doc, "task"), epoch.intValue());
        if (!doc.path("symbols").isArray() || doc.path("symbols").isEmpty() || doc.path("symbols").size() > 128) {
            throw new IOException("invalid registrar symbol universe");
        }
        var symbols = new ArrayList<String>();
        var seen = new HashSet<String>();
        for (JsonNode item : doc.path("symbols")) {
            String s = item.textValue();
            if (s == null || !SYMBOL.matcher(s).matches() || !seen.add(s)) throw new IOException("invalid registrar symbol");
            symbols.add(s);
        }
        JsonNode inventoryNode = doc.path("inventory");
        if (!inventoryNode.isObject() || inventoryNode.size() != 10) {
            throw new IOException("expected full worker artifact inventory");
        }
        var inventory = new HashMap<String, String>();
        inventoryNode.fields().forEachRemaining(e -> inventory.put(e.getKey(), e.getValue().textValue()));
        String input = doc.path("input").textValue();
        if (input == null || !input.equals(inventory.get("manifest.json"))) {
            throw new IOException("sealed worker manifest does not match input");
        }
        return new SealedResearchCompletion.TrustedSeal(attempt, uuid(doc, "seal"),
                doc.path("plan").textValue(), input, symbols, inventory);
    }

    private static UUID uuid(JsonNode doc, String name) throws IOException {
        String raw = doc.path(name).textValue();
        if (raw == null) throw new IOException("missing registrar UUID");
        try {
            UUID parsed = UUID.fromString(raw);
            if (!parsed.toString().equals(raw)) throw new IllegalArgumentException("noncanonical UUID");
            return parsed;
        } catch (IllegalArgumentException ex) {
            throw new IOException("invalid registrar UUID");
        }
    }

    private static byte[] readRegular(Path path, int maxBytes) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("expected registrar file");
        try (var channel = Files.newByteChannel(path, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS));
             var in = Channels.newInputStream(channel)) {
            byte[] data = in.readNBytes(maxBytes + 1);
            if (data.length == 0 || data.length > maxBytes) throw new IOException("invalid registrar file length");
            return data;
        }
    }

    private static String required(Map<String, String> env, String name) {
        String value = env.get(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("missing verifier configuration");
        return value;
    }

    private static void requireVerifierRole(DataSource source, String role) throws Exception {
        try (var connection = source.getConnection();
             var statement = connection.prepareStatement("""
                SELECT current_user = ? AND NOT (rolsuper OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls)
                  AND has_function_privilege(current_user, 'ah.prepare_sealed_receipt(text,uuid,integer,uuid,jsonb)', 'EXECUTE')
                  AND has_function_privilege(current_user, 'ah.finalize_sealed_receipt(text,uuid,uuid,bytea)', 'EXECUTE')
                  AND NOT has_function_privilege(current_user, 'ah.request(text,text,jsonb)', 'EXECUTE')
                  AND NOT has_schema_privilege(current_user, 'ah', 'CREATE')
                  AND NOT EXISTS (
                     SELECT 1 FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON c.relnamespace=n.oid
                      WHERE n.nspname='ah' AND c.relkind IN ('r','p','v','m','f')
                        AND has_table_privilege(current_user, c.oid, 'INSERT,UPDATE,DELETE,TRUNCATE')
                  )
                  AND NOT EXISTS (
                     SELECT 1 FROM pg_catalog.pg_proc p JOIN pg_catalog.pg_namespace n ON p.pronamespace=n.oid
                      WHERE n.nspname='ah' AND p.proname IN ('prepare_sealed_receipt','finalize_sealed_receipt')
                        AND pg_has_role(current_user, p.proowner, 'MEMBER')
                  )
                  FROM pg_catalog.pg_roles WHERE rolname = current_user
                """)) {
            statement.setQueryTimeout(5);
            statement.setString(1, role);
            try (var result = statement.executeQuery()) {
                if (!result.next() || !result.getBoolean(1)) throw new IOException("dedicated verifier role required");
            }
        }
    }
}
