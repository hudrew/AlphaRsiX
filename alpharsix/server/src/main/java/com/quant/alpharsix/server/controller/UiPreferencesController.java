package com.quant.alpharsix.server.controller;

import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizAssert;
import com.quant.alpharsix.server.framework.aop.AuditLog;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.framework.util.SafePathUtils;
import com.quant.alpharsix.server.service.AlpharsixPortalContext;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Portal UI preference endpoints backed by config/ui-preferences.yaml and archived by ConfigHistoryService.
 */
@Tag(name = "UI Preferences", description = "管理后台界面偏好设置（常用菜单 YAML 持久化）")
@RestController
@RequestMapping("/api/ui/preferences")
@RequiredArgsConstructor
public class UiPreferencesController {

    public static final int MAX_FAVORITE_MENUS = 12;
    private static final int MAX_KEY_LENGTH = 128;

    private final AlpharsixPortalContext ctx;
    private final Object ioLock = new Object();

    @Operation(summary = "读取管理后台界面偏好（含常用菜单列表）")
    @GetMapping
    public Map<String, Object> getPreferences() throws IOException {
        Path path = ctx.getUiPreferencesPath();
        String fileName = path != null ? path.getFileName().toString() : "ui-preferences.yaml";
        synchronized (ioLock) {
            if (path == null || !Files.isRegularFile(path)) {
                return buildResponse(false, false, List.of(), "", fileName);
            }
            String rawYaml = Files.readString(path, StandardCharsets.UTF_8);
            Map<String, Object> parsed = JsonYamlUtils.readYamlMap(rawYaml);
            List<String> favorites = extractFavoriteMenus(parsed.get("favoriteMenus"));
            String updatedAtUtc = parsed.get("updatedAtUtc") instanceof String s ? s : "";
            return buildResponse(false, true, favorites, updatedAtUtc, fileName);
        }
    }

    @AuditLog(module = "CONFIG", action = "UPDATE_UI_PREFERENCES")
    @Operation(summary = "保存管理后台界面偏好（常用菜单 YAML 持久化）")
    @PutMapping
    public Map<String, Object> putPreferences(@RequestBody(required = false) UpdatePreferencesRequest req) throws IOException {
        BizAssert.notNull(req, ErrorCode.CONFIG_INVALID, "偏好配置请求体不能为空");
        BizAssert.notNull(req.favoriteMenus(), ErrorCode.CONFIG_INVALID, "favoriteMenus 字段不能为空");

        List<String> sanitized = validateAndNormalizeFavorites(req.favoriteMenus());
        String nowUtc = Instant.now().toString();
        Map<String, Object> document = new LinkedHashMap<>();
        document.put("favoriteMenus", sanitized);
        document.put("updatedAtUtc", nowUtc);
        String yamlText = "# Managed by Alpharsix Admin Portal (" + nowUtc + ")\n"
                + JsonYamlUtils.writeYaml(document);

        Path path = ctx.getUiPreferencesPath();
        synchronized (ioLock) {
            ctx.snapshotConfigBeforeWrite("ui_preferences", "ui_save");
            SafePathUtils.writeStringAtomic(path, yamlText);
        }
        ctx.publishEvent("CONFIG_CHANGED", Map.of("configKey", "ui_preferences"));
        return buildResponse(true, true, sanitized, nowUtc, path.getFileName().toString());
    }

    private static List<String> validateAndNormalizeFavorites(List<String> rawKeys) {
        Set<String> deduped = new LinkedHashSet<>();
        for (String raw : rawKeys) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            String key = raw.trim();
            BizAssert.isTrue(key.startsWith("/") && key.length() <= MAX_KEY_LENGTH && isSafeMenuKey(key),
                    ErrorCode.CONFIG_INVALID, "非法菜单标识: " + key);
            if ("/dashboard".equals(key)) {
                continue;
            }
            deduped.add(key);
        }
        BizAssert.isTrue(deduped.size() <= MAX_FAVORITE_MENUS,
                ErrorCode.CONFIG_INVALID, "常用菜单最多支持 " + MAX_FAVORITE_MENUS + " 项");
        return new ArrayList<>(deduped);
    }

    private static List<String> extractFavoriteMenus(Object value) {
        if (!(value instanceof List<?> rawList)) {
            return List.of();
        }
        Set<String> deduped = new LinkedHashSet<>();
        for (Object item : rawList) {
            if (!(item instanceof String s) || s.isBlank()) {
                continue;
            }
            String key = s.trim();
            if (key.startsWith("/") && key.length() <= MAX_KEY_LENGTH && isSafeMenuKey(key) && !"/dashboard".equals(key)) {
                deduped.add(key);
                if (deduped.size() >= MAX_FAVORITE_MENUS) {
                    break;
                }
            }
        }
        return new ArrayList<>(deduped);
    }

    private static boolean isSafeMenuKey(String key) {
        for (int i = 0; i < key.length(); i++) {
            char ch = key.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                return false;
            }
        }
        return true;
    }

    private static Map<String, Object> buildResponse(
            boolean includeSaved,
            boolean configured,
            List<String> favoriteMenus,
            String updatedAtUtc,
            String fileName
    ) {
        Map<String, Object> resp = new LinkedHashMap<>();
        if (includeSaved) {
            resp.put("saved", true);
        }
        resp.put("configured", configured);
        resp.put("favoriteMenus", favoriteMenus);
        resp.put("updatedAtUtc", updatedAtUtc);
        resp.put("fileName", fileName);
        return resp;
    }

    public record UpdatePreferencesRequest(List<String> favoriteMenus) {}
}
