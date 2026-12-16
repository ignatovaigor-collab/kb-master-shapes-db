package com.knowledgecoach.kb.assigner.rulematcher.extension;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementValidator;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.ResponseValidator;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Purpose: checks an extension response against its packet: every candidate decided exactly once and none invented.
 * Place: pass 2 of the matcher; a valid response gives one decision per candidate, with its rule and cells added.
 * Contract: the decision's itemId is the candidate id, so the store keys it like a pass-1 item.
 * Verification: ExtensionValidatorTest.
 */
public final class ExtensionValidator implements ResponseValidator {

    private final ObjectMapper mapper;

    public ExtensionValidator(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public JudgementValidator.Outcome validate(JsonNode packet, String responseContent) {
        JsonNode response;
        try {
            response = mapper.readTree(responseContent);
        } catch (Exception e) {
            return new JudgementValidator.Outcome(List.of("Response is not valid JSON"), List.of(), List.of());
        }
        Map<String, JsonNode> candidates = new HashMap<>();
        for (JsonNode c : packet.path("candidates")) candidates.put(c.path("candId").asText(), c);

        List<String> errors = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        List<JudgementValidator.Checked> checked = new ArrayList<>();
        for (JsonNode decision : response.path("decisions")) {
            String id = decision.path("candId").asText();
            JsonNode candidate = candidates.get(id);
            if (candidate == null) {
                errors.add("Unknown candidate " + id);
                continue;
            }
            if (!seen.add(id)) {
                errors.add("Candidate decided more than once: " + id);
                continue;
            }
            List<String> flags = new ArrayList<>();
            if ("ASSIGN".equals(decision.path("verdict").asText()) && decision.path("evidence").size() == 0) {
                flags.add("ASSIGN_WITHOUT_EVIDENCE");
            }
            ObjectNode copy = decision.deepCopy();
            copy.put("itemId", id);
            copy.set("ruleId", candidate.path("ruleId"));
            copy.set("ruleName", candidate.path("ruleName"));
            copy.set("T", candidate.path("T"));
            copy.set("R", candidate.path("R"));
            ArrayNode cells = copy.putArray("cells");
            candidate.path("cells").forEach(cells::add);
            checked.add(new JudgementValidator.Checked(copy, flags, true));
        }
        Set<String> missing = new LinkedHashSet<>(candidates.keySet());
        missing.removeAll(seen);
        if (!missing.isEmpty()) errors.add("Candidates without a decision: " + String.join(", ", missing));
        return new JudgementValidator.Outcome(errors, checked, List.of());
    }
}
