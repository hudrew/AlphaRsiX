package com.quant.alpharsix.server.framework.util;

import cn.hutool.core.util.StrUtil;
import cn.hutool.crypto.digest.DigestUtil;

/**
 * Reusable secret masking and cryptographic fingerprinting utilities powered by Hutool.
 */
public final class SecretMaskUtils {

    private SecretMaskUtils() {}

    public static String maskSecret(String raw) {
        if (StrUtil.isBlank(raw)) return "";
        String trimmed = raw.trim();
        if (trimmed.length() <= 8) {
            return "****";
        }
        return trimmed.substring(0, 4) + "****" + trimmed.substring(trimmed.length() - 4);
    }

    public static String sha256Hex(String input) {
        return DigestUtil.sha256Hex(input == null ? "" : input);
    }

    public static String firstNonBlank(String... candidates) {
        if (candidates == null) return "";
        for (String c : candidates) {
            if (StrUtil.isNotBlank(c)) return c.trim();
        }
        return "";
    }
}
