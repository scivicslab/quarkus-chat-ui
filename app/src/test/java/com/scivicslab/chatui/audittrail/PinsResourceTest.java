package com.scivicslab.chatui.audittrail;

import com.scivicslab.chatui.core.actor.ChatUiActorSystem;
import com.scivicslab.chatui.core.iolog.IoLogDbUrl;
import com.scivicslab.chatui.core.pins.PinRepository;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Tag("PinnedBubbles_261227_oo01")
@DisplayName("Pin の REST")
class PinsResourceTest {

    private static PinsResource resource(Path dir) {
        ChatUiActorSystem system = new ChatUiActorSystem() {
            @Override
            public boolean hasChat(String projectId, String chatId) {
                return "project1".equals(projectId) && "01".equals(chatId);
            }
        };
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL(IoLogDbUrl.forPort(dir.resolve("iolog").toString(), 28092, false));
        PinsResource resource = new PinsResource();
        resource.actorSystem = system;
        resource.repository = new PinRepository(ds);
        return resource;
    }

    @Test
    @DisplayName("PUT した Pin が GET に出て、DELETE で消える")
    void saveListDelete(@TempDir Path dir) {
        PinsResource resource = resource(dir);
        assertEquals(200, resource.save("project1", "01", new PinsResource.Body("t1", "answer", "x", null)).getStatus());

        List<?> listed = (List<?>) resource.list("project1", "01").getEntity();
        assertEquals(1, listed.size());

        assertEquals(200, resource.delete("project1", "01", "t1", "answer").getStatus());
        assertEquals(List.of(), resource.list("project1", "01").getEntity());
    }

    @Test
    @DisplayName("無い会話は 404")
    void unknownConversation(@TempDir Path dir) {
        PinsResource resource = resource(dir);
        assertEquals(404, resource.list("project1", "99").getStatus());
        assertEquals(404, resource.save("project1", "99", new PinsResource.Body("t1", "answer", "x", null)).getStatus());
        assertEquals(404, resource.delete("project1", "99", "t1", "answer").getStatus());
    }

    @Test
    @DisplayName("空の値と知らない役割は 400")
    void badInput(@TempDir Path dir) {
        PinsResource resource = resource(dir);
        for (PinsResource.Body body : new PinsResource.Body[] {null,
                new PinsResource.Body("", "answer", "x", null),
                new PinsResource.Body("t1", "error", "x", null),
                new PinsResource.Body("t1", null, "x", null),
                new PinsResource.Body("t1", "answer", " ", null)}) {
            assertEquals(400, resource.save("project1", "01", body).getStatus(), String.valueOf(body));
        }
        assertEquals(400, resource.delete("project1", "01", null, "answer").getStatus());
    }
}
