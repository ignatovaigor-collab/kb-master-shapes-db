package com.knowledgecoach.kb.assigner.rulematcher;

import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.Candidate;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.LineageResolution;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.MAPPER;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.Route;

import com.fasterxml.jackson.databind.JsonNode;
import com.knowledgecoach.kb.assigner.common.target.TargetDocument;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Purpose: lists the candidate table shapes of the selected parent and of the rest of the KB family.
 * Place: copied from the Studio's TableCandidateRetriever; the evaluation holdout lists are not carried over.
 * Contract: the parent path keeps exact-file reuse; the corpus path excludes the target file and the parent.
 */
final class TableCandidateRetriever {

    /** Selected-parent occurrences. Exact-file reuse is intentional on this authorized path. */
    List<Candidate> retrieveDirectParent(Connection kb, String buildId, TargetDocument target,
            LineageResolution lineage) throws Exception {
        if (!lineage.confirmed() || lineage.parentDocumentIds().isEmpty()) return List.of();
        return retrieveCandidates(kb, buildId, target, null, lineage.parentDocumentIds(), List.of(), false, false);
    }

    /** Independent corpus evidence excludes both the exact target file and the selected parent. */
    List<Candidate> retrieveCorpus(Connection kb, String buildId, TargetDocument target, Route route,
            List<Long> excludedParentDocumentIds) throws Exception {
        return retrieveCandidates(kb, buildId, target, route.family(), List.of(),
                List.copyOf(new LinkedHashSet<>(excludedParentDocumentIds)), true, true);
    }

    private List<Candidate> retrieveCandidates(Connection kb, String buildId, TargetDocument target, String family,
            List<Long> includedDocumentIds, List<Long> excludedDocumentIds,
            boolean suppressExactFile, boolean deduplicateByShape) throws Exception {
        Map<String, CandidateChoice> bestByShape = new LinkedHashMap<>();
        try (PreparedStatement statement = kb.prepareStatement("""
                SELECT s.shape_id, s.family, s.source_title, s.normalized_signature,
                       s.structural_signature, s.header_signature, s.control_signature,
                       s.hierarchy_signature, s.occurrence_count,
                       ss.document_id, ss.table_object_pk, d.form_code, d.source_title,
                       ss.raw_source_json,
                       (SELECT o.canonical_id FROM ref_document_object o
                         WHERE o.build_id=ss.build_id AND o.object_pk=ss.table_object_pk),
                       ss.occurrence_position,
                       CASE WHEN EXISTS (
                           SELECT 1 FROM ref_source_artifact a
                           WHERE a.build_id=d.build_id AND a.source_title=d.source_title
                             AND a.document_code=d.form_code AND a.artifact_type='ENRICHED'
                             AND a.sha256=?
                       ) THEN 1 ELSE 0 END AS exact_source_file
                FROM ref_table_shape s
                JOIN ref_table_shape_source ss
                  ON ss.build_id=s.build_id AND ss.shape_id=s.shape_id
                JOIN ref_document d
                  ON d.build_id=ss.build_id AND d.document_id=ss.document_id
                WHERE s.build_id=?
                  AND (? IS NULL OR s.family=?)
                ORDER BY s.shape_id, ss.document_id, ss.occurrence_position""")) {
            statement.setString(1, target.sourceSha256());
            statement.setString(2, buildId);
            statement.setString(3, family);
            statement.setString(4, family);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    long documentId = rows.getLong(10);
                    if (!includedDocumentIds.isEmpty() && !includedDocumentIds.contains(documentId)) continue;
                    if (excludedDocumentIds.contains(documentId)) continue;
                    if (suppressExactFile && target.documentCode().equals(rows.getString(12))
                            && target.sourceTitle().equals(rows.getString(13))) continue;
                    if (suppressExactFile && rows.getInt(17) == 1) continue;
                    JsonNode raw = rows.getString(14) == null ? MAPPER.createObjectNode()
                            : MAPPER.readTree(rows.getString(14));
                    Candidate candidate = new Candidate(
                            rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4),
                            rows.getString(5), rows.getString(6), rows.getString(7), rows.getString(8),
                            rows.getInt(9), rows.getLong(10), rows.getLong(11), rows.getString(15),
                            rows.getInt(16), rows.getString(12),
                            rows.getString(13), text(raw, "textSignature"),
                            text(raw, "optionSetSignature"), text(raw, "rowTypeSignature"));
                    int rank = rank(candidate, target, includedDocumentIds);
                    String key = deduplicateByShape ? candidate.shapeId()
                            : candidate.shapeId() + "|" + candidate.sourceTableObjectPk();
                    CandidateChoice existing = bestByShape.get(key);
                    if (existing == null || rank < existing.rank) {
                        bestByShape.put(key, new CandidateChoice(candidate, rank));
                    }
                }
            }
        }
        return bestByShape.values().stream().sorted(Comparator.comparingInt(CandidateChoice::rank)
                        .thenComparing(row -> row.candidate.shapeId()))
                .map(CandidateChoice::candidate).toList();
    }

    private static int rank(Candidate candidate, TargetDocument target, List<Long> parentDocumentIds) {
        if (parentDocumentIds.contains(candidate.sourceDocumentId())) return 0;
        if (target.documentCode().equals(candidate.sourceFormCode())
                && target.sourceTitle().equals(candidate.sourceDocumentTitle())) return 1;
        if (target.sourceTitle().equals(candidate.sourceDocumentTitle())) return 2;
        return 3;
    }

    private static String text(JsonNode node, String name) {
        JsonNode value = node.get(name);
        return value == null || value.isNull() ? null : value.asText();
    }

    private record CandidateChoice(Candidate candidate, int rank) {}
}
