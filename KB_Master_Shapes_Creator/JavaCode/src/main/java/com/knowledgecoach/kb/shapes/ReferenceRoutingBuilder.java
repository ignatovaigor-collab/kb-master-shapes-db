package com.knowledgecoach.kb.shapes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * Step 11.6 compiler for native, verified-shared KBCR, and title-scoped AID routing.
 *
 * <p>The relational reference corpus is authoritative. This builder never reads the old fingerprint
 * libraries to decide membership. It verifies KBCR lineage with same-code, same-description,
 * identical rule-profile, and compatible table-structure evidence. AID documents are deliberately
 * routed to a title-qualified collection. All database changes and validation rows commit in one
 * transaction; the compatibility export is generated from those SQL-backed decisions.</p>
 */
public final class ReferenceRoutingBuilder {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);
    private static final double MIN_KBCR_TABLE_COVERAGE = 0.80;
    private static final int BATCH_SIZE = 1_000;

    private static List<PrefixRoute> prefixRoutes(RoutingConfig routing) {
        List<PrefixRoute> routes = new ArrayList<>();
        for (String title : routing.titles()) {
            for (String prefix : routing.nativePrefixes(title)) {
                routes.add(new PrefixRoute(title, prefix + "-", title, "NATIVE_PREFIX", 100));
            }
        }
        for (String title : routing.sharedKbcrTitles()) {
            routes.add(new PrefixRoute(title, "KBCR-", "Shared/KBCR", "SHARED_KBCR_PREFIX", 200));
        }
        for (String title : routing.titles()) {
            routes.add(new PrefixRoute(title, "AID-", "Shared/AID_entries/" + title,
                    "TITLE_SCOPED_AID_PREFIX", 150));
        }
        return routes;
    }

    private ReferenceRoutingBuilder() {}

    public static void main(String[] args) throws Exception {
        Config config = Config.parse(args);
        if (config.help) {
            System.out.println("Usage: ReferenceRoutingBuilder --db <path> --routing-config <routing.json> "
                    + "[--build <id>] [--legacy-master-shapes <path>]");
            return;
        }

        RoutingConfig routing = RoutingConfig.load(config.routingConfig);
        Path databasePath = config.database.toAbsolutePath().normalize();
        RoutingResult result;
        try (InheritanceDatabase database = InheritanceDatabase.open(databasePath)) {
            String buildId = config.buildId == null ? onlyBuildId(databasePath) : config.buildId;
            database.requireMutableBuild(buildId);
            result = database.inTransaction(connection -> buildRouting(connection, buildId, routing));
            database.checkpointWal();
        }

        Path corpusRoot = databasePath.getParent();
        require(corpusRoot != null, "Database must have a parent directory");
        Path buildRoot = corpusRoot.resolve("staging").resolve(result.buildId);
        Path validationRoot = buildRoot.resolve("validation");
        Path exportRoot = buildRoot.resolve("exports").resolve("MASTER_SHAPES");
        Files.createDirectories(validationRoot);
        exportCompatibility(result, exportRoot, config.legacyMasterShapes != null
                ? config.legacyMasterShapes.toAbsolutePath().normalize()
                : buildRoot.resolve("legacy_master_shapes_not_provided"));

        RoutingManifest manifest = RoutingManifest.from(result);
        manifest.completedAt = Instant.now().toString();
        manifest.status = "REFERENCE_ROUTING_COMPLETE";
        manifest.databasePath = databasePath.toString();
        manifest.databaseSha256 = sha256(databasePath);
        manifest.exportRoot = exportRoot.toString();
        manifest.legacyRoutingIndexMatched = result.legacyRoutingIndexMatched;
        Path manifestPath = validationRoot.resolve("reference_routing_manifest.json");
        Path reportPath = validationRoot.resolve("reference_routing_report.md");
        MAPPER.writeValue(manifestPath.toFile(), manifest);
        Files.writeString(reportPath, renderReport(manifest), StandardCharsets.UTF_8);

        System.out.println("Reference routing " + manifest.status);
        System.out.println("  build:               " + result.buildId);
        System.out.println("  prefix routes:       " + result.prefixRoutes.size());
        System.out.println("  form routes:         " + result.formRoutes.size());
        System.out.println("  KBCR memberships:    " + result.kbcrMemberships.size());
        System.out.println("  AID memberships:     " + result.aidMemberships.size());
        System.out.println("  repaired coordinates:" + result.coordinatesUpdated);
        System.out.println("  validations:         " + result.validations.size() + " passed");
        System.out.println("  export:              " + exportRoot);
        System.out.println("  report:              " + reportPath);
    }

    private static RoutingResult buildRouting(
            Connection connection, String buildId, RoutingConfig routing) throws Exception {
        require("STAGING".equals(buildStatus(connection, buildId)),
                "Routing can only be rebuilt while the reference build is STAGING");
        RoutingResult result = new RoutingResult();
        result.routing = routing;
        result.buildId = buildId;
        result.startedAt = Instant.now().toString();
        result.documents.addAll(loadDocuments(connection, buildId));
        int expectedDocuments = BuildManifestExpectations.load(connection, buildId).documents;
        require(result.documents.size() == expectedDocuments,
                "Expected " + expectedDocuments + " manifest documents; found "
                        + result.documents.size());

        clearRouting(connection, buildId);
        result.coordinatesUpdated = repairCoordinatesAndBuildProfiles(connection, buildId, result.documents);
        Map<String, SharedEvidence> kbcrEvidence = verifyKbcrGroups(result.documents, routing);
        createRoutesAndMemberships(result, kbcrEvidence);
        insertRoutes(connection, buildId, result);
        insertMemberships(connection, buildId, result);
        validate(connection, result, kbcrEvidence);
        return result;
    }

    private static List<DocumentRow> loadDocuments(Connection connection, String buildId) throws Exception {
        Map<Long, DocumentRow> documents = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT document_id, source_title, family, form_code, landlord_uri, form_uri,
                       object_count, control_count, rule_count
                FROM ref_document WHERE build_id=? ORDER BY document_id""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    DocumentRow row = new DocumentRow();
                    row.documentId = rows.getLong(1);
                    row.sourceTitle = rows.getString(2);
                    row.prefix = rows.getString(3);
                    row.formCode = rows.getString(4);
                    row.landlordUri = rows.getString(5);
                    row.formUri = rows.getString(6);
                    row.objectCount = rows.getLong(7);
                    row.controlCount = rows.getLong(8);
                    row.ruleCount = rows.getLong(9);
                    documents.put(row.documentId, row);
                }
            }
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT document_id, metadata_key, metadata_value
                FROM ref_metadata_entry WHERE build_id=? ORDER BY document_id, metadata_key""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    DocumentRow document = documents.get(rows.getLong(1));
                    if (document != null) document.metadata.put(rows.getString(2), rows.getString(3));
                }
            }
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT document_id, rule_id, COUNT(*)
                FROM ref_rule_instance WHERE build_id=?
                GROUP BY document_id, rule_id ORDER BY document_id, rule_id""")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    DocumentRow document = documents.get(rows.getLong(1));
                    if (document != null) document.ruleProfile.put(rows.getString(2), rows.getInt(3));
                }
            }
        }
        return new ArrayList<>(documents.values());
    }

    private static long repairCoordinatesAndBuildProfiles(
            Connection connection, String buildId, List<DocumentRow> documents) throws Exception {
        long updated = 0;
        try (PreparedStatement select = connection.prepareStatement("""
                SELECT object_pk, parent_object_pk, object_type,
                       table_ordinal, row_ordinal, cell_ordinal
                FROM ref_document_object
                WHERE build_id=? AND document_id=? AND source_layer='CANONICAL'
                ORDER BY sequence_index, object_pk""");
             PreparedStatement update = connection.prepareStatement("""
                UPDATE ref_document_object
                SET table_ordinal=?, row_ordinal=?, cell_ordinal=?
                WHERE build_id=? AND object_pk=?""")) {
            int pending = 0;
            for (DocumentRow document : documents) {
                select.setString(1, buildId);
                select.setLong(2, document.documentId);
                List<ObjectRow> objects = new ArrayList<>();
                Map<Long, ObjectRow> byPk = new HashMap<>();
                try (ResultSet rows = select.executeQuery()) {
                    while (rows.next()) {
                        ObjectRow object = new ObjectRow(
                                rows.getLong(1), nullableLong(rows, 2),
                                rows.getString(3).toLowerCase(Locale.ROOT),
                                nullableInt(rows, 4), nullableInt(rows, 5), nullableInt(rows, 6));
                        objects.add(object);
                        byPk.put(object.objectPk, object);
                    }
                }

                Map<Long, ObjectCoordinate> coordinates = new HashMap<>();
                Map<Long, List<Long>> rowsByTable = new LinkedHashMap<>();
                Map<Long, Integer> cellsByRow = new HashMap<>();
                int tableCounter = 0;
                for (ObjectRow object : objects) {
                    if ("table".equals(object.type)) {
                        coordinates.put(object.objectPk,
                                new ObjectCoordinate(++tableCounter, null, null, object.objectPk, null));
                        rowsByTable.put(object.objectPk, new ArrayList<>());
                    }
                }
                Map<Long, Integer> rowCounters = new HashMap<>();
                for (ObjectRow object : objects) {
                    if ("table_row".equals(object.type) || "tablerow".equals(object.type)) {
                        ObjectCoordinate table = object.parentPk == null ? null : coordinates.get(object.parentPk);
                        require(table != null && table.tablePk != null,
                                "Table row parent is not a table: object " + object.objectPk);
                        int row = rowCounters.merge(table.tablePk, 1, Integer::sum);
                        coordinates.put(object.objectPk,
                                new ObjectCoordinate(table.table, row, null, table.tablePk, object.objectPk));
                        rowsByTable.get(table.tablePk).add(object.objectPk);
                    }
                }
                Map<Long, Integer> cellCounters = new HashMap<>();
                for (ObjectRow object : objects) {
                    if ("table_cell".equals(object.type) || "tablecell".equals(object.type)) {
                        ObjectCoordinate row = object.parentPk == null ? null : coordinates.get(object.parentPk);
                        require(row != null && row.rowPk != null,
                                "Table cell parent is not a row: object " + object.objectPk);
                        int cell = cellCounters.merge(row.rowPk, 1, Integer::sum);
                        coordinates.put(object.objectPk,
                                new ObjectCoordinate(row.table, row.row, cell, row.tablePk, row.rowPk));
                        cellsByRow.merge(row.rowPk, 1, Integer::sum);
                    }
                }
                for (ObjectRow object : objects) {
                    ObjectCoordinate coordinate = resolveCoordinate(object, byPk, coordinates, new LinkedHashSet<>());
                    if (!equal(object.oldTable, coordinate.table)
                            || !equal(object.oldRow, coordinate.row)
                            || !equal(object.oldCell, coordinate.cell)) {
                        setInteger(update, 1, coordinate.table);
                        setInteger(update, 2, coordinate.row);
                        setInteger(update, 3, coordinate.cell);
                        update.setString(4, buildId);
                        update.setLong(5, object.objectPk);
                        update.addBatch();
                        updated++;
                        if (++pending == BATCH_SIZE) { update.executeBatch(); pending = 0; }
                    }
                }
                for (Map.Entry<Long, List<Long>> table : rowsByTable.entrySet()) {
                    List<Integer> vector = new ArrayList<>();
                    for (Long rowPk : table.getValue()) vector.add(cellsByRow.getOrDefault(rowPk, 0));
                    document.tableProfile.add(vector);
                }
            }
            if (pending > 0) update.executeBatch();
        }
        return updated;
    }

    private static ObjectCoordinate resolveCoordinate(
            ObjectRow object, Map<Long, ObjectRow> byPk,
            Map<Long, ObjectCoordinate> coordinates, Set<Long> visiting) {
        ObjectCoordinate known = coordinates.get(object.objectPk);
        if (known != null) return known;
        require(visiting.add(object.objectPk), "Cycle in canonical parent graph at " + object.objectPk);
        ObjectCoordinate result;
        if (object.parentPk == null) {
            result = new ObjectCoordinate(null, null, null, null, null);
        } else {
            ObjectRow parent = byPk.get(object.parentPk);
            require(parent != null, "Missing canonical parent " + object.parentPk);
            result = resolveCoordinate(parent, byPk, coordinates, visiting);
        }
        visiting.remove(object.objectPk);
        coordinates.put(object.objectPk, result);
        return result;
    }

    private static Map<String, SharedEvidence> verifyKbcrGroups(
            List<DocumentRow> documents, RoutingConfig routing) throws Exception {
        Map<String, List<DocumentRow>> groups = new TreeMap<>();
        for (DocumentRow document : documents) {
            if ("KBCR".equals(document.prefix)) {
                groups.computeIfAbsent(document.formCode, ignored -> new ArrayList<>()).add(document);
            }
        }
        Set<String> requiredTitles = new LinkedHashSet<>(routing.sharedKbcrTitles());
        String titleCount = switch (requiredTitles.size()) {
            case 2 -> "two";
            case 3 -> "three";
            default -> String.valueOf(requiredTitles.size());
        };
        Map<String, SharedEvidence> result = new TreeMap<>();
        for (Map.Entry<String, List<DocumentRow>> entry : groups.entrySet()) {
            String formCode = entry.getKey();
            List<DocumentRow> members = entry.getValue();
            Set<String> titles = new LinkedHashSet<>();
            for (DocumentRow member : members) titles.add(member.sourceTitle);
            require(members.size() == requiredTitles.size() && titles.equals(requiredTitles),
                    formCode + " must occur exactly once in each shared title " + requiredTitles);
            for (DocumentRow member : members) {
                require(formCode.equals(member.metadata.get("taakc:indexName")),
                        formCode + " metadata indexName does not match the form code in " + member.sourceTitle);
            }
            String description = normalized(members.get(0).metadata.get("taakc:workPaperDescription"));
            require(description != null, formCode + " has no work-paper description");
            for (DocumentRow member : members) {
                require(description.equals(normalized(member.metadata.get("taakc:workPaperDescription"))),
                        formCode + " descriptions differ across titles");
                require(members.get(0).ruleProfile.equals(member.ruleProfile),
                        formCode + " rule profiles differ across titles");
            }
            double minimumCoverage = 1.0;
            for (int i = 0; i < members.size(); i++) {
                for (int j = i + 1; j < members.size(); j++) {
                    minimumCoverage = Math.min(minimumCoverage,
                            tableCoverage(members.get(i).tableProfile, members.get(j).tableProfile));
                }
            }
            require(minimumCoverage >= MIN_KBCR_TABLE_COVERAGE,
                    formCode + " table-shape coverage " + minimumCoverage
                            + " is below " + MIN_KBCR_TABLE_COVERAGE);
            SharedEvidence evidence = new SharedEvidence();
            evidence.formCode = formCode;
            evidence.titles.addAll(titles.stream().sorted().toList());
            evidence.descriptionSha256 = sha256Text(description);
            evidence.ruleProfileSha256 = sha256Text(MAPPER.writeValueAsString(members.get(0).ruleProfile));
            evidence.identicalRuleProfile = true;
            evidence.minimumPairTableCoverage = minimumCoverage;
            evidence.minimumRequiredCoverage = MIN_KBCR_TABLE_COVERAGE;
            evidence.decision = "VERIFIED_SHARED";
            evidence.reason = "same code and metadata lineage across " + titleCount
                    + " titles; identical rule profile; compatible table structures";
            result.put(formCode, evidence);
        }
        return result;
    }

    private static void createRoutesAndMemberships(
            RoutingResult result, Map<String, SharedEvidence> kbcrEvidence) throws Exception {
        for (PrefixRoute prefix : prefixRoutes(result.routing)) {
            long count = result.documents.stream()
                    .filter(document -> document.sourceTitle.equals(prefix.sourceTitle)
                            && document.formCode.startsWith(prefix.formPrefix))
                    .count();
            require(count > 0, "Prefix route has no documents: " + prefix);
            RouteRow row = new RouteRow();
            row.sourceTitle = prefix.sourceTitle;
            row.formPrefix = prefix.formPrefix;
            row.family = prefix.family;
            row.routeType = prefix.routeType;
            row.priority = prefix.priority;
            row.evidence.put("authority", "ref_document");
            row.evidence.put("matchingDocumentCount", count);
            row.evidence.put("decision", prefix.routeType);
            result.prefixRoutes.add(row);
        }

        Map<String, Integer> aidCodeTitleCounts = new HashMap<>();
        for (DocumentRow document : result.documents) {
            if ("AID".equals(document.prefix)) {
                aidCodeTitleCounts.merge(document.formCode, 1, Integer::sum);
            }
        }
        for (DocumentRow document : result.documents) {
            RouteRow route = new RouteRow();
            route.sourceTitle = document.sourceTitle;
            route.formPrefix = document.prefix + "-";
            route.formCode = document.formCode;
            route.priority = 300;
            route.evidence.put("authority", "ref_document");
            route.evidence.put("documentId", document.documentId);
            route.evidence.put("landlordUri", document.landlordUri);
            route.evidence.put("formUri", document.formUri);
            route.evidence.put("ruleCount", document.ruleCount);
            route.evidence.put("tableCount", document.tableProfile.size());
            if ("KBCR".equals(document.prefix)) {
                route.family = "Shared/KBCR";
                route.routeType = "SHARED_KBCR_FORM";
                route.evidence.put("sharedEvidence", kbcrEvidence.get(document.formCode));
                MembershipRow membership = membership(document, "Shared/KBCR", "VERIFIED_SHARED");
                membership.evidence.put("sharedEvidence", kbcrEvidence.get(document.formCode));
                result.kbcrMemberships.add(membership);
            } else if ("AID".equals(document.prefix)) {
                route.family = "Shared/AID_entries/" + document.sourceTitle;
                route.routeType = "TITLE_SCOPED_AID_FORM";
                route.evidence.put("sameCodeTitleOccurrences", aidCodeTitleCounts.get(document.formCode));
                route.evidence.put("decision", "keep title-specific until explicit lineage and structural evidence prove same real form");
                MembershipRow membership = membership(document, route.family, "TITLE_SCOPED");
                membership.evidence.put("sameCodeTitleOccurrences", aidCodeTitleCounts.get(document.formCode));
                membership.evidence.put("reason", "AID code alone is not lineage; title-qualified membership prevents cross-title collisions");
                result.aidMemberships.add(membership);
            } else {
                route.family = document.sourceTitle;
                route.routeType = "NATIVE_FORM";
                route.evidence.put("decision", "native prefix and source title agree");
                require(validNative(result.routing, document),
                        "Invalid native route: " + document.sourceTitle + "/" + document.formCode);
            }
            result.formRoutes.add(route);
        }
    }

    private static MembershipRow membership(DocumentRow document, String collection, String status) {
        MembershipRow result = new MembershipRow();
        result.collectionName = collection;
        result.sourceTitle = document.sourceTitle;
        result.formCode = document.formCode;
        result.documentId = document.documentId;
        result.membershipStatus = status;
        result.evidence.put("documentId", document.documentId);
        result.evidence.put("formCode", document.formCode);
        result.evidence.put("sourceTitle", document.sourceTitle);
        result.evidence.put("landlordUri", document.landlordUri);
        result.evidence.put("formUri", document.formUri);
        return result;
    }

    private static boolean validNative(RoutingConfig routing, DocumentRow document) {
        return routing.nativePrefixes(document.sourceTitle).contains(document.prefix);
    }

    private static void insertRoutes(Connection connection, String buildId, RoutingResult result) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_family_route(
                    build_id, source_title, form_prefix, form_code, family,
                    route_type, priority, evidence_json)
                VALUES(?,?,?,?,?,?,?,?)""")) {
            for (RouteRow row : concat(result.prefixRoutes, result.formRoutes)) {
                statement.setString(1, buildId);
                statement.setString(2, row.sourceTitle);
                statement.setString(3, row.formPrefix);
                setString(statement, 4, row.formCode);
                statement.setString(5, row.family);
                statement.setString(6, row.routeType);
                statement.setInt(7, row.priority);
                statement.setString(8, MAPPER.writeValueAsString(row.evidence));
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static void insertMemberships(
            Connection connection, String buildId, RoutingResult result) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_shared_membership(
                    build_id, collection_name, source_title, form_code, document_id,
                    membership_status, evidence_json)
                VALUES(?,?,?,?,?,?,?)""")) {
            for (MembershipRow row : concat(result.kbcrMemberships, result.aidMemberships)) {
                statement.setString(1, buildId);
                statement.setString(2, row.collectionName);
                statement.setString(3, row.sourceTitle);
                statement.setString(4, row.formCode);
                statement.setLong(5, row.documentId);
                statement.setString(6, row.membershipStatus);
                statement.setString(7, MAPPER.writeValueAsString(row.evidence));
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static void validate(
            Connection connection, RoutingResult result, Map<String, SharedEvidence> kbcrEvidence)
            throws Exception {
        String buildId = result.buildId;
        List<ValidationRow> validations = new ArrayList<>();
        validations.add(new ValidationRow("routing_prefix_routes", result.prefixRoutes.size(),
                scalar(connection, "SELECT COUNT(*) FROM ref_family_route WHERE build_id=? AND form_code IS NULL", buildId)));
        validations.add(new ValidationRow("routing_form_routes", result.documents.size(),
                scalar(connection, "SELECT COUNT(*) FROM ref_family_route WHERE build_id=? AND form_code IS NOT NULL", buildId)));
        validations.add(new ValidationRow("routing_document_coverage", result.documents.size(),
                scalar(connection, "SELECT COUNT(DISTINCT form_code || char(31) || source_title) FROM ref_family_route WHERE build_id=? AND form_code IS NOT NULL", buildId)));
        validations.add(new ValidationRow("routing_kbcr_memberships", result.kbcrMemberships.size(),
                scalar(connection, "SELECT COUNT(*) FROM ref_shared_membership WHERE build_id=? AND collection_name='Shared/KBCR' AND membership_status='VERIFIED_SHARED'", buildId)));
        validations.add(new ValidationRow("routing_kbcr_groups",
                result.documents.stream().filter(document -> "KBCR".equals(document.prefix))
                        .map(document -> document.formCode).distinct().count(),
                kbcrEvidence.size()));
        validations.add(new ValidationRow("routing_aid_memberships", result.aidMemberships.size(),
                scalar(connection, "SELECT COUNT(*) FROM ref_shared_membership WHERE build_id=? AND collection_name LIKE 'Shared/AID_entries/%' AND membership_status='TITLE_SCOPED'", buildId)));
        // Name kept from the first corpus: titles outside the shared set must hold no KBCR membership.
        String sharedTitles = result.routing.sharedKbcrTitles().stream()
                .map(title -> "'" + title.replace("'", "''") + "'")
                .collect(Collectors.joining(","));
        validations.add(new ValidationRow("routing_audit_kbcr_exclusions", 0,
                scalar(connection, "SELECT COUNT(*) FROM ref_shared_membership WHERE build_id=? AND collection_name='Shared/KBCR' AND source_title NOT IN (" + sharedTitles + ")", buildId)));
        validations.add(new ValidationRow("routing_table_rows_coordinated",
                scalar(connection, "SELECT COUNT(*) FROM ref_document_object WHERE build_id=? AND source_layer='CANONICAL' AND object_type='table_row'", buildId),
                scalar(connection, "SELECT COUNT(*) FROM ref_document_object WHERE build_id=? AND source_layer='CANONICAL' AND object_type='table_row' AND row_ordinal IS NOT NULL", buildId)));
        validations.add(new ValidationRow("routing_table_cells_coordinated",
                scalar(connection, "SELECT COUNT(*) FROM ref_document_object WHERE build_id=? AND source_layer='CANONICAL' AND object_type='table_cell'", buildId),
                scalar(connection, "SELECT COUNT(*) FROM ref_document_object WHERE build_id=? AND source_layer='CANONICAL' AND object_type='table_cell' AND cell_ordinal IS NOT NULL", buildId)));
        long fkErrors = 0;
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("PRAGMA foreign_key_check")) {
            while (rows.next()) fkErrors++;
        }
        validations.add(new ValidationRow("routing_foreign_key_check", 0, fkErrors));

        for (ValidationRow validation : validations) {
            require(validation.expected == validation.actual,
                    validation.name + " failed: expected " + validation.expected
                            + ", actual " + validation.actual);
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO ref_build_validation(
                    build_id, validation_name, status, expected_count,
                    actual_count, detail_text)
                VALUES(?,?,?,?,?,?)""")) {
            for (ValidationRow validation : validations) {
                statement.setString(1, buildId);
                statement.setString(2, validation.name);
                statement.setString(3, "PASSED");
                statement.setLong(4, validation.expected);
                statement.setLong(5, validation.actual);
                statement.setString(6, "Relational routing compiler gate passed");
                statement.addBatch();
            }
            statement.executeBatch();
        }
        result.validations.addAll(validations);
    }

    private static void clearRouting(Connection connection, String buildId) throws SQLException {
        for (String sql : List.of(
                "DELETE FROM ref_shared_membership WHERE build_id=?",
                "DELETE FROM ref_family_route WHERE build_id=?",
                "DELETE FROM ref_build_validation WHERE build_id=? AND validation_name LIKE 'routing_%'")) {
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setString(1, buildId);
                statement.executeUpdate();
            }
        }
    }

    private static void exportCompatibility(
            RoutingResult result, Path exportRoot, Path legacyRoot) throws Exception {
        Path parent = exportRoot.getParent();
        require(parent != null, "Export root has no parent");
        Files.createDirectories(parent);
        Path building = parent.resolve("MASTER_SHAPES.building");
        deleteTree(building);
        Files.createDirectories(building);

        for (String family : result.routing.titles()) {
            ArrayNode rows = MAPPER.createArrayNode();
            result.formRoutes.stream()
                    .filter(route -> "NATIVE_FORM".equals(route.routeType) && family.equals(route.family))
                    .sorted(Comparator.comparing(route -> route.formCode))
                    .forEach(route -> rows.add(routeJson(route)));
            writeJson(building.resolve(family).resolve("RouteMembership.json"), rows);
        }

        ArrayNode kbcr = MAPPER.createArrayNode();
        result.kbcrMemberships.stream()
                .sorted(Comparator.comparing((MembershipRow row) -> row.formCode)
                        .thenComparing(row -> row.sourceTitle))
                .forEach(row -> kbcr.add(membershipJson(row)));
        writeJson(building.resolve("Shared").resolve("KBCR_membership.json"), kbcr);

        for (String title : result.routing.titles()) {
            ArrayNode aid = MAPPER.createArrayNode();
            result.aidMemberships.stream().filter(row -> title.equals(row.sourceTitle))
                    .sorted(Comparator.comparing(row -> row.formCode))
                    .forEach(row -> aid.add(membershipJson(row)));
            writeJson(building.resolve("Shared").resolve("AID_entries")
                    .resolve(title + "_membership.json"), aid);
        }

        LinkedHashMap<String, String> legacyIndex = new LinkedHashMap<>();
        for (String title : result.routing.titles()) {
            String prefixes = result.routing.nativePrefixes(title).stream()
                    .map(prefix -> prefix + "-").collect(Collectors.joining("/"));
            legacyIndex.put(prefixes, title + "/");
        }
        legacyIndex.put("KBCR-", "Shared/KBCR_* (merged "
                + String.join("+", result.routing.sharedKbcrTitles()) + ")");
        legacyIndex.put("AID-", "Shared/AID_entries/<Title>_* (kept separate; see AID_FormGroups.json)");
        Path indexPath = building.resolve("_index").resolve("FamilyRoutingIndex.json");
        writeJson(indexPath, MAPPER.valueToTree(legacyIndex));

        Path oldIndex = legacyRoot.resolve("_index").resolve("FamilyRoutingIndex.json");
        result.legacyRoutingIndexMatched = Files.isRegularFile(oldIndex)
                && MAPPER.readTree(oldIndex.toFile()).equals(MAPPER.valueToTree(legacyIndex));
        ObjectNode manifest = MAPPER.createObjectNode();
        manifest.put("buildId", result.buildId);
        manifest.put("generatedAt", Instant.now().toString());
        manifest.put("authority", "kc_inheritance.db/ref_family_route + ref_shared_membership");
        manifest.put("prefixRoutes", result.prefixRoutes.size());
        manifest.put("formRoutes", result.formRoutes.size());
        manifest.put("kbcrMemberships", result.kbcrMemberships.size());
        manifest.put("aidMemberships", result.aidMemberships.size());
        manifest.put("legacyRoutingIndexMatched", result.legacyRoutingIndexMatched);
        manifest.put("note", "Shape/form/option compatibility files are generated in Step 11.7 from SQL templates; this export establishes the SQL-backed folder and routing membership layer.");
        writeJson(building.resolve("_index").resolve("RelationalRoutingManifest.json"), manifest);

        deleteTree(exportRoot);
        try {
            Files.move(building, exportRoot, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(building, exportRoot);
        }
    }

    private static ObjectNode routeJson(RouteRow row) {
        ObjectNode json = MAPPER.createObjectNode();
        json.put("sourceTitle", row.sourceTitle);
        json.put("formPrefix", row.formPrefix);
        json.put("formCode", row.formCode);
        json.put("family", row.family);
        json.put("routeType", row.routeType);
        json.put("priority", row.priority);
        json.set("evidence", MAPPER.valueToTree(row.evidence));
        return json;
    }

    private static ObjectNode membershipJson(MembershipRow row) {
        ObjectNode json = MAPPER.createObjectNode();
        json.put("collectionName", row.collectionName);
        json.put("sourceTitle", row.sourceTitle);
        json.put("formCode", row.formCode);
        json.put("documentId", row.documentId);
        json.put("membershipStatus", row.membershipStatus);
        json.set("evidence", MAPPER.valueToTree(row.evidence));
        return json;
    }

    private static void writeJson(Path path, JsonNode value) throws Exception {
        if (path.getParent() != null) Files.createDirectories(path.getParent());
        MAPPER.writeValue(path.toFile(), value);
    }

    private static String renderReport(RoutingManifest row) {
        return """
                # Relational native and shared routing report

                - Build: `%s`
                - Status: **%s**
                - Database: `%s`
                - Database SHA-256: `%s`
                - Build status after routing: **STAGING / inactive**
                - Compatibility export: `%s`

                | Result | Count |
                |---|---:|
                | Prefix routes | %,d |
                | Document-specific form routes | %,d |
                | Verified shared KBCR memberships | %,d |
                | Title-scoped AID memberships | %,d |
                | Coordinate rows repaired | %,d |
                | Validation gates passed | %,d |

                KBCR sharing was accepted only for form codes that occur once in each configured shared
                title; the metadata index and normalized description agree; the complete rule profile is
                identical; and the minimum pairwise structural-table coverage is at least %.2f. Titles
                outside the shared set contribute no KBCR member.

                Every AID document remains in `Shared/AID_entries/<Title>`. A repeated AID code is not
                treated as lineage. The generated legacy routing index is semantically identical to the
                existing index: **%s**.

                Step 11.6 establishes SQL-backed routing and membership. Step 11.7 will generate the
                legacy form/table/option fingerprint files from relational shapes and anchors.
                """.formatted(row.buildId, row.status, row.databasePath, row.databaseSha256,
                row.exportRoot, row.prefixRoutes, row.formRoutes, row.kbcrMemberships,
                row.aidMemberships, row.coordinatesUpdated, row.validationsPassed,
                MIN_KBCR_TABLE_COVERAGE, row.legacyRoutingIndexMatched);
    }

    private static String onlyBuildId(Path database) throws Exception {
        try (Connection connection = java.sql.DriverManager.getConnection(
                "jdbc:sqlite:file:" + database.toString().replace('\\', '/') + "?mode=ro");
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT build_id FROM ref_build ORDER BY created_at")) {
            require(rows.next(), "No reference build exists");
            String buildId = rows.getString(1);
            require(!rows.next(), "Multiple builds exist; pass --build explicitly");
            return buildId;
        }
    }

    private static String buildStatus(Connection connection, String buildId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT status FROM ref_build WHERE build_id=?")) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) {
                require(rows.next(), "Unknown build: " + buildId);
                return rows.getString(1);
            }
        }
    }

    private static long scalar(Connection connection, String sql, String buildId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, buildId);
            try (ResultSet rows = statement.executeQuery()) { return rows.next() ? rows.getLong(1) : 0; }
        }
    }

    private static double tableCoverage(List<List<Integer>> left, List<List<Integer>> right) {
        Map<String, Integer> a = multiset(left);
        Map<String, Integer> b = multiset(right);
        int intersection = 0;
        for (String key : a.keySet()) intersection += Math.min(a.get(key), b.getOrDefault(key, 0));
        int denominator = Math.min(left.size(), right.size());
        return denominator == 0 ? (left.isEmpty() && right.isEmpty() ? 1.0 : 0.0)
                : (double) intersection / denominator;
    }

    private static Map<String, Integer> multiset(List<List<Integer>> profile) {
        Map<String, Integer> result = new HashMap<>();
        for (List<Integer> row : profile) result.merge(row.toString(), 1, Integer::sum);
        return result;
    }

    private static String normalized(String value) {
        return value == null ? null : value.replaceAll("\\s+", " ").trim().toLowerCase(Locale.ROOT);
    }

    private static Integer nullableInt(ResultSet rows, int column) throws SQLException {
        int value = rows.getInt(column);
        return rows.wasNull() ? null : value;
    }

    private static Long nullableLong(ResultSet rows, int column) throws SQLException {
        long value = rows.getLong(column);
        return rows.wasNull() ? null : value;
    }

    private static boolean equal(Object left, Object right) {
        return left == null ? right == null : left.equals(right);
    }

    private static void setInteger(PreparedStatement statement, int index, Integer value) throws SQLException {
        if (value == null) statement.setNull(index, java.sql.Types.INTEGER);
        else statement.setInt(index, value);
    }

    private static void setString(PreparedStatement statement, int index, String value) throws SQLException {
        if (value == null) statement.setNull(index, java.sql.Types.VARCHAR);
        else statement.setString(index, value);
    }

    @SafeVarargs
    private static <T> List<T> concat(List<T>... lists) {
        List<T> result = new ArrayList<>();
        for (List<T> list : lists) result.addAll(list);
        return result;
    }

    private static void deleteTree(Path root) throws Exception {
        if (!Files.exists(root)) return;
        try (var walk = Files.walk(root)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) deleteWithRetry(path);
        }
    }

    // Windows scanners can hold a freshly written file open for a moment.
    private static void deleteWithRetry(Path path) throws Exception {
        for (int attempt = 1; ; attempt++) {
            try {
                Files.delete(path);
                return;
            } catch (java.io.IOException e) {
                if (attempt == 8) throw e;
                Thread.sleep(150L * attempt);
            }
        }
    }

    private static String sha256(Path file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) >= 0) if (read > 0) digest.update(buffer, 0, read);
        }
        return hex(digest.digest());
    }

    private static String sha256Text(String value) throws Exception {
        return hex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static String hex(byte[] value) {
        StringBuilder result = new StringBuilder(value.length * 2);
        for (byte b : value) result.append(String.format("%02x", b));
        return result.toString();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }

    private record PrefixRoute(String sourceTitle, String formPrefix, String family,
                               String routeType, int priority) {}
    private record ObjectCoordinate(Integer table, Integer row, Integer cell,
                                    Long tablePk, Long rowPk) {}
    private record ObjectRow(long objectPk, Long parentPk, String type,
                             Integer oldTable, Integer oldRow, Integer oldCell) {}
    private record ValidationRow(String name, long expected, long actual) {}

    private static final class DocumentRow {
        long documentId;
        String sourceTitle;
        String prefix;
        String formCode;
        String landlordUri;
        String formUri;
        long objectCount;
        long controlCount;
        long ruleCount;
        Map<String, String> metadata = new TreeMap<>();
        Map<String, Integer> ruleProfile = new TreeMap<>();
        List<List<Integer>> tableProfile = new ArrayList<>();
    }

    public static final class SharedEvidence {
        public String formCode;
        public List<String> titles = new ArrayList<>();
        public String descriptionSha256;
        public String ruleProfileSha256;
        public boolean identicalRuleProfile;
        public double minimumPairTableCoverage;
        public double minimumRequiredCoverage;
        public String decision;
        public String reason;
    }

    private static final class RouteRow {
        String sourceTitle;
        String formPrefix;
        String formCode;
        String family;
        String routeType;
        int priority;
        Map<String, Object> evidence = new LinkedHashMap<>();
    }

    private static final class MembershipRow {
        String collectionName;
        String sourceTitle;
        String formCode;
        long documentId;
        String membershipStatus;
        Map<String, Object> evidence = new LinkedHashMap<>();
    }

    private static final class RoutingResult {
        RoutingConfig routing;
        String buildId;
        String startedAt;
        long coordinatesUpdated;
        boolean legacyRoutingIndexMatched;
        List<DocumentRow> documents = new ArrayList<>();
        List<RouteRow> prefixRoutes = new ArrayList<>();
        List<RouteRow> formRoutes = new ArrayList<>();
        List<MembershipRow> kbcrMemberships = new ArrayList<>();
        List<MembershipRow> aidMemberships = new ArrayList<>();
        List<ValidationRow> validations = new ArrayList<>();
    }

    public static final class RoutingManifest {
        public String buildId;
        public String startedAt;
        public String completedAt;
        public String status;
        public String databasePath;
        public String databaseSha256;
        public String exportRoot;
        public long documents;
        public long prefixRoutes;
        public long formRoutes;
        public long kbcrMemberships;
        public long aidMemberships;
        public long coordinatesUpdated;
        public long validationsPassed;
        public boolean legacyRoutingIndexMatched;

        static RoutingManifest from(RoutingResult result) {
            RoutingManifest row = new RoutingManifest();
            row.buildId = result.buildId;
            row.startedAt = result.startedAt;
            row.documents = result.documents.size();
            row.prefixRoutes = result.prefixRoutes.size();
            row.formRoutes = result.formRoutes.size();
            row.kbcrMemberships = result.kbcrMemberships.size();
            row.aidMemberships = result.aidMemberships.size();
            row.coordinatesUpdated = result.coordinatesUpdated;
            row.validationsPassed = result.validations.size();
            return row;
        }
    }

    private static final class Config {
        Path database;
        String buildId;
        Path legacyMasterShapes;
        Path routingConfig;
        boolean help;

        static Config parse(String[] args) {
            Config result = new Config();
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "--db" -> result.database = Path.of(required(args, ++i, "--db"));
                    case "--build" -> result.buildId = required(args, ++i, "--build");
                    case "--legacy-master-shapes" -> result.legacyMasterShapes =
                            Path.of(required(args, ++i, "--legacy-master-shapes"));
                    case "--routing-config" -> result.routingConfig = Path.of(required(args, ++i, "--routing-config"));
                    case "--help", "-h" -> result.help = true;
                    default -> throw new IllegalArgumentException("Unknown argument: " + args[i]);
                }
            }
                        if (!result.help && result.database == null) throw new IllegalArgumentException("--db is required");
            if (!result.help && result.routingConfig == null) throw new IllegalArgumentException("--routing-config is required");
            return result;
        }

        private static String required(String[] args, int index, String option) {
            if (index >= args.length) throw new IllegalArgumentException(option + " requires a value");
            return args[index];
        }
    }
}
