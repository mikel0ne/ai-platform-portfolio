package io.github.mikel0ne.autoops.rag.rerank;

import io.github.mikel0ne.autoops.rag.DocChunk;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Skips a reranker for a cool-down after consecutive failures, then lets a single call try it again. A 503 is the reranker
 * saying its queue is full and a 4xx is a fault of the request: neither counts as a failure nor clears the ones counted.
 */
@Slf4j
class CircuitBreakerReranker implements Reranker {

    private final Reranker delegate;
    private final int failureThreshold;
    private final Duration cooldown;
    private final Clock clock;

    private int consecutiveFailures;
    private Instant openUntil;
    private boolean probing;

    CircuitBreakerReranker(Reranker delegate, int failureThreshold, Duration cooldown, Clock clock) {
        this.delegate = delegate;
        this.failureThreshold = failureThreshold;
        this.cooldown = cooldown;
        this.clock = clock;
    }

    @Override
    public List<DocChunk> rank(String question, List<DocChunk> chunks) {
        boolean probe = admit();
        try {
            List<DocChunk> ranked = delegate.rank(question, chunks);
            succeeded();
            return ranked;
        } catch (HttpServerErrorException.ServiceUnavailable | HttpClientErrorException notAFailure) {
            throw notAFailure;
        } catch (RuntimeException failure) {
            failed(probe);
            throw failure;
        } finally {
            if (probe) {
                endProbe();
            }
        }
    }

    @Override
    public String name() {
        return delegate.name();
    }

    private synchronized boolean admit() {
        if (openUntil == null) {
            return false;
        }
        if (probing || clock.instant().isBefore(openUntil)) {
            throw new RerankerSkippedException(name() + " is cooling down");
        }
        probing = true;
        return true;
    }

    private synchronized void succeeded() {
        if (openUntil != null) {
            log.warn("{} answers again: circuit closed", name());
        }
        consecutiveFailures = 0;
        openUntil = null;
    }

    private synchronized void failed(boolean probe) {
        consecutiveFailures++;
        if (probe || consecutiveFailures >= failureThreshold) {
            openUntil = clock.instant().plus(cooldown);
            log.warn("Circuit open: {} skipped for {} s after {} consecutive failures", name(), cooldown.toSeconds(),
                    consecutiveFailures);
        }
    }

    private synchronized void endProbe() {
        probing = false;
    }
}
