package com.knowledgecoach.kb.studio.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.knowledgecoach.kb.studio.StudioConfig;
import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StudioServerTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SECRET = "SECRET-KEY-123";
    private final HttpClient client = HttpClient.newHttpClient();
    private Path dir;
    private StudioServer server;

    @BeforeEach
    void start(@TempDir Path temp) throws Exception {
        dir = temp;
        Files.writeString(temp.resolve("azure.config"), "# settings\nendpoint=https://example.openai.azure.com\napiKey=" + SECRET + "\nmodel=m\n");
        server = StudioServer.start(config(temp.resolve("kb.db")), Map.of());
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private StudioConfig config(Path kb) {
        return new StudioConfig(0, kb, dir.resolve("runs.db"), dir.resolve("work"), dir.resolve("azure.config"), 1,
                dir.resolve("assigner"), dir.resolve("processor"), dir.resolve("shapes"));
    }

    private static void miniKb(Path file, int version) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file); Statement s = c.createStatement()) {
            s.executeUpdate("CREATE TABLE schema_version (version INTEGER PRIMARY KEY, description TEXT, checksum TEXT, applied_at TEXT)");
            s.executeUpdate("INSERT INTO schema_version VALUES (" + version + ", 'x', 'h', 'now')");
            s.executeUpdate("CREATE TABLE ref_build (build_id TEXT PRIMARY KEY, created_at TEXT, status TEXT, active_flag INTEGER, source_manifest_sha256 TEXT)");
            s.executeUpdate("INSERT INTO ref_build VALUES ('b-old', '2026-01-01', 'PUBLISHED', 1, 'h')");
            s.executeUpdate("INSERT INTO ref_build VALUES ('b-new', '2026-02-01', 'VALIDATING', 0, 'h')");
            s.executeUpdate("INSERT INTO ref_build VALUES ('b-bad', '2026-03-01', 'FAILED', 0, 'h')");
        }
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.port() + path);
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String contentType, String body, String... headers) throws Exception {
        boolean hasOrigin = false;
        for (int i = 0; i < headers.length; i += 2) hasOrigin |= headers[i].equals("Origin");
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path)).POST(HttpRequest.BodyPublishers.ofString(body));
        if (contentType != null) builder.header("Content-Type", contentType);
        if (!hasOrigin) builder.header("Origin", "http://127.0.0.1:" + server.port());
        for (int i = 0; i < headers.length; i += 2) builder.header(headers[i], headers[i + 1]);
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** One raw HTTP/1.1 request, so the Host header and the path can be sent exactly as written. */
    private String raw(String requestLine, String host) throws Exception {
        try (Socket socket = new Socket(InetAddress.getByName("127.0.0.1"), server.port())) {
            socket.setSoTimeout(5_000);
            socket.getOutputStream().write((requestLine + " HTTP/1.1\r\nHost: " + host + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            socket.getInputStream().transferTo(out);
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    private String await(String id, String status) throws Exception {
        for (int i = 0; i < 200; i++) {
            String now = server.jobStore().get(id).path("status").asText();
            if (now.equals(status)) return now;
            Thread.sleep(25);
        }
        throw new AssertionError("Job " + id + " is not " + status);
    }

    @Test
    void healthAndStaticFilesCarrySecurityHeaders() throws Exception {
        HttpResponse<String> health = get("/health");
        assertEquals(200, health.statusCode());
        assertEquals("ok", MAPPER.readTree(health.body()).path("status").asText());
        assertEquals("no-store", health.headers().firstValue("Cache-Control").orElse(null));
        assertEquals("nosniff", health.headers().firstValue("X-Content-Type-Options").orElse(null));

        HttpResponse<String> page = get("/");
        assertEquals(200, page.statusCode());
        assertTrue(page.headers().firstValue("Content-Type").orElse("").startsWith("text/html"));
        assertTrue(page.headers().firstValue("Content-Security-Policy").orElse("").contains("default-src 'self'"));
        assertTrue(page.body().contains("KC Rules Studio"));

        HttpResponse<String> script = get("/js/app.js");
        assertEquals(200, script.statusCode());
        assertTrue(script.headers().firstValue("Content-Type").orElse("").startsWith("text/javascript"));
        assertEquals(404, get("/js/missing.js").statusCode());
        assertEquals(404, get("/js/").statusCode());
    }

    @Test
    void headReturnsTheHeadersWithoutABody() throws Exception {
        HttpResponse<String> head = client.send(HttpRequest.newBuilder(uri("/")).method("HEAD", HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, head.statusCode());
        assertEquals("", head.body());
    }

    @Test
    void onlyTheListedExplainPdfsAreServedInlineFromBesideTheModuleFolders() throws Exception {
        assertEquals(404, get("/docs/readme.pdf").statusCode());
        assertEquals(404, get("/docs/bigpicture.pdf").statusCode());

        byte[] readme = "%PDF-1.4 readme".getBytes(StandardCharsets.US_ASCII);
        byte[] picture = "%PDF-1.4 picture".getBytes(StandardCharsets.US_ASCII);
        Files.write(dir.resolve("README.pdf"), readme);
        Files.write(dir.resolve("BigPicture.pdf"), picture);
        Files.write(dir.resolve("Other.pdf"), readme);
        for (Object[] doc : new Object[][] {{"readme", readme, "README.pdf"}, {"bigpicture", picture, "BigPicture.pdf"}}) {
            HttpResponse<byte[]> response = client.send(HttpRequest.newBuilder(uri("/docs/" + doc[0] + ".pdf")).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());

            assertEquals(200, response.statusCode());
            assertEquals("application/pdf", response.headers().firstValue("Content-Type").orElse(null));
            assertEquals("inline; filename=\"" + doc[2] + "\"", response.headers().firstValue("Content-Disposition").orElse(null));
            assertArrayEquals((byte[]) doc[1], response.body());
        }
        assertEquals(404, get("/docs/other.pdf").statusCode());
        assertEquals(404, get("/docs/..%2FREADME.pdf").statusCode());
        assertEquals(405, post("/docs/readme.pdf", "application/json", "{}").statusCode());
    }

    @Test
    void noPathCanLeaveTheWebFolder() throws Exception {
        assertNull(StaticFiles.relative("/../pom.xml"));
        assertNull(StaticFiles.relative("/css/../../x.html"));
        assertNull(StaticFiles.relative("/.hidden.html"));
        assertNull(StaticFiles.relative("/a\\b.html"));
        assertNull(StaticFiles.relative("/c:/x.html"));
        assertTrue(raw("GET /%2e%2e/pom.xml", "127.0.0.1:" + server.port()).startsWith("HTTP/1.1 404"));
        assertTrue(raw("GET /css/%2e%2e/%2e%2e/pom.xml", "127.0.0.1:" + server.port()).startsWith("HTTP/1.1 404"));
        assertTrue(raw("GET /..%5Cpom.xml", "127.0.0.1:" + server.port()).startsWith("HTTP/1.1 404"));
    }

    @Test
    void configShowsPathsAndFlagsButNeverTheKey() throws Exception {
        HttpResponse<String> response = get("/api/v1/config");

        assertEquals(200, response.statusCode());
        assertFalse(response.body().contains(SECRET));
        assertFalse(response.body().contains("example.openai.azure.com"));
        JsonNode azure = MAPPER.readTree(response.body()).path("azure");
        assertTrue(azure.path("configured").asBoolean());
        assertTrue(azure.path("keyPresent").asBoolean());
        assertTrue(azure.path("endpointHttps").asBoolean());
        assertEquals("m", azure.path("model").asText());
        assertEquals("medium", azure.path("reasoningEffort").asText());
        assertEquals(32000, azure.path("maxCompletionTokens").asInt());
        assertEquals(360, azure.path("timeoutSeconds").asInt());
        assertEquals(4, azure.path("workers").asInt());
        assertFalse(MAPPER.readTree(response.body()).path("kbDbFound").asBoolean());
    }

    @Test
    void kbBuildsAreListedFromTheReadOnlyKb(@TempDir Path other) throws Exception {
        assertEquals(404, get("/api/v1/kb/builds").statusCode());

        Path kb = other.resolve("kb.db");
        miniKb(kb, 11);
        try (StudioServer withKb = StudioServer.start(config(kb), Map.of())) {
            HttpResponse<String> response = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + withKb.port() + "/api/v1/kb/builds")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            JsonNode body = MAPPER.readTree(response.body());
            assertEquals(11, body.path("schemaVersion").asInt());
            assertEquals(3, body.path("builds").size());
            assertTrue(body.path("builds").get(0).path("usable").asBoolean());
            assertTrue(body.path("builds").get(1).path("shadowOnly").asBoolean());
            assertFalse(body.path("builds").get(2).path("usable").asBoolean());
        }

        Path wrong = other.resolve("wrong.db");
        miniKb(wrong, 3);
        try (StudioServer withWrong = StudioServer.start(config(wrong), Map.of())) {
            HttpResponse<String> response = client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + withWrong.port() + "/api/v1/kb/builds")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(409, response.statusCode());
            assertTrue(response.body().contains("Unsupported KB schema version"));
        }
    }

    @Test
    void aRequestForAnotherHostNameIsRefused() throws Exception {
        int port = server.port();
        assertTrue(raw("GET /health", "127.0.0.1:" + port).startsWith("HTTP/1.1 200"));
        assertTrue(raw("GET /health", "localhost:" + port).startsWith("HTTP/1.1 200"));
        assertTrue(raw("GET /health", "evil.example:" + port).startsWith("HTTP/1.1 403"));
        assertTrue(raw("GET /health", "127.0.0.1:" + (port + 1)).startsWith("HTTP/1.1 403"));
        assertTrue(raw("GET /health", "127.0.0.1").startsWith("HTTP/1.1 403"));
    }

    @Test
    void changingRequestsNeedASameOriginJsonRequest() throws Exception {
        String origin = "http://127.0.0.1:" + server.port();

        assertEquals(403, post("/api/v1/jobs/x/cancel", "application/json", "{}", "Origin", "http://evil.example").statusCode());
        assertEquals(403, post("/api/v1/jobs/x/cancel", "application/json", "{}", "Origin", origin + ".evil.example").statusCode());
        assertEquals(415, post("/api/v1/jobs/x/cancel", "text/plain", "{}").statusCode());
        assertEquals(415, post("/api/v1/jobs/x/cancel", "application/x-www-form-urlencoded", "a=b").statusCode());
        assertEquals(404, post("/api/v1/jobs/x/cancel", "application/json", "{}", "Origin", origin).statusCode());
        assertEquals(404, post("/api/v1/jobs/x/cancel", "application/json", "{}").statusCode());

        HttpResponse<String> noOrigin = client.send(HttpRequest.newBuilder(uri("/api/v1/jobs/x/cancel"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{}")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(403, noOrigin.statusCode());
        assertTrue(noOrigin.body().contains("Origin header required"));
        assertEquals(403, post("/api/v1/jobs/x/cancel", "application/json", "{}", "Sec-Fetch-Site", "cross-site").statusCode());
    }

    @Test
    void unknownRoutesAndWrongMethodsAreJsonErrors() throws Exception {
        HttpResponse<String> unknown = get("/api/v1/nope");
        assertEquals(404, unknown.statusCode());
        assertEquals("Not found", MAPPER.readTree(unknown.body()).path("error").asText());

        assertEquals(405, post("/health", "application/json", "{}").statusCode());
        assertTrue(raw("PATCH /health", "127.0.0.1:" + server.port()).startsWith("HTTP/1.1 405"));
        assertEquals(405, post("/", "application/json", "{}").statusCode());
    }

    @Test
    void jobsCanBeListedReadAndCancelledOverHttp() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        String done = server.jobs().submit("demo", "Quick", context -> context.log("hello"));
        await(done, "DONE");
        String loop = server.jobs().submit("demo", "Loop", context -> {
            started.countDown();
            while (true) {
                context.checkCancelled();
                Thread.sleep(10);
            }
        });
        assertTrue(started.await(5, TimeUnit.SECONDS));

        JsonNode list = MAPPER.readTree(get("/api/v1/jobs?limit=10").body()).path("jobs");
        assertEquals(2, list.size());
        assertEquals("DONE", MAPPER.readTree(get("/api/v1/jobs/" + done).body()).path("status").asText());
        JsonNode lines = MAPPER.readTree(get("/api/v1/jobs/" + done + "/log").body()).path("lines");
        assertEquals("hello", lines.get(0).path("line").asText());
        assertEquals(0, MAPPER.readTree(get("/api/v1/jobs/" + done + "/log?after=1").body()).path("lines").size());
        assertEquals(404, get("/api/v1/jobs/job-nope").statusCode());
        assertEquals(400, get("/api/v1/jobs?limit=abc").statusCode());

        HttpResponse<String> cancel = post("/api/v1/jobs/" + loop + "/cancel", "application/json", "{}");
        assertEquals(200, cancel.statusCode());
        assertTrue(Set.of("RUNNING", "CANCELLED").contains(MAPPER.readTree(cancel.body()).path("status").asText()));
        await(loop, "CANCELLED");
    }

    @Test
    void anOversizedBodyIsRefused() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        String loop = server.jobs().submit("demo", "Loop", context -> {
            started.countDown();
            while (!context.cancelled()) Thread.sleep(10);
        });
        assertTrue(started.await(5, TimeUnit.SECONDS));

        // Only the header is sent: the server must refuse by the announced length without waiting for the body.
        try (Socket socket = new Socket(InetAddress.getByName("127.0.0.1"), server.port())) {
            socket.setSoTimeout(5_000);
            socket.getOutputStream().write(("POST /api/v1/jobs/" + loop + "/cancel HTTP/1.1\r\nHost: 127.0.0.1:" + server.port()
                    + "\r\nOrigin: http://127.0.0.1:" + server.port() + "\r\nContent-Type: application/json\r\nContent-Length: 2000000\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            String status = new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();
            assertTrue(status.startsWith("HTTP/1.1 413"), status);
        }
        assertEquals(400, post("/api/v1/jobs/" + loop + "/cancel", "application/json", "{not json").statusCode());
        server.jobs().cancel(loop);
    }

    @Test
    void theServerListensOnLoopbackOnly() throws Exception {
        assertEquals("127.0.0.1", server.address().getHostAddress());
    }
}
