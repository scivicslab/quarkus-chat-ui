package com.scivicslab.chatui.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.scivicslab.chatui.core.provider.ProviderContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CodexModelCatalogTest {

    @Test
    void modelListComesFromTheCodexAppServer(@TempDir Path dir) throws Exception {
        Path fake = dir.resolve("fake-codex-app-server");
        Files.writeString(fake, """
                #!/bin/sh
                IFS= read -r initialize
                printf '%s\\n' '{"id":1,"result":{"userAgent":"fake"}}'
                IFS= read -r model_list
                printf '%s\\n' '{"method":"account/updated","params":{"authMode":"chatgpt"}}'
                printf '%s\\n' '{"id":2,"result":{"data":[{"id":"new-default","model":"new-default","hidden":false,"isDefault":true},{"id":"another","model":"another","hidden":false,"isDefault":false}],"nextCursor":null}}'
                """);
        assertTrue(fake.toFile().setExecutable(true));

        CodexModelCatalog catalog = new CodexModelCatalog(List.of(fake.toString()),
                Duration.ofSeconds(2), Duration.ofMinutes(1));
        CodexModelCatalog.Snapshot snapshot = catalog.snapshot();

        assertEquals(List.of("new-default", "another"), snapshot.models().stream().map(m -> m.name()).toList());
        assertEquals("new-default", snapshot.defaultModel());
    }

    @Test
    void noConfiguredModelLeavesSelectionToCodex(@TempDir Path dir) throws Exception {
        assertTrue(modelOfTheFirstTurn(dir, null).isMissingNode());
    }

    @Test
    void explicitlyConfiguredModelIsStillPassedToCodex(@TempDir Path dir) throws Exception {
        assertEquals("chosen-model", modelOfTheFirstTurn(dir, "chosen-model").asText());
    }

    private static JsonNode modelOfTheFirstTurn(Path dir, String configured) throws Exception {
        FakeCodex fake = new FakeCodex(dir);
        HarnessSettings settings = new HarnessSettings("bypassPermissions", dir.resolve("sessions"), 1, "sonnet", configured, dir);
        CodexProvider provider = new CodexProvider(settings, "p", "c", dir, List.of(fake.write().toString()));
        provider.sendPrompt("hello", null, event -> { }, ProviderContext.simple(null));
        provider.cancel();
        return fake.received("turn/start").getFirst().path("model");
    }
}
