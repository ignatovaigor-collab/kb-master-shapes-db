package com.knowledgecoach.kb.inputprocessor.inventory;

import com.fasterxml.jackson.databind.JsonNode;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;

import com.knowledgecoach.kb.inputprocessor.common.DocumentCode;
import com.knowledgecoach.kb.inputprocessor.common.Files2;
import com.knowledgecoach.kb.inputprocessor.common.Hashing;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Step 0: read-only inventory of an input package.
 *
 * <p>Hashes every Word, HTML, metadata, entity/risk and GenSum file, pairs Word with annotated
 * HTML by document code, and counts the human-authored {@code script#rules} entries. The result
 * is written as {@code source_manifest.json}, the contract the downstream reference tools read.
 * Nothing under an input package is ever modified.</p>
 */
public final class SourceInventory {

    public static final String MANIFEST_FILE = "source_manifest.json";
    public static final String REPORT_FILE = "source_report.md";
    public static final String STATUS_COMPLETE = "SOURCE_INVENTORY_COMPLETE";
    public static final String STATUS_FAILED = "SOURCE_INVENTORY_FAILED";

    private SourceInventory() {}

    /** Scans the given packages (title to folder) into one manifest; does not write anything. */
    public static Manifest scan(String buildId, Path artifactRoot, Path stagingRoot,
                                Map<String, Path> sources) throws Exception {
        Manifest manifest = new Manifest();
        manifest.buildId = buildId;
        manifest.createdAt = Instant.now().toString();
        manifest.artifactRoot = artifactRoot.toAbsolutePath().normalize().toString();
        manifest.stagingRoot = stagingRoot.toAbsolutePath().normalize().toString();
        for (Map.Entry<String, Path> source : sources.entrySet()) {
            manifest.packages.add(scanPackage(source.getKey(), source.getValue()));
        }
        finish(manifest);
        return manifest;
    }

    /** Recomputes totals, blocking issues and status after the package list is final. */
    public static void finish(Manifest manifest) {
        manifest.totals = Totals.from(manifest.packages);
        manifest.blockingIssues.clear();
        for (PackageEntry pkg : manifest.packages) manifest.blockingIssues.addAll(pkg.blockingIssues);
        manifest.status = manifest.blockingIssues.isEmpty() ? STATUS_COMPLETE : STATUS_FAILED;
    }

    /** Writes source_manifest.json and source_report.md into the manifest's staging root. */
    public static Path write(Manifest manifest) throws IOException {
        Path stagingRoot = Path.of(manifest.stagingRoot);
        Path manifestPath = stagingRoot.resolve(MANIFEST_FILE);
        Files2.refuseExisting(manifestPath, "Source manifest already exists; outputs are immutable");
        Files.createDirectories(stagingRoot);
        Files2.writeJsonAtomically(manifestPath, manifest);
        Files.writeString(stagingRoot.resolve(REPORT_FILE), renderReport(manifest), StandardCharsets.UTF_8);
        return manifestPath;
    }

    public static Manifest read(Path manifestPath) throws IOException {
        return Files2.MAPPER.readValue(manifestPath.toFile(), Manifest.class);
    }

    private static PackageEntry scanPackage(String title, Path configuredRoot) throws Exception {
        Path root = configuredRoot.toAbsolutePath().normalize();
        PackageEntry result = new PackageEntry();
        result.title = title;
        result.rootPath = root.toString();

        if (!Files.isDirectory(root)) {
            result.blockingIssues.add("Missing source package: " + root);
            return result;
        }

        Map<String, List<Artifact>> wordsByCode = new TreeMap<>();
        Map<String, List<Artifact>> htmlByCode = new TreeMap<>();

        scanArtifactDirectory(root, "Word", "WORD", ".docx", result, wordsByCode);
        scanArtifactDirectory(root, "Html", "HTML", ".html", result, htmlByCode);
        scanArtifactDirectory(root, "Metadata", "METADATA", null, result, null);
        scanArtifactDirectory(root, "EntityAndRiskLists", "ENTITY_LIST", null, result, null);
        scanArtifactDirectory(root, "GenSum", "GENSUM", null, result, null);

        Map<String, Boolean> codes = new TreeMap<>();
        wordsByCode.keySet().forEach(code -> codes.put(code, Boolean.TRUE));
        htmlByCode.keySet().forEach(code -> codes.put(code, Boolean.TRUE));

        for (String code : codes.keySet()) {
            List<Artifact> words = wordsByCode.getOrDefault(code, List.of());
            List<Artifact> htmls = htmlByCode.getOrDefault(code, List.of());

            DocumentEntry doc = new DocumentEntry();
            doc.documentCode = code;
            doc.wordArtifacts.addAll(words);
            doc.htmlArtifacts.addAll(htmls);

            if (words.size() > 1 || htmls.size() > 1) {
                doc.pairingStatus = "AMBIGUOUS";
                doc.issues.add("Expected at most one Word and one HTML artifact for " + code
                        + " but found word=" + words.size() + ", html=" + htmls.size());
                result.blockingIssues.add(title + "/" + code + ": " + doc.issues.get(0));
            } else if (words.size() == 1 && htmls.size() == 1) {
                doc.pairingStatus = "PAIRED";
            } else if (htmls.size() == 1) {
                doc.pairingStatus = "HTML_ONLY_GROUND_TRUTH";
            } else {
                doc.pairingStatus = "WORD_ONLY_NO_GROUND_TRUTH";
            }

            if (htmls.size() == 1) {
                Artifact html = htmls.get(0);
                RulesInfo rules = readRules(Path.of(html.absolutePath));
                doc.rulesScriptPresent = rules.present;
                doc.groundTruthRuleCount = rules.count;
                doc.rulesParseError = rules.error;
                html.rulesScriptPresent = rules.present;
                html.groundTruthRuleCount = rules.count;
                html.rulesParseError = rules.error;

                if (!rules.present) {
                    String issue = title + "/" + code + ": annotated HTML has no script#rules";
                    doc.issues.add(issue);
                    result.blockingIssues.add(issue);
                } else if (rules.error != null) {
                    String issue = title + "/" + code + ": rules JSON is invalid: " + rules.error;
                    doc.issues.add(issue);
                    result.blockingIssues.add(issue);
                }
            }
            result.documents.add(doc);
        }

        result.counts = PackageCounts.from(result);
        return result;
    }

    private static void scanArtifactDirectory(
            Path packageRoot, String directoryName, String artifactType, String requiredExtension,
            PackageEntry target, Map<String, List<Artifact>> byCode) throws Exception {

        Path directory = packageRoot.resolve(directoryName);
        if (!Files.isDirectory(directory)) return;

        List<Path> files;
        try (Stream<Path> walk = Files.walk(directory)) {
            files = walk.filter(Files::isRegularFile)
                    .filter(path -> !path.getFileName().toString().startsWith("~$"))
                    .filter(path -> requiredExtension == null
                            || path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(requiredExtension))
                    .sorted()
                    .toList();
        }

        for (Path file : files) {
            Artifact artifact = artifact(packageRoot, file, artifactType);
            target.artifacts.add(artifact);
            if (byCode != null) {
                Optional<String> code = DocumentCode.of(file);
                if (code.isPresent()) {
                    artifact.documentCode = code.get();
                    byCode.computeIfAbsent(code.get(), ignored -> new ArrayList<>()).add(artifact);
                }
            }
        }
    }

    private static Artifact artifact(Path packageRoot, Path file, String artifactType) throws Exception {
        Artifact artifact = new Artifact();
        artifact.artifactType = artifactType;
        artifact.absolutePath = file.toAbsolutePath().normalize().toString();
        artifact.packageRelativePath = packageRoot.relativize(file).toString().replace('\\', '/');
        artifact.sizeBytes = Files.size(file);
        artifact.modifiedAt = Files.getLastModifiedTime(file).toInstant().toString();
        artifact.sha256 = Hashing.sha256(file);
        return artifact;
    }

    private static RulesInfo readRules(Path htmlFile) {
        try {
            org.jsoup.nodes.Document html = Jsoup.parse(htmlFile.toFile(), StandardCharsets.UTF_8.name());
            Element script = html.selectFirst("script#rules");
            if (script == null) return new RulesInfo(false, 0, null);
            String json = script.data().trim();
            if (json.isEmpty()) return new RulesInfo(true, 0, "rules script is empty");
            JsonNode node = Files2.MAPPER.readTree(json);
            if (!node.isArray()) return new RulesInfo(true, 0, "rules script root is not a JSON array");
            return new RulesInfo(true, node.size(), null);
        } catch (Exception e) {
            return new RulesInfo(true, 0, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    public static String renderReport(Manifest manifest) {
        StringBuilder out = new StringBuilder();
        out.append("# Input Package Source Inventory\n\n")
                .append("- Build ID: `").append(manifest.buildId).append("`\n")
                .append("- Created: `").append(manifest.createdAt).append("`\n")
                .append("- Status: **").append(manifest.status).append("**\n\n")
                .append("| Title | HTML | Paired | HTML-only GT | Word-only | GT rules | Issues |\n")
                .append("|---|---:|---:|---:|---:|---:|---:|\n");
        for (PackageEntry pkg : manifest.packages) {
            PackageCounts c = pkg.counts;
            if (c == null) {
                out.append('|').append(pkg.title).append("|-|-|-|-|-|").append(pkg.blockingIssues.size()).append("|\n");
                continue;
            }
            out.append('|').append(pkg.title)
                    .append('|').append(c.htmlFiles)
                    .append('|').append(c.pairedDocuments)
                    .append('|').append(c.htmlOnlyGroundTruthDocuments)
                    .append('|').append(c.wordOnlyDocuments)
                    .append('|').append(c.groundTruthRuleInstances)
                    .append('|').append(pkg.blockingIssues.size()).append("|\n");
        }
        Totals t = manifest.totals;
        out.append("|**Total**|").append(t.htmlFiles)
                .append('|').append(t.pairedDocuments)
                .append('|').append(t.htmlOnlyGroundTruthDocuments)
                .append('|').append(t.wordOnlyDocuments)
                .append('|').append(t.groundTruthRuleInstances)
                .append('|').append(t.blockingIssueCount).append("|\n\n");

        if (!manifest.blockingIssues.isEmpty()) {
            out.append("## Blocking issues\n\n");
            for (String issue : manifest.blockingIssues) out.append("- ").append(issue).append('\n');
        }
        return out.toString();
    }

    private record RulesInfo(boolean present, int count, String error) {}

    public static final class Manifest {
        public String buildId;
        public String createdAt;
        public String status;
        public String artifactRoot;
        public String stagingRoot;
        public List<PackageEntry> packages = new ArrayList<>();
        public Totals totals;
        public List<String> blockingIssues = new ArrayList<>();
    }

    public static final class PackageEntry {
        public String title;
        public String rootPath;
        public List<Artifact> artifacts = new ArrayList<>();
        public List<DocumentEntry> documents = new ArrayList<>();
        public PackageCounts counts;
        public List<String> blockingIssues = new ArrayList<>();
    }

    public static final class Artifact {
        public String artifactType;
        public String documentCode;
        public String absolutePath;
        public String packageRelativePath;
        public long sizeBytes;
        public String modifiedAt;
        public String sha256;
        public Boolean rulesScriptPresent;
        public Integer groundTruthRuleCount;
        public String rulesParseError;
    }

    public static final class DocumentEntry {
        public String documentCode;
        public String pairingStatus;
        public List<Artifact> wordArtifacts = new ArrayList<>();
        public List<Artifact> htmlArtifacts = new ArrayList<>();
        public boolean rulesScriptPresent;
        public int groundTruthRuleCount;
        public String rulesParseError;
        public List<String> issues = new ArrayList<>();
    }

    public static final class PackageCounts {
        public int artifacts;
        public int wordFiles;
        public int htmlFiles;
        public int metadataFiles;
        public int entityListFiles;
        public int genSumFiles;
        public int pairedDocuments;
        public int htmlOnlyGroundTruthDocuments;
        public int wordOnlyDocuments;
        public int ambiguousDocuments;
        public int groundTruthRuleInstances;

        static PackageCounts from(PackageEntry pkg) {
            PackageCounts counts = new PackageCounts();
            counts.artifacts = pkg.artifacts.size();
            for (Artifact artifact : pkg.artifacts) {
                switch (artifact.artifactType) {
                    case "WORD" -> counts.wordFiles++;
                    case "HTML" -> counts.htmlFiles++;
                    case "METADATA" -> counts.metadataFiles++;
                    case "ENTITY_LIST" -> counts.entityListFiles++;
                    case "GENSUM" -> counts.genSumFiles++;
                    default -> { }
                }
            }
            for (DocumentEntry doc : pkg.documents) {
                switch (doc.pairingStatus) {
                    case "PAIRED" -> counts.pairedDocuments++;
                    case "HTML_ONLY_GROUND_TRUTH" -> counts.htmlOnlyGroundTruthDocuments++;
                    case "WORD_ONLY_NO_GROUND_TRUTH" -> counts.wordOnlyDocuments++;
                    case "AMBIGUOUS" -> counts.ambiguousDocuments++;
                    default -> { }
                }
                counts.groundTruthRuleInstances += doc.groundTruthRuleCount;
            }
            return counts;
        }
    }

    public static final class Totals {
        public int packageCount;
        public int artifacts;
        public int wordFiles;
        public int htmlFiles;
        public int metadataFiles;
        public int entityListFiles;
        public int genSumFiles;
        public int pairedDocuments;
        public int htmlOnlyGroundTruthDocuments;
        public int wordOnlyDocuments;
        public int ambiguousDocuments;
        public int groundTruthRuleInstances;
        public int blockingIssueCount;

        static Totals from(List<PackageEntry> packages) {
            Totals totals = new Totals();
            totals.packageCount = packages.size();
            for (PackageEntry pkg : packages) {
                PackageCounts c = pkg.counts;
                if (c == null) continue;
                totals.artifacts += c.artifacts;
                totals.wordFiles += c.wordFiles;
                totals.htmlFiles += c.htmlFiles;
                totals.metadataFiles += c.metadataFiles;
                totals.entityListFiles += c.entityListFiles;
                totals.genSumFiles += c.genSumFiles;
                totals.pairedDocuments += c.pairedDocuments;
                totals.htmlOnlyGroundTruthDocuments += c.htmlOnlyGroundTruthDocuments;
                totals.wordOnlyDocuments += c.wordOnlyDocuments;
                totals.ambiguousDocuments += c.ambiguousDocuments;
                totals.groundTruthRuleInstances += c.groundTruthRuleInstances;
                totals.blockingIssueCount += pkg.blockingIssues.size();
            }
            return totals;
        }
    }
}
