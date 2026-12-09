package com.knowledgecoach.kb.shapes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.LinkedHashSet;
import java.util.Set;

/** Imports only explicit, reviewed lineage decisions; structural similarity never confirms lineage. */
public final class ReferenceLineageManifestImporter {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private ReferenceLineageManifestImporter() {}

    public static void main(String[] args) throws Exception {
        Path database = null;
        Path manifest = null;
        String build = null;
        for (int i = 0; i < args.length; i++) switch (args[i]) {
            case "--db" -> database = Path.of(args[++i]);
            case "--build" -> build = args[++i];
            case "--manifest" -> manifest = Path.of(args[++i]);
            default -> throw new IllegalArgumentException("Unknown argument " + args[i]);
        }
        if (manifest == null || database == null || build == null)
            throw new IllegalArgumentException("--db, --build and --manifest are required");
        JsonNode root = MAPPER.readTree(manifest.toFile());
        if (!build.equals(root.path("buildId").asText()))
            throw new IllegalArgumentException("Lineage manifest buildId does not match " + build);
        final String selectedBuild = build;
        try (InheritanceDatabase db = InheritanceDatabase.open(database)) {
            db.requireMutableBuild(selectedBuild);
            int[] counts = db.inTransaction(connection -> importManifest(connection, selectedBuild, root));
            System.out.println("Confirmed internal lineage edges: " + counts[0]);
            System.out.println("External descendant lineage decisions: " + counts[1]);
        }
    }

    private static int[] importManifest(Connection connection, String buildId, JsonNode root) throws Exception {
        int internal = 0;
        int external = 0;
        Set<String> directed = new LinkedHashSet<>();
        for (JsonNode edge : root.path("internalEdges")) {
            long parent = document(connection, buildId, edge.path("parentTitle").asText(),
                    edge.path("parentFormCode").asText());
            long child = document(connection, buildId, edge.path("childTitle").asText(),
                    edge.path("childFormCode").asText());
            if (parent == child || directed.contains(child + ">" + parent))
                throw new IllegalArgumentException("Self-link or two-node cycle in lineage manifest");
            directed.add(parent + ">" + child);
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO ref_document_lineage_edge(
                      build_id,lineage_id,parent_document_id,child_document_id,relationship_type,
                      parent_version_label,child_version_label,evidence_source,confidence,
                      resolution_status,evidence_json)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?)
                    ON CONFLICT(build_id,parent_document_id,child_document_id,relationship_type)
                    DO UPDATE SET lineage_id=excluded.lineage_id,evidence_source=excluded.evidence_source,
                      confidence=excluded.confidence,resolution_status=excluded.resolution_status,
                      evidence_json=excluded.evidence_json""")) {
                statement.setString(1, buildId);
                statement.setString(2, edge.path("lineageId").asText());
                statement.setLong(3, parent); statement.setLong(4, child);
                statement.setString(5, edge.path("relationshipType").asText("PRIOR_VERSION"));
                statement.setString(6, text(edge, "parentVersion"));
                statement.setString(7, text(edge, "childVersion"));
                statement.setString(8, edge.path("evidenceSource").asText());
                statement.setDouble(9, edge.path("confidence").asDouble());
                statement.setString(10, edge.path("status").asText("CONFIRMED"));
                statement.setString(11, edge.toString());
                statement.executeUpdate(); internal++;
            }
        }
        for (JsonNode edge : root.path("externalEdges")) {
            long parent = document(connection, buildId, edge.path("parentTitle").asText(),
                    edge.path("parentFormCode").asText());
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO ref_external_lineage_edge(
                      build_id,lineage_id,target_namespace,target_document_code,parent_document_id,
                      relationship_type,evidence_source,confidence,resolution_status,reviewed_by,
                      reviewed_at,evidence_json)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
                    ON CONFLICT(build_id,target_namespace,target_document_code,parent_document_id,
                                relationship_type)
                    DO UPDATE SET lineage_id=excluded.lineage_id,evidence_source=excluded.evidence_source,
                      confidence=excluded.confidence,resolution_status=excluded.resolution_status,
                      reviewed_by=excluded.reviewed_by,reviewed_at=excluded.reviewed_at,
                      evidence_json=excluded.evidence_json""")) {
                statement.setString(1, buildId);
                statement.setString(2, edge.path("lineageId").asText());
                statement.setString(3, edge.path("targetNamespace").asText());
                statement.setString(4, edge.path("targetDocumentCode").asText());
                statement.setLong(5, parent);
                statement.setString(6, edge.path("relationshipType").asText("BUSINESS_DESCENDANT"));
                statement.setString(7, edge.path("evidenceSource").asText());
                statement.setDouble(8, edge.path("confidence").asDouble());
                statement.setString(9, edge.path("status").asText("PROVISIONAL"));
                statement.setString(10, text(edge, "reviewedBy"));
                statement.setString(11, text(edge, "reviewedAt"));
                statement.setString(12, edge.toString());
                statement.executeUpdate(); external++;
            }
        }
        return new int[] { internal, external };
    }

    private static long document(Connection connection, String build, String title, String form)
            throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT document_id FROM ref_document WHERE build_id=? AND source_title=? AND form_code=?""")) {
            statement.setString(1, build); statement.setString(2, title); statement.setString(3, form);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) throw new IllegalArgumentException("Unknown parent " + title + "/" + form);
                long id = rows.getLong(1);
                if (rows.next()) throw new IllegalArgumentException("Ambiguous parent " + title + "/" + form);
                return id;
            }
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() || value.asText().isBlank() ? null : value.asText();
    }
}
