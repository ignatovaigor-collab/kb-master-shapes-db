package com.knowledgecoach.kb.assigner.rulematcher;

import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.ControlCheck;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.GateDecision;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.GateResult;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.LineageResolution;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.MatchResult;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.Outcome;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.Route;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.RuleBundle;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.map;

import java.util.ArrayList;
import java.util.List;

/**
 * Purpose: applies the final decision gates to a bundle placement without changing the target.
 * Place: copied from the Studio's InheritanceGateEvaluator; used for bundles of the corpus-fallback path.
 */
final class InheritanceGateEvaluator {

    GateDecision evaluate(String buildStatus, boolean shadowMode, Route route, LineageResolution lineage,
            MatchResult match, RuleBundle bundle, boolean parametersComplete, ControlCheck controls) {
        List<GateResult> gates = new ArrayList<>();
        boolean buildAllowed = "PUBLISHED".equals(buildStatus)
                || shadowMode && "VALIDATING".equals(buildStatus);
        gates.add(gate("REFERENCE_BUILD", buildAllowed,
                buildAllowed ? "Build status is allowed for this run mode"
                        : "Production runs require a PUBLISHED build; shadow runs may use VALIDATING"));
        boolean routeAllowed = !"TITLE_FALLBACK".equals(route.routeType());
        gates.add(gate("FAMILY_ROUTE", routeAllowed,
                routeAllowed ? "Resolved through ref_family_route" : "Only a title fallback route was available"));
        boolean matchAllowed = match.matched() && match.best() != null
                && bundle.sourceShapeId().equals(match.best().candidate().shapeId());
        gates.add(gate("TABLE_MATCH", matchAllowed,
                matchAllowed ? "Best table shape passed score and ambiguity gates"
                        : "Table match is missing, ambiguous, or belongs to another shape"));
        boolean scopeAllowed = !"WITHIN_LINEAGE".equals(bundle.transferScope()) || lineage.confirmed();
        gates.add(gate("TRANSFER_SCOPE", scopeAllowed,
                scopeAllowed ? "Required transfer scope is supported"
                        : "Within-lineage transfer requires authoritative lineage"));
        boolean eligible = bundle.automaticGatePass()
                && "COMPLETE_TRANSFER_ELIGIBLE".equals(bundle.eligibilityClass());
        gates.add(gate("BUNDLE_ELIGIBILITY", eligible,
                bundle.eligibilityClass() + "; automaticGatePass=" + bundle.automaticGatePass()));
        gates.add(gate("PARAMETER_MAPPING", parametersComplete,
                parametersComplete ? "Every required parameter maps to a target-owned object"
                        : "At least one required parameter is missing or ambiguous"));
        gates.add(gate("CONTROL_COMPATIBILITY", controls.compatible(),
                controls.compatible() ? "Every required control is compatible"
                        : "A control proposal requires human review"));
        boolean noConflicts = bundle.conflictCount() == 0;
        gates.add(gate("CONFLICTS", noConflicts,
                noConflicts ? "No bundle conflicts" : bundle.conflictCount() + " conflicting component(s)"));

        Outcome outcome;
        if (!buildAllowed || !routeAllowed) outcome = Outcome.FALLBACK_TO_EXISTING_TIERS;
        else if (!matchAllowed) outcome = "AMBIGUOUS".equals(match.decision())
                ? Outcome.HUMAN_REVIEW : Outcome.FALLBACK_TO_EXISTING_TIERS;
        else if ("REVIEW_ONLY".equals(bundle.eligibilityClass())
                || "CONFLICTING_COMPONENTS".equals(bundle.eligibilityClass())) outcome = Outcome.HUMAN_REVIEW;
        else if ("INCOMPLETE_COMPONENTS".equals(bundle.eligibilityClass())
                || !parametersComplete || !controls.compatible() || !scopeAllowed) outcome = Outcome.ABSTAIN;
        else if (!eligible || !noConflicts) outcome = Outcome.FALLBACK_TO_EXISTING_TIERS;
        else outcome = Outcome.VALIDATED_TRANSFER;

        double confidence = match.best() == null ? 0.0
                : Math.min(match.best().score(), bundle.confidence());
        if (!parametersComplete || !controls.compatible()) confidence = Math.min(confidence, 0.5);
        String rationale = switch (outcome) {
            case VALIDATED_TRANSFER -> "Exact bundle, table, parameter, control, scope, and conflict gates passed.";
            case HUMAN_REVIEW -> "Evidence is relevant but ambiguous, review-only, or conflicting.";
            case ABSTAIN -> "The required mapping is incomplete; no transfer should be attempted.";
            case FALLBACK_TO_EXISTING_TIERS -> "Reference evidence did not satisfy the inheritance gates.";
        };
        return new GateDecision(outcome, confidence, parametersComplete, List.copyOf(gates), rationale,
                map("bundleKey", bundle.bundleKey(), "shapeId", bundle.sourceShapeId(),
                        "scope", bundle.transferScope(), "route", route.family(),
                        "shadowMode", shadowMode, "buildStatus", buildStatus));
    }

    private static GateResult gate(String name, boolean passed, String detail) {
        return new GateResult(name, passed ? "PASS" : "FAIL", passed ? "INFO" : "BLOCKING",
                detail, map("passed", passed));
    }
}
