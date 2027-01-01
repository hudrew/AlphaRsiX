package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.server.framework.config.AlpharsixServerProperties;
import lombok.extern.slf4j.Slf4j;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * MQL5 static safety audit (with Python lexical auditor delegation & Java regex fallback)
 * and Core/ manifest SHA-256 resolver extracted from {@link AlphaRsiPolicyGuard}.
 */
@Slf4j
final class AlphaRsiMql5AuditGuard {

    private static final Pattern COMMENT_PATTERN =
            Pattern.compile("//[^\\n]*|/\\*[\\s\\S]*?\\*/");
    private static final Pattern RULE_NO_DLL =
            Pattern.compile("#import\\s+\"[^\"]*\\.dll\"", Pattern.CASE_INSENSITIVE);
    private static final Pattern RULE_NO_ESCAPE =
            Pattern.compile("\\b(WebRequest|ShellExecute[AW]?|FileDelete|SendFTP|SendMail)\\s*\\(", Pattern.CASE_INSENSITIVE);
    private static final Pattern RULE_NO_ORDER =
            Pattern.compile("\\b(OrderSend|OrderSendAsync|PositionClose|CTrade)\\b");
    private static final Pattern RULE_NO_MACRO =
            Pattern.compile(
                    "#define\\s+\\w+\\s+[^\\n]*\\b(OrderSend|OrderSendAsync|PositionClose|CTrade|WebRequest|ShellExecute[AW]?|FileDelete|SendFTP|SendMail|iClose|iOpen|iHigh|iLow|iTime|CopyBuffer|CopyRates)\\b",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern RULE_NO_NEG_SHIFT =
            Pattern.compile("\\b(iClose|iOpen|iHigh|iLow|iTime|CopyBuffer|CopyRates)\\s*\\([^;]*,\\s*-\\d+", Pattern.DOTALL);
    private static final Pattern RULE_NO_ZERO_SHIFT =
            Pattern.compile(
                    "\\b(?:iClose|iOpen|iHigh|iLow|iTime)\\s*\\(\\s*[^,;]+,\\s*[^,;]+,\\s*\\(?\\s*0\\s*\\)?\\s*\\)"
                            + "|\\b(?:CopyBuffer|CopyRates)\\s*\\(\\s*[^,;]+,\\s*[^,;]+,\\s*\\(?\\s*0\\s*\\)?\\s*,"
                            + "|\\b(?:iHighest|iLowest)\\s*\\(\\s*[^,;]+,\\s*[^,;]+,\\s*[^,;]+,\\s*[^,;]+,\\s*\\(?\\s*0\\s*\\)?\\s*\\)",
                    Pattern.DOTALL);
    private static final Pattern RULE_NO_ABS_PRICE =
            Pattern.compile(
                    "\\b(Bid|Ask|Close|iClose\\s*\\([^)]*\\)|SymbolInfoDouble\\s*\\([^)]*SYMBOL_(?:BID|ASK)[^)]*\\))\\s*"
                            + "(==|!=|>=|<=|>|<)\\s*[1-9]\\d{2,}(?:\\.\\d+)?\\b"
                            + "|\\b[1-9]\\d{2,}(?:\\.\\d+)?\\s*(==|!=|>=|<=|>|<)\\s*"
                            + "(Bid|Ask|Close|iClose\\s*\\([^)]*\\)|SymbolInfoDouble\\s*\\([^)]*SYMBOL_(?:BID|ASK)[^)]*\\))\\b",
                    Pattern.DOTALL);

    private AlphaRsiMql5AuditGuard() {}

    static Map<String, Object> runMql5Audit(AlphaRsiSidecarClient sidecarClient, String source) {
        var remote = sidecarClient.auditMql5(source);
        if (remote.isPresent()) {
            Map<String, Object> out = new LinkedHashMap<>(remote.get());
            out.putIfAbsent("audit_engine", "python-lexical-auditor");
            out.putIfAbsent("degraded_audit", false);
            return out;
        }
        log.warn("Python AI Harness unavailable for audit-mql5, using degraded Java regex guardrail");
        String cleaned = stripCommentsPreserveLines(source);
        List<String> violations = new ArrayList<>();
        if (RULE_NO_DLL.matcher(cleaned).find()) {
            violations.add("NO_DLL_IMPORT");
        }
        if (RULE_NO_ESCAPE.matcher(cleaned).find()) {
            violations.add("NO_EXTERNAL_ESCAPE");
        }
        if (RULE_NO_ORDER.matcher(cleaned).find()) {
            violations.add("NO_SLOT_ORDER_EXEC");
        }
        if (RULE_NO_MACRO.matcher(cleaned).find()) {
            violations.add("NO_MACRO_OBFUSCATION");
        }
        if (RULE_NO_NEG_SHIFT.matcher(cleaned).find()) {
            violations.add("NO_LOOKAHEAD_NEGATIVE_SHIFT");
        }
        if (RULE_NO_ZERO_SHIFT.matcher(cleaned).find()) {
            violations.add("NO_UNCLOSED_BAR_SHIFT_ZERO");
        }
        if (RULE_NO_ABS_PRICE.matcher(cleaned).find()) {
            violations.add("NO_ABSOLUTE_PRICE_HARDCODE");
        }
        Map<String, Object> fallback = new LinkedHashMap<>();
        fallback.put("passed", violations.isEmpty());
        fallback.put("violations", violations);
        fallback.put("audit_engine", "java-regex-fallback");
        fallback.put("degraded_audit", true);
        return fallback;
    }

    static String resolveCoreManifestSha256(
            AlpharsixServerProperties properties,
            String explicitSha,
            String baseMq5Path,
            List<String> coreFiles) {
        if (explicitSha != null && !explicitSha.isBlank()) {
            String normalized = explicitSha.trim().toLowerCase(Locale.ROOT);
            if (!normalized.matches("^[0-9a-f]{64}$")) {
                throw new BizException(ErrorCode.BAD_REQUEST,
                        "coreManifestSha256 必须为合法的 64 位十六进制 SHA-256 摘要（可由 MT5 主机执行 alpha_rsi_harness.py --print-core-sha 生成）");
            }
            return normalized;
        }
        String configuredRoot = properties != null ? properties.getRsiEaRootDir() : "";
        if (configuredRoot != null && !configuredRoot.isBlank()) {
            Path eaRoot = Path.of(configuredRoot.trim()).toAbsolutePath().normalize();
            if (Files.isDirectory(eaRoot)) {
                List<String> sorted = coreFiles.stream()
                        .map(p -> p.replace('\\', '/'))
                        .sorted()
                        .toList();
                try {
                    MessageDigest md = MessageDigest.getInstance("SHA-256");
                    for (String rel : sorted) {
                        Path full = eaRoot.resolve(rel).toAbsolutePath().normalize();
                        if (!full.startsWith(eaRoot) || !Files.isRegularFile(full)) {
                            throw new BizException(ErrorCode.BAD_REQUEST,
                                    "本机 EA 根目录缺少或越界 Core/ 文件: " + rel + "，请确认文件存在或由 MT5 主机显式提交 coreManifestSha256");
                        }
                        String fileSha = HexFormat.of().formatHex(
                                MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(full)));
                        md.update((rel + ":" + fileSha + "\n").getBytes(StandardCharsets.UTF_8));
                    }
                    return HexFormat.of().formatHex(md.digest());
                } catch (BizException be) {
                    throw be;
                } catch (Exception ex) {
                    throw new BizException(ErrorCode.INTERNAL_ERROR, "计算本机 Core/ SHA-256 失败: " + ex.getMessage());
                }
            }
        }
        throw new BizException(ErrorCode.BAD_REQUEST,
                "跨主机部署无法在服务端直接读取 Core/ 文件：请在 Windows MT5 主机运行 alpha_rsi_harness.py --print-core-sha 获取 64 位 coreManifestSha256 并显式提交，或在服务端配置 alpharsix.server.rsi-ea-root-dir。");
    }

    private static String stripCommentsPreserveLines(String source) {
        if (source == null || source.isEmpty()) return "";
        return COMMENT_PATTERN
                .matcher(source)
                .replaceAll(mr -> "\n".repeat((int) mr.group().chars().filter(ch -> ch == '\n').count()));
    }
}
