package com.scivicslab.chatui.core.actor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The System Log lines a turn writes for its tool calls and the model's text. */
@Tag("TurnStepsInSystemLog_261221_oo01")
@DisplayName("ターンのツールの呼び出しと結果とモデルの文の System Log の行")
class TurnLogLineTest {

    @Test
    @DisplayName("呼び出しの行は、名前と引数を 1 行で書く")
    void startLineHoldsNameAndArguments() {
        assertEquals("turn3/step5/tool start: read {\"path\":\"narration-e2e-1.txt\"}",
                TurnLogLine.toolStart("turn3/step5", "read", "{\"path\":\"narration-e2e-1.txt\"}"));
    }

    @Test
    @DisplayName("引数の改行は空白 1 つになり、200 文字で切って … を付ける")
    void longArgumentsAreOneLineAndCut() {
        String args = "{\"command\":\"grep\n  -rn x\"," + "a".repeat(300) + "}";
        String line = TurnLogLine.toolStart("turn1/step1", "Bash", args);
        String kept = line.substring("turn1/step1/tool start: Bash ".length());
        assertEquals(201, kept.length());
        assertEquals("{\"command\":\"grep -rn x\",", kept.substring(0, 24));
        assertEquals('…', kept.charAt(200));
    }

    @Test
    @DisplayName("結果の行は、名前と結果の先頭を書き、error: で始まる結果は WARNING になる")
    void resultLineAndItsLevel() {
        assertEquals("turn2/step1/tool result: read line one line two",
                TurnLogLine.toolResult("turn2/step1", "read", "line one\nline two\n"));
        assertEquals("WARNING", TurnLogLine.resultType("error: no such file"));
        assertEquals("INFO", TurnLogLine.resultType("line one"));
        assertEquals("INFO", TurnLogLine.resultType(null));
    }

    @Test
    @DisplayName("モデルの文の行は 300 文字で切り、空の文では行を作らない")
    void saidLine() {
        assertEquals("turn4/step2/llm said: 次に ChatUiActorSystem を 読みます",
                TurnLogLine.said("turn4/step2", "\n次に ChatUiActorSystem を\n読みます\n"));
        assertEquals(300 + 1, TurnLogLine.said("t/s", "b".repeat(400)).substring("t/s/llm said: ".length()).length());
        assertNull(TurnLogLine.said("t/s", "  \n "));
        assertNull(TurnLogLine.said("t/s", null));
    }
}
