package com.knowledgecoach.kb.studio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AzureStatusTest {

    @Test
    void defaultsMirrorTheAssignersSettings(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("azure.config");
        Files.writeString(file, "endpoint=https://example.openai.azure.com\napiKey=k\n");

        AzureStatus status = AzureStatus.read(file, Map.of());

        assertTrue(status.configured());
        assertEquals("gpt-5.4", status.model());
        assertEquals("medium", status.reasoningEffort());
        assertEquals(32000, status.maxCompletionTokens());
        assertEquals(360, status.timeoutSeconds());
        assertEquals(4, status.workers());
    }

    @Test
    void fileValuesAreReadAndBadOrLargeNumbersAreHandledLikeTheAssigner(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("azure.config");
        Files.writeString(file, "# c\nmodel = gpt-x\nreasoningEffort=high\nmaxCompletionTokens=abc\ntimeoutSeconds=90\nworkers=99\n");

        AzureStatus status = AzureStatus.read(file, Map.of("AZURE_OPENAI_API_KEY", "k", "AZURE_OPENAI_ENDPOINT", "https://e"));

        assertTrue(status.configured());
        assertEquals("gpt-x", status.model());
        assertEquals("high", status.reasoningEffort());
        assertEquals(32000, status.maxCompletionTokens(), "an unreadable number falls back to the default");
        assertEquals(90, status.timeoutSeconds());
        assertEquals(8, status.workers(), "workers are limited to 8");
    }

    @Test
    void aMissingFileIsNotConfiguredButStillHasDefaults(@TempDir Path dir) {
        AzureStatus status = AzureStatus.read(dir.resolve("none.config"), Map.of());

        assertFalse(status.fileFound());
        assertFalse(status.configured());
        assertEquals("gpt-5.4", status.model());
    }
}
