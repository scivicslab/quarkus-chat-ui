package com.scivicslab.chatui.narration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.scivicslab.chatui.core.iolog.IoLogView;

/** What a running turn's steps become when a Local LLM is asked to say what the turn is doing. */
@Tag("TurnNarration_261221_oo01")
@DisplayName("回答中のターンの説明の材料と指示文")
class TurnNarrationPromptTest {

    private static final long NOW = 1_800_000_000_000L;

    private static IoLogView.TraceStep llm(int step, String thought, String toolCalls) {
        return new IoLogView.TraceStep(step, "turn7/step" + step + "/llm", "llm", thought, toolCalls, "",
                "", "", "", 0, -1, -1, toolCalls.isBlank());
    }

    private static IoLogView.TraceStep tool(int step, String name, String input, String observation) {
        return new IoLogView.TraceStep(1000 + step, "turn7/step" + step + "/tool", "tool", "", "", "",
                name, input, observation, observation.length(), -1, -1, false);
    }

    private static IoLogView.TraceTurn turn(List<IoLogView.TraceStep> steps) {
        return new IoLogView.TraceTurn(7, "List every place translator() is called", steps);
    }

    @Test
    @DisplayName("ステップが 12 を超えると、最後の 12 だけが材料に入る")
    void onlyTheLastTwelveStepsAreRead() {
        List<IoLogView.TraceStep> steps = new ArrayList<>();
        for (int i = 1; i <= 20; i++) steps.add(tool(i, "read", "{\"path\":\"F" + i + ".java\"}", "body " + i));
        TurnNarrationPrompt.Material m = TurnNarrationPrompt.material(turn(steps), null, NOW);

        assertFalse(m.text().contains("F8.java"), m.text());
        assertTrue(m.text().contains("F9.java"), m.text());
        assertTrue(m.text().contains("F20.java"), m.text());
        assertEquals(20, m.toolCalls());
        assertEquals(7, m.turn());
        assertTrue(m.text().contains("20 tool calls"), m.text());
    }

    @Test
    @DisplayName("考え・引数・結果は、それぞれの字数で切られる")
    void longFieldsAreClipped() {
        String longThought = "t".repeat(1000);
        String longInput = "{\"q\":\"" + "i".repeat(1000) + "\"}";
        String longObs = "o".repeat(1000);
        TurnNarrationPrompt.Material m = TurnNarrationPrompt.material(turn(List.of(
                llm(1, longThought, "  grep " + longInput + "\n"),
                tool(1, "grep", longInput, longObs))), null, NOW);

        assertTrue(m.text().contains("t".repeat(TurnNarrationPrompt.THOUGHT_CHARS)), m.text());
        assertFalse(m.text().contains("t".repeat(TurnNarrationPrompt.THOUGHT_CHARS + 1)), m.text());
        assertFalse(m.text().contains("i".repeat(TurnNarrationPrompt.ARGUMENT_CHARS + 1)), m.text());
        assertTrue(m.text().contains("o".repeat(TurnNarrationPrompt.RESULT_CHARS)), m.text());
        assertFalse(m.text().contains("o".repeat(TurnNarrationPrompt.RESULT_CHARS + 1)), m.text());
    }

    @Test
    @DisplayName("人の発言、ツールの名前、呼んだ理由、回答中の分数が材料に入る")
    void promptToolNamesReasonsAndElapsedTimeAreRead() {
        TurnNarrationPrompt.Material m = TurnNarrationPrompt.material(turn(List.of(
                llm(1, "", "  grep {\"pattern\":\"translator()\",\"reason\":\"find the callers\"}\n"),
                tool(1, "grep", "{\"pattern\":\"translator()\"}", "ChatUiActorSystem.java:1047"))),
                NOW - 12 * 60_000L, NOW);

        assertTrue(m.text().contains("List every place translator() is called"), m.text());
        assertTrue(m.text().contains("grep"), m.text());
        assertTrue(m.text().contains("find the callers"), m.text());
        assertTrue(m.text().contains("ChatUiActorSystem.java:1047"), m.text());
        assertTrue(m.text().contains("running for 12 minutes"), m.text());
        assertEquals(1, m.modelSteps());
        assertEquals(1, m.toolCalls());
    }

    @Test
    @DisplayName("最後のモデルの呼び出しのうち、結果がまだ無い物は実行中と書かれる")
    void callsWithoutAResultYetAreMarkedRunning() {
        TurnNarrationPrompt.Material m = TurnNarrationPrompt.material(turn(List.of(
                llm(3, "", "  read {\"path\":\"A.java\"}\n  bash {\"command\":\"mvn test\"}\n"),
                tool(3, "read", "{\"path\":\"A.java\"}", "class A {}"))),
                NOW - 60_000L, NOW);

        assertTrue(m.text().contains("Still running: bash {\"command\":\"mvn test\"}"), m.text());
        assertFalse(m.text().contains("Still running: read"), m.text());
    }

    @Test
    @DisplayName("ターンが終わっていれば、実行中の呼び出しは書かない")
    void aFinishedTurnHasNoRunningCall() {
        TurnNarrationPrompt.Material m = TurnNarrationPrompt.material(turn(List.of(
                llm(3, "", "  bash {\"command\":\"mvn test\"}\n"))), null, NOW);

        assertFalse(m.text().contains("Still running"), m.text());
        assertTrue(m.text().contains("has ended"), m.text());
    }

    @Test
    @DisplayName("ステップが無ければ材料を作らない")
    void noStepsGivesNoMaterial() {
        assertNull(TurnNarrationPrompt.material(turn(List.of()), null, NOW));
        assertNull(TurnNarrationPrompt.material(null, null, NOW));
    }

    @Test
    @DisplayName("指示文は日本語の答えを求め、材料がそのまま最後に付く")
    void promptAsksForJapaneseAndEndsWithTheMaterial() {
        String material = "The person asked (turn 7):\nX";
        String prompt = TurnNarrationPrompt.of(material, "Japanese");
        assertTrue(prompt.contains("in Japanese"), prompt);
        assertTrue(prompt.endsWith("\n\n" + material), prompt);
    }

    @Test
    @DisplayName("指示文は、ターンが終わっていれば最初の文で終わったことを書かせ、作業中とは書かせない")
    void anEndedTurnIsSaidToHaveEndedFirst() {
        String prompt = TurnNarrationPrompt.of("The person asked (turn 7):\nX\nThe turn has ended.", "Japanese");
        assertTrue(prompt.contains("If the turn has ended, your first sentence says that the turn has ended."), prompt);
        assertTrue(prompt.contains("Do not write that it is still working."), prompt);
        assertTrue(prompt.contains("If the turn is still running, explain what the agent is doing right now:"), prompt);
        assertTrue(prompt.startsWith("Below is the record of an AI agent's current turn"), prompt);
    }

    @Test
    @Tag("NarrationLanguage_261221_oo01")
    @DisplayName("指示文は、選んだ言語で答えるよう求める")
    void promptAsksForTheChosenLanguage() {
        String prompt = TurnNarrationPrompt.of("The person asked (turn 7):\nX", "English");
        assertTrue(prompt.contains("Answer the person in English."), prompt);
        assertFalse(prompt.contains("Japanese"), prompt);
        assertTrue(prompt.startsWith("Below is the record of an AI agent's current turn"), prompt);
    }
}
