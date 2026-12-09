package com.knowledgecoach.kb.shapes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Compares a reference build with an independently rebuilt database using logical row hashes. */
public final class ReferenceBuildReproducibilityVerifier {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final List<String> TABLES = List.of(
            "ref_source_artifact", "ref_document", "ref_document_alias",
            "ref_document_object", "ref_object_attribute", "ref_input_control",
            "ref_input_option", "ref_object_relationship", "ref_form_association",
            "ref_rule_catalog_snapshot", "ref_rule_instance", "ref_rule_parameter_group",
            "ref_rule_parameter", "ref_family_route", "ref_shared_membership",
            "ref_metadata_entry", "ref_comment", "ref_comment_anchor",
            "ref_table_shape", "ref_table_shape_source", "ref_table_shape_rule",
            "ref_cell_anchor", "ref_cell_anchor_rule", "ref_rule_invariance",
            "ref_rule_transfer_eligibility", "ref_rule_scope_eligibility",
            "ref_rule_catalog_reconciliation", "ref_document_lineage_edge",
            "ref_rule_recipe", "ref_rule_recipe_scope_eligibility",
            "ref_rule_transfer_bundle", "ref_rule_transfer_bundle_component",
            "ref_rule_transfer_bundle_scope_eligibility");
    private static final Set<String> VOLATILE_COLUMNS = Set.of(
            "created_at", "validated_at", "published_at", "occurred_at", "evaluated_at");
    private static final Map<String, Set<String>> PATH_COLUMNS = Map.of(
            "ref_source_artifact", Set.of("source_path", "snapshot_path"),
            "ref_document", Set.of("source_path"));
    private static final Map<String, Set<String>> SURROGATE_COLUMNS = Map.of(
            "ref_table_shape_source", Set.of("shape_source_pk"),
            "ref_table_shape_rule", Set.of("shape_rule_pk"),
            "ref_cell_anchor_rule", Set.of("anchor_rule_pk"),
            "ref_rule_invariance", Set.of("invariance_pk"),
            "ref_rule_transfer_eligibility", Set.of("eligibility_pk"),
            "ref_rule_scope_eligibility", Set.of("scope_eligibility_pk"),
            "ref_rule_catalog_reconciliation", Set.of("reconciliation_pk"));

    private ReferenceBuildReproducibilityVerifier() {}

    public static void main(String[] args) throws Exception {
        Config config = Config.parse(args);
        if (config.help) {
            System.out.println("Usage: ReferenceBuildReproducibilityVerifier --db <primary.db> "
                    + "--rebuild-db <independent.db> --build <id> [--output <manifest.json>]");
            return;
        }
        require(config.rebuildDatabase != null, "--rebuild-db is required");
        Path primary = config.database.toAbsolutePath().normalize();
        Path rebuild = config.rebuildDatabase.toAbsolutePath().normalize();
        Manifest manifest = new Manifest();
        manifest.buildId = config.buildId;
        manifest.completedAt = Instant.now().toString();
        manifest.primaryDatabase = primary.toString();
        manifest.rebuildDatabase = rebuild.toString();
        manifest.primaryDatabaseSha256 = sha256(primary);
        manifest.rebuildDatabaseSha256 = sha256(rebuild);

        try (Connection left = openReadOnly(primary); Connection right = openReadOnly(rebuild)) {
            require(buildExists(left, config.buildId), "Primary build does not exist");
            require(buildExists(right, config.buildId), "Independent rebuild does not exist");
            for (String table : TABLES) {
                TableFingerprint primaryTable = fingerprint(left, table, config.buildId);
                TableFingerprint rebuildTable = fingerprint(right, table, config.buildId);
                Comparison comparison = new Comparison();
                comparison.table = table;
                comparison.primaryRows = primaryTable.rows;
                comparison.rebuildRows = rebuildTable.rows;
                comparison.primarySha256 = primaryTable.sha256;
                comparison.rebuildSha256 = rebuildTable.sha256;
                comparison.match = primaryTable.rows == rebuildTable.rows
                        && primaryTable.sha256.equals(rebuildTable.sha256);
                if (!comparison.match) manifest.mismatches.add(table);
                manifest.tables.add(comparison);
            }
        }
        manifest.status = manifest.mismatches.isEmpty()
                ? "DETERMINISTIC_REBUILD_MATCH" : "DETERMINISTIC_REBUILD_MISMATCH";
        manifest.tablesCompared = manifest.tables.size();
        manifest.rowsCompared = manifest.tables.stream().mapToLong(row -> row.primaryRows).sum();
        Path output = config.output.toAbsolutePath().normalize();
        Files.createDirectories(output.getParent());
        MAPPER.writeValue(output.toFile(), manifest);
        Path report = output.resolveSibling("deterministic_rebuild_report.md");
        Files.writeString(report, render(manifest), StandardCharsets.UTF_8);
        System.out.println("Reproducibility " + manifest.status);
        System.out.println("  tables:      " + manifest.tablesCompared);
        System.out.println("  rows:        " + manifest.rowsCompared);
        System.out.println("  mismatches:  " + manifest.mismatches.size());
        System.out.println("  manifest:    " + output);
        require(manifest.mismatches.isEmpty(), "Independent rebuild differs: " + manifest.mismatches);
    }

    private static TableFingerprint fingerprint(Connection connection, String table, String buildId)
            throws Exception {
        List<Column> columns = columns(connection, table);
        List<String> selected = columns.stream().map(row -> row.name)
                .filter(name -> !VOLATILE_COLUMNS.contains(name))
                .filter(name -> !PATH_COLUMNS.getOrDefault(table, Set.of()).contains(name))
                .filter(name -> !SURROGATE_COLUMNS.getOrDefault(table, Set.of()).contains(name)).toList();
        List<String> ordering = columns.stream().filter(row -> row.primaryKeyPosition > 0)
                .sorted(Comparator.comparingInt(row -> row.primaryKeyPosition))
                .map(row -> row.name).filter(selected::contains).toList();
        if (ordering.isEmpty()) ordering = selected;
        String sql = "SELECT " + String.join(",", selected) + " FROM " + table
                + " WHERE build_id='" + buildId.replace("'", "''") + "' ORDER BY "
                + String.join(",", ordering);
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        update(digest, table);
        for (String name : selected) update(digest, name);
        long count = 0;
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(sql)) {
            ResultSetMetaData metadata = rows.getMetaData();
            while (rows.next()) {
                count++;
                for (int index = 1; index <= metadata.getColumnCount(); index++) {
                    Object value = rows.getObject(index);
                    if (value == null) {
                        digest.update((byte) 0);
                    } else if (value instanceof byte[] bytes) {
                        digest.update((byte) 1);
                        digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                        digest.update(bytes);
                    } else {
                        digest.update((byte) 2);
                        String name = metadata.getColumnName(index);
                        update(digest, canonicalValue(name, value));
                    }
                }
            }
        }
        TableFingerprint result = new TableFingerprint();
        result.rows = count;
        result.sha256 = hex(digest.digest());
        return result;
    }

    private static String canonicalValue(String columnName, Object value) {
        if (!(value instanceof String text) || !columnName.endsWith("_json")) {
            return value.toString();
        }
        try {
            StringBuilder result = new StringBuilder(text.length());
            appendCanonicalJson(MAPPER.readTree(text), result);
            return result.toString();
        } catch (Exception ignored) {
            return text;
        }
    }

    private static void appendCanonicalJson(JsonNode node, StringBuilder target) {
        if (node == null || node.isNull()) {
            target.append("null");
        } else if (node.isObject()) {
            target.append('{');
            List<String> names = new ArrayList<>();
            node.fieldNames().forEachRemaining(names::add);
            names.sort(String::compareTo);
            boolean first = true;
            for (String name : names) {
                if (!first) target.append(',');
                first = false;
                try {
                    target.append(MAPPER.writeValueAsString(name));
                } catch (Exception exception) {
                    throw new IllegalStateException(exception);
                }
                target.append(':');
                appendCanonicalJson(node.get(name), target);
            }
            target.append('}');
        } else if (node.isArray()) {
            target.append('[');
            for (int index = 0; index < node.size(); index++) {
                if (index > 0) target.append(',');
                appendCanonicalJson(node.get(index), target);
            }
            target.append(']');
        } else {
            target.append(node.toString());
        }
    }

    private static List<Column> columns(Connection connection, String table) throws Exception {
        List<Column> result = new ArrayList<>();
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("PRAGMA table_info(" + table + ")")) {
            while (rows.next()) {
                Column value = new Column();
                value.name = rows.getString("name");
                value.primaryKeyPosition = rows.getInt("pk");
                result.add(value);
            }
        }
        require(!result.isEmpty(), "Missing comparison table " + table);
        return result;
    }

    private static boolean buildExists(Connection connection, String buildId) throws Exception {
        try (var statement = connection.prepareStatement("SELECT COUNT(*) FROM ref_build WHERE build_id=?")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) { return rows.next() && rows.getLong(1) == 1; }
        }
    }

    private static Connection openReadOnly(Path database) throws Exception {
        return DriverManager.getConnection("jdbc:sqlite:file:"
                + database.toString().replace('\\', '/') + "?mode=ro");
    }

    private static void update(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
        digest.update(bytes);
    }

    private static String sha256(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (var input = Files.newInputStream(path)) {
            byte[] buffer = new byte[1024 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) digest.update(buffer, 0, read);
        }
        return hex(digest.digest());
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) result.append(String.format("%02x", value));
        return result.toString();
    }

    private static String render(Manifest manifest) {
        StringBuilder result = new StringBuilder("# Deterministic reference-build comparison\n\n")
                .append("- **Build:** `").append(manifest.buildId).append("`\n")
                .append("- **Status:** `").append(manifest.status).append("`\n")
                .append("- **Tables compared:** ").append(manifest.tablesCompared).append("\n")
                .append("- **Primary rows compared:** ").append(manifest.rowsCompared).append("\n")
                .append("- **Mismatches:** ").append(manifest.mismatches.size()).append("\n\n")
                .append("| Table | Primary rows | Rebuild rows | Match |\n")
                .append("|---|---:|---:|---|\n");
        for (Comparison row : manifest.tables) {
            result.append("| `").append(row.table).append("` | ").append(row.primaryRows)
                    .append(" | ").append(row.rebuildRows).append(" | ")
                    .append(row.match ? "yes" : "**NO**").append(" |\n");
        }
        return result.toString();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private static final class Column { String name; int primaryKeyPosition; }
    private static final class TableFingerprint { long rows; String sha256; }

    public static final class Comparison {
        public String table;
        public long primaryRows;
        public long rebuildRows;
        public String primarySha256;
        public String rebuildSha256;
        public boolean match;
    }

    public static final class Manifest {
        public String buildId;
        public String completedAt;
        public String status;
        public String primaryDatabase;
        public String rebuildDatabase;
        public String primaryDatabaseSha256;
        public String rebuildDatabaseSha256;
        public long tablesCompared;
        public long rowsCompared;
        public List<String> mismatches = new ArrayList<>();
        public List<Comparison> tables = new ArrayList<>();
    }

    private static final class Config {
        Path database;
        Path rebuildDatabase;
        String buildId;
        Path output;
        boolean outputExplicit;
        boolean help;

        static Config parse(String[] args) {
            Config result = new Config();
            for (int index = 0; index < args.length; index++) {
                switch (args[index]) {
                    case "--db" -> result.database = Path.of(args[++index]);
                    case "--rebuild-db" -> result.rebuildDatabase = Path.of(args[++index]);
                    case "--build" -> result.buildId = args[++index];
                    case "--output" -> { result.output = Path.of(args[++index]); result.outputExplicit = true; }
                    case "--help", "-h" -> result.help = true;
                    default -> throw new IllegalArgumentException("Unknown argument: " + args[index]);
                }
            }
            if (!result.outputExplicit) result.output = result.database.toAbsolutePath().getParent().resolve("staging").resolve(result.buildId).resolve("validation").resolve("deterministic_rebuild_manifest.json");
                        if (!result.help && result.database == null) throw new IllegalArgumentException("--db is required");
            if (!result.help && result.buildId == null) throw new IllegalArgumentException("--build is required");
            return result;
        }
    }
}
