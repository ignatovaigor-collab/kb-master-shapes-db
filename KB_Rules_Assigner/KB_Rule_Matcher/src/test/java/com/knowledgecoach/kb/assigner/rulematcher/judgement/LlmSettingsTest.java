package com.knowledgecoach.kb.assigner.rulematcher.judgement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LlmSettingsTest {

    @Test
    void theFileGivesEndpointKeyAndLimitsAndTheKeyIsNeverPrinted(@TempDir Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("AzureOpenAI.config"), """
                endpoint=https://example.openai.azure.com/openai/v1/chat/completions
                apiKey=secret-test-key
                model=m1
                reasoningEffort=low
                maxCompletionTokens=1000
                timeoutSeconds=30
                workers=99
                """);
        LlmSettings settings = LlmSettings.load(file);
        assertEquals("m1", settings.model());
        assertEquals("low", settings.reasoningEffort());
        assertEquals(1000, settings.maxCompletionTokens());
        assertEquals(8, settings.workers());   // capped
        assertTrue(settings.configured() || System.getenv("AZURE_OPENAI_API_KEY") != null);
        assertFalse(settings.toString().contains("secret-test-key"));
        assertTrue(settings.toString().contains("<hidden>"));
    }

    @Test
    void aMissingFileGivesDefaultsAndIsNotConfiguredWithoutVariables(@TempDir Path dir) throws Exception {
        LlmSettings settings = LlmSettings.load(dir.resolve("nope.config"));
        assertEquals("gpt-5.4", settings.model());
        assertEquals("medium", settings.reasoningEffort());
        assertEquals(32000, settings.maxCompletionTokens());
        assertEquals(4, settings.workers());
        if (System.getenv("AZURE_OPENAI_API_KEY") == null) assertFalse(settings.configured());
    }

    @Test
    void onlyAnHttpsEndpointIsAccepted() {
        assertThrows(IllegalStateException.class,
                () -> new LlmSettings("http://example.com/x", "k", "m", "low", 1, 1, 1).requireSecureEndpoint());
        new LlmSettings("https://example.com/x", "k", "m", "low", 1, 1, 1).requireSecureEndpoint();
    }

    @Test
    void numbersThatCannotBeReadFallBackToTheDefaults(@TempDir Path dir) throws Exception {
        Path file = Files.writeString(dir.resolve("a.config"), "timeoutSeconds=abc\nmaxCompletionTokens=\n");
        LlmSettings settings = LlmSettings.load(file);
        assertEquals(360, settings.timeoutSeconds());
        assertEquals(32000, settings.maxCompletionTokens());
    }
}
