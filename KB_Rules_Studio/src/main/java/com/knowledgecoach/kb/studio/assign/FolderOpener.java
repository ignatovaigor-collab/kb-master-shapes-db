package com.knowledgecoach.kb.studio.assign;

import java.io.IOException;
import java.nio.file.Path;

/**
 * Purpose: shows a file or a folder of the Studio's work area in the file manager of the machine the server runs on.
 * Place: used by AssignService only; tests replace it with a fake that records the path.
 * Contract: the path is always built by the server from a document's own work folder, never taken from a request.
 * Verification: AssignFlowTest.
 */
public interface FolderOpener {

    /** Selects the file in its folder, or opens the folder when the path is one; returns without waiting. */
    void open(Path fileOrFolder) throws IOException;
}
