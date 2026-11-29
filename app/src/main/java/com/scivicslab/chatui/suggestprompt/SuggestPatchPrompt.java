package com.scivicslab.chatui.suggestprompt;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The text asked of the local LLM to get a {@link SuggestPatch}, and the reading of its answer. Plain steps that touch
 * neither a model nor a database. The work frame and the closed vocabularies are the code's; the LLM only proposes
 * changes, and {@link SuggestFrame#apply} decides what is taken.
 */
public final class SuggestPatchPrompt {

    /** One new message is cut to this many characters. */
    public static final int MAX_MESSAGE_CHARS = 3000;

    /** All the new messages of one request together are at most this many characters, oldest first. */
    public static final int MAX_INPUT_CHARS = 12000;

    private static final ObjectMapper JSON = new ObjectMapper();

    private SuggestPatchPrompt() {
    }

    /**
     * One message of a finished turn.
     *
     * @param turn       the turn the message belongs to, counted from 1 in the current I/O log session
     * @param fromPerson {@code true} for what the person wrote, {@code false} for the assistant's answer
     * @param text       the message
     */
    public record Message(int turn, boolean fromPerson, String text) {
    }

    /**
     * A request to the LLM.
     *
     * @param prompt       the text to send; empty when there is nothing new to read, so no call is needed
     * @param digestedUpTo the turn the frame's {@code digested_turn} may advance to once the patch is applied
     */
    public record Built(String prompt, int digestedUpTo) {
        /** @return whether the LLM has to be called */
        public boolean needsModel() {
            return !prompt.isEmpty();
        }
    }

    /**
     * The answer, read.
     *
     * @param patch   the patch; empty when the answer holds no readable JSON object
     * @param reason  why there is no patch; empty when there is one
     * @param dropped the elements of the answer that could not even be read into a patch, and why
     */
    public record Parsed(Optional<SuggestPatch> patch, String reason, List<SuggestFrame.Rejected> dropped) {
        public Parsed {
            dropped = List.copyOf(dropped);
        }
    }

    /**
     * Builds the request. Messages of turns that are not after {@code frame.digestedTurn()} or are after
     * {@code finishedTurn} are not read. Messages are taken oldest first, each cut to {@link #MAX_MESSAGE_CHARS}, until
     * {@link #MAX_INPUT_CHARS} is full. A turn is taken whole or not at all, so {@code digestedUpTo} is the last turn
     * taken whole; but the first turn is always taken, cut at the limit, so that every request moves forward.
     *
     * @param frame        the current work frame
     * @param newMessages  messages of finished turns, oldest first
     * @param finishedTurn the number of the last finished turn
     */
    public static Built build(SuggestFrame frame, List<Message> newMessages, int finishedTurn, SuggestRelation relation) {
        List<Message> readable = new ArrayList<>();
        for (Message m : newMessages) {
            if (m.turn() > frame.digestedTurn() && m.turn() <= finishedTurn && m.text() != null
                    && !m.text().isBlank()) {
                readable.add(m);
            }
        }
        if (readable.isEmpty()) return new Built("", Math.max(frame.digestedTurn(), finishedTurn));

        // Group by turn; a turn is taken whole or not at all, except the first, which is cut at the limit.
        StringBuilder body = new StringBuilder();
        int lastWhole = -1;
        int i = 0;
        boolean allTaken = true;
        while (i < readable.size()) {
            int turn = readable.get(i).turn();
            StringBuilder part = new StringBuilder("[turn " + turn + "]\n");
            while (i < readable.size() && readable.get(i).turn() == turn) {
                Message m = readable.get(i++);
                part.append(m.fromPerson() ? "PERSON: " : "ASSISTANT: ").append(clip(m.text())).append("\n\n");
            }
            if (body.length() + part.length() <= MAX_INPUT_CHARS) {
                body.append(part);
                lastWhole = turn;
            } else {
                if (lastWhole < 0) {
                    body.append(part, 0, MAX_INPUT_CHARS);
                    lastWhole = turn;
                }
                allTaken = false;
                break;
            }
        }
        return new Built(instructions(frame, relation) + body, allTaken ? Math.max(finishedTurn, lastWhole) : lastWhole);
    }

    /**
     * The number the next new topic of {@code frame} is given by {@link SuggestFrame#apply}: one more than the largest
     * {@code topic_id}, dropped topics included. The steps and terms of a new topic in the same patch point to it by this
     * number, so the request tells it instead of leaving the model to guess.
     */
    static int nextTopicId(SuggestFrame frame) {
        return frame.topics().stream().mapToInt(SuggestFrame.Topic::topicId).max().orElse(0) + 1;
    }

    /** The example of a new topic: no {@code topic_id} on the topic, no {@code seq} on its step. */
    private static String newTopicExample(int next) {
        return "{\"overview\": \"The whole conversation in 1-2 sentences.\",\n"
                + " \"topics\": [{\"title\": \"...\", \"summary\": \"...\", \"work_type\": \"implement\", \"status\": \"open\"}],\n"
                + " \"steps\": [{\"topic_id\": " + next + ", \"title\": \"...\", \"progress\": \"in-progress\", \"note\": \"...\"}],\n"
                + " \"terms\": [{\"topic_id\": " + next + ", \"term\": \"...\"}]}";
    }

    /**
     * The example of a change to a topic that is already in the frame, with the numbers of the first topic and its first
     * step; empty for a frame with no topic, which has nothing to update.
     */
    private static String updateExample(SuggestFrame frame) {
        return updateExample(frame, nextTopicId(frame));
    }

    private static String updateExample(SuggestFrame frame, int next) {
        if (frame.topics().isEmpty()) return "";
        SuggestFrame.Topic t = frame.topics().get(0);
        StringBuilder steps = new StringBuilder();
        if (!t.steps().isEmpty()) {
            steps.append("{\"topic_id\": ").append(t.topicId()).append(", \"seq\": ").append(t.steps().get(0).seq())
                    .append(", \"progress\": \"done\"},\n         ");
        }
        steps.append("{\"topic_id\": ").append(t.topicId())
                .append(", \"title\": \"...\", \"progress\": \"not-started\"}");
        return "{\"topics\": [{\"topic_id\": " + t.topicId() + ", \"summary\": \"...\", \"status\": \"done\"},\n"
                + "            {\"title\": \"...\", \"work_type\": \"verify\", \"status\": \"open\"}],\n"
                + " \"steps\": [" + steps + ",\n"
                + "         {\"topic_id\": " + next + ", \"title\": \"...\", \"progress\": \"not-started\"}],\n"
                + " \"terms\": [{\"topic_id\": " + t.topicId() + ", \"term\": \"...\"}]}";
    }

    /**
     * The numbers the code gives next, told to the model so that it never has to guess them. {@link SuggestFrame#apply}
     * accepts a new topic or step with exactly these numbers, or with none, and nothing else.
     */
    static String announcedNumbers(SuggestFrame frame) {
        int next = nextTopicId(frame);
        StringBuilder b = new StringBuilder("- The numbers the code gives next. New topics get topic_id " + next + ", "
                + (next + 1) + ", " + (next + 2) + " and so on, in the order you write them. The next new step of a "
                + "topic gets the seq shown here:");
        if (frame.topics().isEmpty()) {
            b.append(" (no topic yet; the first step of a new topic is seq 1).");
        } else {
            for (SuggestFrame.Topic t : frame.topics()) {
                b.append(" topic ").append(t.topicId()).append(" -> ").append(SuggestFrame.nextSeq(t.steps())).append(';');
            }
            b.append(" a new topic starts at seq 1.");
        }
        b.append(" Leaving the number out is always right; any other number is thrown away.\n");
        return b.toString();
    }

    private static String instructions(SuggestFrame frame, SuggestRelation relation) {
        int next = nextTopicId(frame);
        String update = updateExample(frame);
        return "You keep a work frame of a conversation between a person and an AI assistant: the topics being worked on, "
                + "their steps and the terms that came up. Below are the current work frame as JSON and the new messages. "
                + "Reply with the changes the new messages make to the frame.\n\n"
                + "Reply with ONLY a JSON object, no preamble and no code fence. Every key is optional.\n\n"
                + "Example 1, a NEW topic. The topic has no topic_id and its step has no seq, because the code numbers them. "
                + "The next new topic gets the number " + next + " in this frame, so its steps and terms point to it with "
                + "\"topic_id\": " + next + " (a second new topic gets " + (next + 1) + ", and so on, in the order you write them):\n"
                + newTopicExample(next) + "\n\n"
                + (update.isEmpty() ? ""
                        : "Example 2, changes to a topic that is ALREADY in the current work frame (use the topic_id and seq "
                                + "that the frame shows), together with a NEW topic (the second element of \"topics\", which has no "
                                + "topic_id; the last step points to it by the number " + next + "):\n" + update + "\n\n")
                + "Rules:\n"
                + "- Write topic_id on a topic ONLY to update a topic that is in the current work frame. Never write topic_id "
                + "on a new topic. Write seq on a step ONLY to update a step that is in the current work frame. Never write "
                + "seq on a new step. A step or a term always carries the topic_id of the topic it belongs to.\n"
                + announcedNumbers(frame)
                + "- A topic without topic_id is new and needs title and work_type. A topic with a topic_id of the frame "
                + "is updated; write only the fields that change.\n"
                + "- A step with the seq of an existing step updates it. A step without seq is added at the end and needs a title.\n"
                + "- overview is the whole conversation in 1-2 sentences, not a summary of the new messages. Rewrite it with "
                + "the new information, starting from the current overview. If the new messages do not change the whole "
                + "picture, leave overview out.\n"
                + "- A topic is a major subject of the conversation, not one request. Before you create a topic, check whether "
                + "the new request continues the subject of a topic already in the frame. If it does (a follow-up, a fix, a "
                + "question about the same work), do not create a new topic; update that topic and add a step to it.\n"
                + "- A topic title says WHICH SOFTWARE and WHICH FEATURE the work is about, so that a reader who was not in the "
                + "conversation knows what it is. Good titles: \"fcitx5-slm-ime のモデル作成と評価\", "
                + "\"quarkus-chat-ui の suggest prompt 作成\". BAD title: \"job 6261753 の結果確認\" (a job number says nothing "
                + "about the work). Keep private nicknames, job numbers, request numbers and step numbers out of titles; "
                + "the same rule applies to overview.\n"
                + "- A step is one action of the work, named by a verb phrase a reader outside the conversation can follow "
                + "(for example \"Train the model on the new corpus\"). There is no number in a step title. List the steps "
                + "in the order the work proceeds; steps that are planned but not begun are \"not-started\".\n"
                + "- Write only what changed. Anything you leave out stays as it is. If nothing changed, reply {}.\n"
                + "- Nothing is deleted. To drop a topic, set its status to \"dropped\".\n"
                + "- work_type is one of: investigate, design, implement, verify, operate, write.\n"
                + "- status is one of: open, done, dropped.\n"
                + "- progress is one of: not-started, in-progress, blocked, done.\n"
                + "- Do not write has_superior, has_subordinates, delegate_squad or turn numbers; they are not yours to set.\n"
                + "- Terms are words a reader may need explained; add only what came up in the new messages.\n"
                + "- Limits (anything longer is thrown away, not cut): overview " + SuggestFrame.MAX_OVERVIEW
                + " characters; title " + SuggestFrame.MAX_TITLE + "; summary " + SuggestFrame.MAX_SUMMARY
                + "; note " + SuggestFrame.MAX_NOTE + "; term " + SuggestFrame.MAX_TERM + "; at most "
                + SuggestFrame.MAX_OPEN_TOPICS + " open topics, " + SuggestFrame.MAX_STEPS_PER_TOPIC
                + " steps and " + SuggestFrame.MAX_TERMS_PER_TOPIC + " terms per topic.\n"
                + "- Write in the language the person has been using.\n\n"
                + "Current work frame:\n" + SuggestDigest.of(frame, relation) + "\n\n"
                + "New messages:\n";
    }

    private static String clip(String text) {
        String t = text.strip();
        return t.length() <= MAX_MESSAGE_CHARS ? t : t.substring(0, MAX_MESSAGE_CHARS) + "…";
    }

    /**
     * Reads the LLM's answer, tolerating a code fence or sentences around the object. A field of the wrong type drops
     * its element, which is reported; nothing is repaired. Whether the values are in the vocabularies and limits is
     * {@link SuggestFrame#apply}'s to decide.
     */
    public static Parsed parse(String reply) {
        if (reply == null || reply.isBlank()) return new Parsed(Optional.empty(), "the answer is empty", List.of());
        JsonNode obj = firstObject(reply);
        if (obj == null) return new Parsed(Optional.empty(), "the answer holds no JSON object", List.of());

        List<SuggestFrame.Rejected> dropped = new ArrayList<>();
        String overview = null;
        JsonNode ov = obj.get("overview");
        if (ov != null && !ov.isNull()) {
            if (ov.isTextual()) overview = ov.asText();
            else dropped.add(new SuggestFrame.Rejected("overview", "not a string"));
        }
        List<SuggestPatch.TopicPatch> topics = new ArrayList<>();
        for (Element e : elements(obj, "topics", dropped)) {
            try {
                requireObject(e);
                topics.add(new SuggestPatch.TopicPatch(intOf(e.node, "topic_id"), textOf(e.node, "title"),
                        textOf(e.node, "summary"), textOf(e.node, "work_type"), textOf(e.node, "status")));
            } catch (IllegalArgumentException x) {
                dropped.add(new SuggestFrame.Rejected(e.name, x.getMessage()));
            }
        }
        List<SuggestPatch.StepPatch> steps = new ArrayList<>();
        for (Element e : elements(obj, "steps", dropped)) {
            try {
                requireObject(e);
                steps.add(new SuggestPatch.StepPatch(intOf(e.node, "topic_id"), intOf(e.node, "seq"),
                        textOf(e.node, "title"), textOf(e.node, "progress"), textOf(e.node, "note")));
            } catch (IllegalArgumentException x) {
                dropped.add(new SuggestFrame.Rejected(e.name, x.getMessage()));
            }
        }
        List<SuggestPatch.TermPatch> terms = new ArrayList<>();
        for (Element e : elements(obj, "terms", dropped)) {
            try {
                requireObject(e);
                terms.add(new SuggestPatch.TermPatch(intOf(e.node, "topic_id"), textOf(e.node, "term")));
            } catch (IllegalArgumentException x) {
                dropped.add(new SuggestFrame.Rejected(e.name, x.getMessage()));
            }
        }
        return new Parsed(Optional.of(new SuggestPatch(overview, topics, steps, terms)), "", dropped);
    }

    private record Element(String name, JsonNode node) {
    }

    private static List<Element> elements(JsonNode obj, String key, List<SuggestFrame.Rejected> dropped) {
        JsonNode array = obj.get(key);
        if (array == null || array.isNull()) return List.of();
        if (!array.isArray()) {
            dropped.add(new SuggestFrame.Rejected(key, "not an array"));
            return List.of();
        }
        List<Element> out = new ArrayList<>();
        for (int i = 0; i < array.size(); i++) {
            out.add(new Element(key + "[" + i + "]", array.get(i)));
        }
        return out;
    }

    private static void requireObject(Element e) {
        if (!e.node.isObject()) throw new IllegalArgumentException("not an object");
    }

    private static Integer intOf(JsonNode e, String key) {
        JsonNode v = e.get(key);
        if (v == null || v.isNull()) return null;
        if (!v.isIntegralNumber() || !v.canConvertToInt()) throw new IllegalArgumentException(key + " is not an integer");
        return v.intValue();
    }

    private static String textOf(JsonNode e, String key) {
        JsonNode v = e.get(key);
        if (v == null || v.isNull()) return null;
        if (!v.isTextual()) throw new IllegalArgumentException(key + " is not a string");
        return v.asText();
    }

    /** @return the first JSON object that can be read from the reply, trying each opening brace in turn */
    private static JsonNode firstObject(String reply) {
        int from = reply.indexOf('{');
        while (from >= 0) {
            try (JsonParser p = JSON.getFactory().createParser(reply.substring(from))) {
                JsonNode n = JSON.readTree(p);
                if (n != null && n.isObject()) return n;
            } catch (Exception ignored) {
                // not an object here; try the next brace
            }
            from = reply.indexOf('{', from + 1);
        }
        return null;
    }
}
