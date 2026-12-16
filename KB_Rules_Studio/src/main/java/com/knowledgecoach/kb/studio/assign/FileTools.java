package com.knowledgecoach.kb.studio.assign;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Purpose: copies a folder the user names into the work folder, and deletes folders the Studio made itself.
 * Place: used by TitleService and the Knowledge Base pipeline; nothing here writes outside the paths it is given.
 * Contract: links are skipped, a copy stops at 20,000 files, a delete refuses anything outside the base folder.
 * Verification: TitleServiceTest, KbFlowTest.
 */
public final class FileTools {

    static final int MAX_FILES = 20_000;

    private FileTools() {}

    /** Copies the files of a folder (not its links); returns how many. The check runs per entry so a cancel is seen. */
    public static int copyTree(Path from, Path to, Consumer<String> log, Runnable check) throws IOException {
        int files = 0;
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path source : walk.toList()) {
                check.run();
                Path target = to.resolve(from.relativize(source).toString());
                if (Files.isSymbolicLink(source)) {
                    log.accept("Skipped a link: " + from.relativize(source));
                    continue;
                }
                if (Files.isDirectory(source)) Files.createDirectories(target);
                else {
                    if (++files > MAX_FILES) throw new IllegalStateException("The folder has more than " + MAX_FILES + " files; is it the package folder?");
                    Files.createDirectories(target.getParent());
                    Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        return files;
    }

    /** Deletes a folder the Studio made itself; refuses the base folder and anything outside it. */
    public static void deleteInside(Path base, Path folder) throws IOException {
        Path normal = folder.toAbsolutePath().normalize();
        if (!normal.startsWith(base.toAbsolutePath().normalize()) || normal.equals(base.toAbsolutePath().normalize())) {
            throw new IllegalStateException("Refusing to delete outside the work folder: " + normal);
        }
        if (!Files.exists(normal)) return;
        if (Files.exists(base) && !normal.toRealPath().startsWith(base.toRealPath())) {
            throw new IllegalStateException("Refusing to delete outside the work folder (a link leads out): " + normal);
        }
        try (Stream<Path> walk = Files.walk(normal)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
        }
    }
}
