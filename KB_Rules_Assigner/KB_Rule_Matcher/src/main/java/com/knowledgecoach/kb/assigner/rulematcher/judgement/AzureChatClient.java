package com.knowledgecoach.kb.assigner.rulematcher.judgement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Purpose: a non-streaming Azure OpenAI chat completion with a strict JSON-schema response.
 * Place: copied from the Studio's AzureChatClient; the schema name is now a parameter for later passes.
 * Contract: the key is sent only in the api-key header of an https request and appears in no result or message.
 */
public final class AzureChatClient implements ChatClient {
    private final LlmSettings settings;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    public AzureChatClient(LlmSettings settings, ObjectMapper mapper) {
        this.settings = settings;
        this.mapper = mapper;
    }

    @Override
    public Completion complete(String systemPrompt, String userMessage, String schemaName, JsonNode outputSchema)
            throws IOException {
        if (!settings.configured()) throw new IOException("Azure OpenAI endpoint or key is not configured");
        settings.requireSecureEndpoint();
        ObjectNode body = mapper.createObjectNode();
        body.put("model", settings.model());
        body.put("max_completion_tokens", settings.maxCompletionTokens());
        body.put("reasoning_effort", settings.reasoningEffort());
        ArrayNode messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", systemPrompt);
        messages.addObject().put("role", "user").put("content", userMessage);
        ObjectNode format = body.putObject("response_format");
        format.put("type", "json_schema");
        ObjectNode js = format.putObject("json_schema");
        js.put("name", schemaName);
        js.put("strict", true);
        js.set("schema", outputSchema);

        HttpRequest request = HttpRequest.newBuilder(URI.create(settings.endpoint()))
                .timeout(Duration.ofSeconds(settings.timeoutSeconds()))
                .header("api-key", settings.apiKey()).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body), StandardCharsets.UTF_8)).build();
        long started = System.nanoTime();
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted", e);
        }
        long latency = (System.nanoTime() - started) / 1_000_000;
        String requestId = response.headers().firstValue("x-request-id").orElse(null);
        JsonNode json;
        try {
            json = mapper.readTree(response.body());
        } catch (IOException e) {
            json = null;
        }
        if (response.statusCode() != 200 || json == null) {
            String error = json != null ? json.path("error").path("message").asText(response.body()) : response.body();
            return new Completion(response.statusCode(), null, null, 0, 0, 0, latency, requestId, response.body(),
                    error == null ? "" : error.substring(0, Math.min(400, error.length())));
        }
        JsonNode choice = json.path("choices").path(0);
        JsonNode usage = json.path("usage");
        return new Completion(200, choice.path("message").path("content").asText(null), choice.path("finish_reason").asText(null),
                usage.path("prompt_tokens").asInt(), usage.path("completion_tokens").asInt(),
                usage.path("completion_tokens_details").path("reasoning_tokens").asInt(), latency, requestId, response.body(), null);
    }
}
