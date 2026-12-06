package com.scivicslab.chatui.suggestprompt;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What the screen reads of a work frame ({@code GET .../suggest-frame}): the topic, step and term lists, and when the
 * frame was last brought up to date. Plain steps; no DB and no LLM.
 */
public final class SuggestFrameView {

    private SuggestFrameView() {
    }

    /**
     * @param frame        the conversation's current work frame
     * @param finishedTurn the number of the last finished turn of the conversation
     * @return a JSON-ready map. {@code available} is whether the big-picture entry has anything to show (the frame has
     *         an open topic); {@code newTurns} is how many turns have finished since {@code digestedTurn}.
     */
    public static Map<String, Object> of(SuggestFrame frame, int finishedTurn) {
        return of(frame, finishedTurn, SuggestPromptKeeper.Progress.IDLE, SuggestRelation.NONE);
    }

    /**
     * As {@link #of(SuggestFrame, int)}, with {@code analysis}: the update under way. {@code readTurns} is how many of
     * the turns the update set out to read are read, and {@code totalTurns} how many it has to read now (turns that
     * finished during the update count); both are 0 when no update is running.
     */
    public static Map<String, Object> of(SuggestFrame frame, int finishedTurn, SuggestPromptKeeper.Progress progress,
                                         SuggestRelation relation) {
        StagedSuggestions.TopicStage stage = StagedSuggestions.topicStage(frame);
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("available", !stage.choices().isEmpty());
        root.put("hasSuperior", relation.hasSuperior());
        root.put("hasSubordinates", relation.hasSubordinates());
        root.put("epoch", frame.epoch());
        root.put("overview", frame.overview());
        root.put("revision", frame.revision());
        root.put("updatedAt", frame.updatedAt());
        root.put("digestedTurn", frame.digestedTurn());
        root.put("finishedTurn", finishedTurn);
        root.put("newTurns", Math.max(0, finishedTurn - frame.digestedTurn()));
        Map<String, Object> analysis = new LinkedHashMap<>();
        analysis.put("calling", progress.calling());
        analysis.put("running", progress.running());
        analysis.put("startedAt", progress.startedAt());
        analysis.put("fromTurn", progress.fromTurn());
        analysis.put("readTurns", progress.running() ? Math.max(0, frame.digestedTurn() - progress.fromTurn()) : 0);
        analysis.put("totalTurns", progress.running() ? Math.max(0, finishedTurn - progress.fromTurn()) : 0);
        root.put("analysis", analysis);
        List<Map<String, Object>> topics = new ArrayList<>();
        for (StagedSuggestions.TopicChoice t : stage.choices()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("topicId", t.topicId());
            m.put("title", t.title());
            m.put("workType", t.workType());
            m.put("delegateSquad", t.delegateSquad());
            StagedSuggestions.StepStage steps = StagedSuggestions.stepStage(frame, t.topicId());
            List<Map<String, Object>> stepList = new ArrayList<>();
            for (StagedSuggestions.StepChoice s : steps.choices()) {
                Map<String, Object> sm = new LinkedHashMap<>();
                sm.put("seq", s.seq());
                sm.put("title", s.title());
                sm.put("progress", s.progress());
                stepList.add(sm);
            }
            m.put("skipSteps", steps.skip());
            m.put("steps", stepList);
            m.put("terms", frame.topics().stream().filter(x -> x.topicId() == t.topicId()).findFirst()
                    .map(x -> x.terms().stream().map(SuggestFrame.Term::term).toList()).orElse(List.of()));
            topics.add(m);
        }
        root.put("skipTopics", stage.skip());
        root.put("topics", topics);
        root.put("sessionTopics", sessionTopics(frame, relation));
        return root;
    }

    /**
     * Every topic of the session for the topics screen: open ones first, then done ones, each newest first (by
     * {@code lastTurn}, then by {@code topicId}, both descending). Dropped topics are left out. Each topic carries all of
     * its steps in {@code seq} order. {@code delegateSquad} is set only when the conversation has subordinates.
     */
    private static List<Map<String, Object>> sessionTopics(SuggestFrame frame, SuggestRelation relation) {
        java.util.Comparator<SuggestFrame.Topic> newestFirst = java.util.Comparator
                .comparingInt(SuggestFrame.Topic::lastTurn).thenComparingInt(SuggestFrame.Topic::topicId).reversed();
        List<SuggestFrame.Topic> shown = new ArrayList<>();
        for (String status : List.of("open", "done")) {
            frame.topics().stream().filter(t -> t.status().equals(status)).sorted(newestFirst).forEach(shown::add);
        }
        List<Map<String, Object>> list = new ArrayList<>();
        for (SuggestFrame.Topic t : shown) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("topicId", t.topicId());
            m.put("title", t.title());
            m.put("summary", t.summary());
            m.put("workType", t.workType());
            m.put("status", t.status());
            m.put("delegateSquad", relation.hasSubordinates() ? t.delegateSquad() : null);
            m.put("lastTurn", t.lastTurn());
            m.put("stepsDone", (int) t.steps().stream().filter(s -> s.progress().equals("done")).count());
            m.put("stepsTotal", t.steps().size());
            List<Map<String, Object>> steps = new ArrayList<>();
            t.steps().stream().sorted(java.util.Comparator.comparingInt(SuggestFrame.Step::seq)).forEach(st -> {
                Map<String, Object> sm = new LinkedHashMap<>();
                sm.put("seq", st.seq());
                sm.put("title", st.title());
                sm.put("progress", st.progress());
                sm.put("note", st.note());
                steps.add(sm);
            });
            m.put("steps", steps);
            list.add(m);
        }
        return list;
    }
}
