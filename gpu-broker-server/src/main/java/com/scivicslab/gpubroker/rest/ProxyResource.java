package com.scivicslab.gpubroker.rest;

import com.scivicslab.gpubroker.actor.AiServiceEndpointWorker;
import com.scivicslab.gpubroker.actor.JobQueue;
import com.scivicslab.gpubroker.boot.DrainingException;
import com.scivicslab.gpubroker.boot.JobQueueRegistry;
import com.scivicslab.gpubroker.config.LiveConfig;
import com.scivicslab.gpubroker.config.LimitedRequestBody;
import com.scivicslab.gpubroker.config.ReplayedReasoningBody;
import com.scivicslab.gpubroker.model.Job;
import com.scivicslab.gpubroker.model.Priority;
import com.scivicslab.gpubroker.model.RequestBody;
import com.scivicslab.gpubroker.model.ResponseSink;
import com.scivicslab.gpubroker.history.StatusHistoryStore;
import com.scivicslab.gpubroker.response.GenerationMeasuringResponseSink;
import com.scivicslab.gpubroker.response.RepetitionStoppingResponseSink;
import com.scivicslab.gpubroker.response.StreamStart;
import com.scivicslab.gpubroker.response.StreamingResponseSink;
import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.ActorSystem;

import io.smallrye.mutiny.Multi;
import io.smallrye.mutiny.Uni;
import io.vertx.core.buffer.Buffer;
import jakarta.inject.Inject;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;

import org.jboss.resteasy.reactive.RestMulti;

/**
 * The synchronous-streaming receiving end (the {@code VLLM_CHAT} kind's
 * path): accepts a request, submits it, and returns a streaming response
 * whose headers reflect whatever {@code Content-Type} the {@code
 * AiServiceEndpoint} actually responds with.
 *
 * <p>{@code Content-Type} is not known until an {@code AiServiceEndpoint}
 * connects, so the response is built in two stages via {@code
 * RestMulti.fromUniResponse}: a {@link Uni}{@code <StreamStart>} that
 * resolves once {@code ResponseSink.start} is called, and the body {@link
 * Multi} it carries (already live and possibly buffering before that point).
 */
@Path("/queue/{queueName}")
public class ProxyResource {

    @Inject
    JobQueueRegistry queues;

    @Inject
    ActorSystem system;

    @Inject
    LiveConfig config;

    @Inject
    ActorRef<StatusHistoryStore> history;

    @POST
    public RestMulti<Buffer> submit(@PathParam("queueName") String queueName, byte[] rawBody,
                                     @HeaderParam("Content-Type") String contentType,
                                     @HeaderParam("X-Job-Priority") @DefaultValue("foreground") String priorityHeader,
                                     @HeaderParam("X-Submitter-Id") @DefaultValue("unknown") String submitterId) {
        if (queues.isDraining()) {
            return RestMulti.fromMultiData(Multi.createFrom().<Buffer>failure(new DrainingException()))
                    .status(503)
                    .build();
        }

        ActorRef<JobQueue> queue = queues.get(queueName);
        if (queue == null) {
            return RestMulti.fromMultiData(Multi.createFrom().<Buffer>failure(new NotFoundException()))
                    .status(404)
                    .build();
        }

        // A submitter listed under background-submitters runs at background whatever it asked for.
        Priority priority = config.priorityFor(submitterId, Priority.fromHeader(priorityHeader));
        // Every chat request arrives here: OpenAiCompatResource resolves a queue name and delegates
        // to this method, and a client that names the queue itself posts to it directly. It is
        // therefore the one place a limit can be put that holds for every client
        // (RunawayGenerationLimits_260915_oo01).
        RequestBody request = LimitedRequestBody.of(
                ReplayedReasoningBody.of(new RequestBody(rawBody, contentType)),
                config.generationLimitFor(queueName));
        Uni<StreamStart> started = Uni.createFrom().emitter(emitter -> {
            ResponseSink sink = new GenerationMeasuringResponseSink(
                    new RepetitionStoppingResponseSink(new StreamingResponseSink(emitter), queueName),
                    queueName,
                    measured -> history.tell(h -> h.recordGeneration(java.time.Instant.now(), measured)));
            Job job = Job.first(request, priority, sink);
            // This body may run on the I/O thread, so it must return at once and must not wait. What follows the
            // submit (sending the job to the endpoint the queue chose) is the queue actor's own message, so there
            // is nothing to wait for and no completion callback.
            queue.tell(q -> {
                String endpointId = q.submit(job);
                if (endpointId != null) {
                    dispatch(endpointId, job);
                }
            });
        });

        return RestMulti.fromUniResponse(started, StreamStart::data, s -> headersOf(s.contentType()), StreamStart::status);
    }

    private MultivaluedMap<String, String> headersOf(String contentType) {
        MultivaluedMap<String, String> headers = new MultivaluedHashMap<>();
        headers.add("Content-Type", contentType);
        return headers;
    }

    private void dispatch(String endpointId, Job job) {
        ActorRef<AiServiceEndpointWorker> worker = system.getActor(endpointId);
        worker.tell(w -> w.assign(job));
    }
}
