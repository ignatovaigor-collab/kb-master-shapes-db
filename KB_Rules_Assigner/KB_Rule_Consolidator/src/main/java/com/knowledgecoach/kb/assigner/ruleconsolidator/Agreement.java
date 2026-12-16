package com.knowledgecoach.kb.assigner.ruleconsolidator;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.HashMap;
import java.util.Map;

/**
 * Purpose: compares a model decision with where the deterministic engine put the same item: AGREE or DISAGREE.
 * Place: the Studio's JudgementService.agreement; it is only a review signal, it never changes what is applied.
 * Contract: AGREE needs every placement of the model at the engine's cell under the same key; no placement is LLM_ONLY.
 * Verification: AgreementTest.
 */
public final class Agreement {

    public static final String AGREE = "AGREE";
    public static final String DISAGREE = "DISAGREE";
    public static final String LLM_ONLY = "LLM_ONLY";
    public static final String ENGINE_ONLY = "ENGINE_ONLY";
    public static final String NONE = "NONE";

    private Agreement() {}

    public static String of(String verdict, JsonNode modelPlacements, JsonNode engine) {
        if (!"ASSIGN".equals(verdict)) return engine.size() > 0 ? ENGINE_ONLY : NONE;
        if (engine.size() == 0) return LLM_ONLY;
        Map<String, JsonNode> byKey = new HashMap<>();
        for (JsonNode e : engine) byKey.put(e.path("key").asText(), e);
        for (JsonNode p : modelPlacements) {
            JsonNode e = byKey.get(p.path("key").asText());
            if (e == null || !same(e, p, "T") || !same(e, p, "R") || !same(e, p, "C")) return DISAGREE;
        }
        return AGREE;
    }

    /** A missing number and a null are the same: a row has no cell, a table has no row. */
    private static boolean same(JsonNode a, JsonNode b, String field) {
        JsonNode x = a.path(field), y = b.path(field);
        boolean xNull = x.isNull() || x.isMissingNode(), yNull = y.isNull() || y.isMissingNode();
        return xNull || yNull ? xNull && yNull : x.asInt() == y.asInt();
    }
}
