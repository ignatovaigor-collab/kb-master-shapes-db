package com.knowledgecoach.kb.assigner.common.target;

import java.util.List;
import java.util.Map;

/**
 * Purpose: one visible target table with the signatures the matcher compares; ordinals follow visible HTML order.
 * Place: built by {@link TargetDocumentLoader}; supplemental cells and rows come from the HTML twin of a Word table.
 */
public record TargetTable(
        String id, int ordinal, String sourceLayer, int tableDepth,
        String normalizedSignature, String structuralSignature, String schemaSignature,
        String headerSignature, String textSignature, String controlSignature,
        String alternateControlSignature, String optionSetSignature,
        String hierarchySignature, String rowTypeSignature,
        List<TargetRow> rows, Map<String, TargetCell> supplementalCells,
        Map<Integer, String> supplementalRows) {

    /** The cell at 1-based row and column, or null when it does not exist. */
    public TargetCell cell(Integer row, Integer column) {
        if (row == null || column == null || row < 1) return null;
        if (row <= rows.size()) {
            TargetRow targetRow = rows.get(row - 1);
            if (column >= 1 && column <= targetRow.cells().size()) return targetRow.cells().get(column - 1);
        }
        return supplementalCells.get(row + ":" + column);
    }

    /** The object id of the table, a row or a cell, by level TABLE, ROW or anything else for a cell. */
    public String objectId(String level, Integer row, Integer column) {
        if ("TABLE".equals(level)) return id;
        if (row == null || row < 1) return null;
        if ("ROW".equals(level)) {
            return row <= rows.size() ? rows.get(row - 1).id() : supplementalRows.get(row);
        }
        TargetCell targetCell = cell(row, column);
        return targetCell == null ? null : targetCell.id();
    }
}
