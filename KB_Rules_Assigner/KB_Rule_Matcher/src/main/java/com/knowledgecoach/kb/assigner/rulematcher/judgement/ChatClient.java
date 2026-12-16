package com.knowledgecoach.kb.assigner.rulematcher.judgement;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;

/**
 * Purpose: one structured-output completion from a chat model.
 * Place: from the Studio's ChatClient; the Azure client is the real one, tests use a fake that replays responses.
 * Contract: an implementation never logs, stores or returns the credential.
 */
public interface ChatClient {

    record Completion(int httpStatus, String content, String finishReason, int promptTokens, int completionTokens,
            int reasoningTokens, long latencyMs, String requestId, String responseJson, String error) {
        public boolean usable() {
            return httpStatus == 200 && content != null && !content.isBlank();
        }
    }

    Completion complete(String systemPrompt, String userMessage, String schemaName, JsonNode outputSchema) throws IOException;
}
