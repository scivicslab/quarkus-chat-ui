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

        /**
         * Sends {@code prompt} to {@code chat} with an image and waits for its reply
         * ({@code ImageReviewLoop_261223_oo01}); throws when the image cannot be read, or there is no reply.
         *
         * @param image the image's path
         */
        default String ask(String chat, String prompt, String waiter, String image) {
            throw new IllegalStateException("images cannot be sent here");
        }

        /** As {@link #ask(String, String, String, String)}, to one of {@code chat}'s workers. */
        default String askWorker(String chat, String worker, String prompt, String waiter, String image) {
            throw new IllegalStateException("images cannot be sent here");
        }

        /** Sends {@code prompt} to one of {@code chat}'s workers and waits for its reply; throws when there is none. */
        String askWorker(String chat, String worker, String prompt, String waiter);

        /** Makes a worker of {@code chat}; returns its full name, or throws why none was made. */
        String addWorker(String chat, String provider, String model);

        /** Deletes one of {@code chat}'s workers; throws why it was refused. */
        String removeWorker(String chat, String worker);

        /**
         * Makes an image with a graph template on the image backend, showing it in {@code chat}'s bubbles
         * ({@code ImageBackendComfyUi_261223_oo01}); returns the image's absolute path, or throws why none was made.
         *
         * @param image the input image's path, or blank
         */
        default String image(String chat, String graph, String prompt, String image) {
            throw new IllegalStateException("no image backend here");
        }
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

    /**
     * @param image the path of an image to send with the prompt, or {@code null} for none; a blank one is refused, as
     *              it is a name nothing has been kept under yet
     * @return the reply of the conversation itself to {@code prompt}
     */
    public String send(String prompt, String image) {
        if (image == null) return conversations.ask(chat, prompt, myName);
        return conversations.ask(chat, prompt, myName, there(image));
    }

    /**
     * @param image as for {@link #send}
     * @return the reply of the worker to {@code prompt}
     */
    public String sendTo(String worker, String prompt, String image) {
        if (image == null) return conversations.askWorker(chat, worker, prompt, myName);
        return conversations.askWorker(chat, worker, prompt, myName, there(image));
    }

    private static String there(String image) {
        if (image.isBlank()) throw new IllegalStateException("there is no image to send yet");
        return image.strip();
    }

    /** @return the new worker's full name */
    public String addWorker(String provider, String model) {
        return conversations.addWorker(chat, provider, model);
    }

    /** @return the absolute path of the image made with the graph template {@code graph} */
    public String image(String graph, String prompt, String image) {
        return conversations.image(chat, graph, prompt, image);
    }

    /** @return what {@code delete_chat} answered */
    public String removeWorker(String worker) {
        return conversations.removeWorker(chat, worker);
    }
}
