package com.knowledgecoach.kb.studio.assign;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Purpose: the real FolderOpener: Windows Explorer, started with the path as a separate argument.
 * Place: the Studio is a local tool bound to 127.0.0.1, so the file manager opens on the user's own screen.
 * Contract: no shell is involved; other systems get a clear refusal instead of a silent no-op.
 * Verification: none automatic (it starts a window); the route is covered through a fake in AssignFlowTest.
 */
public final class ExplorerFolderOpener implements FolderOpener {

    @Override
    public void open(Path fileOrFolder) throws IOException {
        if (!System.getProperty("os.name", "").toLowerCase().contains("win")) {
            throw new IllegalStateException("Opening a folder is only supported on Windows; the path is " + fileOrFolder);
        }
        List<String> command = Files.isDirectory(fileOrFolder)
                ? List.of("explorer.exe", fileOrFolder.toString())
                : List.of("explorer.exe", "/select,", fileOrFolder.toString());
        new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
    }
}
