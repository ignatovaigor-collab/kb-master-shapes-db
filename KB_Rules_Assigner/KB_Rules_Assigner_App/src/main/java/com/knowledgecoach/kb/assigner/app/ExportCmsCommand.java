package com.knowledgecoach.kb.assigner.app;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.assigner.common.KbDatabase;
import com.knowledgecoach.kb.assigner.common.RunDatabase;
import com.knowledgecoach.kb.assigner.ruleconsolidator.CmsExporter;
import com.knowledgecoach.kb.assigner.ruleconsolidator.SiblingHtml;
import com.knowledgecoach.kb.assigner.ruleconsolidator.SourceControls;
import com.knowledgecoach.kb.assigner.ruleconsolidator.SourceRules;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Purpose: writes the KC CMS import file for a run: the clean HTML with the applied rules, controls and child rows.
 * Place: consolidates the run, then takes the KB rules and drop-downs from the run's stored copy, else from --kb-db.
 * Contract: the HTML on disk is never changed; the export goes to --out-dir; a name without the form code only warns.
 * Verification: ExportCmsCommandTest.
 */
final class ExportCmsCommand {

    static final Set<String> VALUE_OPTIONS = withExtra(ConsolidateCommand.VALUE_OPTIONS, "--kb-db", "--html", "--metadata", "--siblings");

    private ExportCmsCommand() {}

    /** Package layout: <root>/Html/<path>.html has its sidecar at <root>/Metadata/<path>.html.metadata.properties.xml. */
    static Path sidecarOf(Path html) {
        Path absolute = html.toAbsolutePath().normalize();
        for (Path folder = absolute.getParent(); folder != null; folder = folder.getParent()) {
            if (folder.getFileName() != null && "Html".equals(folder.getFileName().toString()) && folder.getParent() != null) {
                Path sidecar = folder.getParent().resolve("Metadata").resolve(folder.relativize(absolute).toString() + ".metadata.properties.xml");
                return Files.isRegularFile(sidecar) ? sidecar : null;
            }
        }
        return null;
    }

    private static Set<String> withExtra(Set<String> base, String... extra) {
        Set<String> all = new HashSet<>(base);
        all.addAll(Set.of(extra));
        return Set.copyOf(all);
    }

    static int run(Options options, PrintStream out) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        Path htmlFile = Path.of(options.required("--html"));
        if (!Files.isRegularFile(htmlFile)) throw new IllegalArgumentException("Target HTML not found: " + htmlFile);
        String metadata = null;
        Path metadataFile = options.get("--metadata") != null ? Path.of(options.get("--metadata")) : sidecarOf(htmlFile);
        if (metadataFile != null) {
            if (!Files.isRegularFile(metadataFile)) throw new IllegalArgumentException("Metadata file not found: " + metadataFile);
            metadata = Files.readString(metadataFile, StandardCharsets.UTF_8);
        } else {
            out.println("Warning: no Metadata sidecar found for the HTML; the target landlord will be the nil identifier (use --metadata)");
        }
        KbDatabase kb = options.get("--kb-db") == null ? null : KbDatabase.open(Path.of(options.get("--kb-db")));
        ObjectNode result = ConsolidateCommand.consolidate(options, mapper);
        String code = result.path("documentCode").asText();
        String name = htmlFile.getFileName().toString();
        if (!name.toLowerCase(Locale.ROOT).contains(code.toLowerCase(Locale.ROOT))) {
            out.println("Warning: the HTML file name does not contain the form code " + code + "; check that it is the right document");
        }

        RunDatabase run = RunDatabase.open(ConsolidateCommand.runDbFile(options));
        CmsExporter exporter = new CmsExporter(SourceRules.fromRunOrKb(run, kb, mapper), mapper)
                .withControls(SourceControls.fromRunOrKb(run, kb, mapper));
        var siblings = MatchRulesCommand.siblingIndex(options);
        if (siblings != null) exporter.withForeign(new SiblingHtml(siblings));
        CmsExporter.Export export = exporter.export(result,
                Files.readString(htmlFile, StandardCharsets.UTF_8), CmsExporter.landlordOf(metadata), name);
        Path dir = ConsolidateCommand.outputDir(options, result);
        Files.createDirectories(dir);
        Files.write(dir.resolve(name), export.bytes());
        Files.writeString(dir.resolve(code + ".consolidated.json"), mapper.writerWithDefaultPrettyPrinter().writeValueAsString(result));
        Path summary = dir.resolve(code + ".export-summary.json");
        Files.writeString(summary, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(export.summary()));
        ConsolidateCommand.print(result, dir.resolve(code + ".consolidated.json"), out);
        out.println("Exported " + export.summary().path("rulesExported").asInt() + " rule(s), "
                + export.summary().path("placeholders").asInt() + " placeholder(s) in " + export.summary().path("rulesWithPlaceholders").asInt()
                + " rule(s), " + export.summary().path("foreignObjectReferencesResolved").asInt() + " reference(s) into other forms moved to the title's new edition, "
                + export.summary().path("foreignObjectReferencesKeptFromKbSource").asInt() + " kept as the KB has them");
        JsonNode markup = export.summary().path("markup");
        if (markup.isObject()) {
            out.println("Markup: " + markup.path("controlsWritten").asInt() + " control(s) and " + markup.path("rowsMadeChildren").asInt()
                    + " child row(s) written, " + markup.path("entriesForReview").asInt() + " entries left for review; skipped "
                    + markup.path("controlsSkipped") + " " + markup.path("rowsSkipped"));
        }
        out.println("CMS file: " + dir.resolve(name).toAbsolutePath().normalize());
        return 0;
    }
}
