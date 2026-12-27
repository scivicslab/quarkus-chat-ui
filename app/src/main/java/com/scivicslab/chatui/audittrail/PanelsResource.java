package com.scivicslab.chatui.audittrail;

import com.scivicslab.chatui.core.actor.ChatUiActorSystem;
import com.scivicslab.chatui.core.panels.Panel;
import com.scivicslab.chatui.core.panels.Panels;
import com.scivicslab.pojoactor.action.ActionResult;

import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;

import org.json.JSONObject;

import java.util.List;
import java.util.Map;

/**
 * The right pane's screens that are read from jars ({@code ReloadablePanels_261227_oo01}): which there are, the page
 * and the answers of each, and reading a jar again while the process runs.
 */
@Path("/api/panels")
public class PanelsResource {

    @Inject
    ChatUiActorSystem actorSystem;

    /** @return the configured panels, those whose jar could not be read included, with the reason */
    @GET
    @Produces(MediaType.APPLICATION_JSON)
    public List<Panel> list() {
        return actorSystem.panels().ask(Panels::list).join();
    }

    /** @return the panel's page; never cached, so that loading the frame again shows the version in use */
    @GET
    @Path("/{name}/page")
    @Produces(MediaType.TEXT_HTML)
    public Response page(@PathParam("name") String name) {
        ActionResult page = actorSystem.callPanel(name, "page", "");
        return Response.status(page.isSuccess() ? 200 : 404)
                .type(page.isSuccess() ? MediaType.TEXT_HTML_TYPE.withCharset("UTF-8") : MediaType.TEXT_PLAIN_TYPE.withCharset("UTF-8"))
                .header("Cache-Control", "no-store")
                .entity(page.getResult()).build();
    }

    /**
     * Asks the panel, handing it the parameters of the URL and where the I/O log database is.
     *
     * @return the panel's JSON, or 500 with {@code {"error": reason}}
     */
    @GET
    @Path("/{name}/query")
    @Produces(MediaType.APPLICATION_JSON)
    public Response query(@PathParam("name") String name, @Context UriInfo uri) {
        return query(name, uri.getQueryParameters());
    }

    Response query(String name, MultivaluedMap<String, String> parameters) {
        JSONObject params = new JSONObject();
        parameters.keySet().forEach(key -> params.put(key, parameters.getFirst(key)));
        String arg = new JSONObject().put("jdbcUrl", actorSystem.ioLogUrlForReading()).put("params", params).toString();
        ActionResult answer = actorSystem.callPanel(name, "query", arg);
        return answer.isSuccess()
                ? Response.ok(answer.getResult()).header("Cache-Control", "no-store").build()
                : Response.serverError().entity(Map.of("error", String.valueOf(answer.getResult()))).build();
    }

    /** @return the panel after its jar was read again: its {@code error} is empty when the new version is in use */
    @POST
    @Path("/{name}/reload")
    @Produces(MediaType.APPLICATION_JSON)
    public Response reload(@PathParam("name") String name) {
        Panel after = actorSystem.panels().ask(p -> p.reload(name)).join();
        if (after == null) {
            return Response.status(404).entity(Map.of("error", "no panel '" + name + "' in chat-ui.panels")).build();
        }
        return Response.ok(after).build();
    }
}
