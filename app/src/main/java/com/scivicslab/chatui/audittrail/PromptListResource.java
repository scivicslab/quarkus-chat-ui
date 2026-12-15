package com.scivicslab.chatui.audittrail;

import com.scivicslab.chatui.core.actor.ChatUiActorSystem;
import com.scivicslab.chatui.core.actor.WorkflowRow;
import com.scivicslab.chatui.promptlist.PromptListRepository;
import com.scivicslab.chatui.promptlist.PromptListYaml;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.List;
import java.util.Map;

/**
 * The saved prompt lists of a project, for the Workflow tab's Save, Load and Delete, and the YAML form of a list for its
 * Export and Import (OneH2PerPortAndPromptListSaveLoad_261215_oo01). A list is the Workflow's rows
 * (WorkflowRowsWithActionsAndSuccessTarget_261215_oo01). Export and Import only convert; nothing is saved
 * until the list is put under a name.
 */
@Path("/api/projects/{projectId}/prompt-lists")
@Produces(MediaType.APPLICATION_JSON)
public class PromptListResource {

    /**
     * The body of a save and of an export, and the answer of a read and of an import: each row as an object of
     * {@code action, worker, provider, model, prompt, next}.
     */
    public record Rows(List<Map<String, Object>> rows) {
        static Rows of(List<WorkflowRow> rows) {
            return new Rows(rows.stream().map(WorkflowRow::toMap).toList());
        }

        List<WorkflowRow> toRows() {
            return rows.stream().map(WorkflowRow::fromMap).toList();
        }
    }

    @Inject
    ChatUiActorSystem actorSystem;

    @Inject
    PromptListRepository repository;

    /** @return the project's lists as {@code [{name, count, updatedAt}]}, or 404 when there is no such project */
    @GET
    public Response list(@PathParam("projectId") String projectId) {
        if (actorSystem.getProject(projectId) == null) return noSuchProject(projectId);
        return Response.ok(repository.list(projectId)).build();
    }

    /** @return {@code {rows}}, or 404 when there is no such project or list, or 400 for a name that is not plain */
    @GET
    @Path("/{name}")
    public Response read(@PathParam("projectId") String projectId, @PathParam("name") String name) {
        Response refused = refuse(projectId, name);
        if (refused != null) return refused;
        return repository.read(projectId, name)
                .map(rows -> Response.ok(Rows.of(rows)).build())
                .orElseGet(() -> error(404, "no prompt list named " + name));
    }

    /** Saves {@code {rows}} under the name, replacing a list of that name. */
    @PUT
    @Path("/{name}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response save(@PathParam("projectId") String projectId, @PathParam("name") String name, Rows body) {
        Response refused = refuse(projectId, name);
        if (refused != null) return refused;
        String why = invalid(body);
        if (why != null) return error(400, why);
        repository.save(projectId, name, body.toRows());
        return Response.ok(Map.of("name", name, "count", body.rows().size())).build();
    }

    /** Deletes the list; 404 when there was none. */
    @DELETE
    @Path("/{name}")
    public Response delete(@PathParam("projectId") String projectId, @PathParam("name") String name) {
        Response refused = refuse(projectId, name);
        if (refused != null) return refused;
        return repository.delete(projectId, name)
                ? Response.ok(Map.of("deleted", name)).build()
                : error(404, "no prompt list named " + name);
    }

    /** @return the YAML of {@code {rows}}, for the browser to download */
    @POST
    @Path("/export")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.TEXT_PLAIN)
    public Response export(Rows body) {
        String why = invalid(body);
        if (why != null) return Response.status(400).type(MediaType.TEXT_PLAIN).entity(why).build();
        return Response.ok(PromptListYaml.toYaml(body.toRows())).build();
    }

    /** @return {@code {rows}} read from the YAML text, or 400 with {@code error} saying why it is not a list */
    @POST
    @Path("/import")
    @Consumes(MediaType.TEXT_PLAIN)
    public Response importYaml(String yaml) {
        try {
            return Response.ok(Rows.of(PromptListYaml.fromYaml(yaml))).build();
        } catch (IllegalArgumentException e) {
            return error(400, e.getMessage());
        }
    }

    private Response refuse(String projectId, String name) {
        if (!ProjectWorkflowCatalog.isSafeName(name)) {
            return error(400, "a name is letters, digits, '.', '_' and '-', starting with a letter or digit: " + name);
        }
        return actorSystem.getProject(projectId) == null ? noSuchProject(projectId) : null;
    }

    private static String invalid(Rows body) {
        if (body == null || body.rows() == null || body.rows().isEmpty()) return "no rows";
        if (body.rows().stream().anyMatch(r -> r == null)) return "a row is missing";
        return null;
    }

    private static Response noSuchProject(String projectId) {
        return error(404, "unknown project: " + projectId);
    }

    private static Response error(int status, String message) {
        return Response.status(status).entity(Map.of("error", message)).build();
    }
}
