package com.scivicslab.chatui.core.actor;

import java.util.concurrent.ExecutionException;
import java.util.function.Function;

import org.json.JSONObject;

import com.scivicslab.pojoactor.action.Action;
import com.scivicslab.pojoactor.action.ActionResult;
import com.scivicslab.turingworkflow.workflow.IIActorRef;
import com.scivicslab.turingworkflow.workflow.IIActorSystem;

/**
 * The workflow actions of a conversation's {@link WorkflowActionDispatcher}, the actor
 * {@code <conversation>.workflowActionDispatcher}. The conversation's {@code workflowInterpreter} names it by its full
 * name (the conversation's own actor is not an IIActor, so a {@code ../} path does not reach it):
 *
 * <pre>{@code
 * - actor: project1/chat-07.workflowActionDispatcher
 *   method: send
 *   arguments: {prompt: "Summarize the discussion."}
 *   execution: direct
 * }</pre>
 *
 * <p>Every action goes through this actor's own mailbox ({@code ask}), so they run one at a time in the order they came.
 * Each is marked {@code orchestrates}: a step that gives no {@code execution} waits for it on a virtual thread, never
 * on a real thread of the pool.</p>
 */
public class WorkflowActionDispatcherIIAR extends IIActorRef<WorkflowActionDispatcher> {

    public WorkflowActionDispatcherIIAR(String actorName, WorkflowActionDispatcher dispatcher, IIActorSystem system) {
        super(actorName, dispatcher, system);
    }

    /**
     * Sends a prompt to the conversation itself and waits for its reply, which is the message.
     *
     * <pre>{@code
     * - actor: project1/chat-07.workflowActionDispatcher
     *   method: send
     *   arguments: {prompt: "Summarize the discussion."}
     * }</pre>
     *
     * @param args {@code {prompt, image}}: what to send, and the path of an image to send with it, left out for none; an
     *             image that cannot be read fails the action
     */
    @Action(value = "send", orchestrates = true)
    public ActionResult send(String args) {
        JSONObject a = new JSONObject(args);
        return queued("no reply", d -> d.send(opt(a, "prompt"), opt(a, "image")));
    }

    /**
     * Sends a prompt to one of the conversation's workers and waits for its reply, which is the message.
     *
     * <p>Fails when the worker does not have this conversation as its superior, is not there, or gave no reply.</p>
     *
     * <pre>{@code
     * - actor: project1/chat-07.workflowActionDispatcher
     *   method: sendTo
     *   arguments: {worker: 'jexl:state.getString("worker_w1")', prompt: "Summarize."}
     * }</pre>
     *
     * @param args {@code {worker, prompt, image}}: the worker (an id or a full name), what to ask, and the path of an
     *             image to send with it, left out for none
     */
    @Action(value = "sendTo", orchestrates = true)
    public ActionResult sendTo(String args) {
        JSONObject a = new JSONObject(args);
        return queued("no reply", d -> d.sendTo(opt(a, "worker"), opt(a, "prompt"), opt(a, "image")));
    }

    /**
     * Makes a worker of the conversation, as {@code create_chat} does with the conversation as the superior; the
     * message is the new conversation's full name.
     *
     * <pre>{@code
     * - actor: project1/chat-07.workflowActionDispatcher
     *   method: addWorker
     *   arguments: {provider: "", model: ""}
     * }</pre>
     *
     * @param args {@code {provider, model}}: blank for {@code create_chat}'s defaults
     */
    @Action(value = "addWorker", orchestrates = true)
    public ActionResult addWorker(String args) {
        JSONObject a = new JSONObject(args);
        return queued("could not add a worker", d -> d.addWorker(opt(a, "provider"), opt(a, "model")));
    }

    /**
     * Deletes one of the conversation's workers, with {@code delete_chat}'s refusals.
     *
     * <pre>{@code
     * - actor: project1/chat-07.workflowActionDispatcher
     *   method: removeWorker
     *   arguments: {worker: 'jexl:state.getString("worker_w1")'}
     * }</pre>
     *
     * @param args {@code {worker}}
     */
    @Action(value = "removeWorker", orchestrates = true)
    public ActionResult removeWorker(String args) {
        JSONObject a = new JSONObject(args);
        return queued("could not remove the worker", d -> d.removeWorker(opt(a, "worker")));
    }

    /**
     * Makes an image with a graph template on the image backend ({@code ImageBackendComfyUi_261223_oo01}); the
     * message is the image's absolute path. The conversation shows the run's progress and then the image in a bubble.
     *
     * <pre>{@code
     * - actor: project1/chat-07.workflowActionDispatcher
     *   method: image
     *   arguments: {graph: "flux-schnell", prompt: "a red bicycle", image: ""}
     * }</pre>
     *
     * @param args {@code {graph, prompt, image}}: the template's name, the text, an input image's path or blank
     */
    @Action(value = "image", orchestrates = true)
    public ActionResult image(String args) {
        JSONObject a = new JSONObject(args);
        return queued("no image", d -> d.image(opt(a, "graph"), opt(a, "prompt"), opt(a, "image")));
    }

    /** Runs {@code f} in this actor's mailbox and waits for it. */
    private ActionResult queued(String failure, Function<WorkflowActionDispatcher, String> f) {
        try {
            return new ActionResult(true, ask(f::apply).get());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ActionResult(false, failure + ": interrupted");
        } catch (ExecutionException e) {
            return new ActionResult(false, failure + ": " + reason(e));
        }
    }

    private static String opt(JSONObject a, String key) {
        return a.isNull(key) ? null : a.get(key).toString();
    }

    private static String reason(Throwable e) {
        while (e.getCause() != null && e.getCause() != e) e = e.getCause();
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
