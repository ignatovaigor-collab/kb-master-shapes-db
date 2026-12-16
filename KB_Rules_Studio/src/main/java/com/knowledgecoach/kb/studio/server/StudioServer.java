package com.knowledgecoach.kb.studio.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.knowledgecoach.kb.studio.StudioConfig;
import com.knowledgecoach.kb.studio.assign.AssignService;
import com.knowledgecoach.kb.studio.assign.ExplorerFolderOpener;
import com.knowledgecoach.kb.studio.assign.FolderOpener;
import com.knowledgecoach.kb.studio.assign.ProcessLauncher;
import com.knowledgecoach.kb.studio.assign.TitleService;
import com.knowledgecoach.kb.studio.assign.TitleStore;
import com.knowledgecoach.kb.studio.assign.ToolLauncher;
import com.knowledgecoach.kb.studio.instructions.InstructionService;
import com.knowledgecoach.kb.studio.instructions.InstructionStore;
import com.knowledgecoach.kb.studio.jobs.JobRunner;
import com.knowledgecoach.kb.studio.jobs.JobStore;
import com.knowledgecoach.kb.studio.jobs.StudioDatabase;
import com.knowledgecoach.kb.studio.kb.KbPipelineService;
import com.knowledgecoach.kb.studio.kb.KbSelection;
import com.knowledgecoach.kb.studio.kb.KbStore;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

/**
 * Purpose: the Studio's local web server: the browser UI files, the JSON API and the background job runner.
 * Place: started by Main; listens on 127.0.0.1 only and checks every request in Guard before routing it.
 * Contract: closing stops the server and job runner (open jobs INTERRUPTED); /docs/{name}.pdf serves only listed files.
 * Verification: StudioServerTest.
 */
public final class StudioServer implements AutoCloseable {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final HttpServer http;
    private final java.util.concurrent.ExecutorService pool;
    private final JobRunner runner;
    private final JobStore jobs;
    private final Router router = new Router();
    private final List<String> allowedHosts;
    private final StudioConfig config;

    private StudioServer(HttpServer http, java.util.concurrent.ExecutorService pool, JobRunner runner, JobStore jobs, StudioConfig config) {
        this.http = http;
        this.config = config;
        this.pool = pool;
        this.runner = runner;
        this.jobs = jobs;
        int port = http.getAddress().getPort();
        this.allowedHosts = List.of("localhost:" + port, "127.0.0.1:" + port, "[::1]:" + port);
    }

    public static StudioServer start(StudioConfig config, Map<String, String> env) throws IOException, SQLException {
        return start(config, env, new ProcessLauncher());
    }

    /** The launcher is replaceable so tests can run the whole flow without starting the other modules. */
    public static StudioServer start(StudioConfig config, Map<String, String> env, ToolLauncher launcher) throws IOException, SQLException {
        return start(config, env, launcher, new ExplorerFolderOpener());
    }

    public static StudioServer start(StudioConfig config, Map<String, String> env, ToolLauncher launcher, FolderOpener opener)
            throws IOException, SQLException {
        StudioDatabase database = StudioDatabase.open(config.workDir().resolve("studio.db"));
        JobStore store = new JobStore(database, MAPPER);
        TitleStore titleStore = new TitleStore(database, MAPPER);
        titleStore.markInterrupted();
        JobRunner runner = new JobRunner(store, config.workers());
        TitleService titles = new TitleService(config, titleStore, runner, launcher, MAPPER);
        KbStore kbStore = new KbStore(database, MAPPER);
        kbStore.markInterrupted();
        KbSelection selection = new KbSelection(config, kbStore);
        InstructionService instructions = new InstructionService(config, new InstructionStore(database, MAPPER), launcher, MAPPER, selection);
        AssignService assign = new AssignService(config, env, titleStore, runner, launcher, MAPPER, selection, opener, instructions);
        KbPipelineService kb = new KbPipelineService(config, kbStore, runner, launcher, MAPPER, selection, assign::anyBusy);
        HttpServer http = HttpServer.create(new InetSocketAddress(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}), config.port()), 0);
        java.util.concurrent.ExecutorService pool = Executors.newFixedThreadPool(8, runnable -> {
            Thread thread = new Thread(runnable, "studio-http");
            thread.setDaemon(true);
            return thread;
        });
        StudioServer server = new StudioServer(http, pool, runner, store, config);
        new Api(config, env, store, runner, titles, assign, kb, selection, instructions, MAPPER).register(server.router);
        http.createContext("/", server::handle);
        http.setExecutor(pool);
        http.start();
        return server;
    }

    public int port() {
        return http.getAddress().getPort();
    }

    public InetAddress address() {
        return http.getAddress().getAddress();
    }

    public JobRunner jobs() {
        return runner;
    }

    public JobStore jobStore() {
        return jobs;
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            Guard.check(exchange, allowedHosts);
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/health") || path.startsWith("/api/")) {
                Router.Response response = router.dispatch(exchange, MAPPER);
                if (response.bytes() != null) {
                    String name = response.fileName().replaceAll("[^A-Za-z0-9._ -]", "_");
                    exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + name + "\"");
                    send(exchange, response.status(), response.contentType(), response.bytes());
                } else {
                    send(exchange, response.status(), "application/json; charset=utf-8", MAPPER.writeValueAsBytes(response.body()));
                }
            } else if (path.startsWith("/docs/") && path.endsWith(".pdf") && ("GET".equals(exchange.getRequestMethod()) || "HEAD".equals(exchange.getRequestMethod()))) {
                Path pdf = config.docPdf(path.substring("/docs/".length(), path.length() - ".pdf".length()));
                if (pdf == null || !Files.isRegularFile(pdf)) throw new HttpError(404, "Document not found");
                exchange.getResponseHeaders().set("Content-Disposition", "inline; filename=\"" + pdf.getFileName() + "\"");
                send(exchange, 200, "application/pdf", Files.readAllBytes(pdf));
            } else if ("GET".equals(exchange.getRequestMethod()) || "HEAD".equals(exchange.getRequestMethod())) {
                StaticFiles.Resource file = StaticFiles.find(path);
                if (file == null) throw new HttpError(404, "Not found");
                send(exchange, 200, file.contentType(), file.bytes());
            } else {
                throw new HttpError(405, "Method not allowed");
            }
        } catch (HttpError e) {
            sendError(exchange, e.status(), e.getMessage());
        } catch (java.util.NoSuchElementException e) {
            sendError(exchange, 404, e.getMessage());
        } catch (IllegalArgumentException e) {
            sendError(exchange, 400, e.getMessage());
        } catch (IllegalStateException e) {
            sendError(exchange, 409, e.getMessage());
        } catch (Exception e) {
            System.err.println("Request failed: " + exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath() + ": " + e);
            sendError(exchange, 500, "Internal error");
        } finally {
            exchange.close();
        }
    }

    private static void sendError(HttpExchange exchange, int status, String message) throws IOException {
        ObjectNode body = MAPPER.createObjectNode().put("error", message);
        send(exchange, status, "application/json; charset=utf-8", MAPPER.writeValueAsBytes(body));
    }

    private static void send(HttpExchange exchange, int status, String contentType, byte[] body) throws IOException {
        var headers = exchange.getResponseHeaders();
        headers.set("Content-Type", contentType);
        headers.set("Cache-Control", "no-store");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("X-Frame-Options", "DENY");
        headers.set("Referrer-Policy", "no-referrer");
        headers.set("Content-Security-Policy", "default-src 'self'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'");
        if ("HEAD".equals(exchange.getRequestMethod())) {
            headers.set("Content-Length", Integer.toString(body.length));
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        // Closing here sends the response before the server drains an unread request body.
        exchange.getResponseBody().close();
    }

    @Override
    public void close() {
        http.stop(0);
        pool.shutdownNow();
        runner.close();
    }
}
