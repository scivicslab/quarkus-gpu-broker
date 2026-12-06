package com.scivicslab.gpubroker.actor;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import com.scivicslab.gpubroker.llm.AiServiceCallException;
import com.scivicslab.gpubroker.llm.AiServiceClient;
import com.scivicslab.gpubroker.model.Job;
import com.scivicslab.pojoactor.core.ActorRef;

/**
 * Test stub for {@link AiServiceClient}. Each {@code send} blocks until the test completes that job
 * ({@link #complete}), so a test can hold endpoints "in flight" and observe completion-driven dispatch
 * deterministically. Jobs are identified by their request body, decoded as a plain label string (there is
 * no separate job id in the real design).
 *
 * <p>Also tracks the maximum number of concurrent {@code send} calls observed for any single address, so a
 * test can assert N=1.
 *
 * <p>Everything the stub remembers lives in one {@link Ledger} run as an actor, so the worker threads that
 * call {@code send} and the test thread that calls the other methods meet in its mailbox and share no field.
 * What a caller has to wait for (the job's start, the job's release) is a promise the ledger owns and
 * completes from a message; the caller waits on it in its own thread.
 */
final class LatchAiServiceClient implements AiServiceClient {

    /** The plain object behind the stub's actor. */
    static final class Ledger {
        private final Map<String, CompletableFuture<Void>> startSignal = new HashMap<>();
        private final Map<String, CompletableFuture<Void>> release = new HashMap<>();
        private final Set<String> started = new HashSet<>();
        private final Set<String> failOnRelease = new HashSet<>();
        private final Map<String, Integer> inFlightPerAddress = new HashMap<>();
        private int maxConcurrentPerAddress;

        private CompletableFuture<Void> startSignalFor(String label) {
            return startSignal.computeIfAbsent(label, k -> new CompletableFuture<>());
        }

        private CompletableFuture<Void> releaseFor(String label) {
            return release.computeIfAbsent(label, k -> new CompletableFuture<>());
        }

        /** A send has begun: counts it in flight, announces its start, and hands back what to wait on. */
        CompletableFuture<Void> begin(String address, String label) {
            int now = inFlightPerAddress.merge(address, 1, Integer::sum);
            maxConcurrentPerAddress = Math.max(maxConcurrentPerAddress, now);
            started.add(label);
            startSignalFor(label).complete(null);
            return releaseFor(label);
        }

        /** A send has returned from its wait; says whether it was told to fail. */
        boolean end(String address, String label) {
            inFlightPerAddress.merge(address, -1, Integer::sum);
            return failOnRelease.contains(label);
        }

        CompletableFuture<Void> started(String label) {
            return startSignalFor(label);
        }

        boolean isStarted(String label) {
            return started.contains(label);
        }

        void complete(String label) {
            releaseFor(label).complete(null);
        }

        void completeAll() {
            release.values().forEach(f -> f.complete(null));
        }

        void failOnRelease(String label) {
            failOnRelease.add(label);
        }

        int maxConcurrentPerAddress() {
            return maxConcurrentPerAddress;
        }
    }

    private final ActorRef<Ledger> ledger = new ActorRef<>("latch-ledger", new Ledger());

    static String label(Job job) {
        return new String(job.request().bytes(), StandardCharsets.UTF_8);
    }

    @Override
    public void send(String address, String path, Job job) {
        String label = label(job);
        ledger.ask(l -> l.begin(address, label)).join().join();   // block until the test completes this job
        if (ledger.ask(l -> l.end(address, label)).join()) {
            throw new AiServiceCallException("stub failure for " + label);
        }
        job.responseSink().start("text/plain", 200);
        job.responseSink().emit(label.getBytes(StandardCharsets.UTF_8));
        job.responseSink().complete();
    }

    /** Block until the given job's send has begun. */
    void awaitStarted(String label) {
        ledger.ask(l -> l.started(label)).join().join();
    }

    boolean isStarted(String label) {
        return ledger.ask(l -> l.isStarted(label)).join();
    }

    /** Release one in-flight job so its endpoint completes and pulls the next. */
    void complete(String label) {
        ledger.tell(l -> l.complete(label)).join();
    }

    /** Release every job (cleanup so actors can finish and the system terminate). */
    void completeAll() {
        ledger.tell(Ledger::completeAll).join();
    }

    /** The next release of this label raises {@link AiServiceCallException} instead of succeeding. */
    void failOnRelease(String label) {
        ledger.tell(l -> l.failOnRelease(label)).join();
    }

    int maxConcurrentPerAddress() {
        return ledger.ask(Ledger::maxConcurrentPerAddress).join();
    }
}
