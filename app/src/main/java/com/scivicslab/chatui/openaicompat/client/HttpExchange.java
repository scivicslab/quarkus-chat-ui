package com.scivicslab.chatui.openaicompat.client;

import com.scivicslab.chatui.core.provider.CancelScope;
import com.scivicslab.pojoactor.core.ActorRef;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Iterator;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.stream.Stream;

/**
 * One HTTP request of a turn, and what ends it from outside. Every blocking step (the send, a read of the next line of the
 * body) runs as one message of an actor made for the request, on that actor's virtual thread; the caller waits on the future
 * {@code ask} returns. The actor owns the response and its body, so no other thread touches them.
 *
 * <p>The turn's cancel closes the actor. Closing an actor interrupts the message it is running, so a send that waits for the
 * server, or a read that waits for the next line, ends at once and the JDK closes the connection; a request that is between
 * two messages finds the actor closed at the next one. {@link #stopped()} is therefore {@code !isAlive()}: no flag is shared
 * between threads.</p>
 */
public final class HttpExchange implements AutoCloseable {

    /** The plain object of the actor: the response of the request, and the body being read. */
    private static final class State {
        private HttpResponse<?> response;
        private Stream<String> lines;
        private Iterator<String> iterator;

        <T> HttpResponse<T> send(HttpClient client, HttpRequest request, HttpResponse.BodyHandler<T> handler) {
            try {
                HttpResponse<T> r = client.send(request, handler);
                response = r;
                return r;
            } catch (IOException | InterruptedException e) {
                throw HttpExchange.<RuntimeException>rethrow(e);
            }
        }

        Integer sendLines(HttpClient client, HttpRequest request) {
            HttpResponse<Stream<String>> r = send(client, request, HttpResponse.BodyHandlers.ofLines());
            lines = r.body();
            iterator = lines.iterator();
            return r.statusCode();
        }

        String drainBody() {
            StringBuilder body = new StringBuilder();
            iterator.forEachRemaining(body::append);
            return body.toString();
        }

        /** @return the next line, or {@code null} when the body has ended */
        String nextLine() {
            try {
                return iterator.hasNext() ? iterator.next() : null;
            } catch (RuntimeException e) {
                closeBody();
                throw e;
            }
        }

        void closeBody() {
            if (lines != null) lines.close();
        }
    }

    private final State state = new State();
    private final ActorRef<State> owner = new ActorRef<>("http-exchange", state);
    private final CancelScope.Registration registration;

    private HttpExchange(CancelScope scope) {
        this.registration = scope.register(owner::close);
    }

    /**
     * @param scope the turn's cancel scope
     * @return the exchange, or {@code null} when the scope is already cancelled (nothing may be sent)
     */
    public static HttpExchange begin(CancelScope scope) {
        HttpExchange exchange = new HttpExchange(scope);
        if (exchange.registration == null) {
            exchange.owner.close();
            return null;
        }
        return exchange;
    }

    /** @return whether the turn's cancel (or an interrupt of the caller) has stopped the request */
    public boolean stopped() {
        return !owner.isAlive();
    }

    /**
     * Sends {@code request} and waits for the response.
     *
     * @throws IOException          when the send failed, or the request was stopped
     * @throws InterruptedException when the caller is interrupted; the request is stopped too
     */
    public <T> HttpResponse<T> send(HttpClient client, HttpRequest request, HttpResponse.BodyHandler<T> handler)
            throws IOException, InterruptedException {
        return await(owner.ask(s -> s.send(client, request, handler)));
    }

    /**
     * Sends {@code request} and waits for the response headers; the body is then read with {@link #nextLine()} or
     * {@link #drainBody()}.
     *
     * @return the status code
     */
    public int sendLines(HttpClient client, HttpRequest request) throws IOException, InterruptedException {
        return await(owner.ask(s -> s.sendLines(client, request)));
    }

    /** @return the whole body, after {@link #sendLines} */
    public String drainBody() throws IOException, InterruptedException {
        return await(owner.ask(State::drainBody));
    }

    /** @return the next line of the body, or {@code null} at its end; a stopped request has no more lines */
    public String nextLine() throws IOException, InterruptedException {
        try {
            return await(owner.ask(State::nextLine));
        } catch (IOException e) {
            if (stopped()) return null;
            throw e;
        }
    }

    private <T> T await(CompletableFuture<T> call) throws IOException, InterruptedException {
        try {
            return call.get();
        } catch (InterruptedException e) {
            owner.close();   // an interrupted caller leaves no request open
            throw e;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (stopped()) throw new IOException("the request was stopped", cause);
            if (cause instanceof IOException io) throw io;
            if (cause instanceof InterruptedException ie) throw ie;
            if (cause instanceof RuntimeException re) throw re;
            throw new IOException(cause);
        }
    }

    @Override
    public void close() {
        registration.close();
        owner.close();
        state.closeBody();   // the actor is closed: nothing else reads the body
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable> T rethrow(Throwable t) throws T {
        throw (T) t;
    }
}
