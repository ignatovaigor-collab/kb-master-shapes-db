package com.knowledgecoach.kb.assigner.rulematcher.judgement;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Purpose: the Azure OpenAI settings of the LLM passes: endpoint, key, model, reasoning effort and limits.
 * Place: read from the git-ignored KB_Config/AzureOpenAI.config; AZURE_OPENAI_ENDPOINT and _API_KEY override it.
 * Contract: no default endpoint or key in source; the endpoint must be https; toString never shows the key.
 * Verification: LlmSettingsTest.
 */
public record LlmSettings(String endpoint, String apiKey, String model, String reasoningEffort,
        int maxCompletionTokens, int timeoutSeconds, int workers) {

    public static final String DEFAULT_FILE = "KB_Config/AzureOpenAI.config";

    public LlmSettings {
        endpoint = endpoint == null ? "" : endpoint.trim();
        apiKey = apiKey == null ? "" : apiKey.trim();
        workers = Math.max(1, Math.min(8, workers));
    }

    /** The file is optional when both variables are set; a missing file and missing variables give an unconfigured value. */
    public static LlmSettings load(Path file) throws IOException {
        Properties properties = new Properties();
        if (file != null && Files.isRegularFile(file)) {
            try (InputStream in = Files.newInputStream(file)) {
                properties.load(in);
            }
        }
        return new LlmSettings(
                env("AZURE_OPENAI_ENDPOINT", properties.getProperty("endpoint", "")),
                env("AZURE_OPENAI_API_KEY", properties.getProperty("apiKey", "")),
                properties.getProperty("model", "gpt-5.4").trim(),
                properties.getProperty("reasoningEffort", "medium").trim(),
                integer(properties, "maxCompletionTokens", 32000),
                integer(properties, "timeoutSeconds", 360),
                integer(properties, "workers", 4));
    }

    public boolean configured() {
        return !endpoint.isBlank() && !apiKey.isBlank();
    }

    /** Throws unless the endpoint is an https URL, so the key is never sent in clear text. */
    public void requireSecureEndpoint() {
        URI uri = URI.create(endpoint);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null) {
            throw new IllegalStateException("The Azure OpenAI endpoint must be an https URL");
        }
    }

    @Override
    public String toString() {
        return "LlmSettings[endpoint=" + endpoint + ", apiKey=" + (apiKey.isBlank() ? "<unset>" : "<hidden>")
                + ", model=" + model + ", reasoningEffort=" + reasoningEffort + ", maxCompletionTokens=" + maxCompletionTokens
                + ", timeoutSeconds=" + timeoutSeconds + ", workers=" + workers + "]";
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static int integer(Properties properties, String name, int fallback) {
        try {
            return Integer.parseInt(properties.getProperty(name, Integer.toString(fallback)).trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
