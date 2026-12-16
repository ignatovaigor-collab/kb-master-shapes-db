package com.knowledgecoach.kb.inputprocessor.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.knowledgecoach.kb.inputprocessor.audit.CompletenessAuditor;
import com.knowledgecoach.kb.inputprocessor.build.BuildAssembler;
import com.knowledgecoach.kb.inputprocessor.enrichment.HybridEnricher;
import com.knowledgecoach.kb.inputprocessor.inventory.SourceInventory;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Runs steps 0, 1 and 2 over tiny synthetic packages. */
class PipelineSmokeTest {

    private static final String HTML = """
            <html><head><script id="rules" type="application/json">[]</script></head><body>
            <table id="11111111-1111-1111-1111-111111111111"><tbody>
            <tr id="22222222-2222-2222-2222-222222222222">
            <td id="33333333-3333-3333-3333-333333333333"><p>Question</p></td>
            <td id="44444444-4444-4444-4444-444444444444"><p>Answer</p></td></tr>
            </tbody></table></body></html>
            """;

    @Test
    void htmlOnlyDocumentIsInventoriedEnrichedAndAudited(@TempDir Path root) throws Exception {
        Path pkg = root.resolve("KB_InputPackages/CommercialTitle_Demo_input");
        writeHtml(pkg, "AUD-100 Demo", "a0a0a0a0-0000-0000-0000-000000000001", "b0b0b0b0-0000-0000-0000-000000000001");
        Layout layout = new Layout(root);
        Layout.PackageRef ref = layout.discover(Set.of()).get(0);
        Path catalog = writeCatalog(root);

        PackageProcessor.Result result = PackageProcessor.process(layout, ref, catalog, false, false);
        assertEquals(PackageProcessor.Status.DONE, result.status(), result.message());
        assertTrue(Files.isRegularFile(ref.outputDir().resolve("Enriched/Demo/AUD/AUD-100_enriched.json")));
        assertTrue(PackageProcessor.isComplete(ref.outputDir()));

        PackageProcessor.Result again = PackageProcessor.process(layout, ref, catalog, false, false);
        assertEquals(PackageProcessor.Status.SKIPPED, again.status());

        CompletenessAuditor.AuditManifest audit = BuildAssembler.assemble(layout, List.of(ref), "test-build");
        assertEquals(CompletenessAuditor.STATUS_PASSED, audit.status);
        assertEquals(1, audit.documentsAudited);
        Path build = layout.buildRoot("test-build");
        assertTrue(Files.isRegularFile(build.resolve("source_manifest.json")));
        assertTrue(Files.isRegularFile(build.resolve("enrichment_manifest.json")));
        assertTrue(Files.isRegularFile(build.resolve("Enriched/Demo/AUD/AUD-100_enriched.json")));
        assertTrue(Files.isRegularFile(build.resolve("validation/completeness_manifest.json")));
        assertTrue(Files.isRegularFile(build.resolve("source_snapshot/Demo/Metadata/AUD-100 Demo.html.metadata.properties.xml")));
    }

    @Test
    void wordTwinAndWordOnlyDocumentsAreClassified(@TempDir Path root) throws Exception {
        Path pkg = root.resolve("Demo_input");
        writeHtml(pkg, "AUD-100 Demo", "a0a0a0a0-0000-0000-0000-000000000002", "b0b0b0b0-0000-0000-0000-000000000002");
        writeHtml(pkg, "AUD-101 Other", "a0a0a0a0-0000-0000-0000-000000000003", "b0b0b0b0-0000-0000-0000-000000000003");
        writeDocx(pkg.resolve("Word/AUD-100 Demo.docx"));
        writeDocx(pkg.resolve("Word/KCO-001 Wordonly.docx"));

        SourceInventory.Manifest manifest = SourceInventory.scan("t", root, root.resolve("out"), java.util.Map.of("Demo", pkg));

        assertEquals(SourceInventory.STATUS_COMPLETE, manifest.status);
        assertEquals(2, manifest.totals.htmlFiles);
        assertEquals(1, manifest.totals.pairedDocuments);
        assertEquals(1, manifest.totals.htmlOnlyGroundTruthDocuments);
        assertEquals(1, manifest.totals.wordOnlyDocuments);
        assertEquals(2, manifest.totals.metadataFiles);
    }

    @Test
    void htmlWithoutRulesScriptIsABlockingIssue(@TempDir Path root) throws Exception {
        Path pkg = root.resolve("Demo_input");
        Files.createDirectories(pkg.resolve("Html"));
        Files.writeString(pkg.resolve("Html/AUD-100 Bad.html"), "<html><body></body></html>");

        SourceInventory.Manifest manifest = SourceInventory.scan("t", root, root.resolve("out"), java.util.Map.of("Demo", pkg));

        assertEquals(SourceInventory.STATUS_FAILED, manifest.status);
        assertEquals(1, manifest.blockingIssues.size());
    }

    @Test
    void enrichmentRefusesAFailedInventory(@TempDir Path root) throws Exception {
        Path pkg = root.resolve("Demo_input");
        Files.createDirectories(pkg.resolve("Html"));
        Files.writeString(pkg.resolve("Html/AUD-100 Bad.html"), "<html></html>");
        SourceInventory.Manifest manifest = SourceInventory.scan("t", root, root.resolve("out"), java.util.Map.of("Demo", pkg));
        Path written = SourceInventory.write(manifest);

        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> HybridEnricher.enrich(manifest, written, writeCatalog(root)));
    }

    /** A two-rule catalog in the shape of the shared Rule_Catalog.json. */
    static Path writeCatalog(Path dir) throws Exception {
        Path file = dir.resolve("Rule_Catalog.json");
        Files.writeString(file, """
                {"ruleCategories":[{"categoryId":"C1","humanReadableName":"Other Rules"}],
                 "rules":[{"ruleId":"R1","categoryId":"C1","humanReadableName":"Hide Content","descriptionText":"Hides content"},
                          {"ruleId":"R2","categoryId":"C1","humanReadableName":"Show Content","descriptionText":"Shows content"}]}
                """);
        return file;
    }

    static void writeHtml(Path pkg, String name, String landlord, String form) throws Exception {
        Files.createDirectories(pkg.resolve("Html"));
        Files.createDirectories(pkg.resolve("Metadata"));
        Files.writeString(pkg.resolve("Html/" + name + ".html"), HTML);
        Properties properties = new Properties();
        properties.setProperty("apollo:dcterms_identifier", "http://wolterskluwer.com/taakc/" + landlord);
        properties.setProperty("apollo:uri", "http://wolterskluwer.com/taakc/" + form);
        try (OutputStream out = Files.newOutputStream(pkg.resolve("Metadata/" + name + ".html.metadata.properties.xml"))) {
            properties.storeToXML(out, null);
        }
    }

    private static void writeDocx(Path file) throws Exception {
        Files.createDirectories(file.getParent());
        try (XWPFDocument document = new XWPFDocument(); OutputStream out = Files.newOutputStream(file)) {
            document.createParagraph().createRun().setText("Demo");
            document.write(out);
        }
    }
}
