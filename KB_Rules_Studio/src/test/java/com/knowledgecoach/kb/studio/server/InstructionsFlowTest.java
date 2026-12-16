package com.knowledgecoach.kb.studio.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgecoach.kb.studio.StudioConfig;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The Manage Instructions API over HTTP: prompt import, card versions, activation with a check, missing cards and the audit log. */
class InstructionsFlowTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();
    private final FakeLauncher launcher = new FakeLauncher();
    private StudioServer server;

    @BeforeEach
    void start(@TempDir Path temp) throws Exception {
        StudioConfig config = InstructionSnapshotTest.config(temp);
        server = StudioServer.start(config, Map.of(), launcher, path -> { });
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String json) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                .header("Content-Type", "application/json").header("Origin", "http://127.0.0.1:" + server.port())
                .POST(HttpRequest.BodyPublishers.ofString(json)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode json(HttpResponse<String> response, int status) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        return MAPPER.readTree(response.body());
    }

    private String edit(String body, boolean activate) throws Exception {
        return MAPPER.createObjectNode().put("author", "ann").put("reason", "tune it").put("body", body).put("activate", activate).toString();
    }

    /** Imports the built-in prompts and makes version 1 of the cards R1 and R2 active; the rule R3 has no card. */
    private void prepare() throws Exception {
        post("/api/v1/instructions/import", "{\"author\":\"ann\"}");
        json(post("/api/v1/instructions/cards/R1/versions", edit(InstructionSnapshotTest.BLOCK_1, true)), 201);
        json(post("/api/v1/instructions/cards/R2/versions", edit(InstructionSnapshotTest.BLOCK_2, true)), 201);
    }

    @Test
    void thePromptsAreImportedOnceAndTheCardsAreCreatedInTheDatabase() throws Exception {
        assertFalse(json(get("/api/v1/instructions"), 200).path("imported").asBoolean());

        JsonNode imported = json(post("/api/v1/instructions/import", "{\"author\":\"ann\"}"), 200);
        assertEquals(4, imported.path("importedPrompts").asInt());
        assertFalse(imported.has("importedCards"), "cards are never imported from a file");
        assertFalse(imported.path("imported").asBoolean(), "no card is active yet");
        assertEquals(3, imported.path("missingCards").asInt(), "every catalog rule still needs a card");
        assertEquals(0, json(post("/api/v1/instructions/import", "{\"author\":\"ann\"}"), 200).path("importedPrompts").asInt(), "the import adds only what is missing");
        assertEquals(0, json(get("/api/v1/instructions/cards"), 200).path("items").size());
        json(post("/api/v1/instructions/cards/R1/versions", edit(InstructionSnapshotTest.BLOCK_1, true)), 201);
        json(post("/api/v1/instructions/cards/R2/versions", edit(InstructionSnapshotTest.BLOCK_2, true)), 201);
        JsonNode status = json(get("/api/v1/instructions"), 200);
        assertTrue(status.path("imported").asBoolean());
        assertEquals(1, status.path("missingCards").asInt());

        JsonNode prompts = json(get("/api/v1/instructions/prompts"), 200).path("items");
        assertEquals(4, prompts.size());
        assertEquals("MARKUP", prompts.get(3).path("key").asText());
        assertEquals("Markup (LLM pass 4)", prompts.get(3).path("usedBy").asText());
        assertEquals("mk-2", prompts.get(3).path("builtInVersion").asText());
        assertEquals(201, post("/api/v1/instructions/prompts/MARKUP/versions", edit("A shorter markup prompt.", false)).statusCode());
        assertEquals("PLACEMENT", prompts.get(0).path("key").asText());
        assertEquals("Judge (LLM pass 1)", prompts.get(0).path("usedBy").asText());
        assertEquals("kz-3", prompts.get(0).path("builtInVersion").asText());
        assertEquals(1, prompts.get(0).path("activeVersionNo").asInt());
        JsonNode cards = json(get("/api/v1/instructions/cards"), 200).path("items");
        assertEquals(List_of("R1", "R2"), List_of(cards.get(0).path("key").asText(), cards.get(1).path("key").asText()));
        assertEquals("Sign off", cards.get(0).path("name").asText());

        JsonNode card = json(get("/api/v1/instructions/cards/R1"), 200);
        assertEquals(InstructionSnapshotTest.BLOCK_1, card.path("active").path("body").asText());
        assertTrue(card.path("header").asText().contains("Observed-pattern confidence"), "the generated header is shown");
        assertTrue(card.path("header").asText().contains("**HIGH**"), "rated from the KB");
        assertFalse(card.path("header").asText().contains("RULE CONTEXT"), "the header holds nothing the BA can edit");
        assertEquals(404, get("/api/v1/instructions/cards/NOPE").statusCode());
        assertEquals(404, get("/api/v1/instructions/other/R1").statusCode());

        JsonNode builtIn = json(get("/api/v1/instructions/prompts/PLACEMENT/built-in"), 200);
        assertEquals("kz-3", builtIn.path("version").asText());
        assertEquals(InstructionSnapshotTest.PLACEMENT, builtIn.path("text").asText());
        assertTrue(json(get("/api/v1/instructions/prompts/PLACEMENT"), 200).path("activeIsBuiltIn").asBoolean(), "the import copies the built-in text");
        assertEquals(404, get("/api/v1/instructions/prompts/NOPE/built-in").statusCode());
        assertEquals(201, post("/api/v1/instructions/prompts/PLACEMENT/versions", edit("An older or edited judge prompt.", true)).statusCode());
        assertFalse(json(get("/api/v1/instructions/prompts/PLACEMENT"), 200).path("activeIsBuiltIn").asBoolean(), "an active text that differs is reported");
        assertEquals(201, post("/api/v1/instructions/prompts/PLACEMENT/versions", edit(builtIn.path("text").asText(), true)).statusCode());
        assertTrue(json(get("/api/v1/instructions/prompts/PLACEMENT"), 200).path("activeIsBuiltIn").asBoolean(), "loading the built-in text and saving it brings it back");
    }

    @Test
    void aNewVersionIsSavedFirstAndActivatedLaterAndEverythingIsAudited() throws Exception {
        prepare();
        long checksBefore = launcher.subs().stream().filter("check-instructions"::equals).count();
        String edited = InstructionSnapshotTest.BLOCK_1.replace("Do a thing.", "Do a better thing.");

        JsonNode saved = json(post("/api/v1/instructions/cards/R1/versions", edit(edited, false)), 201);
        assertEquals(2, saved.path("versionNo").asInt());
        assertEquals(1, json(get("/api/v1/instructions/cards/R1"), 200).path("active").path("versionNo").asInt(), "saving does not activate");

        JsonNode activated = json(post("/api/v1/instructions/versions/" + saved.path("versionId").asLong() + "/activate",
                "{\"author\":\"bob\",\"reason\":\"better wording\"}"), 200);
        assertEquals(2, activated.path("active").path("versionNo").asInt());
        assertEquals(edited, activated.path("active").path("body").asText());
        assertEquals(launcher.subs().stream().filter("check-instructions"::equals).count(), checksBefore + 1, "activation runs the check");
        assertTrue(FakeLauncher.arg(launcher.lastCall("check-instructions"), "--rule-cards").endsWith("rule_cards.md"));

        JsonNode audit = json(get("/api/v1/instructions/audit?kind=cards&key=R1"), 200).path("items");
        assertEquals("ACTIVATE", audit.get(0).path("action").asText());
        assertEquals("bob", audit.get(0).path("author").asText());
        assertEquals("better wording", audit.get(0).path("reason").asText());
        assertEquals("CREATE", audit.get(1).path("action").asText());
        assertEquals("tune it", audit.get(1).path("reason").asText());
        assertEquals(1, json(get("/api/v1/instructions/versions/" + saved.path("versionId").asLong()), 200).path("versionNo").asInt() - 1);
    }

    @Test
    void clearingTheAuditLogKeepsEveryVersionAndTheActiveChoice() throws Exception {
        prepare();
        post("/api/v1/instructions/cards/R1/versions", edit(InstructionSnapshotTest.BLOCK_1.replace("Do a thing.", "Do more."), true));
        assertTrue(json(get("/api/v1/instructions/audit"), 200).path("items").size() > 0);

        HttpResponse<String> cleared = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/v1/instructions/audit"))
                .header("Content-Type", "application/json").header("Origin", "http://127.0.0.1:" + server.port())
                .method("DELETE", HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());

        assertTrue(json(cleared, 200).path("cleared").asInt() > 0);
        assertEquals(0, json(get("/api/v1/instructions/audit"), 200).path("items").size());
        JsonNode card = json(get("/api/v1/instructions/cards/R1"), 200);
        assertEquals(2, card.path("active").path("versionNo").asInt());
        assertEquals(2, card.path("versions").size());
    }

    @Test
    void aFailingCheckKeepsTheOldVersionActive() throws Exception {
        prepare();
        JsonNode saved = json(post("/api/v1/instructions/prompts/PLACEMENT/versions", edit("A shorter judge prompt.", false)), 201);
        launcher.exitCodes.put("check-instructions", 1);

        HttpResponse<String> refused = post("/api/v1/instructions/versions/" + saved.path("versionId").asLong() + "/activate",
                "{\"author\":\"bob\",\"reason\":\"try\"}");

        assertEquals(409, refused.statusCode(), refused.body());
        assertTrue(refused.body().contains("was not activated"), refused.body());
        assertEquals(1, json(get("/api/v1/instructions/prompts/PLACEMENT"), 200).path("active").path("versionNo").asInt());
    }

    @Test
    void badInputIsRefusedWithAReason() throws Exception {
        prepare();

        assertEquals(400, post("/api/v1/instructions/cards/R1/versions", edit("no purpose here\n3. x", false)).statusCode());
        assertEquals(400, post("/api/v1/instructions/cards/R1/versions", edit(InstructionSnapshotTest.BLOCK_1, false)).statusCode(), "unchanged");
        assertEquals(400, post("/api/v1/instructions/prompts/PLACEMENT/versions", edit("  ", false)).statusCode());
        assertEquals(400, post("/api/v1/instructions/cards/R1/versions",
                "{\"author\":\"\",\"reason\":\"x\",\"body\":\"Purpose: a\\n3. b\"}").statusCode(), "a name is needed");
        assertEquals(404, post("/api/v1/instructions/versions/999/activate", "{\"author\":\"a\",\"reason\":\"b\"}").statusCode());
        assertEquals(404, post("/api/v1/instructions/prompts/NOPE/versions", edit("x", false)).statusCode());
    }

    @Test
    void theWholeSetCanBeCheckedWithoutActivatingAnything() throws Exception {
        prepare();

        JsonNode result = json(post("/api/v1/instructions/check", "{}"), 200);

        assertTrue(result.path("ok").asBoolean(), result.toString());
        assertEquals("check-instructions", FakeLauncher.sub(launcher.lastCall("check-instructions")));
        assertTrue(result.path("warnings").get(0).asText().contains("Third"), "the rule without a card is named");
    }

    @Test
    void theActiveCardsAreDownloadedAsAFileAndAnEditedFileIsImportedAsInactiveVersions() throws Exception {
        prepare();

        HttpResponse<String> download = get("/api/v1/instructions/cards/export");
        assertEquals(200, download.statusCode());
        assertTrue(download.headers().firstValue("Content-Disposition").orElse("").startsWith("attachment; filename=\"rule-cards-"));
        com.fasterxml.jackson.databind.node.ObjectNode file = (com.fasterxml.jackson.databind.node.ObjectNode) MAPPER.readTree(download.body());
        assertEquals(2, file.path("count").asInt());
        ((com.fasterxml.jackson.databind.node.ObjectNode) file.path("cards").get(1)).put("body", InstructionSnapshotTest.BLOCK_2.replace("Show it.", "Show it twice."));

        com.fasterxml.jackson.databind.node.ObjectNode request = MAPPER.createObjectNode().put("author", "ann").put("apply", false);
        request.set("file", file);
        JsonNode preview = json(post("/api/v1/instructions/cards/import", request.toString()), 200);
        assertEquals(1, preview.path("changed").asInt());
        assertEquals(1, preview.path("same").asInt());
        assertEquals(1, json(get("/api/v1/instructions/cards/R2"), 200).path("versions").size(), "a preview saves nothing");

        request.put("apply", true);
        assertEquals(1, json(post("/api/v1/instructions/cards/import", request.toString()), 200).path("created").asInt());
        JsonNode card = json(get("/api/v1/instructions/cards/R2"), 200);
        assertEquals(2, card.path("versions").size());
        assertEquals(1, card.path("active").path("versionNo").asInt(), "nothing was activated");
        assertEquals(400, post("/api/v1/instructions/cards/import", "{\"author\":\"ann\",\"file\":{\"format\":\"x\"}}").statusCode());
    }

    @Test
    void aRuleWithoutACardIsListedAndGetsADraftThatCannotBeActivatedAsItIs() throws Exception {
        prepare();

        JsonNode missing = json(get("/api/v1/instructions/cards/missing"), 200).path("items");
        assertEquals(1, missing.size());
        assertEquals("R3", missing.get(0).path("key").asText());
        JsonNode draft = json(post("/api/v1/instructions/cards/R3/draft", "{\"author\":\"ann\"}"), 201);
        assertEquals(1, draft.path("versionNo").asInt());
        assertTrue(json(get("/api/v1/instructions/cards/R3"), 200).path("active").isNull());
        assertEquals(409, post("/api/v1/instructions/versions/" + draft.path("versionId").asLong() + "/activate", "{\"author\":\"ann\",\"reason\":\"x\"}").statusCode());
        assertEquals(400, post("/api/v1/instructions/cards/R3/draft", "{\"author\":\"ann\"}").statusCode(), "one draft only");
        assertEquals(404, post("/api/v1/instructions/cards/NOPE/draft", "{\"author\":\"ann\"}").statusCode());
        assertEquals(1, json(get("/api/v1/instructions/cards/missing"), 200).path("items").size(), "it is still missing until a card is active");
    }

    private static java.util.List<String> List_of(String... items) {
        return java.util.List.of(items);
    }
}
