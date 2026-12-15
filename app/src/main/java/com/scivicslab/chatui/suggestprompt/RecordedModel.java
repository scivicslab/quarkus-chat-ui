package com.scivicslab.chatui.suggestprompt;

import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * A {@link SuggestPromptKeeper.Model} that writes the raw reply of every call to a log, whether the call worked or
 * not, so that a reply the frame could not use can be read afterwards. A log that cannot be written never loses the
 * reply, and a failed call is still thrown to the caller.
 */
public final class RecordedModel implements SuggestPromptKeeper.Model {

    private static final Logger LOG = Logger.getLogger(RecordedModel.class.getName());

    /** Asks the model once. */
    public interface Asker {
        /** @return {reply or null, model name or null} */
        String[] ask(String prompt) throws Exception;
    }

    /** Where one record is written. */
    public interface Log {
        void write(String text);
    }

    private final Asker asker;
    private final Asker askerForPerson;
    private final Log log;

    /** @param asker the call of the automatic update; the call for a person is the same */
    public RecordedModel(Asker asker, Log log) {
        this(asker, asker, log);
    }

    /**
     * @param asker          the call of the automatic update, which nobody waits for
     * @param askerForPerson the call of an update a person asked for and waits on
     */
    public RecordedModel(Asker asker, Asker askerForPerson, Log log) {
        this.asker = asker;
        this.askerForPerson = askerForPerson;
        this.log = log;
    }

    @Override
    public String complete(String prompt) throws Exception {
        return ask(asker, prompt);
    }

    @Override
    public String completeForPerson(String prompt) throws Exception {
        return ask(askerForPerson, prompt);
    }

    private String ask(Asker asker, String prompt) throws Exception {
        String[] answer = {null, null};
        try {
            String[] got = asker.ask(prompt);
            if (got != null && got.length >= 2) answer = got;
            return answer[0];
        } finally {
            record(prompt, answer);
        }
    }

    private void record(String prompt, String[] answer) {
        try {
            log.write("MODEL: " + answer[1] + "\n\nINPUT:\n" + prompt + "\n\nOUTPUT:\n"
                    + (answer[0] == null ? "(no answer)" : answer[0]));
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "The raw reply of the work frame could not be written to the I/O log", e);
        }
    }
}
