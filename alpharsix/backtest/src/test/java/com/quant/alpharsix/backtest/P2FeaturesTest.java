package com.quant.alpharsix.backtest;

import com.quant.alpharsix.backtest.admin.AdminEventBus;
import com.quant.alpharsix.backtest.admin.ConfigHistoryService;
import com.quant.alpharsix.backtest.admin.InMemoryLogBufferAppender;
import com.quant.alpharsix.backtest.loader.SimpleSmtpClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class P2FeaturesTest {
    private static final Logger log = LoggerFactory.getLogger(P2FeaturesTest.class);

    @Test
    void configHistoryServiceSnapshotsDiffsAndRollsBackReversibly(@TempDir Path tempDir) throws Exception {
        Path cfgFile = tempDir.resolve("alpharsix-engine-default.yaml");
        Files.writeString(cfgFile, "engineVersion: 1.0.0\ninSampleRatio: 0.6667\n", StandardCharsets.UTF_8);

        ConfigHistoryService svc = new ConfigHistoryService(tempDir, Map.of("engine", cfgFile));
        String snap1 = svc.snapshotBeforeWrite("engine", "initial_edit");
        assertNotNull(snap1);

        Files.writeString(cfgFile, "engineVersion: 1.0.0\ninSampleRatio: 0.7500\n", StandardCharsets.UTF_8);

        List<Map<String, Object>> history = svc.listHistory("engine");
        assertEquals(1, history.size());
        assertEquals(snap1, history.get(0).get("snapshotId"));

        Map<String, Object> diff = svc.diffWithCurrent(snap1);
        assertEquals(false, diff.get("identical"));
        assertTrue(((Number) diff.get("changedLineCount")).intValue() >= 1);

        Map<String, Object> rb = svc.rollback(snap1);
        assertEquals(true, rb.get("rolledBack"));
        assertTrue(Files.readString(cfgFile, StandardCharsets.UTF_8).contains("0.6667"));
        // Rollback itself created a safety pre_rollback snapshot
        assertEquals(2, svc.listHistory("engine").size());
    }

    @Test
    void adminEventBusRecordsRecentEventsAndInMemoryLogBufferCapturesLogs() {
        try (AdminEventBus bus = new AdminEventBus()) {
            bus.publish("LIVE_REFRESH", Map.of("runId", "run_sse_1", "symbols", List.of("XAUUSD")));
            bus.publish("CONFIG_CHANGED", Map.of("configKey", "engine"));
            List<Map<String, Object>> recent = bus.recentEvents();
            assertEquals(2, recent.size());
            assertEquals("LIVE_REFRESH", recent.get(0).get("type"));
            assertEquals("CONFIG_CHANGED", recent.get(1).get("type"));
        }

        String marker = "P2_LOG_MARKER_98765";
        log.warn("Synthetic warning test {}", marker);
        List<Map<String, Object>> found = InMemoryLogBufferAppender.queryLogs("WARN", marker, 20);
        assertFalse(found.isEmpty(), "InMemoryLogBufferAppender must capture WARN logs");
        assertTrue(String.valueOf(found.get(0).get("message")).contains(marker));
    }

    @Test
    void simpleSmtpClientDeliversUtf8MessageToMockSmtpServer() throws Exception {
        AtomicReference<String> received = new AtomicReference<>("");
        try (ServerSocket server = new ServerSocket(0)) {
            int port = server.getLocalPort();
            Thread t = Thread.ofVirtual().start(() -> {
                try (Socket s = server.accept();
                     BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                     BufferedWriter out = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8))) {
                    out.write("220 mock.smtp Ready\r\n");
                    out.flush();
                    StringBuilder transcript = new StringBuilder();
                    String line;
                    boolean inData = false;
                    while ((line = in.readLine()) != null) {
                        transcript.append(line).append('\n');
                        if (inData) {
                            if (".".equals(line)) {
                                inData = false;
                                out.write("250 OK\r\n");
                                out.flush();
                            }
                            continue;
                        }
                        if (line.startsWith("EHLO") || line.startsWith("MAIL") || line.startsWith("RCPT")) {
                            out.write("250 OK\r\n");
                        } else if (line.startsWith("DATA")) {
                            inData = true;
                            out.write("354 Start mail input\r\n");
                        } else if (line.startsWith("QUIT")) {
                            out.write("221 Bye\r\n");
                            out.flush();
                            break;
                        }
                        out.flush();
                    }
                    received.set(transcript.toString());
                } catch (Exception ignored) {
                }
            });

            String url = "smtp://127.0.0.1:" + port + "?from=bot@alpharsix.local&to=trader@alpharsix.local&starttls=false";
            int code = SimpleSmtpClient.send(url, "", "黄金突破提醒", "XAUUSD 向上突破强共振位");
            t.join(3000);
            assertEquals(200, code, "SimpleSmtpClient should return 200 on SMTP 250 OK");
            assertTrue(received.get().contains("XAUUSD"), "SMTP payload should contain message body");
        }
    }
}
