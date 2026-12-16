package com.knowledgecoach.kb.assigner.rulematcher;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgecoach.kb.assigner.common.target.TargetTable;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Purpose: the records the matcher passes between its steps, and the text and JSON helpers they share.
 * Place: copied from the Studio's InheritanceRuntimeSupport; the target records live in KB_Rules_Common.
 * Contract: records are plain data; the helpers are deterministic and keep the Studio's normalization.
 */
final class MatchSupport {

    static final ObjectMapper MAPPER = new ObjectMapper();

    private MatchSupport() {}

    enum Outcome {
        VALIDATED_TRANSFER,
        HUMAN_REVIEW,
        ABSTAIN,
        FALLBACK_TO_EXISTING_TIERS
    }

    record LineageResolution(
            String status, String lineageId, List<Long> parentDocumentIds,
            List<String> parentFormCodes, Map<String, Object> evidence) {
        boolean confirmed() { return status.startsWith("CONFIRMED"); }
    }

    record Route(
            String family, String routeType, String sourceTitle, String formCode,
            int priority, Map<String, Object> evidence) {}

    record Candidate(
            String shapeId, String family, String sourceTitle,
            String normalizedSignature, String structuralSignature, String headerSignature,
            String controlSignature, String hierarchySignature, int occurrenceCount,
            long sourceDocumentId, long sourceTableObjectPk, String sourceTableCanonicalId,
            int sourceTableOrdinal, String sourceFormCode,
            String sourceDocumentTitle, String textSignature, String optionSetSignature,
            String rowTypeSignature) {}

    record ScoredCandidate(Candidate candidate, double score, Map<String, Double> components) {}

    record MatchResult(
            String decision, ScoredCandidate best, ScoredCandidate second, double margin,
            List<ScoredCandidate> candidates, Map<String, Object> evidence) {
        boolean matched() { return "MATCHED".equals(decision); }
    }

    record Alignment(
            String targetObjectId, String targetObjectType, String sourceAnchorId,
            String method, double score, String status, Map<String, Object> evidence) {}

    record BundleComponent(
            long componentPk, long recipePk, String componentType, String parameterDescriptor,
            int position, boolean required, String recipeType, String sourceAnchorId,
            String parameterRole, String controlSignature, String recipeKey,
            String evidenceJson) {}

    record RuleBundle(
            long bundlePk, String bundleKey, String ruleId, String ruleName,
            String sourceShapeId, long parameterRecipePk, int supportCount,
            int distinctDocumentCount, int distinctFormCount, int distinctTitleCount,
            int requiredParameterCount, int mappedParameterCount,
            int requiredControlCount, int mappedControlCount, int componentCount,
            boolean parameterMappingComplete, int conflictCount, String transferScope,
            String eligibilityClass, double confidence, boolean automaticGatePass,
            String rationale, String gateEvidenceJson, List<BundleComponent> components) {}

    record ParameterMapping(
            int groupPosition, int parameterPosition, String parameterRole,
            long recipePk, String sourceAnchorId, String targetObjectId,
            String method, double score, String status, String failureReason,
            Map<String, Object> evidence) {}

    record DirectParameter(
            long parameterPk, long sourceGroupPk, int groupPosition,
            int parameterPosition, int repetitionIndex,
            String parameterRole, boolean nullable, String resolutionStatus,
            String inputValueJson, String referencedLandlordUri, String referencedOriginalObjectId,
            Long referencedObjectPk, Long referencedDocumentId, String referencedFormUri,
            Long sourceObjectDocumentId, String sourceObjectCanonicalId, String sourceObjectType,
            String sourceObjectLayer, Integer sourceObjectSequence, Integer sourceTableOrdinal,
            Integer sourceRowOrdinal, Integer sourceCellOrdinal, String sourceObjectText,
            String expectedControlSignature) {}

    record DirectParameterGroup(
            long sourceGroupPk, int groupPosition, String groupName, String typeHint,
            Boolean canRepeat, Integer minimumOccurrences) {}

    record DirectRuleInstance(
            long ruleInstancePk, long parentDocumentId, String sourceRuleInstanceId,
            String ruleId, String ruleName, String categoryId, String provenance,
            Long primaryTableObjectPk, Integer primaryTableOrdinal,
            List<DirectParameterGroup> parameterGroups, List<DirectParameter> parameters) {}

    record DirectParameterMapping(
            long sourceParameterPk, long sourceGroupPk, Long sourceObjectPk, int groupPosition,
            int parameterPosition, int repetitionIndex, String parameterRole,
            String targetObjectId, String targetLandlordUri, String targetValueJson,
            String method, double score, String status, String failureReason,
            Map<String, Object> evidence) {
        boolean complete() {
            return Set.of("MAPPED", "MAPPED_CONTROL_CREATION_REQUIRED",
                    "PRESERVED_VALUE", "PRESERVED_NULL",
                    "PRESERVED_DOCUMENT_REFERENCE", "MAPPED_EXTERNAL_REFERENCE").contains(status);
        }
    }

    record CorpusCorroboration(
            String status, String selectedParentShapeId, String corpusShapeId,
            Double corpusScore, Double corpusMargin, Map<String, Object> evidence) {}

    record ControlCheck(
            boolean compatible, int requiredCount, int mappedCount,
            List<ControlProposal> proposals, Map<String, Object> evidence) {}

    record ControlProposal(
            String targetObjectId, String proposedControlType, List<String> options,
            String compatibilityStatus, String decision, String rationale,
            Map<String, Object> evidence) {}

    record GateDecision(
            Outcome outcome, double confidence, boolean completeParameterMapping,
            List<GateResult> gates, String rationale, Map<String, Object> evidence) {}

    record GateResult(
            String name, String status, String severity, String detail,
            Map<String, Object> evidence) {}

    record DirectTableWork(
            TargetTable target, MatchResult parentMatch, MatchResult corpusMatch,
            MatchResult selected, String method, CorpusCorroboration corroboration,
            long matchPk) {}

    record DirectDecision(
            Outcome outcome, double confidence, boolean complete,
            List<GateResult> gates, String rationale,
            DirectRuleEligibilityEvaluator.Evidence eligibility) {}

    static String normalize(String value) {
        return value == null ? "" : value.replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
    }

    static String sha256Text(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return hex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) result.append(String.format("%02x", value));
        return result.toString();
    }

    static Set<String> tokens(String value) {
        Set<String> result = new LinkedHashSet<>();
        for (String token : normalize(value).split("[^a-z0-9]+")) {
            if (!token.isBlank()) result.add(token);
        }
        return result;
    }

    static double jaccard(String left, String right) {
        Set<String> a = tokens(left);
        Set<String> b = tokens(right);
        if (a.isEmpty() && b.isEmpty()) return 1.0;
        if (a.isEmpty() || b.isEmpty()) return 0.0;
        Set<String> intersection = new LinkedHashSet<>(a);
        intersection.retainAll(b);
        Set<String> union = new LinkedHashSet<>(a);
        union.addAll(b);
        return (double) intersection.size() / union.size();
    }

    static String json(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    static Map<String, Object> map(Object... pairs) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2) {
            result.put(String.valueOf(pairs[index]), pairs[index + 1]);
        }
        return result;
    }
}
