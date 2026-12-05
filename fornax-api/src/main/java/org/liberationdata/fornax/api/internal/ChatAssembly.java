package org.liberationdata.fornax.api.internal;

import org.liberationdata.fornax.api.ChatDelta;
import org.liberationdata.fornax.api.Reply;
import org.liberationdata.fornax.api.ToolCall;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * One streamed chat reply put together, in-process and from a Fornax4j Server alike, so that the two give the caller
 * the same pieces and the same {@link Reply}: each piece goes on to the caller's callback as it comes and is kept,
 * the tool calls are put together from their pieces by index (as OpenAI's stream splits them), and the times are taken
 * here, where the call is made. The reply's text and reasoning are the pieces given, joined, so they are what the
 * caller saw.
 *
 * <p>An exception from the callback is kept, as well as thrown on: an engine that swallows it (a model with slots
 * cancels the subscription and returns the text so far) can't then pass a reply off as whole, as {@link #reply} throws
 * it. Once {@link #cancel}led, no new piece goes on; one already being given to the callback, on the engine's or the
 * stream's thread, may still arrive.
 *
 * <p>Internal: it is public only so Fornax's own modules can share it, and may change in any release.
 */
public final class ChatAssembly {
    private final Consumer<ChatDelta> onDelta;
    private final long start = System.nanoTime();
    private long first;
    private final StringBuilder text = new StringBuilder(), reasoning = new StringBuilder();
    private final Map<Integer, String[]> calls = new TreeMap<>();   // index -> id, name, arguments so far
    private String finish;
    private int promptTokens, completionTokens;
    private volatile boolean cancelled;
    private volatile Throwable failed;

    /** Times the reply from now. */
    public ChatAssembly(Consumer<ChatDelta> onDelta) { this.onDelta = Objects.requireNonNull(onDelta, "onDelta"); }

    /**
     * No new piece goes on from now: the caller has cancelled. One already being given to the callback may still arrive,
     * as this takes no lock (the thread giving it holds it, and a callback that blocks would hold the canceller too).
     */
    public void cancel() { cancelled = true; }

    /** Whether the caller has cancelled: work not yet started needn't be. */
    public boolean cancelled() { return cancelled; }

    /** A piece of the answer. */
    public synchronized void content(String piece) { give(piece, false, text); }

    /** A piece of the reasoning. */
    public synchronized void reasoning(String piece) { give(piece, true, reasoning); }

    private void give(String piece, boolean isReasoning, StringBuilder into) {
        if (piece == null || piece.isEmpty() || cancelled) return;
        if (first == 0) first = System.nanoTime();
        into.append(piece);
        try { onDelta.accept(new ChatDelta(piece, isReasoning)); }
        catch (RuntimeException | Error e) { failed = e; throw e; }
    }

    /** Whether any reasoning has come as pieces: an engine that sends it whole at the end hasn't. */
    public synchronized boolean reasoningStreamed() { return !reasoning.isEmpty(); }

    /** The answer so far. */
    public synchronized String text() { return text.toString(); }

    /**
     * A piece of tool call {@code index}: its id and name, where this piece has them, and more of its arguments (any of
     * them null where the piece hasn't it).
     */
    public synchronized void toolCall(int index, String id, String name, String arguments) {
        String[] c = calls.computeIfAbsent(index, i -> new String[] {null, null, ""});
        if (id != null && !id.isEmpty()) c[0] = id;
        if (name != null && !name.isEmpty()) c[1] = name;
        if (arguments != null) c[2] += arguments;
    }

    /** Why the reply ended, once known; null says nothing. */
    public synchronized void finish(String reason) { if (reason != null) finish = reason; }

    /** The tokens the prompt and the reply took. */
    public synchronized void usage(int prompt, int completion) {
        promptTokens = prompt;
        completionTokens = completion;
    }

    /**
     * An engine's whole reply ({@code chatJson}'s {@code {"message", "finish_reason", "usage"}}) after its pieces: the
     * content it has beyond the pieces streamed (none, unless the engine streamed less), its reasoning if none came as
     * pieces (an engine that doesn't stream it, as a server sends it then), its tool calls, finish reason and usage.
     */
    public synchronized void engineReply(String json) {
        Object r = Json.parse(json);
        if (Json.get(r, "message", "content") instanceof String content && content.startsWith(text.toString()))
            content(content.substring(text.length()));
        if (!reasoningStreamed() && Json.get(r, "message", "reasoning_content") instanceof String thought) reasoning(thought);
        List<Object> toolCalls = Json.list(Json.get(r, "message", "tool_calls"));
        if (toolCalls != null) for (int i = 0; i < toolCalls.size(); i++) {
            Object c = toolCalls.get(i);
            toolCall(i, Json.get(c, "id") instanceof String id ? id : null,
                    Json.get(c, "function", "name") instanceof String n ? n : null, arguments(Json.get(c, "function", "arguments")));
        }
        finish(Json.get(r, "finish_reason") instanceof String f ? f : null);
        usage(whole(Json.get(r, "usage", "prompt_tokens")), whole(Json.get(r, "usage", "completion_tokens")));
    }

    /** A call's arguments as the model wrote them: a string, or (from an engine that parsed them) an object, written. */
    public static String arguments(Object arguments) {
        return arguments == null ? null : arguments instanceof String s ? s : Json.write(arguments);
    }

    /**
     * The reply, timed now; each tool call with an id of its own ({@link Requests#toolCallId}).
     *
     * @throws RuntimeException the callback's exception, or Error, if it threw one
     */
    public synchronized Reply reply() {
        rethrow();
        long end = System.nanoTime();
        List<ToolCall> out = new ArrayList<>();
        for (String[] c : calls.values())
            out.add(new ToolCall(Requests.toolCallId(c[0]), c[1] == null ? "" : c[1], c[2].isEmpty() ? "{}" : c[2]));
        return new Reply(text.toString(), reasoning.toString(), out, finish, promptTokens, completionTokens,
                Duration.ofNanos((first == 0 ? end : first) - start), Duration.ofNanos(end - start));
    }

    /** Throws the callback's exception, if it threw one: what stopped the reply, rather than what the engine made of that. */
    public void rethrow() {
        Throwable t = failed;
        if (t instanceof RuntimeException e) throw e;
        if (t instanceof Error e) throw e;
    }

    private static int whole(Object n) { return n instanceof Number x ? x.intValue() : 0; }
}
