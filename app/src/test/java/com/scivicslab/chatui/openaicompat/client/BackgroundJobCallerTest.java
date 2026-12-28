package com.scivicslab.chatui.openaicompat.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The call of the work-frame update: a BACKGROUND job on the GPU broker, against a fake broker. */
class BackgroundJobCallerTest {

    /** A fake broker: records what is sent and answers from a script. */
    private static final class FakeBroker implements BackgroundJobCaller.Transport {
        final List<String> posts = new ArrayList<>();
        final List<Map<String, String>> postHeaders = new ArrayList<>();
        final List<String> postBodies = new ArrayList<>();
        final List<String> gets = new ArrayList<>();
        int postStatus = 202;
        String jobId = "job-1";
        final LinkedList<String> getAnswers = new LinkedList<>();
        int getStatus = 200;

        @Override public Reply post(String path, Map<String, String> headers, String body) {
            posts.add(path);
            postHeaders.add(headers);
            postBodies.add(body);
            return new Reply(postStatus, jobId);
        }

        @Override public Reply get(String path) {
            gets.add(path);
            return new Reply(getStatus, getAnswers.isEmpty() ? "{\"status\":\"PENDING\"}" : getAnswers.removeFirst());
        }
    }

    private static String done(String upstream) {
        return "{\"status\":\"DONE\",\"body\":\"" + Base64.getEncoder().encodeToString(upstream.getBytes(StandardCharsets.UTF_8))
                + "\",\"contentType\":\"application/json\"}";
    }

    @Test
    void submitsABackgroundJobAndReturnsTheUpstreamReply() throws Exception {
        FakeBroker broker = new FakeBroker();
        broker.getAnswers.add("{\"status\":\"PENDING\"}");
        broker.getAnswers.add(done("{\"choices\":[{\"message\":{\"content\":\"hello\"}}]}"));
        List<Long> pauses = new ArrayList<>();
        BackgroundJobCaller caller = new BackgroundJobCaller(broker, pauses::add);

        String reply = caller.run("google/gemma-4-26B-A4B-it", "{\"model\":\"m\"}", "chat-ui-28010.suggestprompt");

        assertEquals("{\"choices\":[{\"message\":{\"content\":\"hello\"}}]}", reply);
        assertEquals(List.of("/jobs/chat-google-gemma-4-26B-A4B-it"), broker.posts);
        assertEquals("background", broker.postHeaders.get(0).get("X-Job-Priority"));
        assertEquals("chat-ui-28010.suggestprompt", broker.postHeaders.get(0).get("X-Submitter-Id"));
        assertEquals("application/json", broker.postHeaders.get(0).get("Content-Type"));
        assertEquals("{\"model\":\"m\"}", broker.postBodies.get(0));
        assertEquals(List.of("/jobs/chat-google-gemma-4-26B-A4B-it/job-1", "/jobs/chat-google-gemma-4-26B-A4B-it/job-1"), broker.gets);
        assertEquals(1, pauses.size(), "one pause between the PENDING answer and the DONE answer");
    }

    @Test
    void waitsWithoutAnyCutoffWhileTheJobIsPending() throws Exception {
        FakeBroker broker = new FakeBroker();
        for (int i = 0; i < 500; i++) broker.getAnswers.add("{\"status\":\"PENDING\"}");
        broker.getAnswers.add(done("{}"));
        BackgroundJobCaller caller = new BackgroundJobCaller(broker, ms -> { });
        assertEquals("{}", caller.run("m", "{}", "s"));
        assertEquals(501, broker.gets.size());
    }

    @Test
    void aFailedJobIsAnError() {
        FakeBroker broker = new FakeBroker();
        broker.getAnswers.add("{\"status\":\"FAILED\",\"error\":\"upstream down\"}");
        BackgroundJobCaller caller = new BackgroundJobCaller(broker, ms -> { });
        Exception e = assertThrows(java.io.IOException.class, () -> caller.run("m", "{}", "s"));
        assertTrue(e.getMessage().contains("upstream down"));
    }

    @Test
    void aRefusedSubmissionIsAnError() {
        FakeBroker broker = new FakeBroker();
        broker.postStatus = 429;
        BackgroundJobCaller caller = new BackgroundJobCaller(broker, ms -> { });
        Exception e = assertThrows(java.io.IOException.class, () -> caller.run("m", "{}", "s"));
        assertTrue(e.getMessage().contains("429"));
        assertTrue(broker.gets.isEmpty());
    }

    @Test
    void aServerWithoutAJobQueueIsToldApartFromARefusal() {
        for (int status : new int[] {200, 404, 405, 501}) {
            FakeBroker server = new FakeBroker();
            server.postStatus = status;
            assertThrows(BackgroundJobCaller.NoJobApi.class,
                    () -> new BackgroundJobCaller(server, ms -> { }).run("m", "{}", "s"), "status " + status);
            assertTrue(server.gets.isEmpty());
        }
    }

    @Test
    void aJobTheBrokerForgotIsAnError() {
        FakeBroker broker = new FakeBroker();
        broker.getStatus = 404;
        BackgroundJobCaller caller = new BackgroundJobCaller(broker, ms -> { });
        Exception e = assertThrows(java.io.IOException.class, () -> caller.run("m", "{}", "s"));
        assertTrue(e.getMessage().contains("404"));
    }
}
