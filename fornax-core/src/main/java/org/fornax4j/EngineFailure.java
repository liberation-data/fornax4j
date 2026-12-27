package org.fornax4j;

import java.util.OptionalInt;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * An engine's failure as its message carries it, {@code llama chat failed (rc=2): the prompt is ...}: whether the
 * request caused it, and what it says without the code. Fornax4j Server answers a request's fault with a 400 and the
 * in-process providers with an {@link IllegalArgumentException}, the same message in both; one reading of the codes,
 * so the two can't come to disagree about one.
 */
public final class EngineFailure {
    private EngineFailure() {}

    /**
     * The code where an engine writes it, at its message's start after a few words of its own and before its own text
     * ({@code llama chat failed (rc=2): }, {@code jitllm (rc=7): }): never an {@code (rc=N)} further on, in a file's
     * name or the text of a model's reply that a message quotes (#1059). Group 2 is the {@code ": "} its text follows.
     */
    private static final Pattern RC = Pattern.compile("^[\\w ]*\\(rc=(\\d+)\\)(: )?");

    /** The codes a request causes: 2, a prompt longer than the context; 6, a schema the grammar can't take; 7, bad input. */
    private static final Set<Integer> BY_REQUEST = Set.of(2, 6, 7);

    /** The code a prompt longer than the context fails with, which OpenAI clients check for to trim a conversation. */
    public static final int CONTEXT_EXCEEDED = 2;

    /**
     * The code a chat fails with when the model's reply can't be read in its chat format (a tool call in a form the
     * parser doesn't know, say): the model's failure, not the request's, which the same request may not meet when
     * sent again. Fornax4j Server answers it with a 500 ({@code server_error}, code {@code model_reply_unreadable}),
     * never a 400, so that a client doesn't take its request for a bad one (#1059).
     */
    public static final int REPLY_UNREADABLE = 18;

    /** The engine's return code, where it writes it at its message's start, or none for a failure that carries none. */
    public static OptionalInt code(Throwable e) {
        Matcher m = RC.matcher(String.valueOf(e.getMessage()));
        return m.lookingAt() ? OptionalInt.of(Integer.parseInt(m.group(1))) : OptionalInt.empty();
    }

    /** Whether the request caused it (its code is one of {@link #BY_REQUEST}), rather than the engine or the machine. */
    public static boolean byRequest(Throwable e) {
        OptionalInt c = code(e);
        return c.isPresent() && BY_REQUEST.contains(c.getAsInt());
    }

    /**
     * Whether the model's reply couldn't be read in its chat format (its code is {@link #REPLY_UNREADABLE}); never for a
     * gate's refusal ({@link org.fornax4j.api.RefusedException}), whatever its reason says, as {@link #typed} reads it.
     */
    public static boolean replyUnreadable(Throwable e) {
        if (e instanceof org.fornax4j.api.RefusedException) return false;
        OptionalInt c = code(e);
        return c.isPresent() && c.getAsInt() == REPLY_UNREADABLE;
    }

    /** Its message without the {@code "engine (rc=N): "} before it: what to tell the caller. */
    public static String withoutCode(Throwable e) {
        String m = String.valueOf(e.getMessage());
        Matcher c = RC.matcher(m);
        return c.lookingAt() && c.group(2) != null ? m.substring(c.end()) : m;
    }

    /**
     * An engine's failure as the exception its request's fault is: a prompt longer than the context
     * ({@link #CONTEXT_EXCEEDED}) as a {@link ContextFullException}, fornax-api's type of it, and the request's other
     * faults ({@link #byRequest}) as an {@link IllegalArgumentException}, each with the engine's message without its
     * code and the engine's failure as its cause, which keeps the code. Any other failure, the engine's or the
     * machine's, is returned as it is, as is a gate's refusal ({@link org.fornax4j.api.RefusedException}), whatever
     * its reason says.
     * <p>
     * A model's own calls (fornax-llama's {@code LlamaModel.chat}, say) throw the engine's {@link IllegalStateException}
     * with its code, for a server to read; the providers give their callers the typed exceptions through this. It is
     * public for code that runs an engine's model directly, such as Fornax4j Studio's server, so that its callers get
     * the same types as a provider's, or a server's {@code context_length_exceeded} through fornax-api, without a copy of
     * the codes to drift from these.
     *
     * @param e what the engine's call threw
     * @return the exception to throw in its place: a new one for the request's fault, else {@code e}
     */
    public static RuntimeException typed(IllegalStateException e) {
        if (e instanceof org.fornax4j.api.RefusedException || !byRequest(e)) return e;   // a gate's, whatever its reason says
        String message = withoutCode(e);
        return code(e).getAsInt() == CONTEXT_EXCEEDED ? new ContextFullException(message, e)
                : new IllegalArgumentException(message, e);
    }
}
