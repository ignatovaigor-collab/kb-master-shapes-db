package com.knowledgecoach.kb.assigner.rulematcher;

import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.Alignment;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.BundleComponent;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.ControlCheck;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.ControlProposal;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.RuleBundle;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.map;

import com.knowledgecoach.kb.assigner.common.target.TargetCell;
import com.knowledgecoach.kb.assigner.common.target.TargetRow;
import com.knowledgecoach.kb.assigner.common.target.TargetTable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Purpose: checks the controls a bundle needs and proposes the missing ones for review; it creates none.
 * Place: copied from the Studio's ControlCompatibilityEvaluator; used for bundles of the corpus-fallback path.
 */
final class ControlCompatibilityEvaluator {

    ControlCheck evaluate(TargetTable target, RuleBundle bundle, List<Alignment> alignments) {
        Map<String, Alignment> byAnchor = new HashMap<>();
        for (Alignment alignment : alignments) byAnchor.put(alignment.sourceAnchorId(), alignment);
        Map<String, TargetCell> cells = new HashMap<>();
        for (TargetRow row : target.rows()) for (TargetCell cell : row.cells()) cells.put(cell.id(), cell);
        for (TargetCell cell : target.supplementalCells().values()) cells.put(cell.id(), cell);
        int required = 0;
        int mapped = 0;
        List<ControlProposal> proposals = new ArrayList<>();
        for (BundleComponent component : bundle.components()) {
            if (!"CONTROL_PARAMETER".equals(component.componentType())) continue;
            required++;
            Alignment alignment = byAnchor.get(component.sourceAnchorId());
            TargetCell cell = alignment == null ? null : cells.get(alignment.targetObjectId());
            String expected = component.controlSignature();
            boolean compatible = cell != null && expected != null && expected.equals(cell.controlSignature());
            if (compatible) {
                mapped++;
            } else {
                String targetId = alignment == null || alignment.targetObjectId() == null
                        ? target.id() : alignment.targetObjectId();
                String type = expected == null || expected.isBlank() ? "unknown"
                        : expected.substring(0, expected.indexOf(':') < 0 ? expected.length() : expected.indexOf(':'));
                proposals.add(new ControlProposal(targetId, type, List.of(),
                        cell == null ? "MISSING" : "INCOMPATIBLE", "HUMAN_REVIEW",
                        "A required KB control is absent or has a different type/options; no control was created.",
                        map("sourceAnchorId", component.sourceAnchorId(),
                                "expectedSignature", expected,
                                "actualSignature", cell == null ? null : cell.controlSignature(),
                                "recipeKey", component.recipeKey())));
            }
        }
        boolean compatible = required == mapped && required == bundle.requiredControlCount()
                && bundle.requiredControlCount() == bundle.mappedControlCount();
        return new ControlCheck(compatible, required, mapped, List.copyOf(proposals),
                map("bundleRequiredControls", bundle.requiredControlCount(),
                        "bundleMappedControls", bundle.mappedControlCount(),
                        "runtimeRequiredControls", required,
                        "runtimeMappedControls", mapped));
    }
}
