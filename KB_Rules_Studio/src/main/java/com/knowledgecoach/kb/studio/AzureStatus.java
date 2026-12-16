package com.knowledgecoach.kb.studio;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * Purpose: tells the UI whether Azure OpenAI is set up and which non-secret settings the model passes will use.
 * Place: reads the key=value file and AZURE_OPENAI_* variables the assigner's LlmSettings reads; defaults mirror it.
 * Contract: the key and the endpoint are only tested (present, https); neither is returned or logged.
 * Verification: AzureStatusTest.
 */
public record AzureStatus(boolean fileFound, boolean keyPresent, boolean endpointHttps, String model, String reasoningEffort,
        int maxCompletionTokens, int timeoutSeconds, int workers) {

    public boolean configured() {
        return keyPresent && endpointHttps;
    }

    public static AzureStatus read(Path file, Map<String, String> env) {
        String key = env.get("AZURE_OPENAI_API_KEY");
        String endpoint = env.get("AZURE_OPENAI_ENDPOINT");
        Map<String, String> values = new HashMap<>();
        boolean found = Files.isRegularFile(file);
        if (found) {
            try {
                for (String line : Files.readAllLines(file)) {
                    String trimmed = line.trim();
                    int eq = trimmed.indexOf('=');
                    if (trimmed.startsWith("#") || eq <= 0) continue;
                    values.put(trimmed.substring(0, eq).trim(), trimmed.substring(eq + 1).trim());
                }
            } catch (IOException e) {
                found = false;
                values.clear();
            }
        }
        if (key == null || key.isBlank()) key = values.get("apiKey");
        if (endpoint == null || endpoint.isBlank()) endpoint = values.get("endpoint");
        return new AzureStatus(found, key != null && !key.isBlank(), endpoint != null && endpoint.regionMatches(true, 0, "https://", 0, 8),
                values.getOrDefault("model", "gpt-5.4"), values.getOrDefault("reasoningEffort", "medium"),
                integer(values, "maxCompletionTokens", 32000), integer(values, "timeoutSeconds", 360),
                Math.max(1, Math.min(8, integer(values, "workers", 4))));
    }

    private static int integer(Map<String, String> values, String name, int fallback) {
        try {
            return Integer.parseInt(values.getOrDefault(name, Integer.toString(fallback)));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
