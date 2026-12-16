package com.knowledgecoach.kb.assigner.parentselector;

import com.knowledgecoach.kb.assigner.common.KbDatabase;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Purpose: loads, once, the documents of one KB build and the table profiles the parent ranking compares against.
 * Place: read-only view over {@link KbDatabase}; the SQL is the Studio's ReferenceRepository, run against one build.
 * Contract: tables are the CANONICAL top-level tables; controls are counted through the table that contains them.
 * Verification: KbParentCatalogTest (small KB fixture) and the parent-ranking parity run against the real KB.
 */
public final class KbParentCatalog {

    private static final Pattern SPACE = Pattern.compile("\\s+");

    private final List<KbDocument> documents;
    private final Map<Long, List<KbTableProfile>> tables;

    private KbParentCatalog(List<KbDocument> documents, Map<Long, List<KbTableProfile>> tables) {
        this.documents = documents;
        this.tables = tables;
    }

    public static KbParentCatalog load(KbDatabase kb, String buildId) throws SQLException {
        try (Connection connection = kb.connect()) {
            return new KbParentCatalog(loadDocuments(connection, buildId), loadTables(connection, buildId));
        }
    }

    /** A catalog from data in memory, for tests and callers that already hold the documents. */
    public static KbParentCatalog of(List<KbDocument> documents, Map<Long, List<KbTableProfile>> tables) {
        return new KbParentCatalog(List.copyOf(documents), Map.copyOf(tables));
    }

    public List<KbDocument> documents() {
        return documents;
    }

    public List<KbTableProfile> tables(long documentId) {
        return tables.getOrDefault(documentId, List.of());
    }

    private static List<KbDocument> loadDocuments(Connection connection, String buildId) throws SQLException {
        String sql = """
                WITH table_counts AS (
                    SELECT document_id,COUNT(*) AS tables
                    FROM ref_document_object
                    WHERE build_id=? AND source_layer='CANONICAL' AND object_type='table'
                    GROUP BY document_id
                ), rule_types AS (
                    SELECT document_id,COUNT(DISTINCT rule_id) AS rule_types
                    FROM ref_rule_instance
                    WHERE build_id=?
                    GROUP BY document_id
                )
                SELECT d.document_id,d.source_title,d.form_code,d.family,
                       COALESCE(t.tables,0),COALESCE(d.object_count,0),COALESCE(d.control_count,0),
                       COALESCE(d.rule_count,0),COALESCE(r.rule_types,0)
                FROM ref_document d
                LEFT JOIN table_counts t ON t.document_id=d.document_id
                LEFT JOIN rule_types r ON r.document_id=d.document_id
                WHERE d.build_id=?
                ORDER BY d.source_title,d.form_code,d.document_id""";
        List<KbDocument> result = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, buildId);
            statement.setString(2, buildId);
            statement.setString(3, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    result.add(new KbDocument(rows.getLong(1), rows.getString(2), rows.getString(3), rows.getString(4),
                            rows.getInt(5), rows.getInt(6), rows.getInt(7), rows.getInt(8), rows.getInt(9)));
                }
            }
        }
        return List.copyOf(result);
    }

    private static Map<Long, List<KbTableProfile>> loadTables(Connection connection, String buildId) throws SQLException {
        String sql = """
                WITH RECURSIVE control_ancestors(
                    control_pk,document_id,object_pk,parent_object_pk,object_type,original_cms_id
                ) AS (
                    SELECT c.control_pk,o.document_id,o.object_pk,o.parent_object_pk,o.object_type,o.original_cms_id
                    FROM ref_input_control c
                    JOIN ref_document_object o ON o.build_id=c.build_id AND o.object_pk=c.object_pk
                    WHERE c.build_id=?
                    UNION ALL
                    SELECT a.control_pk,a.document_id,p.object_pk,p.parent_object_pk,p.object_type,p.original_cms_id
                    FROM control_ancestors a
                    JOIN ref_document_object p ON p.build_id=? AND p.object_pk=a.parent_object_pk
                    WHERE a.parent_object_pk IS NOT NULL AND a.object_type<>'html:table'
                ), control_counts AS (
                    SELECT a.document_id,t.table_ordinal,COUNT(DISTINCT a.control_pk) AS controls
                    FROM control_ancestors a
                    JOIN ref_document_object t
                      ON t.build_id=? AND t.document_id=a.document_id
                     AND t.source_layer='CANONICAL' AND t.object_type='table'
                     AND t.original_cms_id=a.original_cms_id
                    WHERE a.object_type='html:table'
                    GROUP BY a.document_id,t.table_ordinal
                )
                SELECT t.document_id,t.table_ordinal,t.canonical_id,
                       COUNT(DISTINCT CASE WHEN o.object_type='table_row' THEN o.row_ordinal END) AS rows,
                       MAX(CASE WHEN o.object_type='table_cell' THEN o.cell_ordinal ELSE 0 END) AS columns,
                       COUNT(DISTINCT CASE WHEN o.object_type='table_cell' THEN o.object_pk END) AS cells,
                       COALESCE(c.controls,0) AS controls,
                       GROUP_CONCAT(CASE WHEN o.object_type='paragraph' THEN COALESCE(o.normalized_text,'') END,' ')
                FROM ref_document_object t
                LEFT JOIN ref_document_object o
                  ON o.build_id=t.build_id AND o.document_id=t.document_id
                 AND o.table_ordinal=t.table_ordinal AND o.source_layer='CANONICAL'
                LEFT JOIN control_counts c
                  ON c.document_id=t.document_id AND c.table_ordinal=t.table_ordinal
                WHERE t.build_id=? AND t.source_layer='CANONICAL' AND t.object_type='table'
                GROUP BY t.document_id,t.table_ordinal,t.canonical_id,c.controls
                ORDER BY t.document_id,t.table_ordinal""";
        Map<Long, List<KbTableProfile>> mutable = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int parameter = 1; parameter <= 4; parameter++) statement.setString(parameter, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    long documentId = rows.getLong(1);
                    int ordinal = rows.getInt(2);
                    String text = TextNormalizer.normalizeText(rows.getString(8));
                    mutable.computeIfAbsent(documentId, ignored -> new ArrayList<>())
                            .add(new KbTableProfile(ordinal, rows.getString(3), summarize(text, "Parent table " + ordinal),
                                    rows.getInt(4), rows.getInt(5), rows.getInt(6), rows.getInt(7), text));
                }
            }
        }
        Map<Long, List<KbTableProfile>> result = new LinkedHashMap<>();
        mutable.forEach((key, value) -> result.put(key, List.copyOf(value)));
        return Map.copyOf(result);
    }

    private static String summarize(String value, String fallback) {
        String text = value == null ? "" : SPACE.matcher(value).replaceAll(" ").trim();
        if (text.isBlank()) return fallback;
        return text.length() <= 150 ? text : text.substring(0, 147) + "...";
    }
}
