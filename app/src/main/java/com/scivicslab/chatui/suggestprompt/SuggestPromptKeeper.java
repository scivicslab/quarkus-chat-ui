package com.scivicslab.chatui.suggestprompt;

import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Keeps one conversation's work frame up to date ({@code SuggestPromptGuidedByWorkFrame_261128_oo01}). A plain POJO:
 * the actor around it ({@code <squad>.suggestprompt}) only gives it one message at a time, so nothing here locks.
 * Everything that waits or touches the outside world comes in through a collaborator, so tests replace them.
 *
 * <p>It has no period of its own. The conversation's {@code Timekeeper} sends {@link #bringUpToDate} at a fixed
 * interval. One update reads the finished turns after {@code digested_turn}, asks the local LLM once, applies the
 * patch, and saves. While finished turns remain unread it sends itself {@code bringUpToDate} again, without waiting for
 * the interval; after an LLM failure it does not, so the next interval retries.</p>
 *
 * <p>The LLM call waits on the actor system's managed thread pool ({@link Launcher}); its result comes back as a message
 * ({@link #onReply}, {@link #onFailure}), so the message loop is never held. Exactly one call is out at a time.</p>
 */
public class SuggestPromptKeeper {

    private static final Logger LOG = Logger.getLogger(SuggestPromptKeeper.class.getName());

    /** Where the finished turns come from. Both reads happen on the keeper's own message loop and do not wait for a turn. */
    public interface Turns {
        /** @return the number of the last finished turn of the conversation's current I/O log session */
        int finishedTurn();

        /**
         * @return the finished turns numbered above {@code afterTurn} and up to {@code upToTurn}, oldest first
         * @throws RuntimeException when the log cannot be read
         */
        List<SuggestPatchPrompt.Message> read(int afterTurn, int upToTurn);
    }

    /** The local LLM. Blocks until the reply, and gives up by itself after its own time limit. */
    public interface Model {
        /** @return the reply text; an exception means the call failed or timed out */
        String complete(String prompt) throws Exception;

        /**
         * The call of an update the person asked for with {@code Analyze conversation}: someone waits for it, so it must not
         * give way to other calls. By default it is the same call.
         */
        default String completeForPerson(String prompt) throws Exception {
            return complete(prompt);
        }
    }

    /** Runs a blocking call away from the message loop, on the actor system's managed thread pool. */
    public interface Launcher {
        void launch(Runnable blockingCall);
    }

    private final String squad;
    private final SuggestRepository repository;
    private final Turns turns;
    private final Model model;
    private final Launcher launcher;
    private final Supplier<SuggestRelation> relation;
    private final LongSupplier clock;
    private final BooleanSupplier updateStopped;
    private Consumer<Consumer<SuggestPromptKeeper>> self = action -> {
        throw new IllegalStateException("the keeper was not bound to its actor");
    };

    private SuggestFrame frame;
    private boolean restored;
    private boolean calling;
    private int callEpoch;
    // One update: from the first call until the frame has caught up, a call failed, or a reply held nothing usable.
    // It spans the gaps between calls of a catch-up, so the screen can show one steady run.
    private boolean running;
    // The running update was asked for by the person: it ignores the stop, and its calls are made for a waiting person.
    private boolean byPerson;
    private long runStartedAt;
    private int runFromTurn;

    /**
     * @param squad      the conversation's name, which keys its rows
     * @param repository where frames are kept
     * @param turns      where the finished turns are read
     * @param model      the local LLM
     * @param launcher   how the LLM call is kept off the message loop
     * @param relation   the conversation's place in the organization, read live each time it is used, never stored
     * @param clock      the time in milliseconds since the epoch
     */
    public SuggestPromptKeeper(String squad, SuggestRepository repository, Turns turns, Model model, Launcher launcher,
                               Supplier<SuggestRelation> relation, LongSupplier clock) {
        this(squad, repository, turns, model, launcher, relation, clock, () -> false);
    }

    /**
     * @param updateStopped whether this conversation's work-frame update is stopped, read live each time it matters: while
     *                      it is, no call starts, and the result of a call that was out is dropped
     */
    public SuggestPromptKeeper(String squad, SuggestRepository repository, Turns turns, Model model, Launcher launcher,
                               Supplier<SuggestRelation> relation, LongSupplier clock, BooleanSupplier updateStopped) {
        this.updateStopped = updateStopped;
        this.squad = squad;
        this.repository = repository;
        this.turns = turns;
        this.model = model;
        this.launcher = launcher;
        this.relation = relation;
        this.clock = clock;
    }

    /**
     * Gives the keeper the way to send itself a message: {@code tell} of its own actor.
     *
     * @param self sends an action to this keeper's own message queue
     */
    public void bind(Consumer<Consumer<SuggestPromptKeeper>> self) {
        this.self = self;
    }

    /** Puts back the newest generation of this conversation's frame, as it was saved; for a conversation brought back. */
    public void restore() {
        restored = true;
        try {
            frame = repository.loadCurrent(squad).orElseGet(() -> SuggestFrame.empty(squad, Math.max(1, repository.maxEpoch(squad))));
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, squad + ": the work frame could not be loaded", e);
        }
    }

    /**
     * Starts a generation for a conversation that was not brought back from its log, that is, a new one. A recreated
     * conversation with the name of a deleted one gets the epoch after the old rows. Does nothing after {@link #restore}.
     */
    public void startIfNew() {
        if (!restored) startNewFrame();
    }

    /**
     * Starts the next generation: the epoch goes up, the frame is empty, and the old rows stay. Called at {@code /clear},
     * when the conversation's turn numbers start again at 1. An answer of the LLM still being awaited belongs to the
     * generation before and is dropped when it arrives.
     */
    public void startNewFrame() {
        try {
            endRun();
            frame = SuggestFrame.empty(squad, repository.maxEpoch(squad) + 1);
            repository.save(frame);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, squad + ": a new work frame could not be started", e);
        }
    }

    /**
     * One update. Does nothing while a call is out, or when every finished turn has been read. Only finished turns are
     * read: a turn that is running is left for later.
     */
    public void bringUpToDate() {
        if (calling) return;
        if (stopped() && !byPerson) {
            endRun();
            return;
        }
        try {
            if (frame == null) restore();
            if (frame == null) {
                endRun();
                return;
            }
            int finished = turns.finishedTurn();
            if (finished <= frame.digestedTurn()) {
                endRun();
                return;
            }
            List<SuggestPatchPrompt.Message> messages = turns.read(frame.digestedTurn(), finished);
            SuggestPatchPrompt.Built built = SuggestPatchPrompt.build(frame, messages, finished, relationNow());
            if (!built.needsModel()) {
                // Only cancelled or failed turns, or turns without a reply: nothing to learn, so only the mark moves.
                advanceTo(built.digestedUpTo());
                return;
            }
            if (!running) {
                running = true;
                runStartedAt = clock.getAsLong();
                runFromTurn = frame.digestedTurn();
            }
            calling = true;
            callEpoch = frame.epoch();
            boolean forPerson = byPerson;
            launcher.launch(() -> call(built, callEpoch, forPerson));
        } catch (RuntimeException e) {
            endRun();
            LOG.log(Level.WARNING, squad + ": the work frame could not be brought up to date", e);
        }
    }

    /** What an {@link #analyzeNow} request found; {@code turns} is the number of finished turns still to be read. */
    public record Analysis(Kind kind, int turns) {
        public enum Kind { STARTED, ALREADY_RUNNING, NOTHING_NEW }
    }

    /**
     * The person pressed {@code Analyze conversation}: one update without waiting for the interval, under the same
     * rules as the interval's (nothing while a call is out, nothing when no turn has finished since
     * {@code digested_turn}). A frame with no topic row at all (a dropped topic counts as one) is read again from the
     * first turn. It answers at once and does not wait for the LLM.
     */
    public Analysis analyzeNow() {
        if (calling) return new Analysis(Analysis.Kind.ALREADY_RUNNING, 0);
        try {
            if (frame == null) restore();
            if (frame == null) return new Analysis(Analysis.Kind.NOTHING_NEW, 0);
            int finished = turns.finishedTurn();
            if (frame.topics().isEmpty() && frame.digestedTurn() > 0 && finished > 0) {
                // A frame that learned nothing is read again from the first turn. Only the button does this: the interval's
                // update and a catch-up go on from the mark. The mark is saved with the first reply.
                frame = new SuggestFrame(frame.squad(), frame.epoch(), frame.overview(), 0, frame.revision(),
                        frame.updatedAt(), frame.topics());
            }
            int unread = finished - frame.digestedTurn();
            if (unread <= 0) return new Analysis(Analysis.Kind.NOTHING_NEW, 0);
            byPerson = true;   // the button works while the automatic update is stopped; the run ends when the frame has caught up
            bringUpToDate();
            return new Analysis(Analysis.Kind.STARTED, unread);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, squad + ": the update asked for could not be started", e);
            return new Analysis(Analysis.Kind.NOTHING_NEW, 0);
        }
    }

    /** Runs on the launcher's thread: waits for the LLM, and hands the result back as a message. */
    private void call(SuggestPatchPrompt.Built built, int epoch, boolean forPerson) {
        String reply;
        try {
            reply = forPerson ? model.completeForPerson(built.prompt()) : model.complete(built.prompt());
        } catch (Exception e) {
            self.accept(k -> k.onFailure(e));
            return;
        }
        self.accept(k -> k.onReply(built, epoch, reply));
    }

    /** The LLM answered. Applies the patch, moves {@code digested_turn}, saves, and goes on if turns remain. */
    public void onReply(SuggestPatchPrompt.Built built, int epoch, String reply) {
        calling = false;
        if (stopped() && !byPerson) {   // the update was stopped while the call was out: its result is dropped, the turns stay unread
            endRun();
            return;
        }
        if (frame == null || frame.epoch() != epoch) {   // a /clear came in between: the answer is for the old frame
            endRun();
            return;
        }
        try {
            SuggestPatchPrompt.Parsed parsed = SuggestPatchPrompt.parse(reply);
            Optional<SuggestPatch> patch = parsed.patch();
            if (patch.isEmpty()) {
                // Nothing readable: the turns stay unread, and the next interval asks again.
                LOG.warning(squad + ": the LLM's reply held no patch: " + parsed.reason());
                endRun();
                return;
            }
            SuggestFrame.Applied applied = frame.apply(patch.get(), built.digestedUpTo(), clock.getAsLong());
            for (SuggestFrame.Rejected r : applied.rejected()) {
                LOG.warning(squad + ": patch element left out: " + r.element() + ": " + r.reason());
            }
            for (SuggestFrame.Rejected r : parsed.dropped()) {
                LOG.warning(squad + ": patch element unreadable: " + r.element() + ": " + r.reason());
            }
            SuggestFrame f = applied.frame();
            frame = new SuggestFrame(f.squad(), f.epoch(), f.overview(), built.digestedUpTo(), f.revision(),
                    f.updatedAt(), f.topics());
            repository.save(frame);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, squad + ": the patch could not be applied", e);
            endRun();
            return;
        }
        continueIfBehind();
    }

    /** The LLM call failed or timed out. {@code digested_turn} does not move, and nothing is read until the next interval. */
    public void onFailure(Exception cause) {
        calling = false;
        endRun();
        LOG.log(Level.WARNING, squad + ": the LLM call for the work frame failed", cause);
    }

    /** Moves {@code digested_turn} without a patch, saves, and goes on if turns remain. */
    private void advanceTo(int turn) {
        if (turn <= frame.digestedTurn()) return;
        frame = new SuggestFrame(frame.squad(), frame.epoch(), frame.overview(), turn, frame.revision(),
                frame.updatedAt(), frame.topics());
        repository.save(frame);
        continueIfBehind();
    }

    /** Catch-up: while finished turns are still unread, update again at once instead of waiting for the interval. */
    private void continueIfBehind() {
        if (turns.finishedTurn() > frame.digestedTurn()) self.accept(SuggestPromptKeeper::bringUpToDate);
        else endRun();
    }

    /**
     * Where the update in hand stands, for the screen.
     *
     * @param calling   whether an LLM call is out
     * @param running   whether an update is under way: from its first call until the frame has caught up or it ended
     *                  without a result; it stays true between the calls of a catch-up
     * @param startedAt when the update began, in milliseconds since the epoch; 0 when none is running
     * @param fromTurn  {@code digested_turn} when the update began; 0 when none is running
     */
    public record Progress(boolean calling, boolean running, long startedAt, int fromTurn) {
        public static final Progress IDLE = new Progress(false, false, 0, 0);
    }

    /** @return the state of the update, whatever started it: the interval, the button, or a catch-up */
    public Progress progress() {
        return running ? new Progress(calling, true, runStartedAt, runFromTurn) : new Progress(calling, false, 0, 0);
    }

    /** Ends the update in hand, whoever asked for it. */
    private void endRun() {
        running = false;
        byPerson = false;
    }

    /** @return whether this conversation's update is stopped; a source that cannot be read counts as not stopped */
    private boolean stopped() {
        try {
            return updateStopped.getAsBoolean();
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, squad + ": whether the update is stopped could not be read", e);
            return false;
        }
    }

    private SuggestRelation relationNow() {
        SuggestRelation r = relation.get();
        return r == null ? SuggestRelation.NONE : r;
    }

    /** @return the frame in hand, or {@code null} before one was loaded or started; for tests */
    public SuggestFrame frame() {
        return frame;
    }

    /** @return whether an LLM call is out; for tests */
    public boolean calling() {
        return calling;
    }
}
