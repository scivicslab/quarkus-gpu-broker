package com.scivicslab.gpubroker.actor;

import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.scheduler.Scheduler;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * The broker's clock: what a message that must arrive later, or again and again, is sent through.
 *
 * <p>It is POJO-actor's {@link Scheduler}, which enqueues the message to the actor it names, so a tick is an
 * ordinary message that waits its turn behind the others. Nothing here sleeps, loops or starts a thread of its
 * own: a wait with a deadline is a message to the one that waits ({@code after}), and a check that repeats is a
 * message that repeats ({@code every}).</p>
 */
public final class Ticks {

    /** Two threads are the scheduler's own; they only enqueue. */
    private static final Scheduler SCHEDULER = new Scheduler(2);

    private Ticks() {}

    /**
     * Sends {@code message} to {@code target} once, {@code delayMs} from now.
     *
     * @return what to give {@link #cancel} to withdraw it
     */
    public static <T> String after(ActorRef<T> target, long delayMs, Consumer<T> message) {
        return SCHEDULER.scheduleOnce("tick-" + UUID.randomUUID(), target, message, delayMs, TimeUnit.MILLISECONDS);
    }

    /**
     * Sends {@code message} to {@code target} again and again, each {@code periodMs} after the previous one was
     * handled, the first after one period.
     *
     * @return what to give {@link #cancel} to stop it
     */
    public static <T> String every(ActorRef<T> target, long periodMs, Consumer<T> message) {
        return SCHEDULER.scheduleWithFixedDelay("tick-" + UUID.randomUUID(), target, message,
                periodMs, periodMs, TimeUnit.MILLISECONDS);
    }

    /** Withdraws a message that has not been sent yet, or stops one that repeats; harmless when it is over. */
    public static void cancel(String id) {
        if (id != null) SCHEDULER.cancelTask(id);
    }
}
