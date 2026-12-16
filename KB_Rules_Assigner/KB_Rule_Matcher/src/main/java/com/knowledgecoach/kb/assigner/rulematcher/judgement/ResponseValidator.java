package com.knowledgecoach.kb.assigner.rulematcher.judgement;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Purpose: checks one model response against the packet it answered, for one LLM pass.
 * Place: implemented by {@link JudgementValidator} (pass 1) and the extension validator (pass 2); used by the runner.
 */
public interface ResponseValidator {

    JudgementValidator.Outcome validate(JsonNode packet, String responseContent);
}
