package com.knowledgecoach.kb.shapes;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Atomic publisher requiring a human approval artifact bound to the validated build hashes. */
public final class ReferenceBuildPublisher {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private ReferenceBuildPublisher() {}

    public static void main(String[] args) throws Exception {
        Config config = Config.parse(args);
        if (config.help) {
            System.out.println("Usage: ReferenceBuildPublisher --approval <approved.json> "
                    + "[--db <path>] [--build <id>] [--publish]\n"
                    + "Without --publish, performs a read-only readiness check.");
            return;
        }
        require(config.approval != null, "--approval is required");
        Path databasePath = config.database.toAbsolutePath().normalize();
        Path approvalPath = config.approval.toAbsolutePath().normalize();
        Approval approval = MAPPER.readValue(approvalPath.toFile(), Approval.class);
        Readiness readiness = inspect(databasePath, approvalPath, approval, config.buildId);

        if (!config.publish) {
            System.out.println("Publication readiness check only; database was not modified.");
            System.out.println("  build:              " + config.buildId);
            System.out.println("  build state:        " + readiness.buildStatus + ", active=" + readiness.activeFlag);
            System.out.println("  approval decision:  " + approval.decision);
            System.out.println("  hash binding:       " + (readiness.hashesMatch ? "MATCH" : "NOT READY"));
            System.out.println("  publication gates:  " + readiness.passedGates + "/" + readiness.totalGates + " passed");
            System.out.println("  publishable:        " + readiness.publishable);
            return;
        }

        require(readiness.publishable, "Publication prerequisites are not satisfied");
        PublicationReceipt receipt = new PublicationReceipt();
        receipt.buildId = config.buildId;
        receipt.reviewer = approval.reviewer;
        receipt.approvalArtifact = approvalPath.toString();
        receipt.approvalArtifactSha256 = sha256(approvalPath);
        receipt.validatedDatabaseSha256 = approval.validatedDatabaseSha256;
        receipt.publishedAt = Instant.now().toString();

        try (InheritanceDatabase database = InheritanceDatabase.open(databasePath)) {
            database.inTransaction(connection -> {
                String previous = activeBuild(connection);
                receipt.previousActiveBuildId = previous;
                long signoffPk = insertSignoff(connection, config.buildId, approvalPath, approval,
                        receipt.approvalArtifactSha256);
                if (previous != null && !previous.equals(config.buildId)) {
                    try (PreparedStatement statement = connection.prepareStatement("""
                            UPDATE ref_build SET status='SUPERSEDED',active_flag=0
                            WHERE build_id=? AND status='PUBLISHED' AND active_flag=1""")) {
                        statement.setString(1, previous);
                        require(statement.executeUpdate() == 1, "Failed to supersede previous build " + previous);
                    }
                    insertEvent(connection, previous, "SUPERSEDED", approval.reviewer,
                            config.buildId, signoffPk, Map.of("supersededBy", config.buildId));
                }
                try (PreparedStatement statement = connection.prepareStatement("""
                        UPDATE ref_build SET status='PUBLISHED',active_flag=1,published_at=CURRENT_TIMESTAMP
                        WHERE build_id=? AND status='VALIDATING' AND active_flag=0""")) {
                    statement.setString(1, config.buildId);
                    require(statement.executeUpdate() == 1, "Build is no longer publishable");
                }
                insertEvent(connection, config.buildId, "PUBLISHED", approval.reviewer,
                        previous, signoffPk, Map.of(
                                "publicationManifestSha256", approval.publicationManifestSha256,
                                "validatedDatabaseSha256", approval.validatedDatabaseSha256,
                                "approvedBundleKeys", approval.approvedBundleKeys));
                return null;
            });
            database.checkpointWal();
        }
        receipt.publishedDatabaseSha256 = sha256(databasePath);
        Path receiptPath = databasePath.getParent().resolve("published")
                .resolve(config.buildId).resolve("publication_receipt.json");
        Files.createDirectories(receiptPath.getParent());
        MAPPER.writeValue(receiptPath.toFile(), receipt);
        System.out.println("Reference build PUBLISHED atomically");
        System.out.println("  build:       " + config.buildId);
        System.out.println("  reviewer:    " + approval.reviewer);
        System.out.println("  receipt:     " + receiptPath);
    }

    private static Readiness inspect(Path databasePath, Path approvalPath, Approval approval,
                                     String buildId) throws Exception {
        Readiness result = new Readiness();
        require(buildId.equals(approval.buildId), "Approval build ID does not match");
        Path manifestPath = Path.of(approval.publicationManifestPath).toAbsolutePath().normalize();
        String manifestHash = Files.isRegularFile(manifestPath) ? sha256(manifestPath) : "missing";
        String databaseHash = sha256(databasePath);
        result.hashesMatch = manifestHash.equals(approval.publicationManifestSha256)
                && databaseHash.equals(approval.validatedDatabaseSha256);
        result.approvalComplete = "APPROVED".equals(approval.decision)
                && approval.reviewer != null && !approval.reviewer.isBlank()
                && approval.reviewedAt != null && !approval.reviewedAt.isBlank()
                && approval.reviewOnlyDisposition != null && !approval.reviewOnlyDisposition.isBlank()
                && approval.conflictSampleDisposition != null && !approval.conflictSampleDisposition.isBlank();
        try (Connection connection = java.sql.DriverManager.getConnection(
                "jdbc:sqlite:file:" + databasePath.toString().replace('\\', '/') + "?mode=ro")) {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT status,active_flag FROM ref_build WHERE build_id=?")) {
                statement.setString(1, buildId);
                try (ResultSet rows = statement.executeQuery()) {
                    require(rows.next(), "Unknown build " + buildId);
                    result.buildStatus = rows.getString(1);
                    result.activeFlag = rows.getInt(2);
                }
            }
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT COUNT(*),SUM(CASE WHEN status='PASSED' THEN 1 ELSE 0 END)
                    FROM ref_build_validation WHERE build_id=? AND validation_name LIKE 'publication_%'""")) {
                statement.setString(1, buildId);
                try (ResultSet rows = statement.executeQuery()) {
                    require(rows.next(), "No publication gate summary");
                    result.totalGates = rows.getLong(1);
                    result.passedGates = rows.getLong(2);
                }
            }
            Set<String> eligible = new LinkedHashSet<>();
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT DISTINCT b.bundle_key FROM ref_rule_transfer_bundle b
                    JOIN ref_rule_transfer_bundle_scope_eligibility e
                      ON e.build_id=b.build_id AND e.bundle_pk=b.bundle_pk
                    WHERE b.build_id=? AND e.automatic_gate_pass=1 ORDER BY b.bundle_key""")) {
                statement.setString(1, buildId);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) eligible.add(rows.getString(1));
                }
            }
            result.bundleKeysMatch = eligible.equals(new LinkedHashSet<>(approval.approvedBundleKeys));
        }
        result.publishable = "VALIDATING".equals(result.buildStatus) && result.activeFlag == 0
                && result.totalGates > 0 && result.totalGates == result.passedGates
                && result.hashesMatch && result.approvalComplete && result.bundleKeysMatch;
        return result;
    }

    private static long insertSignoff(Connection connection, String buildId, Path approvalPath,
                                      Approval approval, String approvalSha) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_build_review_signoff
                (build_id,reviewer,decision,reviewed_at,publication_manifest_path,
                 publication_manifest_sha256,validated_database_sha256,approval_artifact_path,
                 approval_artifact_sha256,approved_bundle_keys_json,review_only_disposition,
                 conflict_sample_disposition,notes)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)""", Statement.RETURN_GENERATED_KEYS)) {
            statement.setString(1, buildId);
            statement.setString(2, approval.reviewer);
            statement.setString(3, approval.decision);
            statement.setString(4, approval.reviewedAt);
            statement.setString(5, approval.publicationManifestPath);
            statement.setString(6, approval.publicationManifestSha256);
            statement.setString(7, approval.validatedDatabaseSha256);
            statement.setString(8, approvalPath.toString());
            statement.setString(9, approvalSha);
            statement.setString(10, MAPPER.writeValueAsString(approval.approvedBundleKeys));
            statement.setString(11, approval.reviewOnlyDisposition);
            statement.setString(12, approval.conflictSampleDisposition);
            statement.setString(13, approval.notes);
            statement.executeUpdate();
            try (ResultSet keys = statement.getGeneratedKeys()) {
                require(keys.next(), "Signoff insert returned no key");
                return keys.getLong(1);
            }
        }
    }

    private static void insertEvent(Connection connection, String buildId, String type,
                                    String actor, String previous, long signoffPk,
                                    Map<String, Object> evidence) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_build_publication_event
                (build_id,event_type,actor,previous_active_build_id,signoff_pk,evidence_json)
                VALUES (?,?,?,?,?,?)""")) {
            statement.setString(1, buildId);
            statement.setString(2, type);
            statement.setString(3, actor);
            statement.setString(4, previous);
            statement.setLong(5, signoffPk);
            statement.setString(6, MAPPER.writeValueAsString(evidence));
            statement.executeUpdate();
        }
    }

    private static String activeBuild(Connection connection) throws Exception {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT build_id FROM ref_build WHERE active_flag=1")) {
            if (!rows.next()) return null;
            String result = rows.getString(1);
            require(!rows.next(), "Multiple active reference builds");
            return result;
        }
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

    public static final class Approval {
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

    private static final class Readiness {
        String buildStatus;
        int activeFlag;
        long totalGates;
        long passedGates;
        boolean hashesMatch;
        boolean approvalComplete;
        boolean bundleKeysMatch;
        boolean publishable;
    }

    public static final class PublicationReceipt {
        public String buildId;
        public String reviewer;
        public String publishedAt;
        public String previousActiveBuildId;
        public String approvalArtifact;
        public String approvalArtifactSha256;
        public String validatedDatabaseSha256;
        public String publishedDatabaseSha256;
    }

    private static final class Config {
        Path database;
        String buildId;
        Path approval;
        boolean publish;
        boolean help;
        static Config parse(String[] args) {
            Config result = new Config();
            for (int index = 0; index < args.length; index++) {
                switch (args[index]) {
                    case "--db" -> result.database = Path.of(args[++index]);
                    case "--build" -> result.buildId = args[++index];
                    case "--approval" -> result.approval = Path.of(args[++index]);
                    case "--publish" -> result.publish = true;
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
