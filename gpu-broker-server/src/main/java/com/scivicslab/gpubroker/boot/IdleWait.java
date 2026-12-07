package com.scivicslab.gpubroker.boot;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import com.scivicslab.gpubroker.actor.JobQueue;
import com.scivicslab.gpubroker.actor.Ticks;
import com.scivicslab.pojoactor.core.ActorRef;

/**
 * Watches a set of queues until all of them are idle or a deadline passes, and says which came first.
 *
 * <p>A plain object run as an actor, driven only by messages: {@link #begin} sends it a {@link #check} every
 * {@value #CHECK_EVERY_MS} ms and one {@link #expire} at the deadline, so the wait is made of messages from
 * {@link Ticks} and nothing sleeps. Whichever of the two settles it first completes the answer {@link #begin} returned; the other
 * finds it settled and does nothing, which is also how a check that was already queued when the deadline came is
 * ignored.</p>
 */
final class IdleWait {

    private static final long CHECK_EVERY_MS = 200;

    private final List<ActorRef<JobQueue>> queues;
    private final CompletableFuture<Boolean> outcome = new CompletableFuture<>();
    private boolean settled;
    private String checks;
    private String deadline;

    IdleWait(List<ActorRef<JobQueue>> queues) {
        this.queues = queues;
    }

    /**
     * Starts the checks and the deadline; {@code self} is this actor's own reference.
     *
     * @return the answer, which this actor completes when it settles: true when every queue was idle, false
     *         when the deadline came first
     */
    CompletableFuture<Boolean> begin(ActorRef<IdleWait> self, long timeoutMs) {
        checks = Ticks.every(self, CHECK_EVERY_MS, IdleWait::check);
        deadline = Ticks.after(self, timeoutMs, IdleWait::expire);
        check();
        return outcome;
    }

    void check() {
        if (!settled && queues.stream().allMatch(q -> q.ask(JobQueue::isIdle).join())) {
            settle(true);
        }
    }

    void expire() {
        if (!settled) {
            settle(false);
        }
    }

    private void settle(boolean idle) {
        settled = true;
        Ticks.cancel(checks);
        Ticks.cancel(deadline);
        outcome.complete(idle);
    }
}
