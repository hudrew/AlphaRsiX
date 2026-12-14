package com.quant.alpharsix.backtest.loader;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Lightweight zero-dependency Java 25 SMTP / SMTPS / STARTTLS email alert client (F2).
 * Supports URL format:
 *   smtps://smtp.example.com:465?from=bot@example.com&to=trader@example.com
 *   smtp://smtp.example.com:587?from=bot@example.com&to=trader@example.com&starttls=true
 * Password / authorization code is supplied securely via the channel secret (external-secrets.local.yaml).
 */
public final class SimpleSmtpClient {
    private static final Logger log = LoggerFactory.getLogger(SimpleSmtpClient.class);

    private SimpleSmtpClient() {}

    public static int send(String smtpUrl, String password, String subject, String bodyText) {
        if (smtpUrl == null || smtpUrl.isBlank()) return -1;
        try {
            URI uri = URI.create(smtpUrl.trim());
            String scheme = uri.getScheme() == null ? "smtps" : uri.getScheme().toLowerCase(Locale.ROOT);
            boolean implicitTls = "smtps".equals(scheme);
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                throw new IllegalArgumentException("SMTP URL 缺少主机名: " + smtpUrl);
            }
            int port = uri.getPort() > 0 ? uri.getPort() : (implicitTls ? 465 : 587);
            Map<String, String> q = parseQuery(uri.getRawQuery());
            String from = q.getOrDefault("from", "");
            String user = q.getOrDefault("user", from);
            String to = q.getOrDefault("to", from);
            boolean useStartTls = !implicitTls && !"false".equalsIgnoreCase(q.getOrDefault("starttls", "true"));

            if (from.isBlank() || to.isBlank()) {
                throw new IllegalArgumentException("SMTP URL 需包含 ?from=<发件人>&to=<收件人>");
            }

            Socket rawSock = new Socket();
            rawSock.connect(new InetSocketAddress(host, port), 8000);
            rawSock.setSoTimeout(10_000);

            Socket activeSock = rawSock;
            if (implicitTls) {
                SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket ssl = (SSLSocket) factory.createSocket(rawSock, host, port, true);
                ssl.startHandshake();
                activeSock = ssl;
            }

            try (Socket s = activeSock) {
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                BufferedWriter out = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8));

                expectCode(readResponse(in), 220);
                writeLine(out, "EHLO alpharsix-control.local");
                String ehloResp = readResponse(in);
                expectCode(ehloResp, 250);

                if (useStartTls && ehloResp.toUpperCase(Locale.ROOT).contains("STARTTLS")) {
                    writeLine(out, "STARTTLS");
                    expectCode(readResponse(in), 220);
                    SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
                    SSLSocket tls = (SSLSocket) factory.createSocket(s, host, port, true);
                    tls.startHandshake();
                    in = new BufferedReader(new InputStreamReader(tls.getInputStream(), StandardCharsets.UTF_8));
                    out = new BufferedWriter(new OutputStreamWriter(tls.getOutputStream(), StandardCharsets.UTF_8));
                    writeLine(out, "EHLO alpharsix-control.local");
                    expectCode(readResponse(in), 250);
                }

                if (password != null && !password.isBlank() && !user.isBlank()) {
                    writeLine(out, "AUTH LOGIN");
                    expectCode(readResponse(in), 334);
                    writeLine(out, Base64.getEncoder().encodeToString(user.getBytes(StandardCharsets.UTF_8)));
                    expectCode(readResponse(in), 334);
                    writeLine(out, Base64.getEncoder().encodeToString(password.trim().getBytes(StandardCharsets.UTF_8)));
                    expectCode(readResponse(in), 235);
                }

                writeLine(out, "MAIL FROM:<" + sanitizeHeader(from) + ">");
                expectCode(readResponse(in), 250);

                for (String rcpt : to.split(",")) {
                    String addr = sanitizeHeader(rcpt);
                    if (!addr.isBlank()) {
                        writeLine(out, "RCPT TO:<" + addr + ">");
                        expectCode(readResponse(in), 250, 251);
                    }
                }

                writeLine(out, "DATA");
                expectCode(readResponse(in), 354);

                String safeSubj = (subject == null || subject.isBlank()) ? "Market Alpharsix Alert" : subject.replaceAll("[\\r\\n]", " ");
                String encodedSubj = "=?UTF-8?B?" + Base64.getEncoder().encodeToString(safeSubj.getBytes(StandardCharsets.UTF_8)) + "?=";
                String safeBody = (bodyText == null ? "" : bodyText).replace("\r\n", "\n").replace("\n.", "\n..");

                StringBuilder mime = new StringBuilder();
                mime.append("From: ").append(sanitizeHeader(from)).append("\r\n");
                mime.append("To: ").append(sanitizeHeader(to)).append("\r\n");
                mime.append("Subject: ").append(encodedSubj).append("\r\n");
                mime.append("MIME-Version: 1.0\r\n");
                mime.append("Content-Type: text/plain; charset=UTF-8\r\n");
                mime.append("\r\n");
                mime.append(safeBody.replace("\n", "\r\n")).append("\r\n.\r\n");

                out.write(mime.toString());
                out.flush();
                expectCode(readResponse(in), 250);

                writeLine(out, "QUIT");
                readResponse(in);
                return 200;
            }
        } catch (Exception ex) {
            log.warn("SMTP email delivery failed: {}", ex.getMessage());
            return -1;
        }
    }

    private static void writeLine(BufferedWriter out, String line) throws IOException {
        out.write(line);
        out.write("\r\n");
        out.flush();
    }

    private static String readResponse(BufferedReader in) throws IOException {
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = in.readLine()) != null) {
            sb.append(line).append('\n');
            if (line.length() < 4 || line.charAt(3) == ' ') {
                break;
            }
        }
        return sb.toString();
    }

    private static void expectCode(String resp, int... allowed) throws IOException {
        if (resp == null || resp.length() < 3) {
            throw new IOException("Empty SMTP server response");
        }
        int code = Integer.parseInt(resp.substring(0, 3));
        for (int ok : allowed) {
            if (code == ok) return;
        }
        throw new IOException("Unexpected SMTP response: " + resp.trim());
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> map = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) return map;
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8).trim().toLowerCase(Locale.ROOT);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8).trim();
                map.put(k, v);
            }
        }
        return map;
    }

    private static String sanitizeHeader(String v) {
        return v == null ? "" : v.replaceAll("[\\r\\n<>]", "").trim();
    }
}
