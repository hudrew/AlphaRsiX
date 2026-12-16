package com.quant.alpharsix.server.service;

import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BlindValidationClaimCliTest {
    private static final String WORKSPACE = "00000000-0000-0000-0000-000000000011";
    private static final String TASK = "00000000-0000-0000-0000-000000000012";
    private static final String P = "a".repeat(64);
    private static final String D = "b".repeat(64);

    @Test void disabledOrUnpinnedApprovalCannotReachTheRegistry(@TempDir Path tmp) throws Exception {
        var file = tmp.resolve("approval.json");
        assertThrows(IllegalStateException.class, () -> BlindValidationClaimCli.readApproval(
                new String[]{file.toString()}, Map.of()));
        var doc = JsonYamlUtils.strictJsonReader().readTree("""
                {"schema":1,"kind":"BLIND_FROZEN_SWEEP_APPROVAL",
                "workspace":"%s","task":"%s","plan_sha256":"%s","input_sha256":"%s"}
                """.formatted(WORKSPACE, TASK, P, D));
        Files.writeString(file, doc.toString());
        String digest = CryptoHashUtils.sha256Hex(Files.readAllBytes(file));
        var env = Map.of("ALPHARSIX_BLIND_EXECUTION_ENABLED", "true", "ALPHARSIX_BLIND_APPROVAL_SHA256", digest);
        assertEquals(TASK, BlindValidationClaimCli.readApproval(new String[]{file.toString()}, env).task().toString());
        Files.writeString(file, doc + "\n");
        assertThrows(IOException.class, () -> BlindValidationClaimCli.readApproval(new String[]{file.toString()}, env));
    }

    @Test void exactRegistryReceiptMustMatchWorkspaceTaskPlanInputRoleEpochAndSymbol() throws Exception {
        var approval = new BlindValidationClaimCli.Approval(java.util.UUID.fromString(WORKSPACE),
                java.util.UUID.fromString(TASK), P, D, "c".repeat(64));
        var node = (com.fasterxml.jackson.databind.node.ObjectNode) JsonYamlUtils.strictJsonReader().readTree("""
                {"workspace":"%s","id":"%s","queue":"BLIND","classification":"HOLDOUT",
                 "epoch":1,"plan":"%s","input":"%s","symbols":["XAUUSD"]}
                """.formatted(WORKSPACE, TASK, P, D));
        assertEquals(TASK, BlindValidationClaimCli.checkedReceipt(node, approval).task().toString());
        for (String key : new String[]{"workspace", "id", "queue", "classification", "plan", "input", "symbols"}) {
            assertThrows(IllegalArgumentException.class, () ->
                    BlindValidationClaimCli.checkedReceipt(node.deepCopy().put(key, "mismatch"), approval));
        }
        assertThrows(IllegalArgumentException.class, () -> BlindValidationClaimCli.checkedReceipt(
                node.deepCopy().put("epoch", 2), approval));
    }


    @Test void registryRollbackAndSingleUseOnDisposablePostgres() throws Exception {
        String base = System.getenv("ALPHARSIX_BLIND_TEST_POSTGRES");
        org.junit.jupiter.api.Assumptions.assumeTrue(base != null && base.matches(
                "jdbc:postgresql://127\\.0\\.0\\.1:[0-9]{4,5}/alpharsix_blind_fixture"));
        var admin = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                base, "postgres", "alpharsix-disposable-fixture");
        String fingerprint = "d".repeat(64);
        String otherTask = "00000000-0000-0000-0000-000000000013";
        try (var cx = admin.getConnection(); var stmt = cx.createStatement()) {
            try (var info = stmt.executeQuery("select current_database(), to_regnamespace('ah') is null")) {
                assertTrue(info.next() && "alpharsix_blind_fixture".equals(info.getString(1)) && info.getBoolean(2));
            }
            for (String name : new String[]{
                    "V2__research_registry.sql", "V3__research_tasks.sql", "V4__local_research_projection.sql",
                    "V5__seal_research_artifacts.sql", "V6__managed_research_receipts.sql",
                    "V7__independent_research_receipts.sql", "V8__require_sealed_research_publication.sql",
                    "V9__sealed_worker_inventory.sql", "V10__bind_private_blind_custody.sql"}) {
                try (var migration = getClass().getResourceAsStream("/research/" + name)) {
                    assertNotNull(migration);
                    stmt.execute(new String(migration.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
                }
            }
            stmt.execute("""
                    create role blind_validator_fixture login password 'blind-disposable-fixture';
                    grant usage on schema ah to blind_validator_fixture;
                    grant execute on function ah.claim_bound_blind(text,uuid,uuid,uuid,bigint,bigint,text,text)
                      to blind_validator_fixture;
                    insert into ah.workspace values ('%s','fixture');
                    insert into ah.principal(id) values ('00000000-0000-0000-0000-000000000014');
                    insert into ah.membership values ('%s','00000000-0000-0000-0000-000000000014','VALIDATOR');
                    insert into ah.credential(fingerprint,workspace_id,principal_id,expires_at)
                      values ('%s','%s','00000000-0000-0000-0000-000000000014',clock_timestamp() + interval '5 minutes');
                    insert into ah.dataset_version(workspace_id,id,manifest_sha,classification,family_id,start_ms,end_ms)
                      values ('%s','00000000-0000-0000-0000-000000000015','%s','HOLDOUT',
                        '00000000-0000-0000-0000-000000000016',1000,2000);
                    insert into ah.experiment(workspace_id,id,version_id,plan_sha,approved,symbols)
                      values ('%s','00000000-0000-0000-0000-000000000017','00000000-0000-0000-0000-000000000015',
                        '%s',true,array['XAUUSD']);
                    insert into ah.queue values ('%s','BLIND',true);
                    insert into ah.task(workspace_id,id,experiment_id,queue_code)
                      values ('%s','%s','00000000-0000-0000-0000-000000000017','BLIND');
                    """.formatted(WORKSPACE, WORKSPACE, fingerprint, WORKSPACE, WORKSPACE, D, WORKSPACE, P,
                    WORKSPACE, WORKSPACE, TASK));
        }

        var validator = new org.springframework.jdbc.datasource.DriverManagerDataSource(base,
                "blind_validator_fixture", "blind-disposable-fixture");
        var correct = new BlindValidationClaimCli.Approval(java.util.UUID.fromString(WORKSPACE),
                java.util.UUID.fromString(TASK), P, D, "c".repeat(64));
        var wrong = new BlindValidationClaimCli.Approval(correct.workspace(), java.util.UUID.fromString(otherTask),
                P, D, correct.approvalSha());
        var family = java.util.UUID.fromString("00000000-0000-0000-0000-000000000016");
        var custody = new BlindValidationClaimCli.Custody(family, 1000, 2000);
        var wrongScope = new BlindValidationClaimCli.Custody(family, 1010, 2000);
        assertThrows(java.sql.SQLException.class, () -> BlindValidationClaimCli.claim(admin, fingerprint, correct, custody));
        assertThrows(java.sql.SQLException.class, () -> BlindValidationClaimCli.claim(validator, fingerprint, wrong, custody));
        assertThrows(java.sql.SQLException.class, () -> BlindValidationClaimCli.claim(validator, fingerprint, correct, wrongScope));
        try (var cx = admin.getConnection(); var q = cx.createStatement();
             var afterWrong = q.executeQuery("select count(*) from ah.holdout_use")) {
            assertTrue(afterWrong.next());
            assertEquals(0, afterWrong.getInt(1));
        }
        assertEquals(correct.task(), BlindValidationClaimCli.claim(validator, fingerprint, correct, custody).task());
        assertThrows(java.sql.SQLException.class, () -> BlindValidationClaimCli.claim(validator, fingerprint, correct, custody));
        try (var cx = admin.getConnection(); var q = cx.createStatement();
             var afterCorrect = q.executeQuery("""
                     select (select count(*) from ah.holdout_use),
                            (select count(*) from ah.artifact),
                            (select count(*) from ah.publication)
                     """)) {
            assertTrue(afterCorrect.next());
            assertEquals(1, afterCorrect.getInt(1));
            assertEquals(0, afterCorrect.getInt(2));
            assertEquals(0, afterCorrect.getInt(3));
        }
    }
}
