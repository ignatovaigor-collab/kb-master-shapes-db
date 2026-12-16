package com.knowledgecoach.kb.assigner.rulematcher;

import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.Alignment;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.BundleComponent;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.ParameterMapping;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.RuleBundle;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Purpose: maps every required parameter of a transfer bundle to a target-owned object through its source anchor.
 * Place: copied from the Studio's RuleParameterMapper; used for bundles of the corpus-fallback path.
 */
final class RuleParameterMapper {

    List<ParameterMapping> map(RuleBundle bundle, List<Alignment> alignments) {
        Map<String, Alignment> byAnchor = new HashMap<>();
        for (Alignment alignment : alignments) byAnchor.put(alignment.sourceAnchorId(), alignment);
        List<ParameterMapping> result = new ArrayList<>();
        int parameterPosition = 0;
        for (BundleComponent component : bundle.components()) {
            if (!("CELL_PARAMETER".equals(component.componentType())
                    || "CONTROL_PARAMETER".equals(component.componentType()))) continue;
            parameterPosition++;
            Alignment alignment = component.sourceAnchorId() == null
                    ? null : byAnchor.get(component.sourceAnchorId());
            boolean mapped = alignment != null && alignment.targetObjectId() != null
                    && !"MISSING".equals(alignment.status());
            String failure = mapped ? null : component.sourceAnchorId() == null
                    ? "Recipe has no source anchor" : "Required target anchor is missing";
            result.add(new ParameterMapping(1, parameterPosition,
                    first(component.parameterRole(), component.parameterDescriptor(), "unspecified"),
                    component.recipePk(), component.sourceAnchorId(),
                    mapped ? alignment.targetObjectId() : null,
                    mapped ? "ANCHOR_TO_TARGET_OBJECT" : "UNMAPPED",
                    mapped ? alignment.score() : 0.0, mapped ? "MAPPED" : "MISSING",
                    failure, MatchSupport.map("componentType", component.componentType(),
                            "recipeKey", component.recipeKey(), "required", component.required())));
        }
        return List.copyOf(result);
    }

    boolean complete(RuleBundle bundle, List<ParameterMapping> mappings) {
        long mapped = mappings.stream().filter(row -> "MAPPED".equals(row.status())).count();
        return bundle.parameterMappingComplete()
                && bundle.requiredParameterCount() == bundle.mappedParameterCount()
                && mapped == bundle.requiredParameterCount();
    }

    private static String first(String... values) {
        for (String value : values) if (value != null && !value.isBlank()) return value;
        return "";
    }
}
