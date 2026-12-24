package io.github.mikel0ne.autoops.error;

import dev.langchain4j.exception.LangChain4jException;
import org.springframework.http.HttpStatus;

// What a caller may read about a failure, over HTTP or MCP: the message of our own exceptions and never that of a library, which
// can carry the answer of the provider.
public record PublicError(HttpStatus status, String message) {

    public static PublicError of(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof InvalidRequestException) {
                return new PublicError(HttpStatus.BAD_REQUEST, cause.getMessage());
            }
            if (cause instanceof NotFoundException) {
                return new PublicError(HttpStatus.NOT_FOUND, cause.getMessage());
            }
            if (cause instanceof TooManyRequestsException) {
                return new PublicError(HttpStatus.TOO_MANY_REQUESTS, cause.getMessage());
            }
            if (cause instanceof LangChain4jException) {
                return new PublicError(HttpStatus.SERVICE_UNAVAILABLE, "The assistant is unavailable, try again in a few minutes");
            }
        }
        return new PublicError(HttpStatus.INTERNAL_SERVER_ERROR, "Error processing the request");
    }
}
