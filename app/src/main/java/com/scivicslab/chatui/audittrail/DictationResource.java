package com.scivicslab.chatui.audittrail;

import com.scivicslab.chatui.dictation.DictationClient;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.List;
import java.util.Map;

import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Voice input for the message box, used by {@code mic.js} ({@code VoiceInputInChatUi_261231_oo01}). The
 * recording and its text are not recorded in the I/O log: what the person sends afterwards is.
 */
@Path("/api/dictation")
@Produces(MediaType.APPLICATION_JSON)
public class DictationResource {

    @ConfigProperty(name = "chat-ui.servers")
    List<String> servers;

    /** @return {@code {"available": false}} when no server of {@code chat-ui.servers} can write a recording down */
    @GET
    public Map<String, Boolean> available() {
        return Map.of("available", new DictationClient(servers).isAvailable());
    }

    /**
     * @param wav a WAV file of 16 kHz, 16 bit, mono
     * @return {@code {"text": ...}}, empty when nobody speaks; 400 for an empty body, 413 for a recording over
     *         {@link DictationClient#MAX_BYTES}, 502 when the text could not be obtained
     */
    @POST
    @Consumes("audio/wav")
    public Response recognize(byte[] wav) {
        if (wav == null || wav.length == 0) {
            return Response.status(400).build();
        }
        if (wav.length > DictationClient.MAX_BYTES) {
            return Response.status(413).build();
        }
        String text = new DictationClient(servers).recognize(wav);
        return text == null ? Response.status(502).build() : Response.ok(Map.of("text", text)).build();
    }
}
