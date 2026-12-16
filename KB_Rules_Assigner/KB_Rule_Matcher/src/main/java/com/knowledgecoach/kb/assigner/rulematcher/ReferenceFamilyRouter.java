package com.knowledgecoach.kb.assigner.rulematcher;

import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.Route;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.map;

import com.knowledgecoach.kb.assigner.common.target.TargetDocument;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Purpose: routes a target form to a KB family through the build's routing registry (ref_family_route).
 * Place: copied from the Studio's ReferenceFamilyRouter; falls back to the target's title when no route exists.
 */
final class ReferenceFamilyRouter {

    Route route(Connection kb, String buildId, TargetDocument target) throws Exception {
        try (PreparedStatement statement = kb.prepareStatement("""
                SELECT family, route_type, source_title, form_code, priority, evidence_json
                FROM ref_family_route
                WHERE build_id=?
                  AND (source_title=? OR source_title IS NULL)
                  AND ? LIKE form_prefix || '%'
                  AND (form_code=? OR form_code IS NULL)
                ORDER BY CASE WHEN form_code=? THEN 0 ELSE 1 END,
                         CASE WHEN source_title=? THEN 0 ELSE 1 END,
                         priority DESC, route_pk
                LIMIT 1""")) {
            statement.setString(1, buildId);
            statement.setString(2, target.sourceTitle());
            statement.setString(3, target.documentCode());
            statement.setString(4, target.documentCode());
            statement.setString(5, target.documentCode());
            statement.setString(6, target.sourceTitle());
            try (ResultSet row = statement.executeQuery()) {
                if (row.next()) {
                    Map<String, Object> evidence = new LinkedHashMap<>();
                    evidence.put("source", "ref_family_route");
                    evidence.put("storedEvidence", row.getString(6));
                    return new Route(row.getString(1), row.getString(2), row.getString(3),
                            row.getString(4), row.getInt(5), evidence);
                }
            }
        }
        Map<String, Object> evidence = map(
                "source", "deterministic title fallback",
                "reason", "No matching exact-form or prefix route exists",
                "targetTitle", target.sourceTitle(),
                "targetFormCode", target.documentCode());
        return new Route(target.sourceTitle(), "TITLE_FALLBACK", target.sourceTitle(),
                target.documentCode(), 0, evidence);
    }
}
