package io.github.mikel0ne.l1copilot.service;

import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

// Two turns of one conversation at once would both read the same pending step. In memory, like the checkpointer it guards.
@Component
public class ConversationTurns {

    private final ConcurrentMap<String, Turnstile> active = new ConcurrentHashMap<>();

    public <T> T oneAtATime(String conversation, Supplier<T> turn) {
        Turnstile turnstile = active.compute(conversation, (key, current) -> {
            Turnstile entered = current == null ? new Turnstile() : current;
            entered.users++;
            return entered;
        });
        turnstile.lock.lock();
        try {
            return turn.get();
        } finally {
            turnstile.lock.unlock();
            active.computeIfPresent(conversation, (key, current) -> --current.users == 0 ? null : current);
        }
    }

    int activeConversations() {
        return active.size();
    }

    private static final class Turnstile {
        private final ReentrantLock lock = new ReentrantLock(true);
        private int users;
    }
}
