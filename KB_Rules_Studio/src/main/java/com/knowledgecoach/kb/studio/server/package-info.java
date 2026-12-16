/**
 * Server: the local HTTP layer of the Studio: guard, router, static UI files and the JSON API.
 *
 * <p>{@link com.knowledgecoach.kb.studio.server.StudioServer} listens on 127.0.0.1 and passes every request through
 * {@link Guard} first. {@link Router} maps a method and path (for example GET /api/v1/jobs/{id}) to a handler;
 * {@link Api} registers the routes (health, settings, KB builds, jobs, title packages, assignment); {@link StaticFiles}
 * serves the browser files packaged under /web. {@link HttpError} carries a status code and a short message to the
 * client. {@code StudioServer} also serves files from outside the jar: GET /docs/{name}.pdf, one of the PDFs listed in
 * {@code StudioConfig.DOCS} (README and BigPicture), which the header menu "Explain" opens in a new window.
 *
 * <p>Contracts: Guard requires a loopback Host with the bound port, and for a changing request a same-origin Origin and,
 * with a body, JSON, because the Studio has no login. Router answers 405 for a known path with another method, 404 for an unknown
 * one, and reads a body once, up to 1 MB. StaticFiles accepts only plain name segments, so no path leaves /web. No
 * route returns a secret, a stack trace or a file outside the settings (apart from the listed Explain PDFs); HttpError carries its own status, NoSuchElementException is 404,
 * IllegalArgumentException 400, IllegalStateException 409, and anything else a plain 500.
 *
 * <p>Relations: Api calls the services of {@code assign}, {@code kb} and {@code instructions} and the job runner of
 * {@code jobs}. Tests: StudioServerTest, StaticUiTest.
 */
package com.knowledgecoach.kb.studio.server;
