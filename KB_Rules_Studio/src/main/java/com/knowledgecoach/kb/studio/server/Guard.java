package com.knowledgecoach.kb.studio.server;

import com.sun.net.httpserver.HttpExchange;
import java.util.List;
import java.util.Set;

/**
 * Purpose: refuses requests that a browser on another site, or a rebinding DNS name, could send to a local server.
 * Place: runs first on every request; the Studio listens on 127.0.0.1 only and has no login, so this is its protection.
 * Contract: Host must be a loopback name with the bound port; a changing request needs a same-origin Origin and JSON.
 * Verification: StudioServerTest.
 */
final class Guard {

    private static final Set<String> METHODS = Set.of("GET", "HEAD", "POST", "PUT", "DELETE");

    private Guard() {}

    static void check(HttpExchange exchange, List<String> allowedHosts) {
        String method = exchange.getRequestMethod();
        if (!METHODS.contains(method)) throw new HttpError(405, "Method not allowed");
        String host = exchange.getRequestHeaders().getFirst("Host");
        if (host == null || !allowedHosts.contains(host.toLowerCase(java.util.Locale.ROOT))) throw new HttpError(403, "Host not allowed");
        if ("GET".equals(method) || "HEAD".equals(method)) return;

        String origin = exchange.getRequestHeaders().getFirst("Origin");
        if (origin == null) throw new HttpError(403, "Origin header required");
        if (!origin.equalsIgnoreCase("http://" + host)) throw new HttpError(403, "Cross-origin request refused");
        String site = exchange.getRequestHeaders().getFirst("Sec-Fetch-Site");
        if (site != null && !Set.of("same-origin", "none").contains(site)) throw new HttpError(403, "Cross-site request refused");
        String length = exchange.getRequestHeaders().getFirst("Content-Length");
        boolean hasBody = (length != null && !"0".equals(length)) || exchange.getRequestHeaders().getFirst("Transfer-Encoding") != null;
        if (hasBody) {
            String type = exchange.getRequestHeaders().getFirst("Content-Type");
            if (type == null || !type.toLowerCase(java.util.Locale.ROOT).startsWith("application/json")) {
                throw new HttpError(415, "Content-Type must be application/json");
            }
        }
    }
}
