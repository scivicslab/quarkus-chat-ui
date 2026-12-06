package com.scivicslab.chatui.suggestprompt;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** The rules the patch request states in words: topics, titles and steps (design 340, t1121, t1125, t1127). */
class SuggestPatchPromptRulesTest {

    private static String prompt() {
        SuggestFrame f = new SuggestFrame("project1/chat-01", 1, "An overview.", 0, 0, 0L, List.of());
        return SuggestPatchPrompt.build(f, List.of(new SuggestPatchPrompt.Message(1, true, "hello")), 1,
                SuggestRelation.NONE).prompt();
    }

    @Test
    void aTopicIsAMajorSubjectAndAFollowUpRequestIsNotANewTopic() {
        String p = prompt();
        assertTrue(p.contains("major subject"), "a topic is a major subject of the conversation");
        assertTrue(p.contains("continues the subject"), "check whether the request continues a topic's subject first");
        assertTrue(p.contains("do not create a new topic"), "a follow-up does not make a new topic");
    }

    @Test
    void aTitleSaysWhichSoftwareAndWhichFeatureAndGivesTwoGoodExamplesAndABadOne() {
        String p = prompt();
        assertTrue(p.contains("WHICH SOFTWARE and WHICH FEATURE"));
        assertTrue(p.contains("fcitx5-slm-ime のモデル作成と評価"));
        assertTrue(p.contains("quarkus-chat-ui の suggest prompt 作成"));
        assertTrue(p.contains("BAD title"), "a bad example is marked as bad");
        assertTrue(p.contains("job 6261753"), "the bad example is the one with a job number");
    }

    @Test
    void privateNamesAndNumbersAreKeptOutOfTitlesAndTheOverview() {
        String p = prompt();
        assertTrue(p.contains("private nicknames"));
        assertTrue(p.contains("job numbers"));
        assertTrue(p.contains("request numbers"));
        assertTrue(p.contains("step numbers"));
        assertTrue(p.contains("the same rule applies to overview"));
    }

    @Test
    void aStepIsOneActionNamedByAVerbPhraseAReaderOutsideTheConversationCanFollowInTheOrderOfTheWork() {
        String p = prompt();
        assertTrue(p.contains("A step is one action"));
        assertTrue(p.contains("verb phrase"));
        assertTrue(p.contains("a reader outside the conversation"));
        assertTrue(p.contains("no number in a step title"));
        assertTrue(p.contains("in the order the work proceeds"));
        assertTrue(p.contains("not-started"));
    }
}
