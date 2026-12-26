package io.github.mikel0ne.autoops.rag.rerank;

import io.github.mikel0ne.autoops.rag.DocChunk;
import lombok.extern.slf4j.Slf4j;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

/** Lets a reranker be called a limited number of times a day. The count lives in memory: a restart starts it again. */
@Slf4j
class DailyCapReranker implements Reranker {

    // Gemini's daily quotas reset at midnight Pacific time.
    private static final ZoneId QUOTA_ZONE = ZoneId.of("America/Los_Angeles");

    private final Reranker delegate;
    private final int cap;
    private final Clock clock;

    private LocalDate day;
    private int used;

    DailyCapReranker(Reranker delegate, int cap, Clock clock) {
        this.delegate = delegate;
        this.cap = cap;
        this.clock = clock;
    }

    @Override
    public List<DocChunk> rank(String question, List<DocChunk> chunks) {
        take();
        return delegate.rank(question, chunks);
    }

    @Override
    public String name() {
        return delegate.name();
    }

    // A failed call also spends quota, so it is counted before it is made.
    private synchronized void take() {
        LocalDate today = LocalDate.ofInstant(clock.instant(), QUOTA_ZONE);
        if (!today.equals(day)) {
            day = today;
            used = 0;
        }
        if (used >= cap) {
            throw new RerankerSkippedException(name() + " reached its daily cap");
        }
        if (++used == cap) {
            log.warn("{} reached its cap of {} calls for today", name(), cap);
        }
    }
}
