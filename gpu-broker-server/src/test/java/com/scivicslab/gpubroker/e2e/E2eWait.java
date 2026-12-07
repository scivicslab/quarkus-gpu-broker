package com.scivicslab.gpubroker.e2e;

import com.scivicslab.gpubroker.actor.Ticks;
import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.ActorSystem;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * How the end-to-end programs wait: a pause or a retry is a message sent through {@link Ticks} to an actor, and the
 * program joins the future that message completes. Nothing here sleeps or loops.
 */
public final class E2eWait {

    private static final ActorSystem SYSTEM = new ActorSystem("e2e-wait");

    private E2eWait() {}

    /** Returns after {@code ms}. */
    public static void pause(long ms) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        ActorRef<CompletableFuture<Void>> clock = SYSTEM.actorOf("pause-" + UUID.randomUUID(), done);
        Ticks.after(clock, ms, f -> f.complete(null));
        try {
            done.get();
        } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException("pause interrupted", e);
        } finally {
            clock.close();
        }
    }

    /**
     * Calls {@code probe} now, and again every {@code periodMs} while it answers {@code null}, until it answers
     * something, throws, or {@code timeoutMs} has passed.
     *
     * @return the probe's answer, or {@code null} when the time ran out
     */
    public static <T> T until(long periodMs, long timeoutMs, Callable<T> probe) throws Exception {
        CompletableFuture<T> done = new CompletableFuture<>();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        ActorRef<Retry<T>> retry = SYSTEM.actorOf("retry-" + UUID.randomUUID(), new Retry<>(probe, deadline, periodMs, done));
        retry.tell(r -> r.attempt(retry));
        try {
            return done.get();
        } finally {
            retry.close();
        }
    }

    /** One probe being retried; each attempt is a message, and the next is sent from the previous one. */
    private static final class Retry<T> {
        private final Callable<T> probe;
        private final long deadline;
        private final long periodMs;
        private final CompletableFuture<T> done;

        Retry(Callable<T> probe, long deadline, long periodMs, CompletableFuture<T> done) {
            this.probe = probe;
            this.deadline = deadline;
            this.periodMs = periodMs;
            this.done = done;
        }

        void attempt(ActorRef<Retry<T>> self) {
            try {
                T answer = probe.call();
                if (answer != null) {
                    done.complete(answer);
                } else if (System.nanoTime() - deadline >= 0) {
                    done.complete(null);
                } else {
                    Ticks.after(self, periodMs, r -> r.attempt(self));
                }
            } catch (Exception e) {
                done.completeExceptionally(e);
            }
        }
    }
}
