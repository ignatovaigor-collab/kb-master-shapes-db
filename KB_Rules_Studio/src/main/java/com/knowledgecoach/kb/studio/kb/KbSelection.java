package com.knowledgecoach.kb.studio.kb;

import com.knowledgecoach.kb.studio.StudioConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.function.Supplier;

/**
 * Purpose: says which KB database the Assign workspace reads: the one given at start, or one a pipeline made.
 * Place: asked by AssignService for every command it starts; the choice is kept in studio.db across restarts.
 * Contract: a kept choice whose file is gone falls back to the start-up database; the database is never changed here.
 * Verification: KbFlowTest.
 */
public final class KbSelection implements Supplier<Path> {

    private static final String SETTING = "kbPipeline";

    private final StudioConfig config;
    private final KbStore store;
    private volatile String pipelineId;

    public KbSelection(StudioConfig config, KbStore store) throws SQLException {
        this.config = config;
        this.store = store;
        String kept = store.setting(SETTING);
        if (kept != null && Files.isRegularFile(config.pipelineDb(kept))) pipelineId = kept;
    }

    @Override
    public Path get() {
        String id = pipelineId;
        return id == null ? config.kbDb() : config.pipelineDb(id);
    }

    /** The pipeline whose database is in use, or null for the start-up database. */
    public String pipelineId() {
        return pipelineId;
    }

    public synchronized void select(String id) throws SQLException {
        store.setSetting(SETTING, id);
        pipelineId = id;
    }
}
