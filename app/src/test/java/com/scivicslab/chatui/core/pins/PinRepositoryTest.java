package com.scivicslab.chatui.core.pins;

import com.scivicslab.chatui.core.iolog.IoLogDbUrl;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("PinnedBubbles_261227_oo01")
@DisplayName("Pin の保存")
class PinRepositoryTest {

    private static PinRepository open(Path dir) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(IoLogDbUrl.forPort(dir.resolve("iolog").toString(), 28093, false));
        return new PinRepository(ds);
    }

    private static List<String> contents(PinRepository repository, String conversation) {
        return repository.list(conversation).stream().map(p -> p.role() + ":" + p.content()).toList();
    }

    @Test
    @DisplayName("保存した Pin は、開き直しても同じ値で読める")
    void savedPinIsReadBack(@TempDir Path dir) {
        open(dir).save("project1/chat-01", "project1/chat-01:s1:t1", "answer", "# plan", 123L);

        PinRepository.Pin pin = open(dir).list("project1/chat-01").get(0);

        assertEquals("project1/chat-01:s1:t1", pin.turnId());
        assertEquals("answer", pin.role());
        assertEquals("# plan", pin.content());
        assertEquals(123L, pin.saidAt());
    }

    @Test
    @DisplayName("同じ会話・turnId・役割は上書きし、役割が違えば別の Pin になる")
    void sameKeyIsReplaced(@TempDir Path dir) {
        PinRepository repository = open(dir);
        repository.save("c", "t1", "answer", "old", null);
        repository.save("c", "t1", "answer", "new", null);
        repository.save("c", "t1", "question", "q", null);

        assertEquals(2, repository.list("c").size());
        assertEquals(List.of("answer:new", "question:q"), contents(repository, "c").stream().sorted().toList());
    }

    @Test
    @DisplayName("削除は指定した 1 件と、指定した会話だけに効く")
    void deletionIsScoped(@TempDir Path dir) {
        PinRepository repository = open(dir);
        repository.save("a", "t1", "question", "q", null);
        repository.save("a", "t1", "answer", "x", null);
        repository.save("b", "t1", "answer", "y", null);

        repository.delete("a", "t1", "question");
        assertEquals(List.of("answer:x"), contents(repository, "a"));

        repository.deleteConversation("a");
        assertEquals(List.of(), contents(repository, "a"));
        assertEquals(List.of("answer:y"), contents(repository, "b"));
    }
}
