package com.knowledgecoach.kb.studio.server;

/**
 * Purpose: an error that the HTTP layer turns into a JSON response with a status code and a short message.
 * Place: thrown by the guard, the router and the handlers; unmapped errors become a plain 500 without details.
 * Contract: the message is written to the client, so it must never hold a secret, a stack trace or a file's content.
 * Verification: StudioServerTest.
 */
final class HttpError extends RuntimeException {

    private final int status;

    HttpError(int status, String message) {
        super(message);
        this.status = status;
    }

    int status() {
        return status;
    }
}
