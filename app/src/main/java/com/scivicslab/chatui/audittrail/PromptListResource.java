package com.scivicslab.chatui.audittrail;

import com.scivicslab.chatui.core.actor.ChatUiActorSystem;
import com.scivicslab.chatui.core.actor.WorkflowList;
import com.scivicslab.chatui.core.actor.WorkflowStep;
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
 * Export and Import (OneH2PerPortAndPromptListSaveLoad_261215_oo01). A list is the Workflow's steps
 * (WorkflowRowsWithActionsAndSuccessTarget_261215_oo01). Export and Import only convert; nothing is saved
 * until the list is put under a name.
 */
@Path("/api/projects/{projectId}/prompt-lists")
@Produces(MediaType.APPLICATION_JSON)
public class PromptListResource {

    /**
     * The body of a save and of an export, and the answer of a read and of an import: each step as an object of
     * {@code actions, next, onFailure}; and, for a list that asks for values when it is run, {@code params}, a mapping
     * from each name to its {@code description} and {@code default}
     * (WorkflowBranchLoopParamsAndInputDataSurvey_261217_oo01).
     */
    public record Steps(Map<String, Object> params, List<Map<String, Object>> steps) {
        static Steps of(WorkflowList list) {
            return new Steps(list.paramsMap(), list.steps().stream().map(WorkflowStep::toMap).toList());
        }

        /** @throws IllegalArgumentException when a parameter's name cannot name one */
        WorkflowList toList() {
            return new WorkflowList(WorkflowList.paramsOf(params), steps.stream().map(WorkflowStep::fromMap).toList());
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

    /** @return {@code {steps}}, or 404 when there is no such project or list, or 400 for a name that is not plain */
    @GET
    @Path("/{name}")
    public Response read(@PathParam("projectId") String projectId, @PathParam("name") String name) {
        Response refused = refuse(projectId, name);
        if (refused != null) return refused;
        return repository.readList(projectId, name)
                .map(list -> Response.ok(Steps.of(list)).build())
                .orElseGet(() -> error(404, "no prompt list named " + name));
    }

    /** Saves {@code {steps}} under the name, replacing a list of that name. */
    @PUT
    @Path("/{name}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response save(@PathParam("projectId") String projectId, @PathParam("name") String name, Steps body) {
        Response refused = refuse(projectId, name);
        if (refused != null) return refused;
        String why = invalid(body);
        if (why != null) return error(400, why);
        try {
            repository.saveList(projectId, name, body.toList());
        } catch (IllegalArgumentException e) {
            return error(400, e.getMessage());
        }
        return Response.ok(Map.of("name", name, "count", body.steps().size())).build();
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

    /** @return the YAML of {@code {steps}}, for the browser to download */
    @POST
    @Path("/export")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.TEXT_PLAIN)
    public Response export(Steps body) {
        String why = invalid(body);
        if (why != null) return Response.status(400).type(MediaType.TEXT_PLAIN).entity(why).build();
        try {
            return Response.ok(PromptListYaml.toYaml(body.toList())).build();
        } catch (IllegalArgumentException e) {
            return Response.status(400).type(MediaType.TEXT_PLAIN).entity(e.getMessage()).build();
        }
    }

    /** @return {@code {steps}} read from the YAML text, or 400 with {@code error} saying why it is not a list */
    @POST
    @Path("/import")
    @Consumes(MediaType.TEXT_PLAIN)
    public Response importYaml(String yaml) {
        try {
            return Response.ok(Steps.of(PromptListYaml.listFromYaml(yaml))).build();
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

    private static String invalid(Steps body) {
        if (body == null || body.steps() == null || body.steps().isEmpty()) return "no steps";
        if (body.steps().stream().anyMatch(r -> r == null)) return "a step is missing";
        return null;
    }

    private static Response noSuchProject(String projectId) {
        return error(404, "unknown project: " + projectId);
    }

    private static Response error(int status, String message) {
        return Response.status(status).entity(Map.of("error", message)).build();
    }
}
