package com.knowledgecoach.kb.assigner.ruleconsolidator;

import java.util.ArrayList;
import java.util.List;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

/**
 * Purpose: the HTML ids of a target document's tables, rows, cells and col elements by 1-based ordinal.
 * Place: the Studio's TargetHtmlIds; only top-level tables count, as in the judgement packets.
 * Contract: a row belongs to its nearest table and a cell to its nearest row; a missing element or id gives null.
 * Verification: CmsExporterTest.
 */
public final class TargetHtmlIds {
    private final List<String> tables = new ArrayList<>();
    private final List<String> sections = new ArrayList<>();
    private final List<List<String>> rows = new ArrayList<>();
    private final List<List<List<String>>> cells = new ArrayList<>();
    private final List<List<String>> columns = new ArrayList<>();

    public static TargetHtmlIds from(Document document) {
        TargetHtmlIds ids = new TargetHtmlIds();
        for (Element table : document.select("table")) {
            if (nearest(table, "table") != null) continue;
            List<String> rowIds = new ArrayList<>();
            List<List<String>> cellIds = new ArrayList<>();
            for (Element row : table.select("tr")) {
                if (nearest(row, "table") != table) continue;
                rowIds.add(idOf(row));
                List<String> inRow = new ArrayList<>();
                for (Element cell : row.select("td,th")) if (nearest(cell, "tr") == row) inRow.add(idOf(cell));
                cellIds.add(inRow);
            }
            List<String> colIds = new ArrayList<>();
            for (Element col : table.select("col")) if (nearest(col, "table") == table) colIds.add(idOf(col));
            ids.columns.add(colIds);
            ids.tables.add(idOf(table));
            ids.sections.add(table.attr("data-section-part-id").isBlank() ? null : table.attr("data-section-part-id"));
            ids.rows.add(rowIds);
            ids.cells.add(cellIds);
        }
        return ids;
    }

    public int tableCount() { return tables.size(); }

    public String table(int t) { return t >= 1 && t <= tables.size() ? tables.get(t - 1) : null; }

    /** The section part id a `section` parameter refers to when a whole table is the section; null when the table has none. */
    public String section(int t) { return t >= 1 && t <= sections.size() ? sections.get(t - 1) : null; }

    public String row(int t, int r) {
        return t >= 1 && t <= rows.size() && r >= 1 && r <= rows.get(t - 1).size() ? rows.get(t - 1).get(r - 1) : null;
    }

    /** The id of the c-th col element of a table (a span is not expanded); null when the HTML has none, as from Word. */
    public String column(int t, int c) {
        return t >= 1 && t <= columns.size() && c >= 1 && c <= columns.get(t - 1).size() ? columns.get(t - 1).get(c - 1) : null;
    }

    public String cell(int t, int r, int c) {
        if (t < 1 || t > cells.size() || r < 1 || r > cells.get(t - 1).size()) return null;
        List<String> inRow = cells.get(t - 1).get(r - 1);
        return c >= 1 && c <= inRow.size() ? inRow.get(c - 1) : null;
    }

    private static Element nearest(Element element, String tag) {
        for (Element parent = element.parent(); parent != null; parent = parent.parent())
            if (parent.tagName().equals(tag)) return parent;
        return null;
    }

    private static String idOf(Element element) {
        String id = element.id();
        return id == null || id.isBlank() ? null : id;
    }
}
