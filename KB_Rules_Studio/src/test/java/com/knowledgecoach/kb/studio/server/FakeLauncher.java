package com.knowledgecoach.kb.studio.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgecoach.kb.studio.assign.ToolLauncher;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Stands in for the processor and the assigner jars: it writes the files each command would write. */
final class FakeLauncher implements ToolLauncher {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    final List<List<String>> calls = new CopyOnWriteArrayList<>();
    final Map<String, Integer> exitCodes = new ConcurrentHashMap<>();
    /** Documents the batch ranking reports as FAILED. */
    final java.util.Set<String> failDocs = ConcurrentHashMap.newKeySet();
    volatile String blockOn;
    volatile CountDownLatch release = new CountDownLatch(1);
    private volatile String lastCode = "X-0";

    static String arg(List<String> command, String name) {
        int i = command.indexOf(name);
        return i < 0 ? null : command.get(i + 1);
    }

    static String sub(List<String> command) {
        return command.get(command.indexOf("-jar") + 2);
    }

    List<String> subs() {
        return calls.stream().map(FakeLauncher::sub).toList();
    }

    List<String> lastCall(String sub) {
        return calls.stream().filter(c -> sub(c).equals(sub)).reduce((a, b) -> b).orElseThrow();
    }

    @Override
    public int run(List<String> command, Path workDir, Consumer<String> log, BooleanSupplier cancelled) throws Exception {
        calls.add(command);
        String sub = sub(command);
        log.accept("fake " + sub);
        if (sub.equals(blockOn)) {
            while (release.getCount() > 0 && !cancelled.getAsBoolean()) Thread.sleep(10);
            if (cancelled.getAsBoolean()) throw new Cancelled();
        }
        Integer exit = exitCodes.get(sub);
        if (exit != null && exit != 0) {
            if (sub.equals("process")) {
                Path output = Path.of(arg(command, "--root")).resolve("KB_OutputResults").resolve(arg(command, "--package") + "_output");
                Files.createDirectories(output);
                Files.writeString(output.resolve("source_manifest.json"), "{\"blockingIssues\":[\"Expected at most one HTML artifact for X\"]}");
                log.accept("  FAILED: 1 blocking inventory issue(s); see source_manifest.json");
            }
            return exit;
        }
        switch (sub) {
            case "process" -> {
                Path enriched = Path.of(arg(command, "--root")).resolve("KB_OutputResults").resolve(arg(command, "--package") + "_output")
                        .resolve("Enriched").resolve("T").resolve("AID");
                Files.createDirectories(enriched);
                Files.writeString(enriched.resolve("AID-837_enriched.json"), "{}");
                Files.writeString(enriched.resolve("AID-841_enriched.json"), "{}");
                Files.writeString(enriched.resolve("bad name_enriched.json"), "{}");
            }
            case "select-parents" -> {
                JsonNode jobs = MAPPER.readTree(Path.of(arg(command, "--targets")).toFile());
                for (int i = 0; i < jobs.size(); i++) {
                    String file = Path.of(jobs.get(i).path("target").asText()).getFileName().toString();
                    String code = file.substring(0, file.length() - "_enriched.json".length());
                    if (failDocs.contains(code)) {
                        log.accept("RESULT\tFAILED\t" + i + "\tCannot read the target of " + code);
                        continue;
                    }
                    String mode = command.contains("--confirm-top") ? "CONFIRMED" : "RECOMMENDED";
                    Path out = Path.of(jobs.get(i).path("outDir").asText());
                    Files.createDirectories(out);
                    Files.writeString(out.resolve(code + ".parent-decision.json"), "{\"schema\":\"parent-decision/1\",\"targetCode\":\"" + code
                            + "\",\"mode\":\"" + mode + "\",\"parentFormCode\":\"AID-301\",\"parentDocumentId\":301,\"candidates\":[{\"rank\":1,\"formCode\":\"AID-301\",\"score\":0.9}]}");
                    log.accept("RESULT\tOK\t" + i + "\t" + code + "\t" + mode + "\tAID-301");
                }
            }
            case "select-parent" -> {
                String file = Path.of(arg(command, "--target")).getFileName().toString();
                String code = file.substring(0, file.length() - "_enriched.json".length());
                lastCode = code;
                String confirm = arg(command, "--confirm");
                boolean none = command.contains("--no-valid-parent");
                boolean top = command.contains("--confirm-top");
                String mode = none ? "NO_VALID_PARENT" : confirm != null || top ? "CONFIRMED" : "RECOMMENDED";
                String form = none ? "null" : "\"" + (confirm != null ? confirm : "AID-301") + "\"";
                Path out = Path.of(arg(command, "--out-dir"));
                Files.createDirectories(out);
                Files.writeString(out.resolve(code + ".parent-decision.json"), "{\"schema\":\"parent-decision/1\",\"targetCode\":\"" + code
                        + "\",\"mode\":\"" + mode + "\",\"parentFormCode\":" + form + ",\"parentDocumentId\":" + (none ? "null" : "301")
                        + ",\"candidates\":[{\"rank\":1,\"formCode\":\"AID-301\",\"score\":0.9}]}");
            }
            case "match-rules" -> {
                String file = Path.of(arg(command, "--target")).getFileName().toString();
                lastCode = file.substring(0, file.length() - "_enriched.json".length());
            }
            case "consolidate" -> {
                Path out = Path.of(arg(command, "--out-dir")).resolve(arg(command, "--run-id"));
                Files.createDirectories(out);
                Files.writeString(out.resolve(lastCode + ".consolidated.json"),
                        "{\"schema\":\"consolidated/1\",\"documentCode\":\"" + lastCode + "\",\"items\":[],\"summary\":{\"items\":3,\"applied\":2"
                                + (command.contains("--target") ? ",\"byAgreement\":{}" : "") + "}}");
            }
            case "export-cms" -> {
                Path out = Path.of(arg(command, "--out-dir")).resolve(arg(command, "--run-id"));
                Files.createDirectories(out);
                Path html = Path.of(arg(command, "--html"));
                Files.writeString(out.resolve(html.getFileName().toString()), "<html>exported</html>");
                Files.writeString(out.resolve(lastCode + ".export-summary.json"), "{\"rulesExported\":2}");
            }
            case "check-instructions" -> log.accept("RESULT {\"ok\":true,\"errors\":[],\"cards\":2,\"prompts\":{}}");
            default -> { }
        }
        return 0;
    }
}
