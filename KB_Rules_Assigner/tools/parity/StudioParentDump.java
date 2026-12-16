import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.knowledgecoach.inheritance.studio.model.ApiModels.ParentCandidate;
import com.knowledgecoach.inheritance.studio.service.PackageCatalogService.TableProfile;
import com.knowledgecoach.inheritance.studio.service.ReferenceRepository;
import Word2HTML.inheritance.TargetDocumentLoader;
import Word2HTML.inheritance.TargetDocumentLoader.PreparedTableProfile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Purpose: dumps the Studio's own parent ranking so the new selector can be compared with it (parity check).
 * Place: throwaway single-file program; run with the Studio fat jar on the classpath (read-only use of the jar).
 * Usage: java -cp STUDIO_JAR StudioParentDump.java OLD_KB_DB BUILD_ID TARGETS_DIR OUT_JSON
 * Contract: opens the old KB read-only through the Studio code and writes only OUT_JSON.
 */
public final class StudioParentDump {

    public static void main(String[] args) throws Exception {
        if (args.length != 4) {
            throw new IllegalArgumentException("Usage: OLD_KB_DB BUILD_ID TARGETS_DIR OUT_JSON");
        }
        ReferenceRepository references = new ReferenceRepository(Path.of(args[0]), args[1]);
        Map<String, Object> result = new LinkedHashMap<>();
        List<Path> files;
        try (Stream<Path> listing = Files.list(Path.of(args[2]))) {
            files = listing.filter(p -> p.getFileName().toString().endsWith("_enriched.json")).sorted().toList();
        }
        for (Path file : files) {
            String code = file.getFileName().toString().replace("_enriched.json", "");
            List<TableProfile> tables = new ArrayList<>();
            for (PreparedTableProfile p : TargetDocumentLoader.tableProfiles(file, "Target package")) {
                tables.add(new TableProfile(p.ordinal(), p.id(), p.label(), p.rows(), p.columns(), p.cells(),
                        p.controls(), p.normalizedText()));
            }
            List<ParentCandidate> candidates = references.candidates(code, tables, 10);
            result.put(code, candidates);
            System.out.println(code + ": " + tables.size() + " tables, top " + candidates.get(0).formCode());
        }
        new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT).writeValue(Path.of(args[3]).toFile(), result);
    }
}
