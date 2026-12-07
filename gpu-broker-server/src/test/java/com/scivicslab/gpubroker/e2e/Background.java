package com.scivicslab.gpubroker.e2e;

import com.scivicslab.pojoactor.core.ActorRef;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * A piece of blocking work (one request to the broker) that runs as a message of an actor of its own, so the
 * program goes on while it runs. The actor's virtual thread is what waits for the HTTP reply.
 */
final class Background<T> implements AutoCloseable {

    /** The work, as the plain object the actor wraps. */
    private record Work<T>(Supplier<T> supplier) {
        T run() {
            return supplier.get();
        }
    }

    private final ActorRef<Work<T>> actor;
    private final CompletableFuture<T> reply;

    private Background(Supplier<T> work) {
        this.actor = new ActorRef<>("background", new Work<>(work));
        this.reply = actor.ask(Work::run);
    }

    /** Starts {@code work} now. */
    static <T> Background<T> start(Supplier<T> work) {
        return new Background<>(work);
    }

    static Background<Void> start(Runnable work) {
        return new Background<>(() -> {
            work.run();
            return null;
        });
    }

    boolean isDone() {
        return reply.isDone();
    }

    /**
     * The work's result, once it has finished.
     *
     * @throws TimeoutException when it has not finished within {@code timeoutMs}
     */
    T await(long timeoutMs) throws Exception {
        Boolean finished = E2eWait.until(100, timeoutMs, () -> reply.isDone() ? Boolean.TRUE : null);
        if (finished == null) {
            throw new TimeoutException("background work still running after " + timeoutMs + " ms");
        }
        return reply.join();
    }

    /** The work's result, waiting as long as it takes. */
    T join() {
        return reply.join();
    }

    @Override
    public void close() {
        actor.close();
    }
}
