package com.knowledgecoach.kb.studio.server;

import com.knowledgecoach.kb.studio.assign.ToolLauncher;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Stands in for the processor and shapes jars: it writes the files each command would write, and refuses what they refuse. */
final class FakeKbLauncher implements ToolLauncher {

    static final String BUNDLE = "bundle|shape_a|b1";
    final List<List<String>> calls = new CopyOnWriteArrayList<>();
    final Map<String, Integer> exitCodes = new ConcurrentHashMap<>();
    volatile String blockOn;
    volatile CountDownLatch release = new CountDownLatch(1);
    volatile String publishable = "true";
    volatile String verifyStatus = "DETERMINISTIC_REBUILD_MATCH";
    volatile boolean failAfterPublish;

    static String arg(List<String> command, String name) {
        int i = command.indexOf(name);
        return i < 0 ? null : command.get(i + 1);
    }

    /** Names the tool and its command, such as "processor:all", "shapes:verify" or "publisher". */
    static String key(List<String> command) {
        if (command.contains("-cp")) return "publisher";
        int jar = command.indexOf("-jar");
        String name = Path.of(command.get(jar + 1)).getFileName().toString();
        return (name.contains("processor") ? "processor:" : "shapes:") + command.get(jar + 2);
    }

    List<String> keys() {
        return calls.stream().map(FakeKbLauncher::key).toList();
    }

    @Override
    public int run(List<String> command, Path workDir, Consumer<String> log, BooleanSupplier cancelled) throws Exception {
        calls.add(command);
        String key = key(command);
        log.accept("fake " + key);
        if (key.equals(blockOn)) {
            while (release.getCount() > 0 && !cancelled.getAsBoolean()) Thread.sleep(10);
            if (cancelled.getAsBoolean()) throw new Cancelled();
        }
        Integer exit = exitCodes.get(key);
        if (exit != null && exit != 0) return exit;
        switch (key) {
            case "processor:all" -> processor(command);
            case "shapes:all" -> {
                Path work = Path.of(arg(command, "--work"));
                String build = Path.of(arg(command, "--build-dir")).getFileName().toString();
                if (Files.exists(work.resolve("staging").resolve(build))) {
                    log.accept("Work build already exists");
                    return 1;
                }
                Files.createDirectories(work.resolve("staging").resolve(build).resolve("validation"));
                database(work.resolve("kc_reference.db"), build);
            }
            case "shapes:verify" -> write(validation(command).resolve("deterministic_rebuild_manifest.json"),
                    "{\"status\":\"" + verifyStatus + "\",\"tablesCompared\":33,\"rowsCompared\":2193150,\"mismatches\":[]}");
            case "shapes:validate" -> validate(command);
            case "shapes:publish-check" -> {
                log.accept("Publication readiness check only; database was not modified.");
                log.accept("  build state:        VALIDATING, active=0");
                log.accept("  hash binding:       " + ("true".equals(publishable) ? "MATCH" : "NOT READY"));
                log.accept("  publishable:        " + publishable);
            }
            case "publisher" -> {
                try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + arg(command, "--db")); Statement s = c.createStatement()) {
                    s.executeUpdate("UPDATE ref_build SET status='PUBLISHED', active_flag=1");
                }
                if (failAfterPublish) return 1;
            }
            default -> { }
        }
        return 0;
    }

    private static void processor(List<String> command) throws Exception {
        Path root = Path.of(arg(command, "--root"));
        Path build = root.resolve("KB_OutputResults").resolve("staging").resolve(arg(command, "--build-id"));
        if (Files.exists(build)) throw new IllegalStateException("staging folder exists; the real tool refuses it too");
        write(build.resolve("source_manifest.json"), "{}");
        write(build.resolve("validation").resolve("completeness_manifest.json"),
                "{\"status\":\"COMPLETENESS_GATE_PASSED\",\"documentsAudited\":2,\"actualGroundTruthRules\":10,\"unresolvedObjectReferences\":0,\"errors\":[]}");
    }

    private static Path validation(List<String> command) {
        return Path.of(arg(command, "--work")).resolve("staging").resolve(arg(command, "--build")).resolve("validation");
    }

    private static void validate(List<String> command) throws Exception {
        Path dir = validation(command);
        String build = arg(command, "--build");
        write(dir.resolve("publication_validation_manifest.json"), "{\"status\":\"PUBLICATION_VALIDATION_PASSED\",\"priorPassedValidations\":94,"
                + "\"unresolvedReferences\":1,\"checks\":[{},{}],\"completeTransferBundleKeys\":[\"" + BUNDLE + "\"]}");
        write(dir.resolve("human_signoff_template.json"), "{\"buildId\":\"" + build + "\",\"decision\":\"PENDING\",\"reviewer\":\"\",\"reviewedAt\":\"\","
                + "\"approvedBundleKeys\":[\"" + BUNDLE + "\"],\"reviewOnlyDisposition\":\"\",\"conflictSampleDisposition\":\"\",\"notes\":\"Review it\"}");
        write(dir.resolve("publication_validation_report.md"), "# Publication validation\nAll gates PASS\n");
        write(dir.resolve("completeness_report.md"), "# Completeness\n");
    }

    private static void write(Path file, String text) throws Exception {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    static void database(Path file, String build) throws Exception {
        Files.createDirectories(file.getParent());
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE schema_version (version INTEGER PRIMARY KEY, description TEXT, checksum TEXT, applied_at TEXT)");
            s.executeUpdate("INSERT INTO schema_version VALUES (11, 'x', 'h', 'now')");
            s.executeUpdate("CREATE TABLE ref_build (build_id TEXT PRIMARY KEY, created_at TEXT, status TEXT, active_flag INTEGER, source_manifest_sha256 TEXT)");
            s.executeUpdate("INSERT INTO ref_build VALUES ('" + build + "', '2026-02-01', 'VALIDATING', 0, 'h')");
        }
    }
}
