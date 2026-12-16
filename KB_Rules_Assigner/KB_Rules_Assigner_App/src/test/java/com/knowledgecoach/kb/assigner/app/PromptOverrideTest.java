package com.knowledgecoach.kb.assigner.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.PromptCatalog;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PromptOverrideTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> VALUES = Set.of("--prompt-file", "--prompt-version");

    private static Options options(String... args) {
        String[] all = new String[args.length + 1];
        all[0] = "judge";
        System.arraycopy(args, 0, all, 1, args.length);
        return Options.parse(all, VALUES, Set.of());
    }

    @Test
    void withoutAFileTheBuiltInPromptIsKept() throws Exception {
        PromptCatalog base = PromptCatalog.placement(MAPPER);

        assertSame(base, PromptOverride.apply(options(), base));
    }

    @Test
    void theSameTextGivesTheSameHashSoAMaintainedCopyOfTheBuiltInPromptIsProvablyTheSame(@TempDir Path dir) throws Exception {
        PromptCatalog base = PromptCatalog.placement(MAPPER);
        Path file = dir.resolve("p.md");
        Files.writeString(file, base.systemPrompt(), StandardCharsets.UTF_8);

        PromptCatalog copy = PromptOverride.apply(options("--prompt-file", file.toString(), "--prompt-version", "dyn-1"), base);

        assertEquals("dyn-1", copy.version());
        assertEquals(base.hash(), copy.hash());
        assertEquals(base.schema(), copy.schema());
        assertEquals(base.schemaName(), copy.schemaName());
    }

    @Test
    void anotherTextChangesTheHashAndKeepsTheSchema(@TempDir Path dir) throws Exception {
        PromptCatalog base = PromptCatalog.extension(MAPPER);
        Path file = dir.resolve("p.md");
        Files.writeString(file, base.systemPrompt() + "\nBe brief.", StandardCharsets.UTF_8);

        PromptCatalog changed = PromptOverride.apply(options("--prompt-file", file.toString(), "--prompt-version", "dyn-2"), base);

        assertNotEquals(base.hash(), changed.hash());
        assertEquals(base.schema(), changed.schema());
        assertEquals(base.systemPrompt() + "\nBe brief.", changed.systemPrompt());
    }

    @Test
    void theFileAndTheVersionGoTogetherAndTheTextIsChecked(@TempDir Path dir) throws Exception {
        PromptCatalog base = PromptCatalog.suggestion(MAPPER);
        Path file = dir.resolve("p.md");
        Files.writeString(file, "text", StandardCharsets.UTF_8);
        Path blank = dir.resolve("blank.md");
        Files.writeString(blank, "  \n", StandardCharsets.UTF_8);
        Path huge = dir.resolve("huge.md");
        Files.writeString(huge, "x".repeat(PromptOverride.MAX_CHARS + 1), StandardCharsets.UTF_8);

        assertThrows(IllegalArgumentException.class, () -> PromptOverride.apply(options("--prompt-version", "v1"), base));
        assertThrows(IllegalArgumentException.class, () -> PromptOverride.apply(options("--prompt-file", file.toString()), base));
        assertThrows(IllegalArgumentException.class, () -> PromptOverride.apply(options("--prompt-file", file.toString(), "--prompt-version", "bad version"), base));
        assertThrows(IllegalArgumentException.class, () -> PromptOverride.apply(options("--prompt-file", dir.resolve("none.md").toString(), "--prompt-version", "v1"), base));
        assertThrows(IllegalArgumentException.class, () -> PromptOverride.apply(options("--prompt-file", blank.toString(), "--prompt-version", "v1"), base));
        assertThrows(IllegalArgumentException.class, () -> PromptOverride.apply(options("--prompt-file", huge.toString(), "--prompt-version", "v1"), base));
        assertFalse(PromptOverride.problem("fine") != null);
    }
}
