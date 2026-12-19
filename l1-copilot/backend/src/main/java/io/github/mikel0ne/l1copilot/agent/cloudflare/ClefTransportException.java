package io.github.mikel0ne.l1copilot.agent.cloudflare;

/** A failed Clef call. Its message never carries the request URL, which holds the Cloudflare account id. */
public class ClefTransportException extends RuntimeException {

    public ClefTransportException(String message) {
        super(message);
    }
}
