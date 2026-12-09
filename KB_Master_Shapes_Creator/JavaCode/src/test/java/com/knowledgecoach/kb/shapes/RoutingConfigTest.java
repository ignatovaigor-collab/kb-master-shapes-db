package com.knowledgecoach.kb.shapes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RoutingConfigTest {

    @TempDir
    Path dir;

    private Path write(String json) throws Exception {
        Path file = dir.resolve("routing.json");
        Files.writeString(file, json);
        return file;
    }

    private String message(String json) throws Exception {
        Path file = write(json);
        return assertThrows(IllegalArgumentException.class, () -> RoutingConfig.load(file)).getMessage();
    }

    @Test
    void keepsTitleOrderPrefixesAndSharedTitles() throws Exception {
        RoutingConfig config = RoutingConfig.load(write("""
                {"titles":[{"title":"B","nativePrefixes":["BBB","KBB"]},{"title":"A","nativePrefixes":["AAA"]}],
                 "sharedKbcrTitles":["A","B"]}"""));
        assertEquals(List.of("B", "A"), config.titles());
        assertEquals(List.of("BBB", "KBB"), config.nativePrefixes("B"));
        assertEquals(List.of(), config.nativePrefixes("Unknown"));
        assertEquals(List.of("A", "B"), config.sharedKbcrTitles());
    }

    @Test
    void sharedTitlesAreOptional() throws Exception {
        RoutingConfig config = RoutingConfig.load(write(
                "{\"titles\":[{\"title\":\"A\",\"nativePrefixes\":[\"AAA\"]}]}"));
        assertTrue(config.sharedKbcrTitles().isEmpty());
    }

    @Test
    void rejectsEmptyConfig() throws Exception {
        assertTrue(message("{\"titles\":[]}").contains("no titles"));
    }

    @Test
    void rejectsBadPrefix() throws Exception {
        assertTrue(message("{\"titles\":[{\"title\":\"A\",\"nativePrefixes\":[\"a1\"]}]}").contains("bad prefix"));
    }

    @Test
    void rejectsPrefixUsedByTwoTitles() throws Exception {
        assertTrue(message("""
                {"titles":[{"title":"A","nativePrefixes":["AAA"]},{"title":"B","nativePrefixes":["AAA"]}]}""")
                .contains("two titles"));
    }

    @Test
    void rejectsDuplicateTitleAndUnknownSharedTitle() throws Exception {
        assertTrue(message("""
                {"titles":[{"title":"A","nativePrefixes":["AAA"]},{"title":"A","nativePrefixes":["BBB"]}]}""")
                .contains("duplicate title"));
        assertTrue(message("""
                {"titles":[{"title":"A","nativePrefixes":["AAA"]}],"sharedKbcrTitles":["Z"]}""")
                .contains("not a title"));
    }

    @Test
    void shippedConfigAndFifthTitleFixtureLoad() throws Exception {
        RoutingConfig shipped = RoutingConfig.load(Path.of("..", "KB_Config", "routing.json"));
        assertEquals(List.of("Audit", "Compilations", "Preparations", "Reviews"), shipped.titles());
        assertEquals(List.of("AUD", "KBA"), shipped.nativePrefixes("Audit"));

        RoutingConfig five = RoutingConfig.load(
                Path.of("..", "test_fixtures", "fifth_title", "routing_five_titles.json"));
        assertEquals(5, five.titles().size());
        assertEquals(List.of("SYN", "KBS"), five.nativePrefixes("Synthetic"));
    }
}
