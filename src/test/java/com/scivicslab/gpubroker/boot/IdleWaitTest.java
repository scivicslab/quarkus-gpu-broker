package com.scivicslab.gpubroker.boot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.scivicslab.gpubroker.actor.JobQueue;
import com.scivicslab.gpubroker.e2e.E2eWait;
import com.scivicslab.gpubroker.model.Job;
import com.scivicslab.gpubroker.model.Priority;
import com.scivicslab.gpubroker.model.RecordingResponseSink;
import com.scivicslab.gpubroker.model.RequestBody;
import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.ActorSystem;

@DisplayName("IdleWait — settles on idle or on the deadline, whichever message comes first")
class IdleWaitTest {

    private ActorSystem system;
    private ActorRef<JobQueue> queue;

    @BeforeEach
    void setUp() {
        system = new ActorSystem("idle-wait-test", 2);
        queue = system.actorOf("queue", new JobQueue());
        queue.tell(q -> q.attach("e1")).join();
    }

    @AfterEach
    void tearDown() {
        system.terminate();
    }

    private void makeBusy() {
        Job job = Job.first(new RequestBody("x".getBytes(StandardCharsets.UTF_8), "text/plain"),
                Priority.BACKGROUND, new RecordingResponseSink());
        queue.tell(q -> q.submit(job)).join();
    }

    private void makeIdle() {
        queue.tell(q -> q.requestWork("e1")).join();
    }

    private CompletableFuture<Boolean> begin(ActorRef<IdleWait> watch, long timeoutMs) {
        return watch.ask(w -> w.begin(watch, timeoutMs)).join();
    }

    @Test
    @DisplayName("queues that are idle: true, with no wait for a tick")
    void idleAtTheStart_settlesTrueAtOnce() throws Exception {
        ActorRef<IdleWait> watch = system.actorOf("watch", new IdleWait(List.of(queue)));

        assertEquals(Boolean.TRUE, begin(watch, 5000).get(3, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("a queue that becomes idle later is noticed by the repeating check: true")
    void becomesIdleLater_settlesTrue() throws Exception {
        makeBusy();
        ActorRef<IdleWait> watch = system.actorOf("watch", new IdleWait(List.of(queue)));
        CompletableFuture<Boolean> outcome = begin(watch, 10_000);
        E2eWait.pause(300);
        assertFalse(outcome.isDone(), "still busy, the deadline is far away");

        makeIdle();

        assertEquals(Boolean.TRUE, E2eWait.until(50, 3000, () -> outcome.isDone() ? outcome.join() : null));
    }

    @Test
    @DisplayName("a queue that never becomes idle: false when the deadline message arrives")
    void neverIdle_settlesFalseAtTheDeadline() throws Exception {
        makeBusy();
        ActorRef<IdleWait> watch = system.actorOf("watch", new IdleWait(List.of(queue)));

        assertEquals(Boolean.FALSE, begin(watch, 300).get(3, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("once settled true, a late deadline message changes nothing")
    void deadlineAfterIdle_isIgnored() throws Exception {
        ActorRef<IdleWait> watch = system.actorOf("watch", new IdleWait(List.of(queue)));
        CompletableFuture<Boolean> outcome = begin(watch, 5000);

        watch.tell(IdleWait::expire).join();

        assertEquals(Boolean.TRUE, outcome.get(3, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("once settled false, a check that finds the queues idle changes nothing")
    void checkAfterDeadline_isIgnored() throws Exception {
        makeBusy();
        ActorRef<IdleWait> watch = system.actorOf("watch", new IdleWait(List.of(queue)));
        CompletableFuture<Boolean> outcome = begin(watch, 200);
        assertEquals(Boolean.FALSE, outcome.get(3, TimeUnit.SECONDS));
        makeIdle();

        watch.tell(IdleWait::check).join();

        assertEquals(Boolean.FALSE, outcome.get(3, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("messages that reach the actor after it is closed settle nothing and raise nothing")
    void messagesAfterClose_areHarmless() throws Exception {
        makeBusy();
        ActorRef<IdleWait> watch = system.actorOf("watch", new IdleWait(List.of(queue)));
        CompletableFuture<Boolean> outcome = begin(watch, 300);
        watch.close();

        E2eWait.pause(700);   // the deadline and several checks have come and gone

        assertFalse(outcome.isDone(), "a closed actor handles no message, so the deadline did not settle it");
    }
}
