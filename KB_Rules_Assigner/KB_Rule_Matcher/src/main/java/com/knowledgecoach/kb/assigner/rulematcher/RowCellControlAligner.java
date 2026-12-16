package com.knowledgecoach.kb.assigner.rulematcher;

import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.Alignment;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.MatchResult;

import com.knowledgecoach.kb.assigner.common.target.TargetCell;
import com.knowledgecoach.kb.assigner.common.target.TargetTable;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Purpose: aligns the anchors of a matched KB shape with target-owned rows and cells by coordinate.
 * Place: copied from the Studio's RowCellControlAligner; it never reuses a historical CMS identifier.
 */
final class RowCellControlAligner {

    List<Alignment> align(Connection kb, String buildId, TargetTable target, MatchResult match) throws Exception {
        if (match.best() == null) return List.of();
        List<Alignment> result = new ArrayList<>();
        try (PreparedStatement statement = kb.prepareStatement("""
                SELECT anchor_id, row_role, column_role, table_row_ordinal, table_cell_ordinal,
                       control_signature, neighborhood_signature, hierarchy_signature
                FROM ref_cell_anchor
                WHERE build_id=? AND shape_id=?
                ORDER BY CASE WHEN table_row_ordinal IS NULL THEN 0 ELSE table_row_ordinal END,
                         CASE WHEN table_cell_ordinal IS NULL THEN 0 ELSE table_cell_ordinal END,
                         anchor_id""")) {
            statement.setString(1, buildId);
            statement.setString(2, match.best().candidate().shapeId());
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    Integer row = nullableInt(rows, 4);
                    Integer cell = nullableInt(rows, 5);
                    String level = cell != null ? "CELL" : row != null ? "ROW" : "TABLE";
                    String targetId = target.objectId(level, row, cell);
                    String status = targetId == null ? "MISSING" : "ALIGNED";
                    double score = targetId == null ? 0.0 : match.best().score();
                    if (targetId != null && cell != null) {
                        TargetCell targetCell = target.cell(row, cell);
                        String requiredControl = rows.getString(6);
                        if (requiredControl != null && !requiredControl.isBlank()
                                && !requiredControl.equals(targetCell.controlSignature())) {
                            status = "CONTROL_CONFLICT";
                            score = Math.min(score, 0.5);
                        }
                    }
                    Map<String, Object> evidence = new LinkedHashMap<>();
                    evidence.put("level", level);
                    evidence.put("rowOrdinal", row);
                    evidence.put("cellOrdinal", cell);
                    evidence.put("rowRole", rows.getString(2));
                    evidence.put("columnRole", rows.getString(3));
                    evidence.put("referenceControlSignature", rows.getString(6));
                    evidence.put("referenceNeighborhood", rows.getString(7));
                    evidence.put("referenceHierarchy", rows.getString(8));
                    result.add(new Alignment(targetId, level, rows.getString(1),
                            "SHAPE_COORDINATE", score, status, evidence));
                }
            }
        }
        return List.copyOf(result);
    }

    private static Integer nullableInt(ResultSet rows, int index) throws Exception {
        int value = rows.getInt(index);
        return rows.wasNull() ? null : value;
    }
}
