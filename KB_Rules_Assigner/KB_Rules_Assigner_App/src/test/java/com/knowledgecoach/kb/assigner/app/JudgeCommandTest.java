package com.knowledgecoach.kb.assigner.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JudgeCommandTest {

    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
    private Path file;

    @BeforeEach
    void fixture(@TempDir Path dir) throws Exception {
        file = Files.writeString(dir.resolve("x.json"), "{}");
    }

    private int run(String... args) {
        return Main.run(args, new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(errBytes, true, StandardCharsets.UTF_8));
    }

    private String err() {
        return errBytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    void missingFilesAreReportedBeforeAnythingIsOpened() {
        assertEquals(1, run("judge", "--kb-db", file.toString(), "--run-db", "nope.db", "--run-id", "r1", "--target", file.toString()));
        assertTrue(err().contains("Run database not found"), err());
        assertEquals(1, run("judge", "--kb-db", file.toString(), "--run-db", file.toString(), "--run-id", "r1", "--target", "nope.json"));
        assertTrue(err().contains("Target file not found"), err());
        assertEquals(1, run("judge", "--kb-db", file.toString(), "--run-db", file.toString(), "--run-id", "r1", "--target",
                file.toString(), "--rule-catalog", "nope.json"));
        assertTrue(err().contains("Rule catalog not found"), err());
    }

    @Test
    void theRunIdAndTheKbAreRequiredAndUnknownOptionsAreRejected() {
        assertEquals(1, run("judge", "--run-db", file.toString(), "--target", file.toString()));
        assertTrue(err().contains("Missing"), err());
        assertEquals(1, run("judge", "--oops", "x"));
        assertTrue(err().contains("Unknown option --oops"), err());
    }
}
