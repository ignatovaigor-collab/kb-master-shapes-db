package com.knowledgecoach.kb.inputprocessor.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The processor reads the rule catalog from one file and never from a copy of its own. */
class MainCatalogTest {

    private static void demoPackage(Path root) throws Exception {
        Path pkg = root.resolve("KB_InputPackages/CommercialTitle_Demo_input");
        PipelineSmokeTest.writeHtml(pkg, "AUD-100 Demo", "a0a0a0a0-0000-0000-0000-000000000001", "b0b0b0b0-0000-0000-0000-000000000001");
    }

    @Test
    void processWithoutACatalogIsRefused(@TempDir Path root) throws Exception {
        demoPackage(root);

        assertEquals(2, Main.run(new String[] {"process", "--root", root.toString()}));
        assertEquals(2, Main.run(new String[] {"process", "--root", root.toString(), "--catalog", root.resolve("missing.json").toString()}));
        assertTrue(Files.notExists(root.resolve("KB_OutputResults")), "nothing is written before the catalog is found");
    }

    @Test
    void processUsesTheGivenCatalog(@TempDir Path root) throws Exception {
        demoPackage(root);
        Path catalog = PipelineSmokeTest.writeCatalog(root);

        assertEquals(0, Main.run(new String[] {"process", "--root", root.toString(), "--catalog", catalog.toString()}));
        assertTrue(Files.isRegularFile(root.resolve("KB_OutputResults/CommercialTitle_Demo_output/Enriched/Demo/AUD/AUD-100_enriched.json")));
    }

    @Test
    void buildNeedsNoCatalog(@TempDir Path root) throws Exception {
        demoPackage(root);
        Path catalog = PipelineSmokeTest.writeCatalog(root);
        assertEquals(0, Main.run(new String[] {"process", "--root", root.toString(), "--catalog", catalog.toString()}));

        assertEquals(0, Main.run(new String[] {"build", "--root", root.toString(), "--build-id", "b1"}));
    }
}
