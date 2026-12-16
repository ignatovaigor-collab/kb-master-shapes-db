import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgecoach.kb.assigner.rulematcher.judgement.JudgementValidator;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.HashMap;
import java.util.Map;

/**
 * Purpose: replays the Studio's stored model responses through the new validator and compares the decisions.
 * Place: throwaway single-file program; run with the shaded jar on the classpath (no model call, store read-only).
 * Usage: java -cp kb-rules-assigner.jar ReplayDecisions.java STUDIO_DB JOB_ID DOCUMENT_CODE
 * Contract: compares item id, usable, flags and decision JSON of each stored DONE chunk; exit code 1 on a difference.
 */
public final class ReplayDecisions {

    public static void main(String[] args) throws Exception {
        if (args.length != 3) throw new IllegalArgumentException("Usage: STUDIO_DB JOB_ID DOCUMENT_CODE");
        ObjectMapper mapper = new ObjectMapper();
        JudgementValidator validator = new JudgementValidator(mapper);
        int chunks = 0, decisions = 0, differences = 0;
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:file:" + args[0].replace('\\', '/') + "?mode=ro");
             PreparedStatement p = c.prepareStatement("""
                     SELECT chunk_name, packet_json, response_json FROM judgement_chunk
                     WHERE job_id=? AND document_code=? AND status='DONE'
                       AND attempt=(SELECT MAX(attempt) FROM judgement_document WHERE job_id=? AND document_code=?)
                     ORDER BY chunk_name""")) {
            p.setString(1, args[1]);
            p.setString(2, args[2]);
            p.setString(3, args[1]);
            p.setString(4, args[2]);
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) {
                    chunks++;
                    String chunk = r.getString(1);
                    JsonNode packet = mapper.readTree(r.getString(2));
                    String content = mapper.readTree(r.getString(3)).path("choices").path(0).path("message").path("content").asText();
                    JudgementValidator.Outcome outcome = validator.validate(packet, content);
                    if (!outcome.ok()) {
                        differences++;
                        System.out.println(chunk + ": the stored response no longer validates: " + outcome.errors());
                        continue;
                    }
                    Map<String, JsonNode[]> stored = new HashMap<>();
                    try (PreparedStatement d = c.prepareStatement("""
                            SELECT item_id, usable, flags_json, decision_json FROM judgement_decision
                            WHERE job_id=? AND document_code=? AND chunk_name=?
                              AND attempt=(SELECT MAX(attempt) FROM judgement_document WHERE job_id=? AND document_code=?)""")) {
                        d.setString(1, args[1]);
                        d.setString(2, args[2]);
                        d.setString(3, chunk);
                        d.setString(4, args[1]);
                        d.setString(5, args[2]);
                        try (ResultSet dr = d.executeQuery()) {
                            while (dr.next()) {
                                stored.put(dr.getString(1), new JsonNode[] {
                                        mapper.getNodeFactory().numberNode(dr.getInt(2)), mapper.readTree(dr.getString(3)),
                                        mapper.readTree(dr.getString(4))});
                            }
                        }
                    }
                    for (JudgementValidator.Checked checked : outcome.decisions()) {
                        decisions++;
                        String id = checked.decision().path("itemId").asText();
                        JsonNode[] old = stored.remove(id);
                        boolean same = old != null && old[0].asInt() == (checked.usable() ? 1 : 0)
                                && old[1].equals(mapper.valueToTree(checked.flags())) && old[2].equals(checked.decision());
                        if (!same) {
                            differences++;
                            System.out.println(chunk + " " + id + ": decision differs from the stored one");
                        }
                    }
                    if (!stored.isEmpty()) {
                        differences++;
                        System.out.println(chunk + ": stored decisions without a replayed one: " + stored.keySet());
                    }
                }
            }
        }
        System.out.println("chunks " + chunks + ", decisions " + decisions + ", differences " + differences);
        System.exit(differences == 0 ? 0 : 1);
    }
}
