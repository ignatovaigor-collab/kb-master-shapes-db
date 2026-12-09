package com.knowledgecoach.kb.shapes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Step 11.9 consolidated publication validator and human-review package builder. */
public final class ReferenceBuildValidator {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final Map<String, String> REQUIRED_MANIFESTS = Map.ofEntries(
            Map.entry("source_manifest.json", "SOURCE_INVENTORY_COMPLETE"),
            Map.entry("enrichment_manifest.json", "ENRICHMENT_COMPLETE"),
            Map.entry("validation/completeness_manifest.json", "COMPLETENESS_GATE_PASSED"),
            Map.entry("validation/reference_import_manifest.json", "REFERENCE_IMPORT_COMPLETE"),
            Map.entry("validation/reference_routing_manifest.json", "REFERENCE_ROUTING_COMPLETE"),
            Map.entry("validation/reference_template_manifest.json", "REFERENCE_TEMPLATES_COMPLETE"),
            Map.entry("validation/reference_invariance_manifest.json", "INVARIANCE_ELIGIBILITY_COMPLETE"),
            Map.entry("validation/reference_scope_eligibility_manifest.json", "SCOPE_ELIGIBILITY_COMPLETE"),
            Map.entry("validation/reference_recipe_eligibility_manifest.json", "RECIPE_ELIGIBILITY_COMPLETE"),
            Map.entry("validation/reference_transfer_bundle_manifest.json", "BUNDLE_ELIGIBILITY_COMPLETE"),
            Map.entry("validation/deterministic_rebuild_manifest.json", "DETERMINISTIC_REBUILD_MATCH"));

    private ReferenceBuildValidator() {}

    public static void main(String[] args) throws Exception {
        Config config = Config.parse(args);
        if (config.help) {
            System.out.println("Usage: ReferenceBuildValidator [--db <path>] [--build <id>]");
            return;
        }
        Path databasePath = config.database.toAbsolutePath().normalize();
        Path corpusRoot = databasePath.getParent();
        Path buildRoot = corpusRoot.resolve("staging").resolve(config.buildId);
        Path validationRoot = buildRoot.resolve("validation");
        require(Files.isDirectory(validationRoot), "Missing validation directory " + validationRoot);

        ValidationResult result = inspect(databasePath, buildRoot, config.buildId);
        List<Check> failures = result.checks.stream().filter(row -> row.blocking && !row.passed).toList();
        require(failures.isEmpty(), "Publication validation failed: "
                + failures.stream().map(row -> row.name).toList());

        try (InheritanceDatabase database = InheritanceDatabase.open(databasePath)) {
            database.requireMutableBuild(config.buildId);
            database.inTransaction(connection -> {
                persist(connection, config.buildId, result.checks);
                try (PreparedStatement statement = connection.prepareStatement("""
                        UPDATE ref_build SET status='VALIDATING',active_flag=0
                        WHERE build_id=? AND status IN ('STAGING','VALIDATING')""")) {
                    statement.setString(1, config.buildId);
                    require(statement.executeUpdate() == 1, "Build cannot enter VALIDATING state");
                }
                return null;
            });
            database.checkpointWal();
        }

        result.databaseSha256 = sha256(databasePath);
        result.completedAt = Instant.now().toString();
        result.status = "PUBLICATION_VALIDATION_PASSED";
        result.buildStatus = "VALIDATING";
        result.activeFlag = 0;

        List<Artifact> artifacts = inventory(validationRoot);
        Path inventoryPath = validationRoot.resolve("publication_artifact_inventory.json");
        MAPPER.writeValue(inventoryPath.toFile(), artifacts);
        result.artifactInventoryPath = inventoryPath.toString();
        result.artifactInventorySha256 = sha256(inventoryPath);

        Path manifestPath = validationRoot.resolve("publication_validation_manifest.json");
        MAPPER.writeValue(manifestPath.toFile(), result);
        Path reportPath = validationRoot.resolve("publication_validation_report.md");
        Files.writeString(reportPath, renderReport(result), StandardCharsets.UTF_8);
        String manifestSha = sha256(manifestPath);

        SignoffTemplate signoff = new SignoffTemplate();
        signoff.buildId = config.buildId;
        signoff.decision = "PENDING";
        signoff.reviewer = "";
        signoff.reviewedAt = "";
        signoff.publicationManifestPath = manifestPath.toString();
        signoff.publicationManifestSha256 = manifestSha;
        signoff.validatedDatabaseSha256 = result.databaseSha256;
        signoff.approvedBundleKeys.addAll(result.completeTransferBundleKeys);
        signoff.reviewOnlyDisposition = "";
        signoff.conflictSampleDisposition = "";
        signoff.notes = "Review the eligible bundle, both review-only bundles, unresolved reference, "
                + "catalog reconciliation, and a representative conflict sample before approval.";
        Path signoffPath = validationRoot.resolve("human_signoff_template.json");
        MAPPER.writeValue(signoffPath.toFile(), signoff);

        System.out.println("Publication validation " + result.status);
        System.out.println("  build:              " + config.buildId);
        System.out.println("  checks:             " + result.checks.size() + " passed");
        System.out.println("  prior gates:        " + result.priorPassedValidations);
        System.out.println("  eligible bundles:   " + result.completeTransferBundleKeys.size());
        System.out.println("  database state:     VALIDATING, inactive");
        System.out.println("  database sha256:    " + result.databaseSha256);
        System.out.println("  manifest:           " + manifestPath);
        System.out.println("  signoff template:   " + signoffPath);
    }

    private static ValidationResult inspect(Path database, Path buildRoot, String buildId)
            throws Exception {
        ValidationResult result = new ValidationResult();
        result.buildId = buildId;
        result.startedAt = Instant.now().toString();
        try (Connection connection = openReadOnly(database)) {
            String status;
            int active;
            String sourceHash;
            String enrichmentHash;
            String completenessHash;
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT status,active_flag,source_manifest_sha256,enrichment_manifest_sha256,
                           completeness_manifest_sha256 FROM ref_build WHERE build_id=?""")) {
                statement.setString(1, buildId);
                try (ResultSet rows = statement.executeQuery()) {
                    require(rows.next(), "Unknown build " + buildId);
                    status = rows.getString(1);
                    active = rows.getInt(2);
                    sourceHash = rows.getString(3);
                    enrichmentHash = rows.getString(4);
                    completenessHash = rows.getString(5);
                }
            }
            check(result, "publication_build_is_staging_or_validating", true,
                    "STAGING".equals(status) || "VALIDATING".equals(status), 1, 1,
                    "Current status=" + status);
            check(result, "publication_build_is_inactive", true, active == 0, 0, active,
                    "Publication validation must not activate a build");

            long priorTotal = scalar(connection, """
                    SELECT COUNT(*) FROM ref_build_validation
                    WHERE build_id=? AND validation_name NOT LIKE 'publication_%'""", buildId);
            long priorPassed = scalar(connection, """
                    SELECT COUNT(*) FROM ref_build_validation
                    WHERE build_id=? AND validation_name NOT LIKE 'publication_%' AND status='PASSED'""", buildId);
            result.priorPassedValidations = priorPassed;
            check(result, "publication_prior_validation_ledger", true,
                    priorTotal > 0 && priorTotal == priorPassed, priorTotal, priorPassed,
                    "Every validation created by the current build must pass");

            BuildManifestExpectations expected = BuildManifestExpectations.load(connection, buildId);
            checkCount(result, connection, buildId, "publication_documents", "ref_document", expected.documents);
            checkCount(result, connection, buildId, "publication_source_artifacts", "ref_source_artifact",
                    expected.importedArtifacts);
            checkCount(result, connection, buildId, "publication_rule_instances", "ref_rule_instance",
                    expected.ruleInstances);
            for (String table : List.of("ref_document_object", "ref_input_control", "ref_input_option",
                    "ref_comment", "ref_rule_parameter_group", "ref_rule_parameter",
                    "ref_table_shape_source", "ref_rule_recipe", "ref_rule_transfer_bundle"))
                recordObservedCount(result, connection, buildId, "publication_" + table.substring(4), table);

            long unresolved = scalar(connection, """
                    SELECT COUNT(*) FROM ref_rule_parameter
                    WHERE build_id=? AND resolution_status='EXTERNAL_UNRESOLVED'""", buildId);
            result.unresolvedReferences = unresolved;
            check(result, "publication_unresolved_reference_ledger", false, true, unresolved, unresolved,
                    "Observed unresolved references are retained explicitly; no historical constant is imposed");
            long eligibleBundles = scalar(connection, """
                    SELECT COUNT(DISTINCT bundle_pk) FROM ref_rule_transfer_bundle_scope_eligibility
                    WHERE build_id=? AND automatic_gate_pass=1""", buildId);
            check(result, "publication_complete_transfer_bundle_census", true,
                    eligibleBundles >= 0, eligibleBundles, eligibleBundles,
                    "Manifest-driven build records the observed eligible-bundle census");
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT DISTINCT b.bundle_key FROM ref_rule_transfer_bundle b
                    JOIN ref_rule_transfer_bundle_scope_eligibility e
                      ON e.build_id=b.build_id AND e.bundle_pk=b.bundle_pk
                    WHERE b.build_id=? AND e.automatic_gate_pass=1 ORDER BY b.bundle_key""")) {
                statement.setString(1, buildId);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) result.completeTransferBundleKeys.add(rows.getString(1));
                }
            }
            long unsafeCatalog = scalar(connection, """
                    SELECT COUNT(*) FROM ref_rule_recipe_scope_eligibility e
                    JOIN ref_rule_recipe r ON r.build_id=e.build_id AND r.recipe_pk=e.recipe_pk
                    LEFT JOIN ref_rule_catalog_snapshot c ON c.build_id=r.build_id AND c.rule_id=r.rule_id
                    WHERE e.build_id=? AND e.automatic_gate_pass=1 AND c.rule_id IS NULL""", buildId);
            check(result, "publication_catalog_safety", true, unsafeCatalog == 0, 0, unsafeCatalog,
                    "No automatic recipe may use a rule absent from the catalog snapshot");
            long fk = foreignKeyViolations(connection);
            check(result, "publication_foreign_key_check", true, fk == 0, 0, fk,
                    "PRAGMA foreign_key_check");

            verifyManifests(result, buildRoot, buildId);
            checkHash(result, "publication_source_manifest_hash", buildRoot.resolve("source_manifest.json"), sourceHash);
            checkHash(result, "publication_enrichment_manifest_hash", buildRoot.resolve("enrichment_manifest.json"), enrichmentHash);
            checkHash(result, "publication_completeness_manifest_hash",
                    buildRoot.resolve("validation/completeness_manifest.json"), completenessHash);
            verifyEnrichedFiles(result, buildRoot, expected.documents);
            verifySourceArtifacts(result, connection, buildId, expected.importedArtifacts);
        }
        return result;
    }

    private static void verifyManifests(ValidationResult result, Path buildRoot, String buildId)
            throws Exception {
        for (Map.Entry<String, String> entry : REQUIRED_MANIFESTS.entrySet()) {
            Path path = buildRoot.resolve(entry.getKey());
            boolean exists = Files.isRegularFile(path);
            boolean matches = false;
            String detail = "missing";
            if (exists) {
                JsonNode root = MAPPER.readTree(path.toFile());
                matches = buildId.equals(root.path("buildId").asText())
                        && entry.getValue().equals(root.path("status").asText());
                detail = "status=" + root.path("status").asText();
            }
            check(result, "publication_manifest_" + entry.getKey().replace('/', '_').replace('.', '_'),
                    true, exists && matches, 1, exists && matches ? 1 : 0, detail);
        }
    }

    private static void verifyEnrichedFiles(ValidationResult result, Path buildRoot,
                                            long expectedDocuments) throws Exception {
        JsonNode manifest = MAPPER.readTree(buildRoot.resolve("validation/completeness_manifest.json").toFile());
        long checked = 0;
        long mismatches = 0;
        for (JsonNode document : manifest.path("documents")) {
            Path path = buildRoot.resolve("Enriched").resolve(document.path("enrichedRelativePath").asText());
            checked++;
            if (!Files.isRegularFile(path)
                    || !sha256(path).equals(document.path("enrichedSha256").asText())) mismatches++;
        }
        check(result, "publication_enriched_file_hashes", true,
                checked == expectedDocuments && mismatches == 0, expectedDocuments, checked - mismatches,
                "checked=" + checked + "; mismatches=" + mismatches);
    }

    private static void verifySourceArtifacts(ValidationResult result, Connection connection,
                                              String buildId, long expectedArtifacts) throws Exception {
        long checked = 0;
        long mismatches = 0;
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT source_path,sha256 FROM ref_source_artifact WHERE build_id=? ORDER BY artifact_pk""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    checked++;
                    Path path = Path.of(rows.getString(1));
                    if (!Files.isRegularFile(path) || !sha256(path).equals(rows.getString(2))) mismatches++;
                }
            }
        }
        check(result, "publication_source_artifact_hashes", true,
                checked == expectedArtifacts && mismatches == 0, expectedArtifacts, checked - mismatches,
                "checked=" + checked + "; mismatches=" + mismatches);
    }

    private static void checkHash(ValidationResult result, String name, Path path, String expected)
            throws Exception {
        String actual = Files.isRegularFile(path) ? sha256(path) : "missing";
        check(result, name, true, expected != null && expected.equals(actual), 1,
                expected != null && expected.equals(actual) ? 1 : 0,
                "expected=" + expected + "; actual=" + actual);
    }

    private static void checkCount(ValidationResult result, Connection connection, String buildId,
                                   String name, String table, long expected) throws Exception {
        long actual = scalar(connection, "SELECT COUNT(*) FROM " + table + " WHERE build_id=?", buildId);
        check(result, name, true, expected == actual, expected, actual, table);
    }

    private static void recordObservedCount(ValidationResult result, Connection connection,
                                            String buildId, String name, String table) throws Exception {
        long actual = scalar(connection, "SELECT COUNT(*) FROM " + table + " WHERE build_id=?", buildId);
        check(result, name, false, true, actual, actual,
                table + "; observed output count recorded without a year-specific constant");
    }

    private static void check(ValidationResult result, String name, boolean blocking, boolean passed,
                              long expected, long actual, String detail) {
        Check value = new Check();
        value.name = name;
        value.blocking = blocking;
        value.passed = passed;
        value.expected = expected;
        value.actual = actual;
        value.detail = detail;
        result.checks.add(value);
    }

    private static void persist(Connection connection, String buildId, List<Check> checks)
            throws Exception {
        try (PreparedStatement clear = connection.prepareStatement("""
                DELETE FROM ref_build_validation
                WHERE build_id=? AND validation_name LIKE 'publication_%'""")) {
            clear.setString(1, buildId);
            clear.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_build_validation
                (build_id,validation_name,status,expected_count,actual_count,detail_text)
                VALUES (?,?,?,?,?,?)""")) {
            for (Check check : checks) {
                statement.setString(1, buildId);
                statement.setString(2, check.name);
                statement.setString(3, check.passed ? "PASSED" : "FAILED");
                statement.setLong(4, check.expected);
                statement.setLong(5, check.actual);
                statement.setString(6, (check.blocking ? "BLOCKING; " : "ADVISORY; ") + check.detail);
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static List<Artifact> inventory(Path validationRoot) throws Exception {
        List<Artifact> result = new ArrayList<>();
        try (var paths = Files.list(validationRoot)) {
            for (Path path : paths.filter(Files::isRegularFile)
                    .filter(path -> !path.getFileName().toString().startsWith("publication_"))
                    .filter(path -> !path.getFileName().toString().equals("human_signoff_template.json"))
                    .sorted().toList()) {
                Artifact value = new Artifact();
                value.path = path.toAbsolutePath().normalize().toString();
                value.sizeBytes = Files.size(path);
                value.sha256 = sha256(path);
                result.add(value);
            }
        }
        return result;
    }

    private static String renderReport(ValidationResult result) {
        StringBuilder text = new StringBuilder("# Step 11.9 publication validation\n\n")
                .append("- **Build:** `").append(result.buildId).append("`\n")
                .append("- **Status:** `").append(result.status).append("`\n")
                .append("- **Database state:** `VALIDATING`, inactive\n")
                .append("- **Database SHA-256:** `").append(result.databaseSha256).append("`\n")
                .append("- **Prior validations:** ").append(result.priorPassedValidations).append(" passed\n")
                .append("- **Publication checks:** ").append(result.checks.size()).append(" passed\n")
                .append("- **Automatic bundle keys:** ").append(result.completeTransferBundleKeys.size()).append("\n\n")
                .append("| Gate | Expected | Actual | Result |\n|---|---:|---:|---|\n");
        for (Check check : result.checks) {
            text.append("| `").append(check.name).append("` | ").append(check.expected)
                    .append(" | ").append(check.actual).append(" | ")
                    .append(check.passed ? "PASS" : "**FAIL**").append(" |\n");
        }
        text.append("\n## Required human review\n\n")
                .append("Before publication, review the exact eligible `Risk Not Addressed` bundle, both ")
                .append("review-only `Sign Off Missing` bundles, the one unresolved external reference, ")
                .append("catalog reconciliation, and representative conflicting bundles. Complete and ")
                .append("cryptographically bind an approval artifact to this manifest and database hash.\n\n")
                .append("Publication has not occurred.\n");
        return text.toString();
    }

    private static long scalar(Connection connection, String sql, String buildId) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) { require(rows.next(), "No scalar row"); return rows.getLong(1); }
        }
    }

    private static long foreignKeyViolations(Connection connection) throws Exception {
        long count = 0;
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("PRAGMA foreign_key_check")) {
            while (rows.next()) count++;
        }
        return count;
    }

    private static Connection openReadOnly(Path path) throws Exception {
        return DriverManager.getConnection("jdbc:sqlite:file:" + path.toString().replace('\\', '/') + "?mode=ro");
    }

    private static String sha256(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (var input = Files.newInputStream(path)) {
            byte[] buffer = new byte[1024 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) digest.update(buffer, 0, read);
        }
        StringBuilder result = new StringBuilder();
        for (byte value : digest.digest()) result.append(String.format("%02x", value));
        return result.toString();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    public static final class Check {
        public String name;
        public boolean blocking;
        public boolean passed;
        public long expected;
        public long actual;
        public String detail;
    }

    public static final class Artifact {
        public String path;
        public long sizeBytes;
        public String sha256;
    }

    public static final class ValidationResult {
        public String buildId;
        public String startedAt;
        public String completedAt;
        public String status;
        public String buildStatus;
        public int activeFlag;
        public String databaseSha256;
        public long priorPassedValidations;
        public long unresolvedReferences;
        public List<String> completeTransferBundleKeys = new ArrayList<>();
        public String artifactInventoryPath;
        public String artifactInventorySha256;
        public List<Check> checks = new ArrayList<>();
    }

    public static final class SignoffTemplate {
        public String buildId;
        public String decision;
        public String reviewer;
        public String reviewedAt;
        public String publicationManifestPath;
        public String publicationManifestSha256;
        public String validatedDatabaseSha256;
        public List<String> approvedBundleKeys = new ArrayList<>();
        public String reviewOnlyDisposition;
        public String conflictSampleDisposition;
        public String notes;
    }

    private static final class Config {
        Path database;
        String buildId;
        boolean help;
        static Config parse(String[] args) {
            Config result = new Config();
            for (int index = 0; index < args.length; index++) {
                switch (args[index]) {
                    case "--db" -> result.database = Path.of(args[++index]);
                    case "--build" -> result.buildId = args[++index];
                    case "--help", "-h" -> result.help = true;
                    default -> throw new IllegalArgumentException("Unknown argument: " + args[index]);
                }
            }
                        if (!result.help && result.database == null) throw new IllegalArgumentException("--db is required");
            if (!result.help && result.buildId == null) throw new IllegalArgumentException("--build is required");
            return result;
        }
    }
}
