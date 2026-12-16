package com.knowledgecoach.kb.studio.server;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** The browser UI is packaged and fits the server's Content-Security-Policy (no inline script or style, no HTML from text). */
class StaticUiTest {

    private static String text(String path) throws Exception {
        StaticFiles.Resource resource = StaticFiles.find(path);
        assertNotNull(resource, path + " is packaged");
        return new String(resource.bytes(), StandardCharsets.UTF_8);
    }

    @Test
    void thePageLoadsOnlyPackagedFilesAndNoInlineCode() throws Exception {
        String html = text("/");

        Matcher refs = Pattern.compile("(?:src|href)=\"(/[^\"]+)\"").matcher(html);
        int found = 0;
        while (refs.find()) {
            assertNotNull(StaticFiles.find(refs.group(1)), refs.group(1) + " is packaged");
            found++;
        }
        assertTrue(found >= 2, "the page names its stylesheet and script");
        assertFalse(Pattern.compile("<script(?![^>]*\\ssrc=)[^>]*>").matcher(html).find(), "no inline script");
        assertFalse(Pattern.compile("\\sstyle=").matcher(html).find(), "no inline style attribute");
        assertFalse(Pattern.compile("\\son[a-z]+=").matcher(html).find(), "no inline event handler");
    }

    @Test
    void thePageHasFourTabsAndTheSetUpAndAssignWorkspaces() throws Exception {
        String html = text("/");
        for (String id : new String[] {"tab-kb", "tab-setup", "tab-assign", "tab-instr", "ws-setup", "ws-assign", "panel-title", "panel-align", "panel-assign", "panel-review", "panel-download"}) {
            assertTrue(html.contains("id=\"" + id + "\""), id + " is on the page");
        }
        assertFalse(html.contains("title-dialog"), "the title package list is a page, not a dialog");
    }

    @Test
    void everyImportedScriptExistsAndNoneBuildsHtmlFromText() throws Exception {
        Set<String> seen = new LinkedHashSet<>();
        Deque<String> todo = new ArrayDeque<>(Set.of("/js/app.js"));
        Pattern imports = Pattern.compile("from \"\\./([a-z]+\\.js)\"");
        Pattern forbidden = Pattern.compile("innerHTML|outerHTML|insertAdjacentHTML|document\\.write|\\beval\\(|new Function\\(|setAttribute\\(\"style\"");
        while (!todo.isEmpty()) {
            String path = todo.pop();
            if (!seen.add(path)) continue;
            String source = text(path);
            Matcher m = imports.matcher(source);
            while (m.find()) todo.push("/js/" + m.group(1));
            assertFalse(forbidden.matcher(source).find(), path + " must not build markup from text or set inline styles");
        }
        assertTrue(seen.containsAll(Set.of("/js/app.js", "/js/api.js", "/js/dom.js", "/js/source.js", "/js/align.js", "/js/titles.js", "/js/assign.js", "/js/review.js", "/js/download.js", "/js/files.js", "/js/assignprogress.js", "/js/passinfo.js", "/js/explain.js", "/js/instructions.js", "/js/instreditor.js", "/js/diff.js", "/js/mode.js", "/js/mdview.js", "/js/llmdebug.js", "/js/jsonview.js", "/js/exampleform.js")), seen.toString());
        assertTrue(text("/").contains("id=\"debug-panel\""), "the side panel for the model calls is on the page");
    }
}
