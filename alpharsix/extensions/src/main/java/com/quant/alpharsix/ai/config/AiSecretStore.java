package com.quant.alpharsix.ai.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Isolated local secret store for direct-entered AI API keys (config/ai-secrets.local.yaml).
 * Keeps plaintext keys completely out of shareable config/ai-advisor-default.yaml.
 */
public final class AiSecretStore {
    private static final Logger log = LoggerFactory.getLogger(AiSecretStore.class);
    public static final String DEFAULT_FILENAME = "ai-secrets.local.yaml";

    private static final ObjectMapper YAML_MAPPER = new ObjectMapper(
            new YAMLFactory().disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER));

    private AiSecretStore() {}

    public static Path defaultSecretPath(Path aiConfigPath) {
        if (aiConfigPath == null) {
            return Path.of("config", DEFAULT_FILENAME);
        }
        Path parent = aiConfigPath.getParent();
        return parent != null ? parent.resolve(DEFAULT_FILENAME) : Path.of(DEFAULT_FILENAME);
    }

    public static Map<String, String> load(Path secretPath) {
        Map<String, String> result = new LinkedHashMap<>();
        if (secretPath == null || !Files.exists(secretPath)) {
            return result;
        }
        try {
            String raw = Files.readString(secretPath, StandardCharsets.UTF_8);
            if (raw.isBlank()) {
                return result;
            }
            SecretFile file = YAML_MAPPER.readValue(raw, SecretFile.class);
            if (file != null && file.getSecrets() != null) {
                for (Map.Entry<String, String> entry : file.getSecrets().entrySet()) {
                    if (entry.getKey() != null && !entry.getKey().isBlank()
                            && entry.getValue() != null && !entry.getValue().isBlank()) {
                        result.put(entry.getKey().trim(), entry.getValue().trim());
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("Failed to load local AI secrets from {}: {}", secretPath, ex.getMessage());
        }
        return result;
    }

    public static void saveAtomic(Path secretPath, Map<String, String> secrets) throws IOException {
        if (secretPath == null) {
            return;
        }
        Map<String, String> cleaned = new LinkedHashMap<>();
        if (secrets != null) {
            for (Map.Entry<String, String> entry : secrets.entrySet()) {
                if (entry.getKey() != null && !entry.getKey().isBlank()
                        && entry.getValue() != null && !entry.getValue().isBlank()) {
                    cleaned.put(entry.getKey().trim(), entry.getValue().trim());
                }
            }
        }
        if (cleaned.isEmpty()) {
            Files.deleteIfExists(secretPath);
            return;
        }
        Path parent = secretPath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        SecretFile file = new SecretFile();
        file.setSecrets(cleaned);
        String yaml = "# Local AI API keys managed by Alpharsix Admin Portal (DO NOT COMMIT)\n"
                + YAML_MAPPER.writeValueAsString(file);
        Path tmp = (parent != null ? parent : Path.of("."))
                .resolve("." + secretPath.getFileName() + ".tmp_" + System.nanoTime());
        Files.writeString(tmp, yaml, StandardCharsets.UTF_8);
        restrictPermissionsQuietly(tmp);
        try {
            Files.move(tmp, secretPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException ex) {
            Files.move(tmp, secretPath, StandardCopyOption.REPLACE_EXISTING);
        }
        restrictPermissionsQuietly(secretPath);
    }

    public static String maskKey(String key) {
        if (key == null || key.isBlank()) {
            return "";
        }
        String trimmed = key.trim();
        if (trimmed.length() <= 6) {
            return "****";
        }
        if (trimmed.length() <= 10) {
            return "***" + trimmed.substring(trimmed.length() - 4);
        }
        String prefix = trimmed.substring(0, Math.min(4, trimmed.length()));
        String suffix = trimmed.substring(trimmed.length() - 4);
        return prefix + "****" + suffix;
    }

    public static String sanitizeErrorMessage(String message, String secret) {
        if (message == null) {
            return "";
        }
        if (secret == null || secret.isBlank() || secret.length() < 6) {
            return message;
        }
        return message.replace(secret, maskKey(secret));
    }

    private static void restrictPermissionsQuietly(Path file) {
        try {
            Set<PosixFilePermission> perms = EnumSet.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE
            );
            Files.setPosixFilePermissions(file, perms);
        } catch (UnsupportedOperationException | IOException ignored) {
            // Non-POSIX filesystems (e.g. Windows NTFS)
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static final class SecretFile {
        private Map<String, String> secrets = new LinkedHashMap<>();

        public Map<String, String> getSecrets() {
            return secrets;
        }

        public void setSecrets(Map<String, String> secrets) {
            this.secrets = secrets == null ? new LinkedHashMap<>() : new LinkedHashMap<>(secrets);
        }
    }
}
