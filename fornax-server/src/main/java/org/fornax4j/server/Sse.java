package org.fornax4j.server;

import com.sun.net.httpserver.HttpExchange;
import org.fornax4j.http.ClientWatch;
import org.fornax4j.http.EventStream;

import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A streamed reply as OpenAI sends one: server-sent events of {@code data: <json>}, ending with {@code data: [DONE]},
 * written through an {@link EventStream} (shared with fornax-studio-server, as are its keep-alives).
 *
 * <p>The status and headers go out with the first event or comment, so a request that fails before anything is
 * streamed (a model the server won't load) still gets an error status. A write that fails means the client has gone:
 * {@code onGone} runs once (it stops the generation), and {@link #data} throws a CancellationException, which from a
 * model's callback stops the generation too. A client that closes the connection is noticed before anything is written
 * too ({@link ClientWatch}: while a long prompt is read, say), within about a tenth of a second, and {@code onGone} runs
 * then: whichever notices first runs it, and only once.
 */
final class Sse implements AutoCloseable {
    /** How often a silent stream is kept alive, and a client that has gone noticed (a test shortens it). */
    static volatile long keepAliveMillis = 3_000;

    private final EventStream stream;
    private final ClientWatch watch;

    Sse(HttpExchange exchange, Runnable onGone) {
        AtomicBoolean ran = new AtomicBoolean();
        Runnable once = () -> { if (ran.compareAndSet(false, true)) onGone.run(); };
        stream = new EventStream(exchange, keepAliveMillis, once);
        watch = ClientWatch.start(exchange, once);
    }

    /**
     * Gives up the stream before anything has been sent, so that the reply can be an ordinary one (an error with its
     * status). False once something has been sent: then a failure can only be reported in the stream.
     */
    boolean abandon() { return stream.abandon(); }

    /** One event; throws a CancellationException if the client has gone. */
    void data(Object json) {
        if (!stream.write("data: " + Json.write(json) + "\n\n")) throw new CancellationException("the client has gone");
    }

    /**
     * A comment ({@code : text}), which OpenAI's clients skip, as server-sent events have them: for what only Fornax's
     * own client reads. Unlike {@link #data} it doesn't throw for a client that has gone: {@code onGone} has stopped the
     * work already, and a comment is written from where an exception would be taken for the work's own failure (a
     * model's load).
     */
    void comment(String text) { stream.write(": " + text + "\n\n"); }

    /** The end of the stream. */
    void done() { stream.write("data: [DONE]\n\n"); }

    @Override public void close() {
        watch.close();
        stream.close();
    }
}
