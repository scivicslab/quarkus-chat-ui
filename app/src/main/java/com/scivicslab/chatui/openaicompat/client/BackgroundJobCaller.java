package com.scivicslab.chatui.openaicompat.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

/**
 * One chat completion run as a BACKGROUND job on the GPU broker: {@code POST /jobs/{queueName}} with
 * {@code X-Job-Priority: background}, then {@code GET /jobs/{queueName}/{jobId}} until the job is done. A job that
 * nobody waits for (the work-frame update) is overtaken by the calls a person waits for, so it may wait in the queue
 * for as long as it takes: there is no cutoff here.
 *
 * <p>A plain object. The HTTP and the pause between two polls are handed in, so it runs against a fake broker; the
 * caller blocks on the virtual thread of the actor that makes the call.</p>
 */
public final class BackgroundJobCaller {

    /** The two requests of the broker's job API. */
    public interface Transport {
        record Reply(int status, String body) {}

        /** POST {@code body} as JSON to {@code path} with {@code headers}. */
        Reply post(String path, Map<String, String> headers, String body) throws IOException, InterruptedException;

        /** GET {@code path}. */
        Reply get(String path) throws IOException, InterruptedException;
    }

    /** The pause between two polls. */
    public interface Pause {
        void pause(long millis) throws InterruptedException;
    }

    /** The server has no job API: it is not the broker, and the same request goes to it as an ordinary completion. */
    public static final class NoJobApi extends IOException {
        NoJobApi(int status) {
            super("The server has no job API (it answered " + status + ")");
        }
    }

    /** How often a job that is not done yet is asked about. */
    public static final long POLL_MILLIS = 2000;

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Transport transport;
    private final Pause pause;

    public BackgroundJobCaller(Transport transport, Pause pause) {
        this.transport = transport;
        this.pause = pause;
    }

    /**
     * @param model       the model id; the broker names its queue from it
     * @param requestBody the chat completion request, as sent to {@code /v1/chat/completions}
     * @param submitterId the {@code X-Submitter-Id} the broker counts the job under
     * @return the body of the upstream chat completion response
     * @throws NoJobApi    when the server is not the broker
     * @throws IOException when the broker refuses the job, forgets it, or the job fails
     */
    public String run(String model, String requestBody, String submitterId) throws IOException, InterruptedException {
        String queue = queueName(model);
        Transport.Reply submitted = transport.post("/jobs/" + queue,
                Map.of("Content-Type", "application/json", "X-Job-Priority", "background", "X-Submitter-Id", submitterId),
                requestBody);
        // The broker accepts a job with 202. An ordinary OpenAI-compatible server does not know the path, or answers every
        // path with 200.
        switch (submitted.status()) {
            case 200, 404, 405, 501 -> throw new NoJobApi(submitted.status());
            default -> { }
        }
        if (submitted.status() != 202) {
            throw new IOException("The broker refused the job (" + submitted.status() + "): " + submitted.body());
        }
        String path = "/jobs/" + queue + "/" + submitted.body().trim();
        while (true) {
            Transport.Reply polled = transport.get(path);
            if (polled.status() != 200) {
                throw new IOException("The broker does not know the job " + path + " (" + polled.status() + ")");
            }
            JsonNode result = JSON.readTree(polled.body());
            String status = result.path("status").asText();
            if ("DONE".equals(status)) {
                return new String(Base64.getDecoder().decode(result.path("body").asText()), StandardCharsets.UTF_8);
            }
            if ("FAILED".equals(status)) {
                throw new IOException("The job failed: " + result.path("error").asText());
            }
            pause.pause(POLL_MILLIS);
        }
    }

    /** The broker's queue name of a chat model, {@code ChatQueueName.of}: {@code chat-} and the id with each unsafe character as {@code -}. */
    static String queueName(String model) {
        return "chat-" + model.replaceAll("[^A-Za-z0-9._-]", "-");
    }
}
