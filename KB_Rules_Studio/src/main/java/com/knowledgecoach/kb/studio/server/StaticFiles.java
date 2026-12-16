package com.knowledgecoach.kb.studio.server;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Purpose: serves the browser UI files that are packaged with the jar under /web.
 * Place: used by StudioServer for every path that is not /health or /api/.
 * Contract: only plain name segments are accepted, so no path can leave /web; the root path serves its index.html.
 * Verification: StudioServerTest.
 */
final class StaticFiles {

    record Resource(byte[] bytes, String contentType) {}

    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");
    private static final Map<String, String> TYPES = Map.of(
            "html", "text/html; charset=utf-8",
            "js", "text/javascript; charset=utf-8",
            "css", "text/css; charset=utf-8",
            "json", "application/json; charset=utf-8",
            "svg", "image/svg+xml",
            "png", "image/png",
            "ico", "image/x-icon");

    private StaticFiles() {}

    /** The file for a request path, or null when the path is not a safe name or no such file is packaged. */
    static Resource find(String path) throws IOException {
        String relative = relative(path);
        if (relative == null) return null;
        String extension = relative.substring(relative.lastIndexOf('.') + 1).toLowerCase(java.util.Locale.ROOT);
        String type = TYPES.get(extension);
        if (type == null) return null;
        try (InputStream in = StaticFiles.class.getResourceAsStream("/web/" + relative)) {
            return in == null ? null : new Resource(in.readAllBytes(), type);
        }
    }

    /** "/" is index.html; null for an empty, hidden, dotted or otherwise unsafe segment. */
    static String relative(String path) {
        if (path == null || !path.startsWith("/")) return null;
        if (path.equals("/")) return "index.html";
        String[] segments = path.substring(1).split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            if (!SEGMENT.matcher(segments[i]).matches() || segments[i].contains("..")) return null;
        }
        return String.join("/", segments);
    }
}
