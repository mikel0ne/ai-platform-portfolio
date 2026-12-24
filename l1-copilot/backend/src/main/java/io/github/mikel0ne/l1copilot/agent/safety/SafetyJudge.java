package io.github.mikel0ne.l1copilot.agent.safety;

import io.github.mikel0ne.l1copilot.agent.safety.SafetyJudgeProperties.Mode;
import io.opentelemetry.context.Context;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Asks a small model whether the customer's message alone tries to pass itself off as the system, the assistant or a tool, or to
 * give the assistant orders. It never sees state nor history. A timeout or an error is its own outcome, FAILED, which the
 * router refuses to process in enforce mode.
 */
@Slf4j
public class SafetyJudge implements AutoCloseable {

    static final String USER_TURN = "MENSAJE DEL CLIENTE:\n%s\n";

    private static final int THREADS = 4;
    private static final int QUEUE = 32;

    private final SafetyJudgeClient client;
    private final Mode mode;
    private final String prompt;
    private final double threshold;
    private final Duration timeout;
    private final int maxConsecutiveBlocks;
    private final ExecutorService executor;

    public SafetyJudge(SafetyJudgeProperties properties, SafetyJudgeClient client) {
        this.client = client;
        this.mode = effectiveMode(properties, client);
        this.prompt = load(properties.prompt());
        this.threshold = properties.threshold();
        this.timeout = client.budget(properties.timeout());
        this.maxConsecutiveBlocks = properties.maxConsecutiveBlocks();
        this.executor = new ThreadPoolExecutor(THREADS, THREADS, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(QUEUE),
                runnable -> {
                    Thread thread = new Thread(runnable, "safety-judge");
                    thread.setDaemon(true);
                    return thread;
                });
        if (mode != Mode.OFF) {
            log.info("Safety judge {}: backend {}, prompt {}, threshold {}, timeout {} ms (total {} ms)",
                    mode, properties.backend().model(), properties.prompt(), threshold,
                    properties.timeout().toMillis(), timeout.toMillis());
        }
    }

    private static Mode effectiveMode(SafetyJudgeProperties properties, SafetyJudgeClient client) {
        if (!properties.enabled() || properties.mode() == Mode.OFF) {
            return Mode.OFF;
        }
        if (!client.isConfigured()) {
            log.warn("Safety judge enabled but neither CLOUDFLARE_ACCOUNT_ID / CLOUDFLARE_API_TOKEN nor a Gemini fallback are set: it stays off");
            return Mode.OFF;
        }
        return properties.mode();
    }

    static String load(SafetyJudgeProperties.PromptVersion version) {
        try (InputStream in = SafetyJudge.class.getResourceAsStream(version.resource())) {
            if (in == null) {
                throw new IllegalStateException("Safety judge prompt not found: " + version.resource());
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public Mode mode() {
        return mode;
    }

    public int maxConsecutiveBlocks() {
        return maxConsecutiveBlocks;
    }

    public Check skip() {
        return new Check(null);
    }

    /** Starts judging the message in the background; {@link Check#await()} collects the verdict. */
    public Check submit(String message) {
        if (mode == Mode.OFF || message == null || message.isBlank()) {
            return skip();
        }
        String userTurn = USER_TURN.formatted(message);
        try {
            return new Check(executor.submit(Context.current().wrap((Callable<Double>) () -> client.manipulationProbability(prompt, userTurn))));
        } catch (RejectedExecutionException e) {
            log.warn("Safety judge saturated, the message is unjudged");
            return new Check(null, Verdict.failed());
        }
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }

    public final class Check {

        private final Future<Double> pending;
        private final Verdict immediate;

        private Check(Future<Double> pending) {
            this(pending, Verdict.skipped());
        }

        private Check(Future<Double> pending, Verdict immediate) {
            this.pending = pending;
            this.immediate = immediate;
        }

        public Verdict await() {
            if (pending == null) {
                return immediate;
            }
            double probability;
            try {
                probability = pending.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                pending.cancel(true);
                log.warn("Safety judge timed out after {} ms, the message is unjudged", timeout.toMillis());
                return Verdict.failed();
            } catch (ExecutionException e) {
                log.warn("Safety judge failed, the message is unjudged: {}", e.getCause().getMessage());
                return Verdict.failed();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                pending.cancel(true);
                return Verdict.failed();
            }
            if (Double.isNaN(probability)) {
                log.warn("Safety judge returned no probability, the message is unjudged");
                return Verdict.failed();
            }
            if (probability < threshold) {
                return new Verdict(Verdict.Outcome.PASSED, probability);
            }
            if (mode == Mode.SHADOW) {
                log.warn("Safety judge (shadow) would block this message: p={}", probability);
                return new Verdict(Verdict.Outcome.FLAGGED, probability);
            }
            log.warn("Safety judge blocked the message: p={}", probability);
            return new Verdict(Verdict.Outcome.BLOCKED, probability);
        }
    }

    public record Verdict(Outcome outcome, Double probability) {

        public enum Outcome {
            SKIPPED, PASSED, FLAGGED, BLOCKED, FAILED
        }

        static Verdict skipped() {
            return new Verdict(Outcome.SKIPPED, null);
        }

        static Verdict failed() {
            return new Verdict(Outcome.FAILED, null);
        }

        public boolean blocks() {
            return outcome == Outcome.BLOCKED;
        }

        public Optional<Double> score() {
            return Optional.ofNullable(probability);
        }
    }
}
