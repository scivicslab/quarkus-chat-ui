package com.scivicslab.chatui.core.actor;

/**
 * Does the actions of one conversation's right-pane Workflow ({@code WorkflowRowsWithActionsAndSuccessTarget_261215_oo01}):
 * sends a prompt to the conversation itself or to one of its workers and waits for the reply, and makes and deletes
 * its workers. It lives in the conversation's child actor {@code <conversation>.workflowActionDispatcher}, a sibling of
 * the {@code workflowInterpreter} that only moves the workflow from state to state.
 *
 * <p>Each conversation has its own, so a dispatcher waiting for a whole turn holds up no other conversation, and its
 * actions go through its own mailbox one after another. It knows its conversation, so no action names it.</p>
 */
public final class WorkflowActionDispatcher {

    /** What the dispatcher's actor name adds to the conversation's name. */
    public static final String SUFFIX = ".workflowActionDispatcher";

    /** What the dispatcher does with conversations; {@link Chats} in chat-ui. */
    public interface Conversations {
        /** Sends {@code prompt} to {@code chat} and waits for its reply; throws when there is none. */
        String ask(String chat, String prompt, String waiter);

        /** Sends {@code prompt} to one of {@code chat}'s workers and waits for its reply; throws when there is none. */
        String askWorker(String chat, String worker, String prompt, String waiter);

        /** Makes a worker of {@code chat}; returns its full name, or throws why none was made. */
        String addWorker(String chat, String provider, String model);

        /** Deletes one of {@code chat}'s workers; throws why it was refused. */
        String removeWorker(String chat, String worker);
    }

    private final String chat;
    private final String myName;
    private final Conversations conversations;

    /**
     * @param chat          the full name of the conversation it serves
     * @param myName        its own actor name: the sender the conversations see, and who waits for their replies
     * @param conversations what it does the actions with
     */
    public WorkflowActionDispatcher(String chat, String myName, Conversations conversations) {
        this.chat = chat;
        this.myName = myName;
        this.conversations = conversations;
    }

    /** @return the reply of the conversation itself to {@code prompt} */
    public String send(String prompt) {
        return conversations.ask(chat, prompt, myName);
    }

    /** @return the reply of the worker to {@code prompt} */
    public String sendTo(String worker, String prompt) {
        return conversations.askWorker(chat, worker, prompt, myName);
    }

    /** @return the new worker's full name */
    public String addWorker(String provider, String model) {
        return conversations.addWorker(chat, provider, model);
    }

    /** @return what {@code delete_chat} answered */
    public String removeWorker(String worker) {
        return conversations.removeWorker(chat, worker);
    }
}
