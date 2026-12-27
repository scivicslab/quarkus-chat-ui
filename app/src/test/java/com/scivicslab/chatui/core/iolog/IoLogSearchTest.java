package com.scivicslab.chatui.core.iolog;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** How a search result names the turn it belongs to; the search itself is in {@link OwnConversationLogIT}. */
class IoLogSearchTest {

    @Test
    void theTurnOfALabelIsReadWholeRatherThanByItsFirstDigit() {
        assertEquals(10, IoLogSearch.turnOf("turn10/step1/llm"));
        assertEquals(1, IoLogSearch.turnOf("turn1/conversation"));
        assertEquals(-1, IoLogSearch.turnOf("turnip/step1"));
        assertEquals(-1, IoLogSearch.turnOf(null));
    }
}
