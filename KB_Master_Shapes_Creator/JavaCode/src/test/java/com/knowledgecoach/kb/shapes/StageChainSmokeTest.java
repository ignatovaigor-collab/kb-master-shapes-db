package com.knowledgecoach.kb.shapes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Runs prepare, import, routing and templates on the four-document synthetic fixture. The input build comes
 * from the KB_InputPackageProcessor jar, so the test is skipped when that jar has not been built or the
 * shared rule catalog (KB_Rules_Assigner/KB_Config/catalogs/Rule_Catalog.json) is not in this clone.
 * The later analysis stages need rules and are not covered here.
 */
class StageChainSmokeTest {

    private static final Path MODULE = Path.of("..").toAbsolutePath().normalize();
    private static final Path PROCESSOR_JAR = MODULE.resolveSibling("KB_InputPackageProcessor")
            .resolve("JavaCode/target/kb-input-package-processor.jar");
    private static final Path FIXTURE = MODULE.resolve("test_fixtures/fifth_title");
    private static final Path CATALOG = MODULE.resolveSibling("KB_Rules_Assigner")
            .resolve("KB_Config/catalogs/Rule_Catalog.json");

    @TempDir
    Path dir;

    private Path buildInput() throws Exception {
        Path packages = dir.resolve("pkg/KB_InputPackages/CommercialTitle_Synthetic_input");
        copyTree(FIXTURE.resolve("CommercialTitle_Synthetic_input"), packages);
        Process process = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-jar",
                PROCESSOR_JAR.toString(), "all", "--root", dir.resolve("pkg").toString(), "--build-id", "syn-only",
                "--catalog", CATALOG.toString())
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start();
        assertEquals(0, process.waitFor(), "input processor failed");
        return dir.resolve("pkg/KB_OutputResults/staging/syn-only");
    }

    private Path configRoot() throws Exception {
        Path root = dir.resolve("root");
        Files.createDirectories(root.resolve("KB_Config"));
        Files.writeString(root.resolve("KB_Config/routing.json"),
                "{\"titles\":[{\"title\":\"Synthetic\",\"nativePrefixes\":[\"SYN\",\"KBS\"]}],\"sharedKbcrTitles\":[]}");
        return root;
    }

    private static void run(Path root, Path work, Path buildDir, String command) {
        List<String> args = new ArrayList<>(List.of("--root", root.toString(), "--work", work.toString(), command));
        if (command.equals("prepare")) args.addAll(List.of("--build-dir", buildDir.toString()));
        else args.addAll(List.of("--build", "syn-only"));
        if (command.equals("import")) args.addAll(List.of("--catalog", CATALOG.toString()));
        assertEquals(0, Main.run(args.toArray(String[]::new)), command + " failed");
    }

    private static List<String> column(Path db, String sql) throws Exception {
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db);
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(sql)) {
            List<String> values = new ArrayList<>();
            while (rows.next()) values.add(rows.getString(1));
            return values;
        }
    }

    private Path runChain(Path root, Path buildDir, String workName) {
        Path work = dir.resolve(workName);
        for (String stage : List.of("prepare", "import", "routing", "templates")) run(root, work, buildDir, stage);
        return work.resolve("kc_reference.db");
    }

    @Test
    void buildsShapesAnchorsAndRoutesDeterministically() throws Exception {
        assumeTrue(Files.isRegularFile(PROCESSOR_JAR), "build KB_InputPackageProcessor first");
        assumeTrue(Files.isRegularFile(CATALOG), "KB_Rules_Assigner/KB_Config/catalogs/Rule_Catalog.json is not in this clone");
        Path buildDir = buildInput();
        Path root = configRoot();

        Path first = runChain(root, buildDir, "work1");
        Path second = runChain(root, buildDir, "work2");

        assertEquals(List.of("4"), column(first, "SELECT count(*) FROM ref_document"));
        assertEquals(List.of("4"), column(first, "SELECT count(*) FROM ref_table_shape_source"));
        assertEquals(List.of("3"), column(first, "SELECT count(*) FROM ref_table_shape"));
        assertEquals(List.of("24"), column(first, "SELECT count(*) FROM ref_cell_anchor"));
        assertTrue(Integer.parseInt(column(first, "SELECT count(*) FROM ref_family_route").get(0)) > 0);

        assertEquals(column(first, "SELECT shape_id FROM ref_table_shape ORDER BY shape_id"),
                column(second, "SELECT shape_id FROM ref_table_shape ORDER BY shape_id"));
        assertEquals(column(first, "SELECT anchor_id FROM ref_cell_anchor ORDER BY anchor_id"),
                column(second, "SELECT anchor_id FROM ref_cell_anchor ORDER BY anchor_id"));
    }

    private static void copyTree(Path from, Path to) throws Exception {
        try (var walk = Files.walk(from)) {
            for (Path path : (Iterable<Path>) walk::iterator) {
                Path target = to.resolve(from.relativize(path).toString());
                if (Files.isDirectory(path)) Files.createDirectories(target);
                else Files.copy(path, target, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }
}
