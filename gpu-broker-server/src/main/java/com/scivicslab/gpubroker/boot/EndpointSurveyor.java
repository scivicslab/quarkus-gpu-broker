package com.scivicslab.gpubroker.boot;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

import org.jboss.logging.Logger;

import com.scivicslab.gpubroker.actor.FanOut;
import com.scivicslab.gpubroker.capacity.EndpointCapacity;
import com.scivicslab.gpubroker.capacity.ServerRun;
import com.scivicslab.gpubroker.capacity.ServerRunReader;
import com.scivicslab.gpubroker.config.BrokerConfig;
import com.scivicslab.gpubroker.config.EndpointInfo;
import com.scivicslab.gpubroker.config.EndpointProbe;
import com.scivicslab.gpubroker.config.LiveConfig;
import com.scivicslab.pojoactor.core.ActorRef;

import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

/**
 * Probes every configured address for every known {@link EndpointProbe} kind and reports what
 * answered. The one place that turns {@code broker.nodes} into a list of live endpoints.
 *
 * <p>Two callers share one reading of it: {@link JobQueueRegistry} (which queues exist and which
 * addresses serve them) and {@code StatusHistoryRecorder} (which addresses were alive). They are
 * separate decisions — see {@code PeriodicRediscovery_260923_oo01} — but not separate probes:
 * running the survey twice a minute would double the traffic to every node and would make the
 * liveness denominator count probes nobody asked for.
 */
@Singleton
public class EndpointSurveyor {

    private static final Logger LOG = Logger.getLogger(EndpointSurveyor.class);

    /** One live endpoint, with the probe kind that recognised it (needed for its request path). */
    public record Found(EndpointProbe probe, EndpointInfo info) {}

    @Inject
    Instance<EndpointProbe> knownProbeBeans;

    /** Read again whenever the file changes, so an edit to nodes or max-concurrency needs no restart. */
    @Inject
    LiveConfig liveConfig;

    /** The slots each server really takes (see {@code DeclaredEndpointConcurrency_261103_oo01}). */
    @Inject
    ActorRef<EndpointCapacity> capacity;

    private final ServerRunReader serverRuns = new ServerRunReader();

    /**
     * Every node IP to probe, with each configured CIDR block expanded to its addresses.
     * The single exit for the package-private {@code CidrRange}.
     */
    public List<String> expandNodeIps() {
        List<String> expanded = new ArrayList<>();
        for (String entry : liveConfig.nodes()) {
            expanded.addAll(CidrRange.expand(entry));
        }
        return expanded;
    }

    /**
     * One round of probing. Returns a {@link Found} per address that answered; an address that
     * answers more than one kind appears once per kind, as the survey itself reports it.
     *
     * <p>Never throws: a round that fails must not stop the next one. A failed round returns
     * whatever did answer, which the callers treat as "these are alive" — the addresses missing
     * from it are recorded as down, and {@code JobQueueRegistry.reconcile} deliberately does
     * nothing about a missing address.
     */
    public List<Found> surveyNow() {
        List<EndpointProbe> knownProbes = knownProbeBeans.stream().toList();
        List<String> nodeIps = expandNodeIps();
        Map<String, BrokerConfig.EndpointCapability> capabilities = liveConfig.capabilities();

        // Each kind's survey already probes its own addresses in parallel; a kind whose survey fails
        // contributes nothing and the others still count.
        List<List<EndpointInfo>> surveys = FanOut.map("survey", knownProbes, probe -> {
            try {
                return probe.survey(nodeIps, capabilities);
            } catch (RuntimeException e) {
                LOG.error("endpoint survey failed; continuing with whatever answered", e);
                return List.<EndpointInfo>of();
            }
        });
        List<Found> found = new ArrayList<>();
        for (int i = 0; i < knownProbes.size(); i++) {
            for (EndpointInfo info : surveys.get(i)) {
                found.add(new Found(knownProbes.get(i), info));
            }
        }
        return withSlotsTheServersTake(found, capabilities);
    }

    /**
     * The same findings, each with the slots its server really takes: for a kind that reports its
     * state in Prometheus text, the server's {@code /metrics} is read (all servers at once), and
     * {@link EndpointCapacity#slotsFor} decides from the operator's {@code max-concurrency}, the
     * start script's declaration, the observation and the kind's default, in that order.
     */
    private List<Found> withSlotsTheServersTake(List<Found> found,
                                                Map<String, BrokerConfig.EndpointCapability> capabilities) {
        // Every server's metrics are read at once; a server that cannot be read gives no run.
        List<Optional<ServerRun>> runs = FanOut.map("metrics", found, f -> {
            Optional<String> path = f.probe().metricsPath();
            try {
                return path.flatMap(p -> serverRuns.read(f.info().address(), p));
            } catch (RuntimeException e) {
                return Optional.<ServerRun>empty();
            }
        });
        List<Found> adjusted = new ArrayList<>(found.size());
        for (int i = 0; i < found.size(); i++) {
            Found f = found.get(i);
            Optional<ServerRun> run = runs.get(i);
            EndpointInfo info = f.info();
            BrokerConfig.EndpointCapability capability = capabilities.get(info.address());
            OptionalInt override = capability != null ? capability.maxConcurrency() : OptionalInt.empty();
            int kindDefault = f.probe().defaultMaxConcurrency();
            Optional<ServerRun> serverRun = run;
            int slots = capacity.ask(c -> c.slotsFor(info.address(), kindDefault, override, serverRun)).join();
            adjusted.add(slots == info.maxConcurrency() ? f
                    : new Found(f.probe(), new EndpointInfo(info.address(), info.queueName(), info.displayName(),
                                                            slots, info.contextLength())));
        }
        return adjusted;
    }
}
