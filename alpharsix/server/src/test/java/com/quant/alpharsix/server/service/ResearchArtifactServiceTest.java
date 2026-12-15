package com.quant.alpharsix.server.service;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.quant.alpharsix.common.util.CryptoHashUtils;
import com.quant.alpharsix.server.framework.util.JsonYamlUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ResearchArtifactServiceTest {
    @TempDir Path root;
    private ResearchArtifactService service;
    private ResearchArtifactService.Attempt attempt;
    private Path bundle;
    private ObjectNode summary;

    @BeforeEach
    void prepareBundle() throws IOException {
        root = root.toRealPath();
        try (var stream = Files.newDirectoryStream(root)) {
            assumeTrue(stream instanceof SecureDirectoryStream<?>, "Artifact mount requires secure directory handles");
        }
        UUID workspace = UUID.randomUUID();
        UUID task = UUID.randomUUID();
        bundle = Files.createDirectories(root.resolve(workspace.toString()).resolve(task + "-2"));
        String plan = "a".repeat(64);
        Path manifest = bundle.resolve("manifest.json");
        Files.writeString(manifest, """
                {"classification":"SYNTHETIC","config":{"alpha-001.yaml":"%s"},"plan":{"symbols":["XAUUSD"]}}
                """.formatted(plan));
        String input = CryptoHashUtils.sha256Hex(manifest);
        summary = JsonYamlUtils.jsonMapper().createObjectNode();
        summary.put("classification", "SYNTHETIC").put("input_sha256", input).put("samples", 2);
        summary.putArray("symbols").add("XAUUSD");
        JsonYamlUtils.jsonMapper().writeValue(bundle.resolve("summary.json").toFile(), summary);
        Files.writeString(bundle.resolve("folds.json"), "[]");
        Files.writeString(bundle.resolve("report.md"), "original report\n");
        writeIndex();
        service = new ResearchArtifactService(root.toString());
        attempt = new ResearchArtifactService.Attempt(workspace, task, 2, input, plan, "SYNTHETIC", null);
    }

    @Test
    void verifiesBundleAndRejectsForgedSummaryBeforeCompletion() throws IOException {
        var result = service.verify(attempt, summary);
        assertEquals(summary, result.summary());
        assertEquals(CryptoHashUtils.sha256Hex(bundle.resolve("checksums.json")), result.seal());
        var forged = summary.deepCopy().put("samples", 3);
        assertThrows(IOException.class, () -> service.verify(attempt, forged));
    }

    @Test
    void rejectsTamperedFileEvenWhenTheChecksumIndexIsRewritten() throws IOException {
        var sealed = withSeal(service.verify(attempt, summary).seal());
        Files.writeString(bundle.resolve("report.md"), "substitute\n");
        assertThrows(IOException.class, () -> service.verify(attempt, summary));
        writeIndex();
        assertThrows(IOException.class, () -> service.verify(sealed, null));
    }

    @Test
    void rejectsSubstituteInputManifestAndEscapingChecksumEntries() throws IOException {
        Path manifest = bundle.resolve("manifest.json");
        Files.writeString(manifest, Files.readString(manifest).replace("alpha-001.yaml", "altered.yaml"));
        writeIndex();
        assertThrows(IOException.class, () -> service.verify(attempt, summary));

        var json = JsonYamlUtils.jsonMapper();
        Path indexPath = bundle.resolve("checksums.json");
        var index = (ObjectNode) json.readTree(indexPath.toFile());
        index.set("../manifest.json", index.remove("manifest.json"));
        json.writeValue(indexPath.toFile(), index);
        assertThrows(IOException.class, () -> service.verify(attempt, summary));
    }

    @Test
    void refusesFileAndAncestorSymlinksEvenWhenTheyContainExpectedBytes() throws IOException {
        Path report = bundle.resolve("report.md");
        Path target = Files.move(report, root.resolve("original.md"));
        Files.createSymbolicLink(report, target);
        assertThrows(IOException.class, () -> service.verify(attempt, summary));
        Files.delete(report);
        Files.move(target, report);

        Path workspace = bundle.getParent();
        Path moved = Files.move(workspace, root.resolve("moved"));
        Files.createSymbolicLink(workspace, moved);
        assertThrows(IOException.class, () -> service.verify(attempt, summary));
    }

    private ResearchArtifactService.Attempt withSeal(String seal) {
        return new ResearchArtifactService.Attempt(attempt.workspace(), attempt.task(), attempt.epoch(), attempt.input(),
                attempt.plan(), attempt.classification(), seal);
    }

    private void writeIndex() throws IOException {
        var json = JsonYamlUtils.jsonMapper();
        var index = json.createObjectNode();
        for (String name : new String[]{"summary.json", "manifest.json", "folds.json", "report.md"}) {
            index.put(name, CryptoHashUtils.sha256Hex(bundle.resolve(name)));
        }
        json.writeValue(bundle.resolve("checksums.json").toFile(), index);
    }
}
