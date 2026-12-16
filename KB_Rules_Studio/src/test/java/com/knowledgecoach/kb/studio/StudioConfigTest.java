package com.knowledgecoach.kb.studio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;

class StudioConfigTest {

    @Test
    void defaultsPointAtTheSiblingModules() {
        StudioConfig config = StudioConfig.of(new String[0], Map.of());

        assertEquals(8095, config.port());
        assertEquals(2, config.workers());
        assertTrue(config.kbDb().isAbsolute());
        assertTrue(config.kbDb().endsWith(Path.of("KB_Master_Shapes_Creator", "KB_Work", "kc_reference.db")));
        assertTrue(config.runDb().endsWith(Path.of("KB_Rules_Assigner", "KB_Rules_Work", "runs.db")));
        assertTrue(config.azureConfig().endsWith(Path.of("KB_Rules_Assigner", "KB_Config", "AzureOpenAI.config")));
        assertTrue(config.workDir().endsWith("KB_Work"));
        assertTrue(config.assignerJar().endsWith(Path.of("KB_Rules_Assigner", "KB_Rules_Assigner_App", "target", "kb-rules-assigner.jar")));
        assertTrue(config.processorJar().endsWith(Path.of("KB_InputPackageProcessor", "JavaCode", "target", "kb-input-package-processor.jar")));
        assertTrue(config.shapesJar().endsWith(Path.of("KB_Master_Shapes_Creator", "JavaCode", "target", "kb-master-shapes-creator.jar")));
        assertTrue(config.pipelineDb("kb-1").endsWith(Path.of("KB_Work", "kb", "pipelines", "kb-1", "work", "kc_reference.db")));
        assertTrue(config.kbProcessorRoot().endsWith(Path.of("KB_Work", "kb", "proc")));
        assertTrue(config.ruleCatalog().endsWith(Path.of("KB_Config", "catalogs", "Rule_Catalog.json")));
    }

    @Test
    void theToolFoldersFollowTheirOptions() {
        StudioConfig config = StudioConfig.of(new String[] {"--assigner-home", "a-home", "--processor-home", "p-home", "--shapes-home", "s-home"}, Map.of());

        assertTrue(config.assignerHome().endsWith("a-home"));
        assertTrue(config.processorHome().endsWith("p-home"));
        assertTrue(config.shapesHome().endsWith("s-home"));
        assertTrue(config.runDb().endsWith(Path.of("a-home", "KB_Rules_Work", "runs.db")));
        assertTrue(config.azureConfig().endsWith(Path.of("a-home", "KB_Config", "AzureOpenAI.config")));
    }

    @Test
    void theCommandLineBeatsTheEnvironmentWhichBeatsTheDefault() {
        Map<String, String> env = Map.of("STUDIO_PORT", "9001", "STUDIO_WORKERS", "3", "STUDIO_KB_DB", "from-env.db");

        StudioConfig config = StudioConfig.of(new String[] {"--port", "9002", "--kb-db", "from-args.db"}, env);

        assertEquals(9002, config.port());
        assertEquals(3, config.workers());
        assertTrue(config.kbDb().endsWith("from-args.db"));
        assertEquals(9001, StudioConfig.of(new String[0], env).port());
    }

    @Test
    void badSettingsAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> StudioConfig.of(new String[] {"--nope", "1"}, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> StudioConfig.of(new String[] {"--port"}, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> StudioConfig.of(new String[] {"--port", "--workers"}, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> StudioConfig.of(new String[] {"--port", "1", "--port", "2"}, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> StudioConfig.of(new String[] {"--port", "70000"}, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> StudioConfig.of(new String[] {"--port", "abc"}, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> StudioConfig.of(new String[] {"--workers", "0"}, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> StudioConfig.of(new String[0], Map.of("STUDIO_WORKERS", "99")));
    }
}
