package com.quant.alpharsix.server.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.quant.alpharsix.backtest.datasource.Mt5LocalQuoteStore;
import com.quant.alpharsix.backtest.loader.DataFileInspector;
import com.quant.alpharsix.backtest.loader.InstrumentRegistry;
import com.quant.alpharsix.common.api.ErrorCode;
import com.quant.alpharsix.common.exception.BizException;
import com.quant.alpharsix.common.model.InstrumentSpec;
import com.quant.alpharsix.engine.config.AlpharsixEngineConfig;
import com.quant.alpharsix.server.dto.ControlPlaneDtos;
import com.quant.alpharsix.server.framework.aop.AuditLog;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import com.quant.alpharsix.server.framework.util.SafePathUtils;
import com.quant.alpharsix.server.framework.web.RawResponse;
import com.quant.alpharsix.server.service.AlpharsixPortalContext;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Tag(name = "Data Files & MT5 Quotes", description = "CSV 数据文件上传、流式体检与本机 MT5 行情直推")
@RestController
@RequiredArgsConstructor
public class DataFileController {

    private final AlpharsixPortalContext ctx;
    private final Mt5LocalQuoteStore mt5LocalQuoteStore;

    private final ObjectMapper jsonMapper = JsonYamlUtils.jsonMapper();


    private static final long MAX_UPLOAD_BYTES = 128L * 1024 * 1024;

    @PostMapping(value = "/api/data/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @AuditLog(module = "DATA", action = "UPLOAD_CSV")
    public Map<String, Object> uploadMultipart(
            @RequestParam("file") MultipartFile file,
            @RequestParam(defaultValue = "tick") String kind,
            @RequestParam(defaultValue = "") String filename
    ) throws IOException {
        try (InputStream input = file.getInputStream()) {
            return saveUpload(kind, filename.isBlank() ? file.getOriginalFilename() : filename, input);
        }
    }

    @PostMapping(value = "/api/data/upload", consumes = MediaType.APPLICATION_JSON_VALUE)
    @AuditLog(module = "DATA", action = "UPLOAD_CSV")
    public Map<String, Object> uploadJson(
            @RequestParam(defaultValue = "") String kind,
            @RequestParam(defaultValue = "") String filename,
            @RequestBody UploadRequest body
    ) throws IOException {
        byte[] csv = (body.content() == null ? "" : body.content()).getBytes(StandardCharsets.UTF_8);
        return saveUpload(kind.isBlank() ? body.kind() : kind, filename.isBlank() ? body.filename() : filename,
                new ByteArrayInputStream(csv));
    }

    @PostMapping("/api/data/upload")
    @AuditLog(module = "DATA", action = "UPLOAD_CSV")
    public Map<String, Object> uploadRaw(
            @RequestParam(defaultValue = "tick") String kind,
            @RequestParam String filename,
            HttpServletRequest request
    ) throws IOException {
        if (request.getContentLengthLong() > MAX_UPLOAD_BYTES) {
            throw new BizException(ErrorCode.PAYLOAD_TOO_LARGE);
        }
        try (InputStream input = request.getInputStream()) {
            return saveUpload(kind, filename, input);
        }
    }

    private Map<String, Object> saveUpload(String kind, String rawFilename, InputStream input) throws IOException {
        String filename = SafePathUtils.sanitizeCsvFilename(rawFilename);
        boolean warmup = kind != null && "warmup".equalsIgnoreCase(kind.trim());
        Path directory = warmup ? ctx.getWarmupDir() : ctx.getTickDir();
        Path target = SafePathUtils.resolveInside(directory, filename);
        Files.createDirectories(directory);
        Path temporary = Files.createTempFile(directory, ".upload-", ".tmp");
        try {
            long bytes;
            try (var output = Files.newOutputStream(temporary)) {
                bytes = copyBounded(input, output, MAX_UPLOAD_BYTES);
            }
            SafePathUtils.moveAtomic(temporary, target);
            return Map.of("uploaded", true, "kind", warmup ? "warmup" : "tick", "fileName", filename, "sizeBytes", bytes);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static long copyBounded(InputStream input, OutputStream output, long maxBytes) throws IOException {
        byte[] buffer = new byte[8192];
        long total = 0L;
        int read;
        while ((read = input.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new BizException(ErrorCode.PAYLOAD_TOO_LARGE);
            }
            output.write(buffer, 0, read);
        }
        return total;
    }

    public record UploadRequest(String kind, String filename, String content) {}

    @Operation(summary = "流式体检 Tick / Warmup CSV 数据文件")
    @PostMapping("/api/data/inspect")
    @AuditLog(module = "DATAFILE", action = "inspectDataFile")
    public Object inspectDataFile(@Valid @RequestBody ControlPlaneDtos.InspectDataFileRequest req) throws IOException {
        String kind = req.kind() != null && !req.kind().isBlank() ? req.kind().trim().toLowerCase(Locale.ROOT) : "tick";
        String filename = SafePathUtils.sanitizeCsvFilename(req.filename());
        Path baseDir = "warmup".equals(kind) ? ctx.getWarmupDir() : ctx.getTickDir();
        Path target = baseDir.resolve(filename).normalize();
        if (!target.startsWith(baseDir.normalize()) || !Files.exists(target)) {
            throw new IllegalArgumentException("数据文件不存在: " + filename);
        }
        String sym = filename.replaceAll("(?i)\\.csv$", "").split("_")[0].toUpperCase(Locale.ROOT);
        InstrumentRegistry reg = ctx.loadRegistrySafe();
        InstrumentSpec spec = reg.find(sym);
        AlpharsixEngineConfig engCfg = ctx.loadEngineConfigSafe();
        return DataFileInspector.inspectCsv(target, kind, spec, engCfg);
    }

    @GetMapping("/api/data/files")
    public Object listDataFiles() throws IOException {
        List<Map<String, Object>> tickFiles = ctx.scanDataDirectory(ctx.getTickDir()).stream()
                .filter(f -> !String.valueOf(f.get("name")).toLowerCase(Locale.ROOT).contains("news_calendar"))
                .toList();
        List<Map<String, Object>> warmupFiles = ctx.scanDataDirectory(ctx.getWarmupDir());
        return Map.of(
                "tickDir", ctx.getTickDir().toString(),
                "warmupDir", ctx.getWarmupDir().toString(),
                "tickFiles", tickFiles,
                "warmupFiles", warmupFiles
        );
    }

    @PostMapping("/api/kline/mt5-ingest")
    @RawResponse
    public Object mt5KlineIngest(
            @RequestBody(required = false) String rawBody
    ) throws IOException {
        String body = rawBody;
        Map<String, Object> req = (body != null && !body.isBlank())
                ? jsonMapper.readValue(body, new TypeReference<>() {}) : Map.of();
        Map<String, Object> result = mt5LocalQuoteStore.ingest(req);
        return result;
    }

    @GetMapping("/api/kline/mt5-ingest/status")
    public Object getMt5KlineStatus() throws IOException {
        return mt5LocalQuoteStore.getStatus();
    }
}
