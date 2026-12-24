package io.github.mikel0ne.l1copilot.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConversationTurnsTest {

    private final ConversationTurns turns = new ConversationTurns();

    @Test
    @DisplayName("A slow turn holds back its own conversation and no other")
    void onlyTheSameConversationWaits() throws Exception {
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var slow = CompletableFuture.supplyAsync(() -> turns.oneAtATime("a", () -> {
            inside.countDown();
            return await(release);
        }));
        assertThat(inside.await(5, TimeUnit.SECONDS)).isTrue();

        var same = CompletableFuture.supplyAsync(() -> turns.oneAtATime("a", () -> true));
        var other = CompletableFuture.supplyAsync(() -> turns.oneAtATime("b", () -> true));

        assertThat(other.get(5, TimeUnit.SECONDS)).isTrue();
        assertThat(same).isNotDone();
        release.countDown();
        assertThat(same.get(5, TimeUnit.SECONDS)).isTrue();
        assertThat(slow.get(5, TimeUnit.SECONDS)).isTrue();
        assertThat(turns.activeConversations()).isZero();
    }

    @Test
    @DisplayName("A failed turn lets the next one in and leaves nothing behind")
    void aFailureReleasesTheConversation() {
        assertThatThrownBy(() -> turns.oneAtATime("a", () -> {
            throw new IllegalStateException("boom");
        })).hasMessage("boom");

        assertThat(turns.oneAtATime("a", () -> true)).isTrue();
        assertThat(turns.activeConversations()).isZero();
    }

    private static boolean await(CountDownLatch latch) {
        try {
            return latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
