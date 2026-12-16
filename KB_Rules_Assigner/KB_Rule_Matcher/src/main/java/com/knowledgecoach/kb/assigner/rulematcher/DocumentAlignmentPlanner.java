package com.knowledgecoach.kb.assigner.rulematcher;

import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.Candidate;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.MatchResult;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.ScoredCandidate;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.jaccard;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.map;
import static com.knowledgecoach.kb.assigner.rulematcher.MatchSupport.normalize;

import com.knowledgecoach.kb.assigner.common.target.TargetCell;
import com.knowledgecoach.kb.assigner.common.target.TargetDocument;
import com.knowledgecoach.kb.assigner.common.target.TargetRow;
import com.knowledgecoach.kb.assigner.common.target.TargetTable;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Purpose: aligns every table, row and cell of a target to one KB document in order, each KB item used once.
 * Place: copied from the Studio's DocumentAlignmentPlanner; visible text and structure decide, not coordinates.
 * Verification: DocumentAlignmentPlannerTest.
 */
final class DocumentAlignmentPlanner {
    private static final double TABLE_FLOOR = 0.45;
    private static final double ROW_FLOOR = 0.38;
    private static final double CELL_FLOOR = 0.34;
    private static final double GAP = -0.06;

    Plan plan(Connection kb, String buildId, TargetDocument target,
            List<Candidate> inputCandidates, TableMatcher matcher,
            double minimumScore, double minimumMargin, int maximumCandidates) throws Exception {
        List<Candidate> parents = uniqueParentTables(inputCandidates);
        double[][] scores = new double[target.tables().size()][parents.size()];
        ScoredCandidate[][] pairs = new ScoredCandidate[target.tables().size()][parents.size()];
        for (int ti = 0; ti < target.tables().size(); ti++) {
            for (int pi = 0; pi < parents.size(); pi++) {
                pairs[ti][pi] = matcher.scoreCandidate(target.tables().get(ti), parents.get(pi));
                scores[ti][pi] = pairs[ti][pi].score();
            }
        }
        Map<Integer, Integer> selected = monotone(scores, TABLE_FLOOR);
        List<TableAlignment> alignments = new ArrayList<>();
        for (int ti = 0; ti < target.tables().size(); ti++) {
            TargetTable targetTable = target.tables().get(ti);
            Integer pi = selected.get(ti);
            List<ScoredCandidate> ranked = new ArrayList<>();
            for (int index = 0; index < parents.size(); index++) ranked.add(pairs[ti][index]);
            ranked.sort(Comparator.comparingDouble(ScoredCandidate::score).reversed()
                    .thenComparingInt(row -> row.candidate().sourceTableOrdinal()));
            ScoredCandidate chosen = pi == null ? null : pairs[ti][pi];
            ScoredCandidate alternative = ranked.stream()
                    .filter(row -> chosen == null || row.candidate().sourceTableObjectPk()
                            != chosen.candidate().sourceTableObjectPk())
                    .findFirst().orElse(null);
            double margin = chosen == null ? 0.0
                    : alternative == null ? chosen.score() : chosen.score() - alternative.score();
            boolean exact = chosen != null
                    && chosen.components().getOrDefault("exactShape", 0.0) == 1.0;
            String decision = chosen == null || chosen.score() < Math.min(0.70, minimumScore)
                    ? "NO_MATCH"
                    : chosen.score() >= minimumScore && (margin >= minimumMargin || exact)
                    ? "MATCHED" : "AMBIGUOUS";
            MatchResult match = new MatchResult(decision, chosen, alternative, margin,
                    ranked.stream().limit(Math.max(1, maximumCandidates)).toList(),
                    map("alignment", "GLOBAL_MONOTONE_ONE_TO_ONE", "targetTable", targetTable.ordinal(),
                            "selectedParentTable", chosen == null ? null
                                    : chosen.candidate().sourceTableOrdinal(),
                            "minimumScore", minimumScore, "minimumMargin", minimumMargin));
            ObjectMap objects = chosen == null ? ObjectMap.empty()
                    : alignObjects(kb, buildId, targetTable, chosen.candidate());
            alignments.add(new TableAlignment(targetTable, match, objects));
        }
        return new Plan(List.copyOf(alignments));
    }

    private static List<Candidate> uniqueParentTables(List<Candidate> input) {
        Map<Long, Candidate> unique = new LinkedHashMap<>();
        input.stream().sorted(Comparator.comparingInt(Candidate::sourceTableOrdinal)
                        .thenComparingLong(Candidate::sourceTableObjectPk))
                .forEach(row -> unique.putIfAbsent(row.sourceTableObjectPk(), row));
        return List.copyOf(unique.values());
    }

    private static ObjectMap alignObjects(Connection kb, String buildId,
            TargetTable target, Candidate source) throws Exception {
        List<SourceRow> sourceRows = loadSourceRows(kb, buildId, source);
        List<TargetRow> targetRows = target.rows();
        double[][] rowScores = new double[targetRows.size()][sourceRows.size()];
        for (int ti = 0; ti < targetRows.size(); ti++) for (int si = 0; si < sourceRows.size(); si++)
            rowScores[ti][si] = rowScore(targetRows.get(ti), sourceRows.get(si));
        Map<Integer, Integer> rowPairs = monotone(rowScores, ROW_FLOOR);
        Map<Integer, TargetRow> rows = new LinkedHashMap<>();
        Map<String, TargetCell> cells = new LinkedHashMap<>();
        Map<String, Double> scores = new LinkedHashMap<>();
        for (Map.Entry<Integer, Integer> pair : rowPairs.entrySet()) {
            TargetRow targetRow = targetRows.get(pair.getKey());
            SourceRow sourceRow = sourceRows.get(pair.getValue());
            rows.put(sourceRow.ordinal(), targetRow);
            scores.put("R" + sourceRow.ordinal(), rowScores[pair.getKey()][pair.getValue()]);
            double[][] cellScores = new double[targetRow.cells().size()][sourceRow.cells().size()];
            for (int ti = 0; ti < targetRow.cells().size(); ti++)
                for (int si = 0; si < sourceRow.cells().size(); si++)
                    cellScores[ti][si] = cellScore(targetRow.cells().get(ti),
                            sourceRow.cells().get(si), ti, si,
                            targetRow.cells().size(), sourceRow.cells().size());
            for (Map.Entry<Integer, Integer> cellPair : monotone(cellScores, CELL_FLOOR).entrySet()) {
                SourceCell sourceCell = sourceRow.cells().get(cellPair.getValue());
                TargetCell targetCell = targetRow.cells().get(cellPair.getKey());
                String key = sourceRow.ordinal() + ":" + sourceCell.ordinal();
                cells.put(key, targetCell);
                scores.put("C" + key, cellScores[cellPair.getKey()][cellPair.getValue()]);
            }
        }
        int sourceCells = sourceRows.stream().mapToInt(row -> row.cells().size()).sum();
        return new ObjectMap(target, Map.copyOf(rows), Map.copyOf(cells), Map.copyOf(scores),
                sourceRows.size(), sourceCells);
    }

    private static List<SourceRow> loadSourceRows(Connection kb, String buildId,
            Candidate source) throws Exception {
        String layer;
        try (PreparedStatement statement = kb.prepareStatement("""
                SELECT source_layer FROM ref_document_object
                WHERE build_id=? AND object_pk=?""")) {
            statement.setString(1, buildId);
            statement.setLong(2, source.sourceTableObjectPk());
            try (ResultSet rows = statement.executeQuery()) {
                layer = rows.next() ? rows.getString(1) : "CANONICAL";
            }
        }
        Map<Integer, MutableSourceRow> rows = new LinkedHashMap<>();
        try (PreparedStatement statement = kb.prepareStatement("""
                SELECT row_ordinal,cell_ordinal,canonical_id,COALESCE(normalized_text,''),
                       COALESCE(row_span,1),COALESCE(column_span,1),object_type
                FROM ref_document_object
                WHERE build_id=? AND document_id=? AND table_ordinal=? AND source_layer=?
                  AND row_ordinal IS NOT NULL
                ORDER BY row_ordinal,CASE WHEN cell_ordinal IS NULL THEN 0 ELSE 1 END,
                         cell_ordinal,sequence_index""")) {
            statement.setString(1, buildId);
            statement.setLong(2, source.sourceDocumentId());
            statement.setInt(3, source.sourceTableOrdinal());
            statement.setString(4, layer);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    int row = result.getInt(1);
                    MutableSourceRow target = rows.computeIfAbsent(row, MutableSourceRow::new);
                    Integer cell = nullableInt(result, 2);
                    if (cell != null) target.cells.putIfAbsent(cell, new SourceCell(cell,
                            result.getString(3), result.getString(4), result.getInt(5), result.getInt(6)));
                }
            }
        }
        return rows.values().stream().map(MutableSourceRow::freeze).toList();
    }

    private static double rowScore(TargetRow target, SourceRow source) {
        String targetText = target.cells().stream().map(TargetCell::text)
                .reduce((a, b) -> a + " " + b).orElse("");
        String sourceText = source.cells().stream().map(SourceCell::text)
                .reduce((a, b) -> a + " " + b).orElse("");
        double text = jaccard(targetText, sourceText);
        double width = ratio(target.cells().size(), source.cells().size());
        double position = 1.0 / (1.0 + Math.abs(target.ordinal() - source.ordinal()));
        if (normalize(targetText).equals(normalize(sourceText)) && width == 1.0) return 1.0;
        return 0.70 * text + 0.22 * width + 0.08 * position;
    }

    private static double cellScore(TargetCell target, SourceCell source, int targetIndex,
            int sourceIndex, int targetWidth, int sourceWidth) {
        double text = jaccard(target.text(), source.text());
        double span = target.rowSpan() == source.rowSpan() && target.columnSpan() == source.columnSpan()
                ? 1.0 : 0.0;
        double column = 1.0 - Math.abs(normalizedPosition(targetIndex, targetWidth)
                - normalizedPosition(sourceIndex, sourceWidth));
        boolean bothBlank = normalize(target.text()).isBlank() && normalize(source.text()).isBlank();
        if ((bothBlank || normalize(target.text()).equals(normalize(source.text())))
                && span == 1.0 && targetWidth == sourceWidth) return 1.0;
        return 0.68 * text + 0.17 * span + 0.15 * Math.max(0, column);
    }

    private static double normalizedPosition(int index, int size) {
        return size <= 1 ? 0 : index / (double) (size - 1);
    }

    private static double ratio(int a, int b) {
        return a == 0 && b == 0 ? 1.0 : a == 0 || b == 0 ? 0.0
                : Math.min(a, b) / (double) Math.max(a, b);
    }

    /** Returns target-index to source-index pairs. */
    static Map<Integer, Integer> monotone(double[][] scores, double floor) {
        int n = scores.length;
        int m = n == 0 ? 0 : scores[0].length;
        double[][] dp = new double[n + 1][m + 1];
        byte[][] step = new byte[n + 1][m + 1];
        for (int i = 1; i <= n; i++) { dp[i][0] = i * GAP; step[i][0] = 1; }
        for (int j = 1; j <= m; j++) { dp[0][j] = j * GAP; step[0][j] = 2; }
        for (int i = 1; i <= n; i++) for (int j = 1; j <= m; j++) {
            double skipTarget = dp[i - 1][j] + GAP;
            double skipSource = dp[i][j - 1] + GAP;
            double match = scores[i - 1][j - 1] >= floor
                    ? dp[i - 1][j - 1] + scores[i - 1][j - 1] : Double.NEGATIVE_INFINITY;
            if (match >= skipTarget && match >= skipSource) { dp[i][j] = match; step[i][j] = 3; }
            else if (skipTarget >= skipSource) { dp[i][j] = skipTarget; step[i][j] = 1; }
            else { dp[i][j] = skipSource; step[i][j] = 2; }
        }
        Map<Integer, Integer> reversed = new LinkedHashMap<>();
        int i = n, j = m;
        while (i > 0 || j > 0) {
            byte value = step[i][j];
            if (value == 3) { reversed.put(i - 1, j - 1); i--; j--; }
            else if (value == 1) i--;
            else if (value == 2) j--;
            else break;
        }
        Map<Integer, Integer> result = new LinkedHashMap<>();
        reversed.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .forEach(entry -> result.put(entry.getKey(), entry.getValue()));
        return result;
    }

    private static Integer nullableInt(ResultSet rows, int index) throws Exception {
        int value = rows.getInt(index);
        return rows.wasNull() ? null : value;
    }

    record Plan(List<TableAlignment> tables) {
        Map<Integer, TableAlignment> byParentOrdinal() {
            Map<Integer, TableAlignment> result = new LinkedHashMap<>();
            for (TableAlignment table : tables) if (table.match().best() != null
                    && !"NO_MATCH".equals(table.match().decision()))
                result.put(table.match().best().candidate().sourceTableOrdinal(), table);
            return Map.copyOf(result);
        }
    }

    record TableAlignment(TargetTable target, MatchResult match, ObjectMap objects) {}

    record ObjectMap(TargetTable target, Map<Integer, TargetRow> rows,
            Map<String, TargetCell> cells, Map<String, Double> scores,
            int sourceRowCount, int sourceCellCount) {
        static ObjectMap empty() { return new ObjectMap(null, Map.of(), Map.of(), Map.of(), 0, 0); }

        String targetObjectId(String sourceType, Integer sourceRow, Integer sourceCell) {
            if (target == null) return null;
            if (sourceType != null && (sourceType.equals("table") || sourceType.equals("html:table")))
                return target.id();
            if (sourceCell != null) {
                TargetCell cell = cells.get(sourceRow + ":" + sourceCell);
                return cell == null ? null : cell.id();
            }
            if (sourceRow != null) {
                TargetRow row = rows.get(sourceRow);
                return row == null ? null : row.id();
            }
            return target.id();
        }

        double score(Integer sourceRow, Integer sourceCell) {
            if (sourceCell != null) return scores.getOrDefault("C" + sourceRow + ":" + sourceCell, 0.0);
            if (sourceRow != null) return scores.getOrDefault("R" + sourceRow, 0.0);
            return 1.0;
        }
    }

    private record SourceCell(int ordinal, String id, String text, int rowSpan, int columnSpan) {}
    private record SourceRow(int ordinal, List<SourceCell> cells) {}
    private static final class MutableSourceRow {
        final int ordinal;
        final Map<Integer, SourceCell> cells = new LinkedHashMap<>();
        MutableSourceRow(int ordinal) { this.ordinal = ordinal; }
        SourceRow freeze() { return new SourceRow(ordinal, List.copyOf(cells.values())); }
    }
}
