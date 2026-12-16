package com.knowledgecoach.kb.assigner.rulematcher.suggestion;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementStore;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementValidator;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SuggestionInputTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private JudgementStore store;

    private void job(String jobId, String passKind, String baseJobId, List<String> decisions) throws Exception {
        store.createJob(jobId, "p", "v", "h", "m", "e", passKind, baseJobId);
        store.putDocument(jobId, "X-1", 1, "r1", 5L, "CONFIRMED", "RUNNING", decisions.size(), 1, null);
        List<JudgementValidator.Checked> checked = new ArrayList<>();
        int i = 0;
        for (String json : decisions) {
            JsonNode d = MAPPER.readTree(json.replace("ID", "X-1-" + (++i)));
            checked.add(new JudgementValidator.Checked(d, List.of(), !json.contains("\"unusable\"")));
        }
        store.saveChunk(new JudgementStore.ChunkRecord(jobId, "X-1", 1, "c1", "hash", decisions.size(), "DONE", 1, "stop", 1, 1, 0, 1, 200,
                null, null, "{}", "{}"), checked);
        store.chunkDone(jobId, "X-1", 1);
        store.setDocumentStatus(jobId, "X-1", 1, "DONE", null);
        store.finishJob(jobId, "DONE");
    }

    @BeforeEach
    void fixture(@TempDir Path temp) throws Exception {
        RunDatabase database = RunDatabase.open(temp.resolve("runs.db"));
        store = new JudgementStore(database, MAPPER);
        try (Connection c = database.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO run_inheritance(inheritance_run_id,reference_build_id,status,configuration_json,started_at)"
                    + " VALUES ('r1','b1','SUCCEEDED','{}','2026-01-01')");
        }
    }

    private static String decision(String rule, String name, String verdict, int table, String extra) {
        return "{\"itemId\":\"ID\",\"ruleId\":\"" + rule + "\",\"ruleName\":\"" + name + "\",\"verdict\":\"" + verdict
                + "\",\"confidence\":\"HIGH\",\"placements\":[{\"key\":\"k\",\"T\":" + table + ",\"R\":2,\"C\":2}]" + extra + "}";
    }

    @Test
    void onlyAssignedUsableDecisionsCountAsPlacedAndRulesAreKeyedByIdPerTable() throws Exception {
        job("p1", "PLACEMENT", null, List.of(
                decision("R1", "Sign off", "ASSIGN", 1, ""), decision("R1", "Sign off", "ASSIGN", 1, ""),
                decision("R1", "Sign off", "ASSIGN", 2, ""), decision("R2", "Show", "REJECT", 1, ""),
                decision("R3", "Copy", "ASSIGN", 1, ",\"unusable\":true")));
        SuggestionInput input = SuggestionInput.load(store, "p1", null, "X-1");
        assertEquals(Map.of("R1", 2), input.placedOn(1));
        assertEquals(Map.of("R1", 1), input.placedOn(2));
        assertEquals(Map.of(), input.placedOn(3));
        assertEquals("Sign off", input.nameOf("R1"));
        assertEquals("R2", input.nameOf("R2"));
    }

    @Test
    void anExtensionJobAddsItsAssignedRowsToTheTableOfTheCandidate() throws Exception {
        job("p1", "PLACEMENT", null, List.of(decision("R1", "Sign off", "ASSIGN", 1, "")));
        job("e1", "EXTENSION", "p1", List.of(
                "{\"itemId\":\"ID\",\"ruleId\":\"R1\",\"ruleName\":\"Sign off\",\"verdict\":\"ASSIGN\",\"confidence\":\"HIGH\",\"T\":1,\"R\":5}",
                "{\"itemId\":\"ID\",\"ruleId\":\"R1\",\"ruleName\":\"Sign off\",\"verdict\":\"REJECT\",\"confidence\":\"HIGH\",\"T\":1,\"R\":6}"));
        SuggestionInput input = SuggestionInput.load(store, "p1", "e1", "X-1");
        assertEquals(Map.of("R1", 2), input.placedOn(1));
    }
}
