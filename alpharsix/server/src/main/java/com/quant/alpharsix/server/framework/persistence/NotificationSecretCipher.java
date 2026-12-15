package com.quant.alpharsix.server.framework.persistence;

import com.quant.alpharsix.common.util.AtomicFileUtils;
import lombok.extern.slf4j.Slf4j;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * Authenticated AES-256-GCM cipher for encrypting sensitive notification channel secrets at rest.
 * Key resolution priority:
 *  1) Explicit ALPHARSIX_CONFIG_SECRET_KEY / alpharsix.server.config-secret-key
 *  2) Auto-generated persistent key file under configDir/.notification-master.key
 *  3) Deterministic local fallback when neither is writable (logged as warning)
 */
@Slf4j
public final class NotificationSecretCipher {

    private static final String PREFIX = "v1:";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final SecretKey key;
    private final String keySource;
    private final SecureRandom secureRandom = new SecureRandom();

    public NotificationSecretCipher(String configuredMasterKey, Path configDir) {
        ResolvedKey resolved = resolveKey(configuredMasterKey, configDir);
        this.key = resolved.key();
        this.keySource = resolved.source();
    }

    public String keySource() {
        return keySource;
    }

    public String encrypt(String plaintext) {
        if (plaintext == null || plaintext.isBlank()) {
            return "";
        }
        try {
            byte[] iv = new byte[IV_BYTES];
            secureRandom.nextBytes(iv);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] encrypted = cipher.doFinal(plaintext.trim().getBytes(StandardCharsets.UTF_8));
            ByteBuffer combined = ByteBuffer.allocate(iv.length + encrypted.length);
            combined.put(iv);
            combined.put(encrypted);
            return PREFIX + Base64.getEncoder().encodeToString(combined.array());
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to encrypt notification secret", ex);
        }
    }

    public String decrypt(String ciphertext) {
        if (ciphertext == null || ciphertext.isBlank()) {
            return "";
        }
        String trimmed = ciphertext.trim();
        if (!trimmed.startsWith(PREFIX)) {
            return trimmed;
        }
        try {
            byte[] raw = Base64.getDecoder().decode(trimmed.substring(PREFIX.length()));
            if (raw.length <= IV_BYTES) {
                throw new IllegalArgumentException("Malformed ciphertext payload");
            }
            byte[] iv = new byte[IV_BYTES];
            byte[] payload = new byte[raw.length - IV_BYTES];
            System.arraycopy(raw, 0, iv, 0, IV_BYTES);
            System.arraycopy(raw, IV_BYTES, payload, 0, payload.length);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            return new String(cipher.doFinal(payload), StandardCharsets.UTF_8);
        } catch (Exception ex) {
            log.error("Failed to decrypt stored notification secret (check ALPHARSIX_CONFIG_SECRET_KEY): {}", ex.getMessage());
            return "";
        }
    }

    private static ResolvedKey resolveKey(String configured, Path configDir) {
        if (configured != null && !configured.isBlank()) {
            return new ResolvedKey(deriveAes256(configured.trim().getBytes(StandardCharsets.UTF_8)), "ENV_MASTER_KEY");
        }
        if (configDir != null) {
            Path keyFile = configDir.resolve(".notification-master.key");
            try {
                if (Files.isRegularFile(keyFile)) {
                    String existing = Files.readString(keyFile, StandardCharsets.UTF_8).trim();
                    if (!existing.isBlank()) {
                        return new ResolvedKey(deriveAes256(existing.getBytes(StandardCharsets.UTF_8)), "KEY_FILE");
                    }
                }
                byte[] randomBytes = new byte[32];
                new SecureRandom().nextBytes(randomBytes);
                String encoded = Base64.getEncoder().encodeToString(randomBytes);
                AtomicFileUtils.writeStringAtomic(keyFile, encoded + "\n");
                return new ResolvedKey(deriveAes256(encoded.getBytes(StandardCharsets.UTF_8)), "KEY_FILE");
            } catch (Exception ex) {
                log.warn("Could not access persistent master key file {}: {}", keyFile, ex.getMessage());
            }
        }
        log.warn("ALPHARSIX_CONFIG_SECRET_KEY is not configured; using fallback local key derivation for notification secrets.");
        return new ResolvedKey(deriveAes256("alpharsix-local-notification-key-v1".getBytes(StandardCharsets.UTF_8)), "FALLBACK_LOCAL");
    }

    private static SecretKey deriveAes256(byte[] seed) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(seed);
            return new SecretKeySpec(digest, "AES");
        } catch (Exception ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private record ResolvedKey(SecretKey key, String source) {}
}
