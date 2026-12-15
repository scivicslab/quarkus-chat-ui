package com.scivicslab.chatui.core.actor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A conversation whose work-frame update was stopped stays stopped after a restart; the others are not touched (plan 390, step 3). */
class SuggestUpdateStopSurvivesRestartTest {

    @Test
    void theStoppedStateComesBackAfterARestartAndResumingIsRecordedToo(@TempDir Path dir) throws Exception {
        try (SystemsOnOneLog systems = new SystemsOnOneLog(dir.resolve("suggest-stop"))) {
            ChatUiActorSystem first = systems.start();
            assertEquals("02", first.createChat("project1"));
            assertEquals("03", first.createChat("project1"));
            assertFalse(first.suggestUpdateStopped("project1", "02"), "a new conversation is not stopped");
            assertTrue(first.setSuggestUpdateStopped("project1", "02", true));
            assertTrue(first.suggestUpdateStopped("project1", "02"));

            ChatUiActorSystem second = systems.start();
            assertTrue(second.suggestUpdateStopped("project1", "02"), "still stopped after the restart");
            assertFalse(second.suggestUpdateStopped("project1", "03"), "the other conversation is not stopped");
            assertFalse(second.setSuggestUpdateStopped("project1", "02", false));

            ChatUiActorSystem third = systems.start();
            assertFalse(third.suggestUpdateStopped("project1", "02"), "resumed, and the resume is what was recorded");
            assertEquals(10, third.timekeeperOf("project1", "02").ask(Timekeeper::urgentWaitMinutes).get(5, TimeUnit.SECONDS),
                    "the limits recorded beside it are unchanged");
        }
    }
}
