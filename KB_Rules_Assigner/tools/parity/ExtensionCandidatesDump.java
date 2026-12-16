import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.rulematcher.extension.ExtensionCandidates;
import com.knowledgecoach.kb.assigner.rulematcher.extension.ExtensionConfig;
import com.knowledgecoach.kb.assigner.rulematcher.extension.ExtensionInput;
import com.knowledgecoach.kb.assigner.rulematcher.extension.ExtensionPlan;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Purpose: runs the new extension candidate generator on the Studio's stored placement job, for a parity check.
 * Place: throwaway single-file program; run with the shaded jar on the classpath (Studio store opened read-only).
 * Usage: java -cp kb-rules-assigner.jar ExtensionCandidatesDump.java STUDIO_DB JOB_ID OUT_JSON [DENSITY] [MIN_KB_ROWS]
 * Contract: writes {code: [{ruleId, T, R, cells}]} for every document of the job; no model call.
 */
public final class ExtensionCandidatesDump {

    public static void main(String[] args) throws Exception {
        if (args.length < 3) throw new IllegalArgumentException("Usage: STUDIO_DB JOB_ID OUT_JSON [DENSITY] [MIN_KB_ROWS]");
        ExtensionConfig config = ExtensionConfig.DEFAULT;
        if (args.length > 3) config = config.withDensity(Double.parseDouble(args[3]));
        if (args.length > 4) config = config.withMinKbRows(Integer.parseInt(args[4]));
        ObjectMapper mapper = new ObjectMapper();
        Map<String, List<Map<String, Object>>> result = new LinkedHashMap<>();
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:file:" + args[0].replace('\\', '/') + "?mode=ro")) {
            List<String> codes = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement("SELECT DISTINCT document_code FROM judgement_document WHERE job_id=? ORDER BY 1")) {
                p.setString(1, args[1]);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) codes.add(r.getString(1));
                }
            }
            for (String code : codes) {
                List<JsonNode> packets = new ArrayList<>();
                List<ObjectNode> decisions = new ArrayList<>();
                String latest = "(SELECT MAX(attempt) FROM judgement_document WHERE job_id=? AND document_code=?)";
                try (PreparedStatement p = c.prepareStatement("SELECT packet_json FROM judgement_chunk WHERE job_id=? AND document_code=? "
                        + "AND status='DONE' AND attempt=" + latest + " ORDER BY chunk_name")) {
                    p.setString(1, args[1]);
                    p.setString(2, code);
                    p.setString(3, args[1]);
                    p.setString(4, code);
                    try (ResultSet r = p.executeQuery()) {
                        while (r.next()) packets.add(mapper.readTree(r.getString(1)));
                    }
                }
                try (PreparedStatement p = c.prepareStatement("SELECT usable, decision_json FROM judgement_decision WHERE job_id=? "
                        + "AND document_code=? AND attempt=" + latest + " ORDER BY item_id")) {
                    p.setString(1, args[1]);
                    p.setString(2, code);
                    p.setString(3, args[1]);
                    p.setString(4, code);
                    try (ResultSet r = p.executeQuery()) {
                        while (r.next()) {
                            ObjectNode d = (ObjectNode) mapper.readTree(r.getString(2));
                            d.put("usable", r.getInt(1) == 1);
                            decisions.add(d);
                        }
                    }
                }
                ExtensionPlan plan = ExtensionCandidates.generate(new ExtensionInput(code, packets, decisions), config);
                List<Map<String, Object>> list = new ArrayList<>();
                for (ObjectNode cand : plan.candidates()) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("ruleId", cand.path("ruleId").asText());
                    m.put("T", cand.path("T").asInt());
                    m.put("R", cand.path("R").asInt());
                    m.put("cells", mapper.convertValue(cand.path("cells"), Object.class));
                    list.add(m);
                }
                result.put(code, list);
                System.out.println(code + ": " + list.size() + " candidate(s)");
            }
        }
        Files.writeString(Path.of(args[2]), mapper.writerWithDefaultPrettyPrinter().writeValueAsString(result));
    }
}
