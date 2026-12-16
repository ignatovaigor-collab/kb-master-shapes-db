package com.knowledgecoach.kb.assigner.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConsolidateCommandTest {

    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();

    private int run(String... args) {
        return Main.run(args, new PrintStream(outBytes, true, StandardCharsets.UTF_8), new PrintStream(errBytes, true, StandardCharsets.UTF_8));
    }

    @Test
    void writesTheConsolidatedFileAndPrintsTheSummary(@TempDir Path dir) throws Exception {
        Path runDb = ConsolidationFixture.runDb(dir);

        int code = run("consolidate", "--run-db", runDb.toString(), "--run-id", "r1", "--out-dir", dir.resolve("out").toString());

        assertEquals(0, code, errBytes.toString(StandardCharsets.UTF_8));
        Path file = dir.resolve("out").resolve("r1").resolve("X-1.consolidated.json");
        assertTrue(Files.isRegularFile(file));
        JsonNode result = new ObjectMapper().readTree(Files.readString(file));
        assertEquals(1, result.path("summary").path("applied").asInt());
        assertTrue(outBytes.toString(StandardCharsets.UTF_8).contains("applied 1"));
    }

    @Test
    void theMarkupControlsConfidenceIsRecordedInThePolicyAndOnlyHighOrMediumIsAccepted(@TempDir Path dir) throws Exception {
        Path runDb = ConsolidationFixture.runDb(dir);

        assertEquals(0, run("consolidate", "--run-db", runDb.toString(), "--run-id", "r1", "--markup-controls-confidence", "MEDIUM",
                "--out-dir", dir.resolve("out").toString()), errBytes.toString(StandardCharsets.UTF_8));
        JsonNode result = new ObjectMapper().readTree(Files.readString(dir.resolve("out/r1/X-1.consolidated.json")));
        assertEquals("MEDIUM", result.path("policy").path("markupControlsConfidence").asText());

        assertEquals(1, run("consolidate", "--run-db", runDb.toString(), "--run-id", "r1", "--markup-controls-confidence", "LOW",
                "--out-dir", dir.resolve("out2").toString()));
        assertTrue(errBytes.toString(StandardCharsets.UTF_8).contains("HIGH or MEDIUM"), errBytes.toString(StandardCharsets.UTF_8));
        assertTrue(Files.notExists(dir.resolve("out2")));
    }

    @Test
    void aRunWithoutAJudgementJobIsAnError(@TempDir Path dir) throws Exception {
        Path runDb = ConsolidationFixture.runDb(dir);

        assertEquals(1, run("consolidate", "--run-db", runDb.toString(), "--run-id", "other"));
        assertTrue(errBytes.toString(StandardCharsets.UTF_8).contains("no finished placement job"));
    }

    @Test
    void aMissingTargetFileIsAnError(@TempDir Path dir) throws Exception {
        Path runDb = ConsolidationFixture.runDb(dir);

        assertEquals(1, run("consolidate", "--run-db", runDb.toString(), "--run-id", "r1", "--target", dir.resolve("none.json").toString(),
                "--out-dir", dir.resolve("out").toString()));
        assertTrue(errBytes.toString(StandardCharsets.UTF_8).contains("Target file not found"));
        assertTrue(Files.notExists(dir.resolve("out")), "nothing is written when the target cannot be read");
    }

    @Test
    void aMissingRunDatabaseIsAnError(@TempDir Path dir) {
        assertEquals(1, run("consolidate", "--run-db", dir.resolve("none.db").toString(), "--run-id", "r1"));
        assertTrue(errBytes.toString(StandardCharsets.UTF_8).contains("Run database not found"));
    }

    @Test
    void aRunIdOrCodeThatCouldLeaveTheOutputFolderIsRefused() throws Exception {
        Options options = Options.parse(new String[] {"consolidate", "--out-dir", "out"}, ConsolidateCommand.VALUE_OPTIONS, java.util.Set.of());
        ObjectMapper mapper = new ObjectMapper();

        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> ConsolidateCommand.outputDir(options, mapper.readTree("{\"runId\":\"..\",\"documentCode\":\"X-1\"}")));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> ConsolidateCommand.outputDir(options, mapper.readTree("{\"runId\":\"r1\",\"documentCode\":\"a/b\"}")));
        assertEquals(Path.of("out").resolve("r1"), ConsolidateCommand.outputDir(options, mapper.readTree("{\"runId\":\"r1\",\"documentCode\":\"X-1\"}")));
    }

    @Test
    void theRunIdIsRequired(@TempDir Path dir) throws Exception {
        Path runDb = ConsolidationFixture.runDb(dir);

        assertEquals(1, run("consolidate", "--run-db", runDb.toString()));
    }
}
