package com.knowledgecoach.kb.studio.kb;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.studio.StudioConfig;
import com.knowledgecoach.kb.studio.assign.FileTools;
import com.knowledgecoach.kb.studio.assign.Names;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * Purpose: keeps the input packages of the Studio's own processor root: list, add a copy of a folder, remove.
 * Place: the first part of the Knowledge Base workspace; a KB build reads every package in this root.
 * Contract: the source folder is only read; nothing changes while a KB job runs; a package folder is <name>_input.
 * Verification: KbFlowTest.
 */
public final class KbPackages {

    private static final String SUFFIX = "_input";

    private final StudioConfig config;
    private final ObjectMapper mapper;
    private final BooleanSupplier locked;

    KbPackages(StudioConfig config, ObjectMapper mapper, BooleanSupplier locked) {
        this.config = config;
        this.mapper = mapper;
        this.locked = locked;
    }

    private Path root() {
        return config.kbProcessorRoot().resolve("KB_InputPackages");
    }

    /** The packages in the Studio's root, and the *_input folders of the processor module that could be added. */
    public ObjectNode list() throws IOException {
        ObjectNode out = mapper.createObjectNode();
        out.put("root", root().toString());
        List<String> names = names();
        ArrayNode packages = out.putArray("packages");
        for (String name : names) {
            ObjectNode node = packages.addObject();
            node.put("name", name);
            long[] size = size(root().resolve(name + SUFFIX));
            node.put("files", size[0]);
            node.put("bytes", size[1]);
        }
        ArrayNode sources = out.putArray("sources");
        Path shipped = config.processorHome().resolve("KB_InputPackages");
        if (Files.isDirectory(shipped)) {
            try (Stream<Path> children = Files.list(shipped)) {
                for (Path dir : children.filter(Files::isDirectory).sorted().toList()) {
                    String folder = dir.getFileName().toString();
                    if (!folder.endsWith(SUFFIX) || folder.length() == SUFFIX.length()) continue;
                    String name = folder.substring(0, folder.length() - SUFFIX.length());
                    ObjectNode node = sources.addObject();
                    node.put("name", name);
                    node.put("path", dir.toString());
                    node.put("added", names.contains(name));
                }
            }
        }
        return out;
    }

    /** Names of the packages in the root, sorted. */
    public List<String> names() throws IOException {
        List<String> names = new ArrayList<>();
        if (Files.isDirectory(root())) {
            try (Stream<Path> children = Files.list(root())) {
                for (Path dir : children.filter(Files::isDirectory).sorted().toList()) {
                    String folder = dir.getFileName().toString();
                    if (folder.endsWith(SUFFIX) && folder.length() > SUFFIX.length()) names.add(folder.substring(0, folder.length() - SUFFIX.length()));
                }
            }
        }
        return names;
    }

    /** Copies a folder (it must hold an Html folder) as package <name>; the source is not changed. */
    public synchronized ObjectNode add(String name, String sourcePath) throws IOException {
        requireUnlocked();
        String clean = name == null ? "" : name.trim();
        if (clean.endsWith(SUFFIX)) clean = clean.substring(0, clean.length() - SUFFIX.length());
        Names.requireSafe(clean, "The package name");
        Path source = Path.of(sourcePath == null ? "" : sourcePath.trim());
        if (!source.isAbsolute() || !Files.isDirectory(source)) throw new IllegalArgumentException("sourcePath must be an existing folder, as a full path");
        if (!Files.isDirectory(source.resolve("Html"))) throw new IllegalArgumentException("The folder must contain an Html folder with the documents");
        Path target = root().resolve(clean + SUFFIX);
        if (Files.exists(target)) throw new IllegalStateException("A package named " + clean + " exists; remove it first or use another name");
        try {
            FileTools.copyTree(source, target, line -> { }, () -> { });
        } catch (IOException | RuntimeException e) {
            FileTools.deleteInside(config.kbRoot(), target);
            throw e;
        }
        ObjectNode out = mapper.createObjectNode();
        out.put("name", clean);
        long[] size = size(target);
        out.put("files", size[0]);
        out.put("bytes", size[1]);
        return out;
    }

    public synchronized void remove(String name) throws IOException {
        requireUnlocked();
        Names.requireSafe(name, "The package name");
        Path target = root().resolve(name + SUFFIX);
        if (!Files.isDirectory(target)) throw new NoSuchElementException("Unknown package " + name);
        FileTools.deleteInside(config.kbRoot(), target);
    }

    private void requireUnlocked() {
        if (locked.getAsBoolean()) throw new IllegalStateException("A Knowledge Base job is running; wait for it before changing the packages");
    }

    private static long[] size(Path folder) throws IOException {
        long[] total = new long[2];
        if (!Files.isDirectory(folder)) return total;
        try (Stream<Path> walk = Files.walk(folder)) {
            for (Path file : walk.filter(Files::isRegularFile).toList()) {
                total[0]++;
                total[1] += Files.size(file);
            }
        }
        return total;
    }
}
