package com.scivicslab.chatui.audittrail;

import com.scivicslab.chatui.core.actor.ChatUiActorSystem;
import com.scivicslab.chatui.core.pins.PinRepository;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.Map;
import java.util.Set;

/** The pinned bubbles of one conversation ({@code PinnedBubbles_261227_oo01}). */
@Path("/api/projects/{projectId}/chats/{chatId}/pins")
@Produces(MediaType.APPLICATION_JSON)
public class PinsResource {

    /** The body of a save. */
    public record Body(String turnId, String role, String content, Long saidAt) {}

    private static final Set<String> ROLES = Set.of("question", "answer");

    @Inject
    ChatUiActorSystem actorSystem;

    @Inject
    PinRepository repository;

    @GET
    public Response list(@PathParam("projectId") String projectId, @PathParam("chatId") String chatId) {
        if (!actorSystem.hasChat(projectId, chatId)) return noSuchChat(projectId, chatId);
        return Response.ok(repository.list(ChatUiActorSystem.chatActorName(projectId, chatId))).build();
    }

    @PUT
    @Consumes(MediaType.APPLICATION_JSON)
    public Response save(@PathParam("projectId") String projectId, @PathParam("chatId") String chatId, Body body) {
        if (!actorSystem.hasChat(projectId, chatId)) return noSuchChat(projectId, chatId);
        if (body == null || blank(body.turnId()) || body.role() == null || !ROLES.contains(body.role())
                || blank(body.content())) {
            return error(400, "turnId, role (question or answer) and content are required");
        }
        repository.save(ChatUiActorSystem.chatActorName(projectId, chatId), body.turnId(), body.role(),
                body.content(), body.saidAt());
        return Response.ok(Map.of("type", "saved")).build();
    }

    @DELETE
    public Response delete(@PathParam("projectId") String projectId, @PathParam("chatId") String chatId,
                           @QueryParam("turnId") String turnId, @QueryParam("role") String role) {
        if (!actorSystem.hasChat(projectId, chatId)) return noSuchChat(projectId, chatId);
        if (blank(turnId) || blank(role)) return error(400, "turnId and role are required");
        repository.delete(ChatUiActorSystem.chatActorName(projectId, chatId), turnId, role);
        return Response.ok(Map.of("type", "deleted")).build();
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static Response noSuchChat(String projectId, String chatId) {
        return error(404, "no such conversation: " + ChatUiActorSystem.chatActorName(projectId, chatId));
    }

    private static Response error(int status, String message) {
        return Response.status(status).entity(Map.of("type", "error", "message", message)).build();
    }
}
