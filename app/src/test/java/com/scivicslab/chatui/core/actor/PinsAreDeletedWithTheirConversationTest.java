package com.scivicslab.chatui.core.actor;

import com.scivicslab.chatui.core.iolog.IoLogDbUrl;
import com.scivicslab.chatui.core.pins.PinRepository;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("PinnedBubbles_261227_oo01")
@DisplayName("会話やプロジェクトを消すと Pin も消える")
class PinsAreDeletedWithTheirConversationTest {

    private static PinRepository repository(Path dir) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(IoLogDbUrl.forPort(dir.resolve("iolog").toString(), 28093, false));
        return new PinRepository(ds);
    }

    @Test
    @DisplayName("消した会話の Pin だけが消える")
    void conversation(@TempDir Path dir) {
        ChatUiActorSystem system = new ChatUiActorSystem();
        system.pinRepository = repository(dir);
        system.init();
        String projectId = system.createProject();
        system.createChat(projectId);                       // 02
        String kept = ChatUiActorSystem.chatActorName(projectId, "01");
        String deleted = ChatUiActorSystem.chatActorName(projectId, "02");
        system.pinRepository.save(kept, "t1", "answer", "x", null);
        system.pinRepository.save(deleted, "t1", "answer", "y", null);

        system.deleteChat(projectId, "02");

        assertEquals(0, system.pinRepository.list(deleted).size());
        assertEquals(1, system.pinRepository.list(kept).size());
    }

    @Test
    @DisplayName("消したプロジェクトの全会話の Pin が消える")
    void project(@TempDir Path dir) {
        ChatUiActorSystem system = new ChatUiActorSystem();
        system.pinRepository = repository(dir);
        system.init();
        String projectId = system.createProject();
        system.createChat(projectId);                       // 02
        String first = ChatUiActorSystem.chatActorName(projectId, "01");
        String second = ChatUiActorSystem.chatActorName(projectId, "02");
        system.pinRepository.save(first, "t1", "answer", "x", null);
        system.pinRepository.save(second, "t1", "answer", "y", null);

        system.deleteProject(projectId);

        assertEquals(0, system.pinRepository.list(first).size());
        assertEquals(0, system.pinRepository.list(second).size());
    }
}
