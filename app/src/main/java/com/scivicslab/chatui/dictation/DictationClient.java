package com.scivicslab.chatui.dictation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.logging.Logger;

/**
 * Has one recording written down by the dictation server behind a quarkus-gpu-broker, the queue
 * {@value #QUEUE} ({@code VoiceInputInChatUi_261231_oo01}). The broker is whichever of
 * {@code chat-ui.servers} lists that queue; an LLM server that is not a broker has none, and a recording is
 * never sent to it. The recording is held in memory only, and neither it nor its text is logged.
 */
public final class DictationClient {

    private static final Logger LOG = Logger.getLogger(DictationClient.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    static final String QUEUE = "dictation-whisper";

    /** 120 seconds, the longest recording the server accepts, plus one: 16 kHz, 16 bit, mono, with a header. */
    public static final int MAX_BYTES = 121 * 16000 * 2 + 4096;

    private static final Duration LIST_TIMEOUT = Duration.ofSeconds(5);

    /** 120 seconds of speech take 20 to recognize; the rest is for waiting behind another recording. */
    private static final Duration RECOGNIZE_TIMEOUT = Duration.ofSeconds(50);

    /** HTTP/1.1, because the servers behind the broker lose the body of a request that asks for HTTP/2. */
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).build();

    private enum Has { YES, NO, UNKNOWN }

    private final List<String> servers;

    /** @param servers base URLs, as {@code chat-ui.servers} gives them */
    public DictationClient(List<String> servers) {
        this.servers = servers.stream().map(s -> s.strip().replaceAll("/+$", "")).toList();
    }

    /**
     * Whether a recording can be written down. A server that does not answer may be back when the person
     * speaks, so it counts as one that can.
     */
    public boolean isAvailable() {
        return servers.stream().anyMatch(s -> hasQueue(s) != Has.NO);
    }

    /** What is said in {@code wav}, empty when nobody speaks, or {@code null} when it could not be obtained. */
    public String recognize(byte[] wav) {
        String broker = servers.stream().filter(s -> hasQueue(s) == Has.YES).findFirst().orElse(null);
        if (broker == null) {
            LOG.warning("Dictation: none of chat-ui.servers lists the queue " + QUEUE);
            return null;
        }
        try {
            HttpResponse<byte[]> r = HTTP.send(HttpRequest.newBuilder(URI.create(broker + "/queue/" + QUEUE))
                    .timeout(RECOGNIZE_TIMEOUT)
                    .header("Content-Type", "audio/wav")
                    .header("X-Submitter-Id", "quarkus-chat-ui")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(wav)).build(), HttpResponse.BodyHandlers.ofByteArray());
            JsonNode text = r.statusCode() == 200 ? MAPPER.readTree(r.body()).path("text") : null;
            if (text == null || !text.isTextual()) {
                LOG.warning("Dictation: HTTP " + r.statusCode() + " without a text, for " + wav.length + " bytes");
                return null;
            }
            return text.asText().strip();
        } catch (IOException e) {
            LOG.warning("Dictation failed: " + e.getClass().getSimpleName());
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private static Has hasQueue(String server) {
        try {
            HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(server + "/queues"))
                    .timeout(LIST_TIMEOUT).build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() >= 500) {
                return Has.UNKNOWN;
            }
            if (r.statusCode() == 200) {
                for (JsonNode queue : MAPPER.readTree(r.body())) {
                    if (QUEUE.equals(queue.path("name").asText())) {
                        return Has.YES;
                    }
                }
            }
            return Has.NO;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return Has.NO;   // it answers /queues with something else: not a broker
        } catch (IOException e) {
            return Has.UNKNOWN;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Has.UNKNOWN;
        }
    }
}
