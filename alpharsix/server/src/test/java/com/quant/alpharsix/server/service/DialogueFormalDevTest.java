package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class DialogueFormalDevTest {
    private static final long DAY = 86_400_000L;
    private static final String MANAGER = "dialogue-fixture-manager-one";
    private static final String OTHER = "dialogue-fixture-manager-two";
    private static final String CROSS_WORKSPACE = "dialogue-fixture-other-workspace";
    private static final String OBSERVER = "dialogue-fixture-reader";
    private static final String WORKER = "dialogue-fixture-dedicated-worker";
    private static final String OLD_WORKER = "dialogue-fixture-generic-worker";
    private static final String BLIND = "dialogue-fixture-blind-validator";
    @TempDir Path temp;

    record Signed(Path bundle, Path key, String pin) {}

    @Test
    void signedFixtureMustRemainDevAndWorkerAggregatesEqualOfflineCli() throws Exception {
        Signed fixture = bundle("DEV", "ORIGINAL_BID_ASK", true); // Independent ephemeral fixture signer only.
        var input = DialogueDevWorkerCli.inspect(fixture.bundle(), fixture.key(), fixture.pin());
        assertEquals("DIALOGUE_DEV_V1", input.evaluatorVersion());
        assertFalse(JsonYamlUtils.jsonMapper().writeValueAsString(input).contains("holdout"));
        var verified = DialogueDevWorkerCli.evaluate(fixture.bundle(), fixture.key(), fixture.pin(), input);
        Path offline = temp.resolve("standalone.json");
        DialogueReviewCli.main(new String[]{"DEV", fixture.bundle().toString(), fixture.key().toString(),
                fixture.pin(), offline.toString()});
        var standalone = DialogueDevWorkerCli.summarize(Files.readAllBytes(offline), input);
        assertEquals(standalone, verified);
        assertEquals("INSUFFICIENT_EVIDENCE", verified.get("verdict"));
        assertEquals("DEV", verified.get("stage"));
        assertNoRaw(JsonYamlUtils.jsonMapper().valueToTree(verified));
        Files.writeString(fixture.bundle().resolve("ticks-001.csv"), "tampered");
        assertThrows(IOException.class, () -> DialogueDevWorkerCli.evaluate(fixture.bundle(), fixture.key(), fixture.pin(), input));
    }

    @Test
    void rejectsBlindSyntheticIncompleteCostAndWrongSigningKey() throws Exception {
        for (Signed specimen : List.of(bundle("HOLDOUT","ORIGINAL_BID_ASK",true),
                bundle("DEV","SYNTHETIC",true), bundle("DEV","ORIGINAL_BID_ASK",false))) {
            assertThrows(IOException.class, () -> DialogueDevWorkerCli.inspect(specimen.bundle(), specimen.key(), specimen.pin()));
        }
        Signed approved = bundle("DEV","ORIGINAL_BID_ASK",true);
        assertThrows(IOException.class, () -> DialogueDevWorkerCli.inspect(approved.bundle(), approved.key(), "0".repeat(64)));
    }

    @Test
    void postgresUpgradeOwnerQueueAttemptAndReportSurviveReconnectAndDenyUnsafeAccess() throws Exception {
        String url = System.getenv("ALPHA_TEST_JDBC_URL");
        assumeTrue(url != null && url.startsWith("jdbc:postgresql:"),
                "Set ALPHA_TEST_JDBC_URL to a disposable test cluster on loopback");
        String user = Objects.toString(System.getenv("ALPHA_TEST_DB_USER"), "postgres");
        String password = Objects.toString(System.getenv("ALPHA_TEST_DB_PASSWORD"), "");
        var target = java.net.URI.create(url.substring(5));
        assumeTrue(Set.of("127.0.0.1","localhost","[::1]").contains(target.getHost()), "Database must be loopback");
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String dbName = "dialogue_fixture_" + suffix;
        String limited = "dialogue_api_" + suffix;
        String testUrl = "jdbc:postgresql://" + target.getRawAuthority() + "/" + dbName;
        try (var parent = DriverManager.getConnection(url, user, password); var stmt = parent.createStatement()) {
            stmt.execute("CREATE DATABASE " + dbName);
            stmt.execute("CREATE ROLE " + limited + " NOLOGIN");
            try {
                try (var db = DriverManager.getConnection(testUrl, user, password)) {
                    ScriptUtils.executeSqlScript(db, new ClassPathResource("db/schema.sql"));
                }
                Flyway.configure().dataSource(testUrl,user,password).locations("classpath:research")
                        .baselineOnMigrate(true).baselineVersion("1").target("9.3").load().migrate();
                var flyway = Flyway.configure().dataSource(testUrl,user,password).locations("classpath:research")
                        .baselineOnMigrate(true).baselineVersion("1").load();
                flyway.migrate();
                assertEquals("10", flyway.info().current().getVersion().getVersion());
                Signed fixture = bundle("DEV","ORIGINAL_BID_ASK",true);
                var input = DialogueDevWorkerCli.inspect(fixture.bundle(), fixture.key(), fixture.pin());
                try (var owner = DriverManager.getConnection(testUrl,user,password)) {
                    UUID w = UUID.randomUUID(), inputId = UUID.randomUUID();
                    sql(owner, "insert into ah.workspace(id,code) values (?,?)", w, "dialogue-fixture");
                    member(owner,w,"MANAGE",MANAGER);
                    member(owner,w,"MANAGE",OTHER);
                    UUID otherWorkspace=UUID.randomUUID();
                    sql(owner, "insert into ah.workspace(id,code) values (?,?)", otherWorkspace, "other-dialogue-fixture");
                    member(owner,otherWorkspace,"MANAGE",CROSS_WORKSPACE);
                    member(owner,w,"READ",OBSERVER);
                    member(owner,w,"WORKER",OLD_WORKER);
                    member(owner,w,"DIALOGUE_WORKER",WORKER);
                    member(owner,w,"VALIDATOR",BLIND);
                    sql(owner,"insert into ah.queue values (?,'DEV',false)",w);
                    sql(owner,"insert into ah.queue values (?,'BLIND',true)",w);
                    var json = JsonYamlUtils.jsonMapper();
                    sql(owner, """
                        insert into ah.dialogue_dev_input(workspace_id,id,manifest_sha,plan_sha,source_sha,baseline_sha,cost_sha,
                         card,train_from,train_to,valid_from,valid_to,costs_verified)
                        values (?,?,?,?,?,?,?,?::jsonb,?,?,?,?,true)
                        """,w,inputId,input.evidenceSha256(),input.planSha256(),input.sourceSha256(),input.baselineSha256(),
                        input.costSha256(),json.writeValueAsString(input.card()),input.train().fromUtcMs(),input.train().toUtcMs(),
                        input.validation().fromUtcMs(),input.validation().toUtcMs());
                    sql(owner,"GRANT USAGE ON SCHEMA ah TO " + limited);
                    sql(owner,"GRANT EXECUTE ON FUNCTION ah.dialogue_dev_request(text,text,jsonb) TO " + limited);
                    // A non-empty aggregate is a separate projection test, not evidence from the toy quote cohort.
                    try (var metric = owner.prepareStatement("SELECT ah.dialogue_dev_score(?::jsonb)::text")) {
                        metric.setString(1, """
                            {"utcDays":12,"opportunities":65,"ordinaryAccepted":24,"candidateAccepted":21,
                             "ordinaryAcceptedDays":11,"candidateAcceptedDays":10,"baselineMeanUsd":-1.2,
                             "ordinaryMeanUsd":-0.6,"candidateMeanUsd":-0.2,"lowerVsBaselineUsd":0.3,
                             "lowerVsOrdinaryUsd":-0.1,"privateLeak":"ticks-fixture-only"}
                            """);
                        try (var metrics=metric.executeQuery()) {
                            assertTrue(metrics.next());
                            var safe=json.readTree(metrics.getString(1));
                            assertEquals(21,safe.path("candidateAccepted").asInt());
                            assertEquals(-0.1,safe.path("lowerVsOrdinaryUsd").asDouble());
                            assertFalse(safe.has("privateLeak"));
                            assertNoRaw(safe);
                        }
                    }
                    Callable<Connection> connect = () -> {
                        Connection c = DriverManager.getConnection(testUrl,user,password);
                        sql(c,"SET ROLE " + limited);
                        return c;
                    };
                    UUID run;
                    try (var api = connect.call()) {
                        assertThrows(SQLException.class, () -> sql(api,"select * from ah.dialogue_dev_input"));
                        assertThrows(SQLException.class, () -> sql(api,"CREATE TABLE ah.forbidden (x int)"));
                        assertThrows(SQLException.class, () -> sql(api,"select ah.request('unused','claim','{}')"));
                        assertEquals(400, request(api,WORKER,null,Map.of()).path("error").asInt());
                        assertEquals("DEV_QUEUE_DISABLED",request(api,MANAGER,"readiness",Map.of()).path("reasonCode").asText());
                        sql(owner,"update ah.queue set enabled=true where workspace_id=? and code='DEV'",w);
                        assertEquals("DEV_NO_APPROVED_INPUT",request(api,MANAGER,"readiness",Map.of()).path("reasonCode").asText());
                        sql(owner,"update ah.dialogue_dev_input set approved=true where workspace_id=? and id=?",w,inputId);
                        assertThrows(SQLException.class, () -> sql(owner,"update ah.dialogue_dev_input set plan_sha=? where id=?",
                                "a".repeat(64),inputId));
                        var readiness = request(api,MANAGER,"readiness",Map.of());
                        assertTrue(readiness.path("available").asBoolean());
                        assertEquals(inputId.toString(),readiness.path("inputs").path(0).path("id").asText());
                        assertNoRaw(readiness);
                        assertEquals(403,request(api,OBSERVER,"readiness",Map.of()).path("error").asInt());
                        assertEquals(403,request(api,OLD_WORKER,"claim",Map.of()).path("error").asInt());
                        assertEquals(403,request(api,BLIND,"claim",Map.of()).path("error").asInt());
                        assertEquals(400,request(api,MANAGER,"submit",Map.of("inputId",inputId,"confirmation",false,
                                "idempotencyKey","fixture-op")).path("error").asInt());
                        try (var executor = Executors.newFixedThreadPool(4)) {
                            var uploads = java.util.stream.IntStream.range(0,8).mapToObj(i -> (Callable<String>) () -> {
                                try (var browser = connect.call()) {
                                    return request(browser,MANAGER,"submit",Map.of("inputId",inputId,"confirmation",true,
                                            "idempotencyKey", "fixture-" + i)).path("id").asText();
                                }
                            }).toList();
                            var ids = executor.invokeAll(uploads);
                            run=UUID.fromString(ids.getFirst().get());
                            for (var id : ids) assertEquals(run.toString(),id.get());
                        }
                    }
                    // Reconnect represents a server restart: there is no in-memory queue.
                    try (var api=connect.call()) {
                        assertEquals(1,request(api,MANAGER,"list",Map.of()).path("runs").size());
                        assertEquals(404,request(api,OTHER,"find",Map.of("id",run)).path("error").asInt());
                        assertEquals(404,request(api,OTHER,"cancel",Map.of("id",run)).path("error").asInt());
                        assertEquals(404,request(api,CROSS_WORKSPACE,"find",Map.of("id",run)).path("error").asInt());
                        assertTrue(request(api,CROSS_WORKSPACE,"list",Map.of()).path("runs").isEmpty());
                        var claim=request(api,WORKER,"claim",Map.of());
                        DialogueDevWorkerCli.verifyClaim(claim,input);
                        assertEquals(1,claim.path("attempt").asInt());
                        assertTrue(request(api,WORKER,"claim",Map.of()).isEmpty());
                        assertNoRaw(claim);
                        sql(owner,"update ah.dialogue_dev_run set lease_until=clock_timestamp()-interval '1 second' where id=?",run);
                        var report=DialogueDevWorkerCli.evaluate(fixture.bundle(),fixture.key(),fixture.pin(),input);
                        assertEquals(409,request(api,WORKER,"complete",Map.of("id",run,"attempt",1,"report",report)).path("error").asInt());
                        assertEquals("WORKER_EXPIRED",request(api,MANAGER,"find",Map.of("id",run)).path("reasonCode").asText());
                        assertEquals("QUEUED",request(api,MANAGER,"retry",Map.of("id",run,"attempt",1)).path("status").asText());
                        var next=request(api,WORKER,"claim",Map.of());
                        assertEquals(2,next.path("attempt").asInt());
                        var bad=new LinkedHashMap<>(report); bad.put("stage","HOLDOUT");
                        assertEquals(400,request(api,WORKER,"complete",Map.of("id",run,"attempt",2,"report",bad)).path("error").asInt());
                        assertEquals("SUCCEEDED",request(api,WORKER,"complete",Map.of("id",run,"attempt",2,"report",report)).path("status").asText());
                        var read=request(api,MANAGER,"find",Map.of("id",run));
                        assertEquals(report.get("reportSha256"),read.at("/result/reportSha256").asText());
                        assertNoRaw(read);
                        assertEquals(403,request(api,WORKER,"complete",Map.of("id",run,"attempt",2,"report",report)).path("error").asInt());
                        sql(owner,"update ah.dialogue_dev_input set approved=false where id=?",inputId);
                        assertTrue(request(api,MANAGER,"find",Map.of("id",run)).path("result").isNull());
                    }
                    try (var check=owner.prepareStatement("select outcome from ah.dialogue_dev_attempt order by attempt");
                         var rows=check.executeQuery()) {
                        assertTrue(rows.next()); assertEquals("EXPIRED",rows.getString(1));
                        assertTrue(rows.next()); assertEquals("SUCCEEDED",rows.getString(1));
                        assertFalse(rows.next());
                    }
                    try (var check=owner.prepareStatement("select count(*) from ah.holdout_use");
                         var rows=check.executeQuery()) {
                        assertTrue(rows.next()); assertEquals(0,rows.getInt(1));
                    }
                }
            } finally {
                stmt.execute("DROP DATABASE " + dbName + " WITH (FORCE)");
                stmt.execute("DROP ROLE " + limited);
            }
        }
    }

    private Signed bundle(String stage, String dataKind, boolean costs) throws Exception {
        Path dir=Files.createTempDirectory(temp,"review-fixture-");
        var key=KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Path pub=Files.write(Files.createTempFile(temp,"trusted-",".der"),key.getPublic().getEncoded());
        long start=Instant.parse("2026-01-05T00:00:00Z").toEpochMilli(), valid=start+DAY, blind=valid+DAY;
        var card=new DialogueTickReplay.Card("XAUUSD.s",5,10,.25,.25,.75,"BOTH","RANGE_15M",1000,250,.02,.10);
        var plan=new DialogueEvidenceEvaluator.Plan(new DialogueEvidenceEvaluator.Window(start,valid),
                new DialogueEvidenceEvaluator.Window(valid,blind),new DialogueEvidenceEvaluator.Window(blind,blind+DAY),
                List.of(new DialogueEvidenceEvaluator.Candidate("LOW",.25)),.5,1000,10,30,10,true);
        var json=JsonYamlUtils.jsonMapper();
        json.writeValue(dir.resolve("plan.json").toFile(),new DialogueReviewCli.Study(card,plan));
        long e=start+980000;
        json.writeValue(dir.resolve("expected.json").toFile(),List.of(new DialogueEvidenceEvaluator.ExpectedEntry("fixture-only",e,"LONG")));
        json.writeValue(dir.resolve("opportunities.json").toFile(),List.of(new DialogueEvidenceEvaluator.Opportunity("fixture-only",e,e+10000,"LONG",-.25)));
        var slices=new java.util.ArrayList<Map<String,Object>>();
        for (int i=1;i<=2;i++) {
            long from=i==1?start:valid;
            String file="ticks-00"+i+".csv";
            var csv=new StringBuilder("utcMs,bid,ask\n");
            for (int j=0;j<2100;j++) {
                double bid=2500+(j % 13)/100.0;
                csv.append(from+j*500L).append(',').append(bid).append(',').append(bid+.2).append('\n');
            }
            Files.writeString(dir.resolve(file),csv);
            slices.add(Map.of("file",file,"fromUtcMs",from,"toUtcMs",from+1_050_000));
        }
        var inventory=new LinkedHashMap<String,String>();
        for (String file : List.of("plan.json","expected.json","opportunities.json","ticks-001.csv","ticks-002.csv"))
            inventory.put(file,CryptoHashUtils.sha256Hex(dir.resolve(file)));
        var metadata=new LinkedHashMap<String,Object>(Map.of("schema","ALPHARSIX_DIALOGUE_REVIEW_V1","stage",stage,
                "dataKind",dataKind,"venue","Bybit-Live-2","brokerSymbol","XAUUSD.s","costsVerified",costs,
                "sourceProofSha256","1".repeat(64),"baselineSha256","2".repeat(64),"costProfileSha256","3".repeat(64)));
        metadata.put("files",inventory); metadata.put("quoteSlices",slices);
        byte[] manifest=json.writeValueAsBytes(metadata);
        Files.write(dir.resolve("review.json"),manifest);
        Signature signed=Signature.getInstance("Ed25519");
        signed.initSign(key.getPrivate());
        signed.update("ALPHARSIX_DIALOGUE_REVIEW_V1\n".getBytes(StandardCharsets.US_ASCII));
        signed.update(manifest);
        Files.write(dir.resolve("review.sig"),signed.sign());
        return new Signed(dir,pub,CryptoHashUtils.sha256Hex(pub));
    }

    private static void member(Connection owner, UUID workspace, String cap, String key) throws SQLException {
        UUID id=UUID.randomUUID();
        sql(owner,"insert into ah.principal(id) values (?)",id);
        sql(owner,"insert into ah.membership values (?,?,?)",workspace,id,cap);
        sql(owner,"insert into ah.credential values (?,?,?,clock_timestamp()+interval '1 day',false)",
                CryptoHashUtils.sha256Hex(key),workspace,id);
    }

    private static void sql(Connection connection, String query, Object... args) throws SQLException {
        try (var stmt=connection.prepareStatement(query)) {
            for (int i=0;i<args.length;i++) stmt.setObject(i+1,args[i]);
            stmt.execute();
        }
    }

    private static JsonNode request(Connection connection,String key,String op,Map<String,?> body) throws Exception {
        var json=JsonYamlUtils.jsonMapper();
        try (var stmt=connection.prepareStatement("select ah.dialogue_dev_request(?,?,?::jsonb)::text")) {
            stmt.setString(1,CryptoHashUtils.sha256Hex(key)); stmt.setString(2,op);
            stmt.setString(3,json.writeValueAsString(body));
            try (var rs=stmt.executeQuery()) {
                assertTrue(rs.next());
                return json.readTree(rs.getString(1));
            }
        }
    }

    private static void assertNoRaw(JsonNode value) {
        String encoded=value.toString();
        for (String bad : List.of("holdout","file://","ticks-","fixture-only","bid,ask","opportunities.json","workspace"))
            assertFalse(encoded.contains(bad),encoded);
    }
}
