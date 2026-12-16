package com.knowledgecoach.kb.assigner.rulematcher;

import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.DirectParameter;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.DirectParameterMapping;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.DirectRuleInstance;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.MAPPER;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.jaccard;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.normalize;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.common.target.TargetCell;
import com.knowledgecoach.kb.assigner.common.target.TargetDocument;
import com.knowledgecoach.kb.assigner.common.target.TargetObject;
import com.knowledgecoach.kb.assigner.common.target.TargetRow;
import com.knowledgecoach.kb.assigner.common.target.TargetTable;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Purpose: maps the ordered parameters of a parent rule to target-owned objects or to preserved values.
 * Place: copied from the Studio's DirectLineageParameterMapper; control-bound parameters get a context check.
 * Verification: DirectLineageParameterMapperTest.
 */
final class DirectLineageParameterMapper {

    List<DirectParameterMapping> map(TargetDocument target, DirectRuleInstance rule,
            DocumentAlignmentPlanner.Plan alignmentPlan) {
        Map<Integer, DocumentAlignmentPlanner.TableAlignment> alignments =
                alignmentPlan == null ? Map.of() : alignmentPlan.byParentOrdinal();
        List<DirectParameterMapping> result = new ArrayList<>();
        for (DirectParameter parameter : rule.parameters()) {
            result.add(mapOne(target, rule, parameter, alignments));
        }
        return List.copyOf(result);
    }

    boolean complete(List<DirectParameterMapping> mappings) {
        return mappings.stream().allMatch(DirectParameterMapping::complete);
    }

    private DirectParameterMapping mapOne(TargetDocument target, DirectRuleInstance rule, DirectParameter parameter,
            Map<Integer, DocumentAlignmentPlanner.TableAlignment> alignments) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("parentDocumentId", rule.parentDocumentId());
        evidence.put("sourceRuleInstancePk", rule.ruleInstancePk());
        evidence.put("sourceCanonicalId", parameter.sourceObjectCanonicalId());
        evidence.put("sourceObjectType", parameter.sourceObjectType());
        evidence.put("sourceTableOrdinal", parameter.sourceTableOrdinal());
        evidence.put("sourceRowOrdinal", parameter.sourceRowOrdinal());
        evidence.put("sourceCellOrdinal", parameter.sourceCellOrdinal());
        evidence.put("repetitionIndex", parameter.repetitionIndex());

        String resolution = parameter.resolutionStatus();
        if ("NOT_REFERENCE".equals(resolution)) {
            return value(parameter, null, null, parameter.inputValueJson(), "PRESERVE_VALUE",
                    1.0, "PRESERVED_VALUE", null, evidence);
        }
        if ("RESOLVED_DOCUMENT".equals(resolution)) {
            boolean present = parameter.referencedDocumentId() != null
                    || parameter.referencedFormUri() != null || parameter.referencedLandlordUri() != null;
            return value(parameter, null, parameter.referencedLandlordUri(), parameter.inputValueJson(),
                    "PRESERVE_DOCUMENT_REFERENCE", present ? 1.0 : 0.0,
                    present ? "PRESERVED_DOCUMENT_REFERENCE" : "MISSING",
                    present ? null : "Resolved document parameter has no document identity", evidence);
        }
        if (parameter.referencedObjectPk() == null) {
            if (parameter.nullable()) return value(parameter, null, null, parameter.inputValueJson(),
                    "PRESERVE_NULL", 1.0, "PRESERVED_NULL", null, evidence);
            return value(parameter, null, null, parameter.inputValueJson(), "UNMAPPED",
                    0.0, "MISSING", "Required parameter has no referenced object", evidence);
        }

        if (parameter.sourceObjectDocumentId() != null
                && parameter.sourceObjectDocumentId() != rule.parentDocumentId()) {
            boolean present = parameter.referencedOriginalObjectId() != null
                    && parameter.referencedLandlordUri() != null;
            return value(parameter, present ? parameter.referencedOriginalObjectId() : null,
                    parameter.referencedLandlordUri(), parameter.inputValueJson(),
                    "PRESERVE_EXTERNAL_REFERENCE", present ? 1.0 : 0.0,
                    present ? "MAPPED_EXTERNAL_REFERENCE" : "MISSING",
                    present ? null : "External object reference lacks landlord or object ID", evidence);
        }

        DocumentAlignmentPlanner.TableAlignment tableAlignment = parameter.sourceTableOrdinal() == null
                ? null : alignments.get(parameter.sourceTableOrdinal());
        String targetObjectId = mapParentObject(target, parameter, tableAlignment);
        String mappingMethod = tableAlignment == null ? "DIRECT_PARENT_OBJECT"
                : "SEMANTIC_SEQUENCE_ALIGNMENT";
        double mappingScore = tableAlignment == null ? 1.0
                : tableAlignment.objects().score(parameter.sourceRowOrdinal(), parameter.sourceCellOrdinal());
        if (tableAlignment != null) {
            evidence.put("alignmentMethod", "GLOBAL_TABLE_AND_SEMANTIC_OBJECT_ALIGNMENT");
            evidence.put("alignmentScore", mappingScore);
            evidence.put("targetTableOrdinal", tableAlignment.target().ordinal());
        }
        String expectedControl = parameter.expectedControlSignature();
        if (expectedControl != null && !expectedControl.isBlank()) {
            evidence.put("expectedControlSignature", expectedControl);
            TargetCell directCell = targetCell(target, targetObjectId);
            String directControl = directCell == null ? null : directCell.controlSignature();
            String sourceContext = semanticText(parameter.sourceObjectText());
            String directContext = semanticContext(target, targetObjectId);
            double contextSimilarity = sourceContext.isBlank() || directContext.isBlank()
                    ? 0.0 : jaccard(sourceContext, directContext);
            boolean directContextCompatible = sourceContext.isBlank()
                    || contextSimilarity >= 0.85;
            boolean directControlCompatible = expectedControl.equals(directControl)
                    && directContextCompatible;
            evidence.put("directCandidateObjectId", targetObjectId);
            evidence.put("directCandidateControlSignature", directControl);
            evidence.put("sourceSemanticContext", sourceContext);
            evidence.put("directCandidateSemanticContext", directContext);
            evidence.put("directCandidateContextSimilarity", contextSimilarity);
            evidence.put("directCandidateContextCompatible", directContextCompatible);
            evidence.put("directCandidateControlCompatible", directControlCompatible);
            // A type-compatible exact ID is not enough: CMS IDs can be reused at another position in a sibling title.
            if (!directControlCompatible) {
                ControlCellMatch controlMatch = matchControlCell(target, parameter);
                evidence.put("controlFallback", controlMatch.evidence());
                if (controlMatch.targetObjectId() != null) {
                    targetObjectId = controlMatch.targetObjectId();
                    mappingMethod = "CONTROL_SIGNATURE_NEAREST_SEQUENCE";
                    mappingScore = controlMatch.score();
                }
            }
        }
        if (targetObjectId == null) {
            return value(parameter, null, null, parameter.inputValueJson(), "UNMAPPED",
                    0.0, "MISSING", "Parent object could not be aligned to a target-owned object", evidence);
        }
        if (parameter.expectedControlSignature() != null
                && !parameter.expectedControlSignature().isBlank()) {
            TargetCell targetCell = targetCell(target, targetObjectId);
            String actual = targetCell == null ? null : targetCell.controlSignature();
            evidence.put("expectedControlSignature", parameter.expectedControlSignature());
            evidence.put("actualControlSignature", actual);
            if (!parameter.expectedControlSignature().equals(actual)) {
                if (actual == null || actual.isBlank() || "none".equals(actual)) {
                    evidence.put("controlAction", "CREATE_FROM_PARENT_AFTER_CELL_MATCH");
                    return value(parameter, targetObjectId, target.landlordUri(),
                            parameter.inputValueJson(), mappingMethod, mappingScore,
                            "MAPPED_CONTROL_CREATION_REQUIRED", null, evidence);
                }
                return value(parameter, targetObjectId, target.landlordUri(),
                        parameter.inputValueJson(), mappingMethod, 0.5,
                        "CONTROL_CONFLICT", "Target control differs from the selected parent", evidence);
            }
        }
        evidence.put("targetOwnership", "TARGET_DOCUMENT");
        return value(parameter, targetObjectId, target.landlordUri(), parameter.inputValueJson(),
                mappingMethod, mappingScore, "MAPPED", null, evidence);
    }

    private static String mapParentObject(TargetDocument target, DirectParameter parameter,
            DocumentAlignmentPlanner.TableAlignment tableAlignment) {
        if (parameter.sourceTableOrdinal() != null) {
            if (tableAlignment == null) return null;
            String mapped = tableAlignment.objects().targetObjectId(parameter.sourceObjectType(),
                    parameter.sourceRowOrdinal(), parameter.sourceCellOrdinal());
            if (mapped != null) return mapped;
            // Coordinates are a safe fallback only when the complete table structure is invariant.
            if (tableAlignment.match().best() != null
                    && tableAlignment.target().structuralSignature().equals(
                    tableAlignment.match().best().candidate().structuralSignature()))
                return tableAlignment.target().objectId(parameter.sourceCellOrdinal() != null ? "CELL"
                                : parameter.sourceRowOrdinal() != null ? "ROW" : "TABLE",
                        parameter.sourceRowOrdinal(), parameter.sourceCellOrdinal());
            return null;
        }
        TargetObject exact = target.objectById(parameter.sourceObjectCanonicalId());
        if (exact != null && sameObjectType(parameter.sourceObjectType(), exact.objectType())) {
            return exact.id();
        }
        if (parameter.sourceObjectType() != null && parameter.sourceObjectSequence() != null) {
            TargetObject structural = target.structuralObject(parameter.sourceObjectType(),
                    parameter.sourceObjectSequence(), normalize(parameter.sourceObjectText()));
            if (structural != null) return structural.id();
        }
        return null;
    }

    private static ControlCellMatch matchControlCell(TargetDocument target, DirectParameter parameter) {
        Map<String, TargetCell> unique = new LinkedHashMap<>();
        for (TargetTable table : target.tables()) {
            for (TargetRow row : table.rows()) {
                for (TargetCell cell : row.cells()) unique.putIfAbsent(cell.id(), cell);
            }
            for (TargetCell cell : table.supplementalCells().values()) {
                unique.putIfAbsent(cell.id(), cell);
            }
        }
        int sourceSequence = parameter.sourceObjectSequence() == null
                ? Integer.MAX_VALUE : parameter.sourceObjectSequence();
        List<CellDistance> allCandidates = unique.values().stream()
                .filter(cell -> parameter.expectedControlSignature().equals(cell.controlSignature()))
                .map(cell -> new CellDistance(cell, sequence(cell.id()),
                        sourceSequence == Integer.MAX_VALUE ? Integer.MAX_VALUE
                                : Math.abs(sequence(cell.id()) - sourceSequence)))
                .filter(row -> row.sequence() >= 0)
                .sorted(Comparator.comparingInt(CellDistance::distance)
                        .thenComparingInt(CellDistance::sequence)
                        .thenComparing(row -> row.cell().id()))
                .toList();
        String sourceNamespace = namespace(parameter.sourceObjectCanonicalId());
        List<CellDistance> sameNamespace = sourceNamespace == null ? List.of()
                : allCandidates.stream()
                .filter(row -> sourceNamespace.equals(namespace(row.cell().id())))
                .toList();
        // The target model exposes both canonical cell aliases (cell_*) and raw HTML objects (html_*).
        List<CellDistance> namespaceCandidates = sameNamespace.isEmpty() ? allCandidates : sameNamespace;
        String sourceContext = semanticText(parameter.sourceObjectText());
        List<CellDistance> contextCandidates = sourceContext.isBlank() ? List.of()
                : namespaceCandidates.stream()
                .filter(row -> semanticContextCompatible(sourceContext,
                        semanticContext(target, row.cell().id())))
                .toList();
        // Repeated text inputs cannot be aligned by control type and sequence alone; the preceding text anchors them.
        List<CellDistance> candidates = contextCandidates.isEmpty()
                ? namespaceCandidates : contextCandidates;
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("expectedControlSignature", parameter.expectedControlSignature());
        evidence.put("sourceSequence", parameter.sourceObjectSequence());
        evidence.put("sourceNamespace", sourceNamespace);
        evidence.put("sourceSemanticContext", sourceContext);
        evidence.put("allCandidateCount", allCandidates.size());
        evidence.put("sameNamespaceCandidateCount", sameNamespace.size());
        evidence.put("semanticContextCandidateCount", contextCandidates.size());
        evidence.put("candidateCount", candidates.size());
        evidence.put("candidateIds", candidates.stream().limit(5)
                .map(row -> row.cell().id() + "@" + row.distance()).toList());
        if (candidates.isEmpty()) return new ControlCellMatch(null, 0.0, evidence);
        CellDistance best = candidates.get(0);
        int secondDistance = candidates.size() < 2 ? Integer.MAX_VALUE : candidates.get(1).distance();
        boolean withinWindow = best.distance() <= 32;
        boolean unambiguous = secondDistance == Integer.MAX_VALUE
                || secondDistance - best.distance() >= 2;
        evidence.put("bestDistance", best.distance());
        evidence.put("secondBestDistance", secondDistance == Integer.MAX_VALUE ? null : secondDistance);
        evidence.put("withinWindow", withinWindow);
        evidence.put("unambiguous", unambiguous);
        if (!withinWindow || !unambiguous) return new ControlCellMatch(null, 0.0, evidence);
        double score = Math.max(0.75, 1.0 - best.distance() / 100.0);
        return new ControlCellMatch(best.cell().id(), score, evidence);
    }

    private static boolean sameObjectType(String source, String target) {
        if (source == null || target == null) return false;
        return source.equals(target)
                || (isCellType(source) && isCellType(target))
                || (isRowType(source) && isRowType(target));
    }

    private static boolean isCellType(String value) {
        return "table_cell".equals(value) || "tablecell".equals(value)
                || "html:td".equals(value) || "html:th".equals(value);
    }

    private static boolean isRowType(String value) {
        return "table_row".equals(value) || "tablerow".equals(value)
                || "html:tr".equals(value);
    }

    private static int sequence(String id) {
        if (id == null) return -1;
        int underscore = id.lastIndexOf('_');
        if (underscore < 0 || underscore == id.length() - 1) return -1;
        try { return Integer.parseInt(id.substring(underscore + 1)); }
        catch (NumberFormatException ignored) { return -1; }
    }

    private static String semanticContext(TargetDocument target, String objectId) {
        if (objectId == null) return "";
        for (TargetTable table : target.tables()) {
            for (int rowIndex = 0; rowIndex < table.rows().size(); rowIndex++) {
                TargetRow row = table.rows().get(rowIndex);
                for (int cellIndex = 0; cellIndex < row.cells().size(); cellIndex++) {
                    TargetCell cell = row.cells().get(cellIndex);
                    if (!objectId.equals(cell.id())) continue;
                    String current = semanticText(cell.text());
                    if (!current.isBlank()) return current;
                    for (int index = cellIndex - 1; index >= 0; index--) {
                        String previous = semanticText(row.cells().get(index).text());
                        if (!previous.isBlank()) return previous;
                    }
                    for (int priorRow = rowIndex - 1; priorRow >= 0; priorRow--) {
                        List<TargetCell> cells = table.rows().get(priorRow).cells();
                        for (int index = cells.size() - 1; index >= 0; index--) {
                            String previous = semanticText(cells.get(index).text());
                            if (!previous.isBlank()) return previous;
                        }
                    }
                    return "";
                }
            }
        }
        TargetObject object = target.objectById(objectId);
        return object == null ? "" : semanticText(object.normalizedText());
    }

    private static String semanticText(String value) {
        String text = normalize(value == null ? "" : value.replace('\u00a0', ' '));
        if (text.isBlank() || text.startsWith("<!doctype") || text.startsWith("[[")
                || text.startsWith("{") || text.equals("html") || text.equals("head")
                || text.equals("body")) return "";
        return text;
    }

    private static boolean semanticContextCompatible(String source, String target) {
        return !source.isBlank() && !target.isBlank() && jaccard(source, target) >= 0.85;
    }

    private static String namespace(String id) {
        if (id == null) return null;
        int underscore = id.lastIndexOf('_');
        return underscore <= 0 ? null : id.substring(0, underscore);
    }

    private static TargetCell targetCell(TargetDocument target, String id) {
        for (TargetTable table : target.tables()) {
            for (TargetRow row : table.rows()) {
                for (TargetCell cell : row.cells()) if (cell.id().equals(id)) return cell;
            }
            for (TargetCell cell : table.supplementalCells().values()) {
                if (cell.id().equals(id)) return cell;
            }
        }
        return null;
    }

    private static DirectParameterMapping value(DirectParameter source, String targetObjectId, String landlord,
            String targetValue, String method, double score, String status, String failure,
            Map<String, Object> evidence) {
        return new DirectParameterMapping(source.parameterPk(), source.sourceGroupPk(), source.referencedObjectPk(),
                source.groupPosition(), source.parameterPosition(), source.repetitionIndex(),
                source.parameterRole(), targetObjectId, landlord,
                rewriteTargetValue(targetValue, targetObjectId, landlord), method, score,
                status, failure, new LinkedHashMap<>(evidence));
    }

    private static String rewriteTargetValue(String sourceJson, String targetObjectId, String landlord) {
        if (sourceJson == null || sourceJson.isBlank()) return sourceJson;
        try {
            var parsed = MAPPER.readTree(sourceJson);
            if (!(parsed instanceof ObjectNode object)) return sourceJson;
            ObjectNode rewritten = object.deepCopy();
            if (targetObjectId != null) rewritten.put("objectId", targetObjectId);
            if (landlord != null) rewritten.put("landlord", landlord);
            return MAPPER.writeValueAsString(rewritten);
        } catch (Exception ignored) {
            return sourceJson;
        }
    }

    private record CellDistance(TargetCell cell, int sequence, int distance) {}
    private record ControlCellMatch(String targetObjectId, double score, Map<String, Object> evidence) {}
}
