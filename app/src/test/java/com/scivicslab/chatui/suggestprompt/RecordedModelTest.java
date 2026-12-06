package com.scivicslab.chatui.suggestprompt;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The model's raw reply of every update is written to the I/O log, whether the call worked or not. */
class RecordedModelTest {

    private final List<String> written = new ArrayList<>();

    @Test
    void aReplyIsWrittenWithTheModelTheInstructionAndTheRawReplyAndReturnedUnchanged() throws Exception {
        RecordedModel model = new RecordedModel(prompt -> new String[] {"{\"topics\": []}  trailing words", "gemma"}, written::add);

        String reply = model.complete("the instruction");

        assertEquals("{\"topics\": []}  trailing words", reply);
        assertEquals(List.of("MODEL: gemma\n\nINPUT:\nthe instruction\n\nOUTPUT:\n{\"topics\": []}  trailing words"), written);
    }

    @Test
    void aFailedCallIsWrittenAsNoAnswerAndTheFailureIsStillThrown() {
        RecordedModel model = new RecordedModel(prompt -> {
            throw new java.util.concurrent.TimeoutException("two minutes");
        }, written::add);

        assertThrows(java.util.concurrent.TimeoutException.class, () -> model.complete("the instruction"));

        assertEquals(1, written.size());
        assertTrue(written.get(0).contains("INPUT:\nthe instruction"));
        assertTrue(written.get(0).endsWith("OUTPUT:\n(no answer)"));
    }

    @Test
    void aNullReplyIsWrittenAsNoAnswer() throws Exception {
        RecordedModel model = new RecordedModel(prompt -> new String[] {null, "gemma"}, written::add);

        model.complete("x");

        assertTrue(written.get(0).endsWith("OUTPUT:\n(no answer)"));
        assertTrue(written.get(0).startsWith("MODEL: gemma"));
    }

    @Test
    void aLogThatCannotBeWrittenDoesNotLoseTheReply() throws Exception {
        RecordedModel model = new RecordedModel(prompt -> new String[] {"the reply", "gemma"}, text -> {
            throw new IllegalStateException("log is closed");
        });

        assertEquals("the reply", model.complete("x"));
    }
}
