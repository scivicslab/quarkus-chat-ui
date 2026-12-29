package com.scivicslab.chatui.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scivicslab.chatui.kernel.BlockingJob;
import com.scivicslab.chatui.kernel.StateOwner;
import com.scivicslab.pojoactor.core.ActorClosedException;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * One {@code codex app-server} process and the JSON-RPC spoken with it over its standard input and output, one JSON
 * object per line ({@code CodexOnAppServer_261229_oo01}).
 *
 * <p>Requests are numbered here and answered through futures. What the server says on its own (the notifications a turn
 * is made of) goes to the listener given at the start, in the order it was written. What the server asks of its client (an
 * approval, a question to the person) is refused at once, because nobody here could answer it and the turn would wait
 * for ever.</p>
 *
 * <p>The numbering, the open requests and the writes belong to one owner, an actor. The two output streams are each read by a
 * {@link BlockingJob}. When the process ends, however it ends, every open request fails and {@link #ended()}
 * completes.</p>
 */
final class CodexAppServer {

    private static final Logger logger = Logger.getLogger(CodexAppServer.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** The arguments after {@code codex} that start the server on its standard streams. */
    static final List<String> ARGUMENTS = List.of("app-server", "--listen", "stdio://");

    /** How much of the end of stderr is kept: the last lines are the ones that say why the process ended. */
    static final int STDERR_LIMIT = 16_384;

    /** How long a process whose standard input was closed may take to end by itself before it is destroyed. */
    private static final long EXIT_WAIT_MS = 2_000;

    /** How a process ended. */
    record End(int exitCode, String stderr) { }

    /** The server answered a request with an error. */
    static final class Refused extends IOException {
        Refused(String message) { super(message); }
    }

    /** What the owner keeps: the requests not yet answered, the writer, and the end of stderr. */
    private static final class Exchange {
        final BufferedWriter in;
        final Map<Long, CompletableFuture<JsonNode>> open = new LinkedHashMap<>();
        final StringBuilder stderr = new StringBuilder();
        long lastId;

        Exchange(BufferedWriter in) { this.in = in; }

        CompletableFuture<JsonNode> request(String method, JsonNode params) {
            long id = ++lastId;
            CompletableFuture<JsonNode> answer = new CompletableFuture<>();
            open.put(id, answer);
            ObjectNode message = MAPPER.createObjectNode().put("id", id).put("method", method);
            message.set("params", params);
            try {
                write(message);
            } catch (IOException e) {
                open.remove(id);
                answer.completeExceptionally(e);
            }
            return answer;
        }

        void write(JsonNode message) throws IOException {
            in.write(message.toString());
            in.write('\n');
            in.flush();
        }

        void answered(JsonNode message) {
            CompletableFuture<JsonNode> answer = open.remove(message.path("id").asLong(-1));
            if (answer == null) return;
            if (message.hasNonNull("error")) {
                answer.completeExceptionally(new Refused(message.path("error").path("message").asText(message.get("error").toString())));
            } else {
                answer.complete(message.path("result"));
            }
        }

        void refuse(JsonNode request) {
            ObjectNode answer = MAPPER.createObjectNode();
            answer.set("id", request.get("id"));
            answer.putObject("error").put("code", -32601)
                    .put("message", "quarkus-chat-ui does not answer " + request.path("method").asText());
            try {
                write(answer);
            } catch (IOException e) {
                logger.log(Level.FINE, "codex stdin closed", e);
            }
        }

        void said(String line) {
            if (!stderr.isEmpty()) stderr.append('\n');
            stderr.append(line);
            if (stderr.length() > STDERR_LIMIT) stderr.delete(0, stderr.length() - STDERR_LIMIT);
        }

        String endOfProcess() {
            for (CompletableFuture<JsonNode> answer : open.values()) {
                answer.completeExceptionally(new IOException("Codex exited before it answered"));
            }
            open.clear();
            return stderr.toString().trim();
        }
    }

    private final Process process;
    private final StateOwner<Exchange> exchange;
    private final CompletableFuture<End> ended = new CompletableFuture<>();

    private CodexAppServer(Process process) {
        this.process = process;
        this.exchange = new StateOwner<>("codex-app-server",
                new Exchange(new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8))));
    }

    /**
     * Starts the process. The server is not yet initialized: {@link #initialize} is the first request.
     *
     * @param launch   the command line, environment and working directory
     * @param listener takes each notification, in order, on the thread that reads the output; it must not block
     * @param onEnd    run once the process has ended and its last notification was handed over
     */
    static CodexAppServer start(HarnessLaunch launch, Consumer<JsonNode> listener, Runnable onEnd) throws IOException {
        CodexAppServer server = new CodexAppServer(launch.processBuilder().start());
        server.read(listener, onEnd);
        return server;
    }

    private void read(Consumer<JsonNode> listener, Runnable onEnd) {
        BlockingJob<Void> stderrReader = BlockingJob.start("codex-stderr", () -> {
            try (BufferedReader err = new BufferedReader(new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = err.readLine()) != null) {
                    String said = line;
                    logger.fine(() -> "codex stderr: " + said);
                    exchange.tell(x -> x.said(said));
                }
            } catch (IOException e) {
                logger.log(Level.FINE, "codex stderr closed", e);
            }
            return null;
        }, process::destroy);
        BlockingJob.start("codex-stdout", () -> {
            try (BufferedReader out = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = out.readLine()) != null) received(line, listener);
            } catch (IOException e) {
                logger.log(Level.FINE, "codex stdout closed", e);
            }
            finish(stderrReader, onEnd);
            return null;
        }, process::destroy);
    }

    private void received(String line, Consumer<JsonNode> listener) {
        JsonNode message;
        try {
            message = MAPPER.readTree(line);
        } catch (IOException e) {
            logger.fine(() -> "codex wrote a line that is not JSON: " + line);
            return;
        }
        if (message == null || !message.isObject()) return;
        if (!message.has("method")) exchange.tell(x -> x.answered(message));
        else if (message.has("id")) exchange.tell(x -> x.refuse(message));
        else listener.accept(message);
    }

    /** The output has closed: waits for the process and its stderr, then fails what is open and tells of the end. */
    private void finish(BlockingJob<Void> stderrReader, Runnable onEnd) throws InterruptedException {
        try {
            if (!process.waitFor(EXIT_WAIT_MS, TimeUnit.MILLISECONDS)) process.destroyForcibly();
            int exit = process.waitFor();
            try {
                stderrReader.result().get(1_000, TimeUnit.MILLISECONDS);
            } catch (TimeoutException | ExecutionException ignored) {
                // stderr is only shown with a failure; what was read so far is used
            }
            ended.complete(new End(exit, exchange.ask(Exchange::endOfProcess)));
        } finally {
            exchange.close();
            onEnd.run();
        }
    }

    /** Introduces this program to the server, which answers no other request before. */
    void initialize(long timeoutMs) throws IOException {
        ObjectNode params = MAPPER.createObjectNode();
        params.putObject("clientInfo").put("name", "chat-ui-with-audit-trail").put("version", "3.0.0");
        call("initialize", params, timeoutMs);
        exchange.tell(x -> {
            try {
                x.write(MAPPER.createObjectNode().put("method", "initialized"));
            } catch (IOException e) {
                logger.log(Level.FINE, "codex stdin closed", e);
            }
        });
    }

    /** Sends a request without waiting; the future fails with {@link Refused} when the server answers with an error. */
    CompletableFuture<JsonNode> request(String method, JsonNode params) {
        try {
            return exchange.ask(x -> x.request(method, params));
        } catch (ActorClosedException e) {
            return CompletableFuture.failedFuture(new IOException("Codex has exited"));
        }
    }

    /**
     * Sends a request and waits for its answer.
     *
     * @throws Refused     when the server answers with an error
     * @throws IOException when the process ends first, or no answer came in time
     */
    JsonNode call(String method, JsonNode params, long timeoutMs) throws IOException {
        try {
            return request(method, params).get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException io) throw io;
            throw new IOException(e.getCause());
        } catch (TimeoutException e) {
            throw new IOException("Codex did not answer " + method + " within " + timeoutMs / 1000 + " seconds");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while waiting for Codex to answer " + method);
        }
    }

    boolean isAlive() { return process.isAlive(); }

    /** Completes when the process has ended. */
    CompletableFuture<End> ended() { return ended; }

    /** @return how the process ended, waiting at most {@code timeoutMs}, or {@code null} when it still runs */
    End awaitEnd(long timeoutMs) {
        try {
            return ended.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException | TimeoutException e) {
            return null;
        }
    }

    /**
     * Ends the process without waiting for it. Its standard input is closed, on which the server ends by itself; one that has
     * not ended a moment later is destroyed.
     */
    void stop() {
        try {
            exchange.tell(x -> {
                try {
                    x.in.close();
                } catch (IOException e) {
                    logger.log(Level.FINE, "codex stdin closed", e);
                }
            });
        } catch (ActorClosedException e) {
            return;
        }
        destroyAfter(EXIT_WAIT_MS);
    }

    /** Destroys the process unless it has ended {@code ms} from now, without waiting for that. */
    void destroyAfter(long ms) {
        BlockingJob.start("codex-stop", () -> {
            if (awaitEnd(ms) == null) {
                process.destroy();
                if (awaitEnd(EXIT_WAIT_MS) == null) process.destroyForcibly();
            }
            return null;
        }, null);
    }
}
