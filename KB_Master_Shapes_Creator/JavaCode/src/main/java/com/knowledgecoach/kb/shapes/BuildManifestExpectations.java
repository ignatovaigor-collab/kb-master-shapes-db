package com.knowledgecoach.kb.shapes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;

/** Reads build expectations from the immutable pre-import source inventory. */
final class BuildManifestExpectations {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    final Path manifestPath;
    final int documents;
    final int originalArtifacts;
    final int importedArtifacts;
    final int ruleInstances;

    private BuildManifestExpectations(Path manifestPath, int documents,
            int originalArtifacts, int importedArtifacts, int ruleInstances) {
        this.manifestPath = manifestPath;
        this.documents = documents;
        this.originalArtifacts = originalArtifacts;
        this.importedArtifacts = importedArtifacts;
        this.ruleInstances = ruleInstances;
    }

    static BuildManifestExpectations load(Connection connection, String buildId) throws Exception {
        Path artifactRoot;
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT artifact_root FROM ref_build WHERE build_id=?")) {
            statement.setString(1, buildId);
            try (ResultSet row = statement.executeQuery()) {
                if (!row.next()) throw new IllegalArgumentException("Unknown build " + buildId);
                artifactRoot = Path.of(row.getString(1)).toAbsolutePath().normalize();
            }
        }
        Path manifest = artifactRoot.resolve("staging").resolve(buildId).resolve("source_manifest.json");
        if (!Files.isRegularFile(manifest))
            throw new IllegalStateException("Missing immutable source manifest " + manifest);
        JsonNode root = MAPPER.readTree(manifest.toFile());
        if (!buildId.equals(root.path("buildId").asText()))
            throw new IllegalStateException("Source manifest build ID does not match " + buildId);
        if (!"SOURCE_INVENTORY_COMPLETE".equals(root.path("status").asText()))
            throw new IllegalStateException("Source manifest is not complete: " + manifest);
        JsonNode totals = root.path("totals");
        int documents = totals.path("pairedDocuments").asInt()
                + totals.path("htmlOnlyGroundTruthDocuments").asInt();
        int artifacts = totals.path("artifacts").asInt();
        int rules = totals.path("groundTruthRuleInstances").asInt();
        if (documents <= 0 || artifacts <= 0)
            throw new IllegalStateException("Source manifest has no importable documents or artifacts");
        // The importer registers the original inventory plus one generated enriched artifact per document.
        return new BuildManifestExpectations(manifest, documents, artifacts,
                artifacts + documents, rules);
    }
}
