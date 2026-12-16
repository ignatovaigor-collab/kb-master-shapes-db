package com.knowledgecoach.kb.studio.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Purpose: maps a method and path such as GET /api/v1/jobs/{id} to a handler and hands it the path and query values.
 * Place: used by StudioServer for /health and /api/; static files are served elsewhere.
 * Contract: a known path with another method is 405, an unknown path 404; a body is read once and limited to 1 MB.
 * Verification: StudioServerTest.
 */
final class Router {

    static final int MAX_BODY = 1_048_576;

    /** What a handler gets. */
    record Request(String method, Map<String, String> params, Map<String, String> query, HttpExchange exchange, ObjectMapper mapper) {

        /** The JSON body; an empty body is an empty object. */
        JsonNode body() throws IOException {
            String length = exchange.getRequestHeaders().getFirst("Content-Length");
            if (length != null) {
                try {
                    if (Long.parseLong(length.trim()) > MAX_BODY) throw new HttpError(413, "Request body is too large");
                } catch (NumberFormatException e) {
                    throw new HttpError(400, "Content-Length is not a number");
                }
            }
            byte[] bytes = exchange.getRequestBody().readNBytes(MAX_BODY + 1);
            if (bytes.length > MAX_BODY) throw new HttpError(413, "Request body is too large");
            if (bytes.length == 0) return mapper.createObjectNode();
            try {
                return mapper.readTree(bytes);
            } catch (IOException e) {
                throw new HttpError(400, "Request body is not valid JSON");
            }
        }

        int intQuery(String name, int fallback) {
            String value = query.get(name);
            if (value == null) return fallback;
            try {
                return Integer.parseInt(value);
            } catch (NumberFormatException e) {
                throw new HttpError(400, "Query value " + name + " must be a number");
            }
        }
    }

    /** A JSON body, or when bytes is set a file (served as a download with its file name). */
    record Response(int status, JsonNode body, byte[] bytes, String contentType, String fileName) {
        Response(int status, JsonNode body) {
            this(status, body, null, null, null);
        }

        static Response file(byte[] bytes, String contentType, String fileName) {
            return new Response(200, null, bytes, contentType, fileName);
        }
    }

    interface Handler {
        Response handle(Request request) throws Exception;
    }

    private record Route(String method, String[] segments, Handler handler) {}

    private final List<Route> routes = new ArrayList<>();

    void add(String method, String pattern, Handler handler) {
        routes.add(new Route(method, split(pattern), handler));
    }

    Response dispatch(HttpExchange exchange, ObjectMapper mapper) throws Exception {
        String[] path = split(exchange.getRequestURI().getPath());
        boolean pathKnown = false;
        for (Route route : routes) {
            Map<String, String> params = match(route.segments(), path);
            if (params == null) continue;
            pathKnown = true;
            if (route.method().equals(exchange.getRequestMethod())
                    || ("HEAD".equals(exchange.getRequestMethod()) && "GET".equals(route.method()))) {
                return route.handler().handle(new Request(exchange.getRequestMethod(), params, query(exchange), exchange, mapper));
            }
        }
        throw new HttpError(pathKnown ? 405 : 404, pathKnown ? "Method not allowed" : "Not found");
    }

    private static String[] split(String path) {
        List<String> parts = new ArrayList<>();
        for (String part : path.split("/")) if (!part.isEmpty()) parts.add(part);
        return parts.toArray(new String[0]);
    }

    private static Map<String, String> match(String[] pattern, String[] path) {
        if (pattern.length != path.length) return null;
        Map<String, String> params = new HashMap<>();
        for (int i = 0; i < pattern.length; i++) {
            if (pattern[i].startsWith("{") && pattern[i].endsWith("}")) params.put(pattern[i].substring(1, pattern[i].length() - 1), path[i]);
            else if (!pattern[i].equals(path[i])) return null;
        }
        return params;
    }

    private static Map<String, String> query(HttpExchange exchange) {
        Map<String, String> out = new HashMap<>();
        String raw = exchange.getRequestURI().getRawQuery();
        if (raw == null || raw.isEmpty()) return out;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            String name = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
            out.putIfAbsent(name, eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return out;
    }
}
