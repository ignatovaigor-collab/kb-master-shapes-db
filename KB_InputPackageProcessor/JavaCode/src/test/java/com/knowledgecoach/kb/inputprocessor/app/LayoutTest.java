package com.knowledgecoach.kb.inputprocessor.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LayoutTest {

    @Test
    void titleDropsKnownPrefixes() {
        assertEquals("Audit", Layout.titleOf("CommercialTitle_Audit"));
        assertEquals("Reviews", Layout.titleOf("INPUT_PACKAGE_CommercialTitle_Reviews"));
        assertEquals("Real_Estate", Layout.titleOf("Real_Estate"));
    }

    @Test
    void discoversOnlyInputFoldersAndMapsOutputNames(@TempDir Path root) throws Exception {
        Files.createDirectories(root.resolve("KB_InputPackages/CommercialTitle_Audit_input"));
        Files.createDirectories(root.resolve("KB_InputPackages/CommercialTitle_Reviews_input"));
        Files.createDirectories(root.resolve("KB_InputPackages/not_a_package"));
        Layout layout = new Layout(root);

        List<Layout.PackageRef> all = layout.discover(Set.of());
        assertEquals(List.of("CommercialTitle_Audit", "CommercialTitle_Reviews"),
                all.stream().map(Layout.PackageRef::name).toList());
        assertEquals("Audit", all.get(0).title());
        assertTrue(all.get(0).outputDir().endsWith(Path.of("KB_OutputResults", "CommercialTitle_Audit_output")));

        assertEquals(1, layout.discover(Set.of("CommercialTitle_Reviews")).size());
        assertThrows(IllegalArgumentException.class, () -> layout.discover(Set.of("Missing")));
    }
}
