package com.scivicslab.chatui.suggestprompt;

import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The datasource {@code iolog} as the application configures it: the named datasource exists, its URL is the I/O log
 * DB's ({@code chat-ui.iolog.db-path} with the HTTP port), and the Suggest prompt repository bean works on it. {@code @QuarkusTest}, so this is
 * an integration test that runs with the production configuration (only the DB directory is a temporary one).
 */
@QuarkusTest
@TestProfile(IoLogDatasourceIT.Profile.class)
class IoLogDatasourceIT {

    static final Path DIR = tempDir();

    private static Path tempDir() {
        try {
            return Files.createTempDirectory("suggest-ds-it").toAbsolutePath();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("chat-ui.iolog.db-path", DIR.resolve("chat-ui-iolog").toString());
        }
    }

    @Inject
    @DataSource("iolog")
    AgroalDataSource iolog;

    @Inject
    SuggestRepository repository;

    @Test
    void theNamedDatasourceOpensTheIoLogDb() throws Exception {
        String url = iolog.getConfiguration().connectionPoolConfiguration().connectionFactoryConfiguration().jdbcUrl();
        System.out.println(url);
        assertTrue(url.startsWith("jdbc:h2:" + DIR + "/chat-ui-iolog-"), url);
        try (Connection c = iolog.getConnection()) {
            assertTrue(c.getMetaData().getURL().contains("chat-ui-iolog-"));
        }
    }

    @Test
    void theRepositoryBeanSavesAndLoadsOnIt() {
        SuggestFrame frame = new SuggestFrame("project1/it", 1, "o", 1, 1, 1L, List.of());
        repository.save(frame);
        assertEquals(frame, repository.loadCurrent("project1/it").orElseThrow());
        assertEquals(1, repository.maxEpoch("project1/it"));
    }
}
