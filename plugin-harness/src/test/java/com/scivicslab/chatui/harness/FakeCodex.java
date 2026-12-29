package com.scivicslab.chatui.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A shell script that stands for {@code codex app-server}: it reads requests line by line and answers each by the shell
 * code given for its method. Without any it opens thread {@code thread-1} and answers every turn with {@code OK}.
 *
 * <p>The code of a method may call {@code reply <result>}, {@code refuse <message>}, {@code begin} (answers
 * {@code turn/start} and starts the turn), {@code say <text>}, {@code tokens <input> <cached> <output>},
 * {@code notify <method> <more params>}, {@code finish} and {@code interrupted}, and read {@code $line}, {@code $thread}
 * and {@code $turn}, the number of the turn in this process.</p>
 */
final class FakeCodex {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String HEAD = """
            #!/bin/bash
            here='%s'
            echo "$*" >> "$here/starts"
            thread=thread-1; turn=0; item=0
            reply() { printf '{"id":%%s,"result":%%s}\\n' "$id" "$1"; }
            refuse() { printf '{"id":%%s,"error":{"code":-32600,"message":"%%s"}}\\n' "$id" "$1"; }
            notify() { printf '{"method":"%%s","params":{"threadId":"%%s","turnId":"turn-%%s"%%s}}\\n' "$1" "$thread" "$turn" "$2"; }
            begin() {
              turn=$((turn+1))
              reply "{\\"turn\\":{\\"id\\":\\"turn-$turn\\"}}"
              printf '{"method":"turn/started","params":{"threadId":"%%s","turn":{"id":"turn-%%s"}}}\\n' "$thread" "$turn"
            }
            say() { item=$((item+1)); notify item/agentMessage/delta ",\\"itemId\\":\\"m$item\\",\\"delta\\":\\"$1\\""; }
            tokens() { notify thread/tokenUsage/updated ",\\"tokenUsage\\":{\\"last\\":{\\"inputTokens\\":$1,\\"cachedInputTokens\\":$2,\\"outputTokens\\":$3},\\"modelContextWindow\\":258400}"; }
            ended() { printf '{"method":"turn/completed","params":{"threadId":"%%s","turn":{"id":"turn-%%s","status":"%%s"%%s}}}\\n' "$thread" "$turn" "$1" "$2"; }
            finish() { ended completed; }
            interrupted() { reply '{}'; ended interrupted; }
            while IFS= read -r line; do
              printf '%%s\\n' "$line" >> "$here/requests"
              [[ $line =~ \\"id\\":([0-9]+) ]] && id=${BASH_REMATCH[1]}
              [[ $line =~ \\"method\\":\\"([^\\"]+)\\" ]] && method=${BASH_REMATCH[1]}
              case "$method" in
            """;

    private final Path dir;
    private final Map<String, String> code = new LinkedHashMap<>();

    FakeCodex(Path dir) {
        this.dir = dir;
        on("initialize", "reply '{}'");
        on("initialized", ":");
        on("thread/start", "reply \"{\\\"thread\\\":{\\\"id\\\":\\\"$thread\\\"},\\\"model\\\":\\\"gpt-default\\\"}\"");
        on("thread/resume", "[[ $line =~ \\\"threadId\\\":\\\"([^\\\"]+)\\\" ]] && thread=${BASH_REMATCH[1]}\n"
                + "reply \"{\\\"thread\\\":{\\\"id\\\":\\\"$thread\\\"},\\\"model\\\":\\\"gpt-default\\\"}\"");
        on("turn/start", "begin; say OK; finish");
        on("turn/interrupt", "interrupted");
        on("model/list", "reply '{\"data\":[{\"model\":\"gpt-other\",\"defaultReasoningEffort\":\"high\"},"
                + "{\"model\":\"gpt-default\",\"isDefault\":true,\"defaultReasoningEffort\":\"medium\"}]}'");
    }

    /** Answers {@code method} with {@code shell} from now on. */
    FakeCodex on(String method, String shell) {
        code.put(method, shell);
        return this;
    }

    /** @return the executable script */
    Path write() throws Exception {
        StringBuilder script = new StringBuilder(HEAD.formatted(dir));
        code.forEach((method, shell) -> script.append("    ").append(method).append(")\n").append(shell).append("\n;;\n"));
        script.append("  esac\ndone\n");
        Path path = dir.resolve("fake-codex");
        Files.writeString(path, script.toString());
        if (!path.toFile().setExecutable(true)) throw new IllegalStateException("not executable: " + path);
        return path;
    }

    /** @return the parameters of every request of {@code method} received so far, by any process of the script */
    List<JsonNode> received(String method) throws Exception {
        List<JsonNode> found = new ArrayList<>();
        if (!Files.exists(dir.resolve("requests"))) return found;
        for (String line : Files.readAllLines(dir.resolve("requests"))) {
            JsonNode request = MAPPER.readTree(line);
            if (method.equals(request.path("method").asText())) found.add(request.path("params"));
        }
        return found;
    }

    /** @return the arguments of each process started so far */
    List<String> starts() throws Exception {
        return Files.exists(dir.resolve("starts")) ? Files.readAllLines(dir.resolve("starts")) : List.of();
    }
}
