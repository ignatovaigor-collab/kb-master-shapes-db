package com.knowledgecoach.kb.shapes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MainTest {

    @TempDir
    Path dir;

    @Test
    void helpExitsWithZero() {
        assertEquals(0, Main.run(new String[] {"--help"}));
    }

    @Test
    void usageErrorsExitWithTwo() throws Exception {
        Files.createDirectories(dir.resolve("KB_Config"));
        String root = dir.toString();
        assertEquals(2, Main.run(new String[] {}));
        assertEquals(2, Main.run(new String[] {"--root", root, "bogus"}));
        assertEquals(2, Main.run(new String[] {"--root", root, "routing", "extra"}));
        assertEquals(2, Main.run(new String[] {"--root", root, "routing", "--build", "bad id"}));
        assertEquals(2, Main.run(new String[] {"--root", root, "prepare"}));
        assertEquals(2, Main.run(new String[] {"--root", root, "verify", "--build", "b1"}));
    }

    @Test
    void initDbCreatesTheSchemaAndIsRepeatable() throws Exception {
        Files.createDirectories(dir.resolve("KB_Config"));
        Path db = dir.resolve("work/kc_reference.db");
        String[] args = {"--root", dir.toString(), "--db", db.toString(), "init-db"};

        assertEquals(0, Main.run(args));
        assertEquals(0, Main.run(args));

        try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db);
             Statement statement = connection.createStatement();
             ResultSet tables = statement.executeQuery(
                     "SELECT count(*) FROM sqlite_master WHERE name IN "
                             + "('ref_build','ref_table_shape','ref_cell_anchor','ref_family_route')")) {
            assertTrue(tables.next());
            assertEquals(4, tables.getInt(1));
        }
    }

    @Test
    void importAndScopeNeedTheSharedCatalog() throws Exception {
        Files.createDirectories(dir.resolve("KB_Config"));
        String root = dir.toString();
        assertEquals(2, Main.run(new String[] {"--root", root, "--build", "b1", "--catalog", dir.resolve("missing.json").toString(), "import"}));
        assertEquals(2, Main.run(new String[] {"--root", root, "--build", "b1", "--catalog", dir.resolve("missing.json").toString(), "scope"}));
        assertEquals(2, Main.run(new String[] {"--root", root, "--build", "b1", "import"}),
                "no catalog of its own: the default is the assigner's file beside the module");
        Path buildDir = Files.createDirectories(dir.resolve("input/b1"));
        assertEquals(2, Main.run(new String[] {"--root", root, "--work", dir.resolve("work").toString(), "--build-dir", buildDir.toString(), "all"}));
        assertTrue(Files.notExists(dir.resolve("work/staging")), "all stops before it prepares a work build");
    }

    @Test
    void stageWithoutAWorkBuildExitsWithTwo() throws Exception {
        Files.createDirectories(dir.resolve("KB_Config"));
        assertEquals(2, Main.run(new String[] {"--root", dir.toString(), "import"}));
    }
}
