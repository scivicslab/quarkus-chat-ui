package com.scivicslab.chatui.core.actor;

import com.scivicslab.chatui.agent.AskChatTool;
import com.scivicslab.chatui.core.provider.LlmProvider;
import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.turingworkflow.workflow.IIActorSystem;

/**
 * What a job's workflow does with the instance's conversations: asks one a question and waits for its reply, empties
 * its history, stops it, and puts it on a model, an agent loop, a provider kind, thinking or not, an effort. Each
 * conversation is named in full ({@code project1/chat-02}). Holds nothing that changes, so every job uses the one
 * instance, registered as the actor {@code chats}; what a job needs to keep (a reply) it keeps in its own state.
 */
public final class Chats implements WorkflowActionDispatcher.Conversations {

    /**
     * Long: the conversation runs a whole turn
     * inside the call, and a turn that searches the web and reads what it found takes minutes
     * ({@code ChainedRolesInAPlan_260913_oo01}).
     */
    static final int ASK_TIMEOUT_SECONDS = 1800;

    /**
     * How a conversation is put on another provider kind. Changing the kind builds a provider from a plugin the
     * instance was started with, which is {@code ChatUiActorSystem}'s work; without it a kind cannot be changed
     * ({@code ChooseTheLlmPerRole_260915_oo01}).
     */
    public interface ProviderChanger {
        /**
         * @param chatName the conversation's full actor name
         * @param kind     the provider kind, e.g. {@code claude}
         * @param tools    the tool set, or {@code ""} for the kind's own default
         * @return what went wrong, or {@code null} when the change was made
         */
        String change(String chatName, String kind, String tools);
    }


    private final IIActorSystem system;
    private final ActorRef<CallWatchdog> watchdog;
    /** Makes and deletes conversations; {@code null} where there are none to make (a test). */
    private final ConversationControls controls;
    private final ProviderChanger providerChanger;

    /**
     * @param watchdog        the {@link CallWatchdog} a question is registered with while it waits
     * @param providerChanger how to change a conversation's provider kind; {@code null} to refuse to
     */
    public Chats(IIActorSystem system, ActorRef<CallWatchdog> watchdog, ProviderChanger providerChanger) {
        this(system, watchdog, providerChanger, null);
    }

    /**
     * @param controls makes and deletes the workers of a conversation; {@code null} to refuse to
     */
    public Chats(IIActorSystem system, ActorRef<CallWatchdog> watchdog, ProviderChanger providerChanger,
                 ConversationControls controls) {
        this.system = system;
        this.watchdog = watchdog;
        this.providerChanger = providerChanger;
        this.controls = controls;
    }


    /**
     * Sends a prompt to a conversation and waits for its reply.
     *
     * @param waiter who waits, the name the {@link CallWatchdog} records the wait under: the job's own actor name,
     *               {@code jexl:self} in a workflow
     * @return the reply
     * @throws IllegalStateException when the conversation is not there, or gave no reply
     */
    @Override
    public String ask(String chat, String prompt, String waiter) {
        return asked(chat, prompt, waiter, java.util.List.of());
    }

    /**
     * Sends a prompt with an image to a conversation and waits for its reply ({@code ImageReviewLoop_261223_oo01}).
     *
     * @param image the path of an image file inside the readable range
     * @throws IllegalArgumentException when the image cannot be sent, saying why
     */
    @Override
    public String ask(String chat, String prompt, String waiter, String image) {
        if (controls == null) throw new IllegalStateException("images cannot be sent here");
        return asked(chat, prompt, waiter, java.util.List.of(controls.readImage(image)));
    }

    /** @param images data URLs of the images to send with the prompt */
    private String asked(String chat, String prompt, String waiter, java.util.List<String> images) {
        require(chat, "chat");
        require(prompt, "prompt");
        require(waiter, "waiter");
        String reply = AskChatTool.askQualified(system, watchdog, waiter.strip(), chat.strip(), prompt,
                ASK_TIMEOUT_SECONDS, images);
        if (reply == null) throw new IllegalStateException("no reply from " + chat.strip());
        if (reply.startsWith("error:")) throw new IllegalStateException(reply);
        return reply;
    }

    /**
     * Sends a prompt to one of {@code chat}'s workers and waits for its reply
     * ({@code WorkflowRowsWithActionsAndSuccessTarget_261215_oo01}).
     *
     * @param worker the worker: a bare id, {@code chat-<id>} or a full name in {@code chat}'s project
     * @return the reply
     * @throws IllegalStateException when the worker is not {@code chat}'s, is not there, or gave no reply
     */
    @Override
    public String askWorker(String chat, String worker, String prompt, String waiter) {
        return ask(workerOf(chat, worker), prompt, waiter);
    }

    /** As {@link #askWorker(String, String, String, String)}, with the image at the path {@code image}. */
    @Override
    public String askWorker(String chat, String worker, String prompt, String waiter, String image) {
        return ask(workerOf(chat, worker), prompt, waiter, image);
    }

    /**
     * Makes a conversation in {@code chat}'s project with {@code chat} as its superior, as {@code create_chat} does.
     *
     * @param provider the provider as {@code list_providers} prints it; blank for {@code create_chat}'s default
     * @param model    one of the provider's models; blank for its default
     * @return the new conversation's full name
     * @throws IllegalStateException with {@code create_chat}'s reason when nothing was made
     */
    @Override
    public String addWorker(String chat, String provider, String model) {
        String[] me = conversation(chat);
        if (controls == null) throw new IllegalStateException("workers cannot be made here");
        com.scivicslab.chatui.agent.CreateChatTool.Created made = com.scivicslab.chatui.agent.CreateChatTool.made(
                system, controls, me[0], me[1], provider, model, "", null);
        if (made.chatName() == null) throw new IllegalStateException(made.message());
        return made.chatName();
    }

    /**
     * Deletes one of {@code chat}'s workers, with {@code delete_chat}'s refusals.
     *
     * @param worker the worker: a bare id, {@code chat-<id>} or a full name in {@code chat}'s project
     * @throws IllegalStateException when the worker is not {@code chat}'s, or {@code delete_chat} refused
     */
    @Override
    public String removeWorker(String chat, String worker) {
        String name = workerOf(chat, worker);
        String[] me = conversation(chat);
        String answer = com.scivicslab.chatui.agent.DeleteChatTool.delete(controls, me[0], chat.strip(), name);
        if (!answer.startsWith("ok:")) throw new IllegalStateException(answer);
        return answer;
    }

    /**
     * Makes an image on the image backend and shows it in {@code chat} ({@code ImageBackendComfyUi_261223_oo01}).
     *
     * @throws IllegalStateException when there is no image backend, or it made none
     */
    @Override
    public String image(String chat, String graph, String prompt, String image) {
        String[] me = conversation(chat);
        if (controls == null) throw new IllegalStateException("images cannot be made here");
        return controls.makeImage(me[0], me[1], graph, prompt == null ? "" : prompt, image == null ? "" : image);
    }

    /** @return the worker's full name, once it is known to have {@code chat} as its superior */
    private String workerOf(String chat, String worker) {
        String[] me = conversation(chat);
        require(worker, "worker");
        String name = ChatUiActorSystem.resolveChatName(me[0], worker.strip());
        String[] it = ChatUiActorSystem.splitConversationSquadId(name);
        if (controls == null || it == null || !it[0].equals(me[0]) || !me[1].equals(controls.superiorOf(it[0], it[1]))) {
            throw new IllegalStateException("refused — " + name + " is not a worker of " + chat.strip());
        }
        return name;
    }

    /** @return {@code [project, bare id]} of a conversation's full name */
    private static String[] conversation(String chat) {
        require(chat, "chat");
        String[] parts = ChatUiActorSystem.splitConversationSquadId(chat.strip());
        if (parts == null) throw new IllegalArgumentException("not a conversation's full name: " + chat.strip());
        return parts;
    }

    /**
     * Empties a conversation's history, so the next prompt starts from nothing
     * ({@code SelfContainedPromptsPerCriterion_260913_oo01}): each prompt of a checklist run carries the rule and the
     * whole text, and history left to accumulate pushes the model past its window.
     */
    public String clear(String chat) {
        session(chat).tell(a -> ((ChatSession) a).clearHistory()).join();
        return "cleared the history of " + chat.strip();
    }

    /**
     * Ends a conversation: its recorded session and the history it holds. Removing its actor is not enough on its
     * own, since a running session in the I/O log is reopened at the next start; the lines it wrote stay.
     */
    public String end(String chat) {
        session(chat).tell(a -> ((ChatSession) a).clearHistory()).join();
        // Out of its project's list, so the project does not build it again (EachActorRecordsItsOwnState_261118_oo01).
        String[] parts = ChatUiActorSystem.splitConversationSquadId(chat.strip());
        if (parts != null) {
            ActorRef<Project> project = system.getActor(parts[0]);
            if (project != null) project.tell(p -> p.conversationRemoved(parts[1])).join();
        }
        return "ended the conversation " + chat.strip();
    }

    /**
     * Stops whatever a conversation is in the middle of, as the Cancel button does: a job that has stopped waiting
     * has to stop the work too ({@code WhenTheTwoRolesDoNotAgree_260915_oo01}).
     */
    public String stop(String chat) {
        session(chat).tellNow(a -> ((ChatSession) a).cancel()).join();
        return "told " + chat.strip() + " to stop";
    }

    /** Puts a conversation on a model; blank leaves it as it was ({@code ChooseTheLlmPerRole_260915_oo01}). */
    public String setModel(String chat, String model) {
        require(chat, "chat");
        if (blank(model)) return "no model named; " + chat.strip() + " stays as it was";
        provider(chat).tellNow(p -> p.setModel(model.strip())).join();
        // The conversation records it, as it records every change of its settings (EachActorRecordsItsOwnState_261118_oo01).
        recordSettings(chat, model.strip());
        return chat.strip() + " runs on " + model.strip();
    }

    /**
     * Puts a conversation on another agent loop, which also decides how each of its prompts is built
     * ({@code AgentLoopDecidesThePrompt_261020_oo01}); blank leaves it as it was.
     */
    public String setAgentLoop(String chat, String loop) {
        require(chat, "chat");
        if (blank(loop)) return "no agent loop named; " + chat.strip() + " stays as it was";
        String refused = session(chat).setAgentLoopWorkflowFile(loop.strip());
        if (refused != null) throw new IllegalStateException(refused);
        return chat.strip() + " runs " + loop.strip();
    }

    /**
     * Says whether a conversation asks its model to skip the thinking phase
     * ({@code ThinkingAndEffortAreConversationSettings_260917_oo01}); blank leaves it as it was.
     */
    public String setNoThink(String chat, String value) {
        require(chat, "chat");
        if (blank(value)) return "nothing said about thinking; " + chat.strip() + " stays as it was";
        boolean noThink = Boolean.parseBoolean(value.strip());
        session(chat).tell(a -> {
            ChatSession c = (ChatSession) a;
            c.setNoThink(noThink);
            c.recordSettings(null);
        }).join();
        return chat.strip() + (noThink ? " answers without thinking" : " thinks as it did");
    }

    /** Says how hard a conversation's harness works on an answer, where it has such a setting; blank leaves it as it was. */
    public String setEffort(String chat, String effort) {
        require(chat, "chat");
        if (blank(effort)) return "no effort named; " + chat.strip() + " stays as it was";
        provider(chat).tellNow(p -> p.setEffort(effort.strip())).join();
        recordSettings(chat, null);
        return chat.strip() + " works at " + effort.strip();
    }

    /**
     * Puts a conversation on a provider kind ({@code openai-compat}, {@code claude}, {@code codex}); blank leaves it
     * as it was. A kind this instance was not started with is a failure, not a silent fallback.
     *
     * @param tools the tool set, or blank for the kind's own default
     */
    public String setProvider(String chat, String kind, String tools) {
        require(chat, "chat");
        if (blank(kind)) return "no provider named; " + chat.strip() + " stays as it was";
        if (providerChanger == null) {
            throw new IllegalStateException("this instance cannot change a provider kind; name a model instead, or set the provider on "
                    + chat.strip() + " before running");
        }
        String why = providerChanger.change(chat.strip(), kind.strip(), tools == null ? "" : tools.strip());
        if (why != null) throw new IllegalStateException(why);
        return chat.strip() + " talks to " + kind.strip();
    }

    /** Has the conversation record its settings; a provider with no conversation around it (a test) records nothing. */
    private void recordSettings(String chat, String model) {
        Object s = system.getIIActor(chat.strip() + ".chat");
        if (s instanceof ChatSessionIIAR c) c.recordSettingsDirect(model);
    }

    private ChatSessionIIAR session(String chat) {
        require(chat, "chat");
        Object s = system.getIIActor(chat.strip() + ".chat");
        if (!(s instanceof ChatSessionIIAR c)) throw new IllegalStateException("chat not found: " + chat.strip());
        return c;
    }

    private ActorRef<LlmProvider> provider(String chat) {
        ActorRef<LlmProvider> p = system.getActor(chat.strip() + ".chat.provider");
        if (p == null) throw new IllegalStateException("chat not found: " + chat.strip());
        return p;
    }

    private static void require(String value, String what) {
        if (blank(value)) throw new IllegalArgumentException(what + " is required");
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
