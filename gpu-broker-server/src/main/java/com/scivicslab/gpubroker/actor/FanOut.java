package com.scivicslab.gpubroker.actor;

import com.scivicslab.pojoactor.core.ActorRef;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;

/**
 * Runs one piece of blocking work per item side by side and gives the results back in the items' order.
 *
 * <p>Every item gets an actor of its own for the length of the call: the work runs as that actor's message, on its
 * virtual thread, so a call that waits for the network (a probe that may take its whole timeout) holds no real
 * thread and the items wait together instead of one after another. The actors are plain {@link ActorRef}s that no
 * system registers, so no name has to be unique, and they are closed before the call returns.</p>
 *
 * <p>The caller waits for the answers as it does for any {@code ask}: with {@code join()} on the replies.</p>
 */
public final class FanOut {

    private FanOut() {}

    /** One item and the work to do on it: the plain object each fan-out actor wraps. */
    private record Task<T, R>(T item, Function<T, R> work) {
        R run() {
            return work.apply(item);
        }
    }

    /**
     * Applies {@code work} to every item at once.
     *
     * @param label  names the actors (for a thread dump), followed by the item's position
     * @return the results, in the order of {@code items}
     * @throws RuntimeException the first failure of {@code work}, as it was thrown
     */
    public static <T, R> List<R> map(String label, List<T> items, Function<T, R> work) {
        List<ActorRef<Task<T, R>>> actors = new ArrayList<>(items.size());
        try {
            List<CompletableFuture<R>> replies = new ArrayList<>(items.size());
            for (int i = 0; i < items.size(); i++) {
                ActorRef<Task<T, R>> actor = new ActorRef<>(label + "-" + i, new Task<>(items.get(i), work));
                actors.add(actor);
                replies.add(actor.ask(Task::run));
            }
            List<R> results = new ArrayList<>(items.size());
            for (var reply : replies) {
                results.add(reply.join());
            }
            return results;
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            throw e;
        } finally {
            actors.forEach(ActorRef::close);
        }
    }
}
