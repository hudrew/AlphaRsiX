package com.quant.alpharsix.server.framework.util;

import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.common.util.SecretMasker;

/**
 * Reusable secret masking and cryptographic fingerprinting utilities delegating to pure-JDK common helpers.
 */
public final class SecretMaskUtils {

    private SecretMaskUtils() {}

    public static String maskSecret(String raw) {
        return SecretMasker.maskSecret(raw);
    }

    public static String sha256Hex(String input) {
        return CryptoHashUtils.sha256Hex(input);
    }

    public static String firstNonBlank(String... candidates) {
        return SecretMasker.firstNonBlank(candidates);
    }
}
