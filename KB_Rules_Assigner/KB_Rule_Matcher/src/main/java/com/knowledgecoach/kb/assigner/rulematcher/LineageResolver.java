package com.knowledgecoach.kb.assigner.rulematcher;

import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.LineageResolution;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Purpose: confirms that the parent document named in the parent decision exists in the KB build.
 * Place: from the Studio's LineageResolver, reduced to the exact-document-id path the Studio always used.
 * Contract: it never infers a parent from names; an unknown id gives UNRESOLVED_PARENT.
 */
final class LineageResolver {

    LineageResolution resolve(Connection kb, String buildId, String targetCode, long parentDocumentId)
            throws Exception {
        List<Long> parents = new ArrayList<>();
        List<String> forms = new ArrayList<>();
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("requestedParentDocumentId", parentDocumentId);
        evidence.put("targetFormCode", targetCode);
        evidence.put("inferenceAllowed", false);
        try (PreparedStatement statement = kb.prepareStatement("""
                SELECT document_id, form_code, source_title
                FROM ref_document
                WHERE build_id=? AND document_id=?""")) {
            statement.setString(1, buildId);
            statement.setLong(2, parentDocumentId);
            try (ResultSet rows = statement.executeQuery()) {
                if (rows.next()) {
                    parents.add(rows.getLong(1));
                    forms.add(rows.getString(2));
                    evidence.put("resolvedParentTitle", rows.getString(3));
                }
            }
        }
        evidence.put("matchedParentCount", parents.size());
        return new LineageResolution(parents.size() == 1 ? "CONFIRMED_EXACT_PARENT" : "UNRESOLVED_PARENT",
                null, List.copyOf(parents), List.copyOf(forms), evidence);
    }
}
