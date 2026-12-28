package com.scivicslab.chatui.core.iolog;

import io.smallrye.config.PropertiesConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The datasource {@code iolog} opens the very file the I/O log store writes, with the same URL, so that one instance
 * keeps one H2 file (OneH2PerPortAndPromptListSaveLoad_261215_oo01). No DB is opened.
 */
class IoLogDatasourceConfigTest {

    @Test
    void theUrlIsTheOneTheLogStoreUsesWithAndWithoutCompression() {
        for (boolean compress : new boolean[] {true, false}) {
            String url = IoLogDbUrl.forPort("/var/lib/chat-ui/chat-ui-iolog", 28030, compress);
            String store = IoLogSessions.jdbcUrl(
                    new IoLogSessions.Settings("/var/lib/chat-ui/chat-ui-iolog-28030", compress, "dev"));
            System.out.println(url);
            assertEquals(store, url);
        }
        assertEquals("jdbc:h2:/var/lib/chat-ui/chat-ui-iolog-28030;AUTO_SERVER=TRUE;COMPRESS=TRUE",
                IoLogDbUrl.forPort("/var/lib/chat-ui/chat-ui-iolog", 28030, true));
    }

    @Test
    void aRelativePathIsTakenFromTheWorkingDirectory() {
        assertEquals("jdbc:h2:" + Path.of("").toAbsolutePath().resolve("chat-ui-iolog-18090") + ";AUTO_SERVER=TRUE",
                IoLogDbUrl.forPort("chat-ui-iolog", 18090, false));
    }

    private static SmallRyeConfig config(Map<String, String> properties) {
        return new SmallRyeConfigBuilder().withInterceptors(new IoLogDatasourceConfig())
                .withSources(new PropertiesConfigSource(properties, "test", 100)).build();
    }

    @Test
    void theDatasourceUrlFollowsTheIoLogSettingsUnderBothSpellingsOfTheKey() {
        SmallRyeConfig c = config(Map.of("chat-ui.iolog.db-path", "/data/chat-ui-iolog", "quarkus.http.port", "28030",
                "chat-ui.iolog.compress", "false"));
        String quoted = c.getValue("quarkus.datasource.\"iolog\".jdbc.url", String.class);
        String plain = c.getValue("quarkus.datasource.iolog.jdbc.url", String.class);
        System.out.println(quoted);
        assertEquals("jdbc:h2:/data/chat-ui-iolog-28030;AUTO_SERVER=TRUE", quoted);
        assertEquals(quoted, plain);
    }

    @Test
    void withNoSettingsItUsesTheDefaultsOfTheIoLogStore() {
        String url = config(Map.of()).getValue("quarkus.datasource.\"iolog\".jdbc.url", String.class);
        assertEquals(IoLogDbUrl.forPort("chat-ui-iolog", 28030, true), url);
    }

    @Test
    void aUrlSetByHandWinsAndOtherKeysAreLeftAlone() {
        SmallRyeConfig c = config(Map.of("quarkus.datasource.\"iolog\".jdbc.url", "jdbc:h2:mem:x"));
        assertEquals("jdbc:h2:mem:x", c.getValue("quarkus.datasource.\"iolog\".jdbc.url", String.class));
        assertEquals(java.util.Optional.empty(),
                c.getOptionalValue("quarkus.datasource.\"other\".jdbc.url", String.class));
    }
}
