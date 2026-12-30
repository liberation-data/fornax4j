package org.fornax4j.api.internal;

import org.fornax4j.api.ChatDelta;
import org.fornax4j.api.Reply;
import org.fornax4j.api.TokenLogprob;
import org.fornax4j.api.ToolCall;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.regex.Pattern;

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
 * <p>For a request with logprobs, a piece of the answer goes on with the tokens it finishes
 * ({@link ChatDelta#logprobs()}), and the reply has those the pieces had, so that the pieces' tokens, joined, are the
 * reply's: from a server, each chunk's own ({@link #content(String, List)}); in-process, the engine's, lined up with the
 * pieces by their bytes ({@link #engineLogprobs}, {@link ContentTokens}).
 *
 * <p>A load ({@link #loading}, {@link #loaded}) goes on to the callback too, and restarts the generation's clock, so
 * that the reply's first token and tokens a second are the model's, not its load's ({@link Reply}). The callback's
 * exception for a load is kept, not thrown: the load is the pool's, which would take it for a model that failed to
 * load, so the work throws it ({@link #rethrow}) once it has its model, before generating anything.
 *
 * <p>Internal: it is public only so Fornax's own modules can share it, and may change in any release.
 */
public final class ChatAssembly {
    private final Consumer<ChatDelta> onDelta;
    private final long start = System.nanoTime();
    private long generating = start;   // when generating began: the call, or the end of its model's load
    private long first;
    private final StringBuilder text = new StringBuilder(), reasoning = new StringBuilder();
    private final TreeMap<Integer, String[]> calls = new TreeMap<>();   // index -> id, name, arguments so far
    private final ContentTokens engineTokens = new ContentTokens();   // in-process: the engine's, by the pieces' bytes
    private final List<TokenLogprob> pending = new ArrayList<>();    // tokens for the next piece of the answer
    private final List<TokenLogprob> logprobs = new ArrayList<>();   // tokens given on with the pieces, for the reply
    private String finish;
    private int promptTokens, completionTokens;
    private volatile boolean cancelled;
    private volatile Throwable failed;

    /** Times the reply from now: what the caller waits for begins with the call. */
    public ChatAssembly(Consumer<ChatDelta> onDelta) { this.onDelta = Objects.requireNonNull(onDelta, "onDelta"); }

    /**
     * No new piece goes on from now: the caller has cancelled. One already being given to the callback may still arrive,
     * as this takes no lock (the thread giving it holds it, and a callback that blocks would hold the canceller too).
     */
    public void cancel() { cancelled = true; }

    /** Whether the caller has cancelled: work not yet started needn't be. */
    public boolean cancelled() { return cancelled; }

    /** A piece of the answer, with the engine's tokens it finishes where the engine gave some ({@link #engineLogprobs}). */
    public synchronized void content(String piece) { content(piece, null); }

    /**
     * A piece of the answer and its tokens (null for none), as a server's chunk has them in its {@code logprobs}: they
     * go on with it, and with the engine's it finishes. Tokens with no piece (an empty one) go on with the next.
     */
    public synchronized void content(String piece, List<TokenLogprob> tokens) {
        if (tokens != null) pending.addAll(tokens);
        if (piece == null || piece.isEmpty()) return;
        pending.addAll(ContentTokens.of(engineTokens.sent(piece)));
        give(piece, false, text);
    }

    /**
     * The engine's tokens for the pieces of the answer that come next, a JSON array as OpenAI's
     * {@code logprobs.content} lists them: the piece after its {@code LOGPROBS_MARK}, for a request with logprobs. Each
     * goes on with the piece that brings its last byte.
     */
    public synchronized void engineLogprobs(String json) { engineTokens.add(json); }

    /** A piece of the reasoning. */
    public synchronized void reasoning(String piece) { give(piece, true, reasoning); }

    private void give(String piece, boolean isReasoning, StringBuilder into) {
        if (piece == null || piece.isEmpty() || cancelled) return;
        if (first == 0) first = System.nanoTime();
        into.append(piece);
        List<TokenLogprob> tokens = List.of();
        if (!isReasoning && !pending.isEmpty()) {
            tokens = List.copyOf(pending);
            pending.clear();
            logprobs.addAll(tokens);
        }
        try {
            onDelta.accept(new ChatDelta(isReasoning ? ChatDelta.Kind.REASONING : ChatDelta.Kind.TEXT, piece,
                    Duration.ZERO, null, tokens));
        }
        catch (RuntimeException | Error e) { failed = e; throw e; }
    }

    /** The call's model isn't loaded, and loading it has begun. */
    public synchronized void loading() { loading(null); }

    /**
     * The call's model isn't loaded, and loading it has begun, as {@code report} says of it (null for no report): what
     * was unloaded to make room, and about how long it will take.
     */
    public synchronized void loading(org.fornax4j.api.LoadReport report) {
        reported = null;
        tell(ChatDelta.loading(report));
    }

    /** The report a server's stream sent before its load's comment ({@link LoadReports#comment}), until that comes. */
    private org.fornax4j.api.LoadReport reported;

    /**
     * The model has loaded, in {@code took} as the engine or the server timed it: the generation is timed from now, and
     * the reply's {@link Reply#load()} is the wait until now.
     */
    public synchronized void loaded(Duration took) {
        generating = System.nanoTime();
        tell(ChatDelta.loaded(took));
    }

    /**
     * What a Fornax4j Server streams, as a comment ({@code : fornax loading}), when a chat's model isn't loaded and
     * loading it begins. A comment, so that OpenAI's clients, which skip comments as server-sent events have them, are
     * told nothing they don't know.
     */
    public static final String LOADING_COMMENT = "fornax loading";

    /**
     * What it streams when the model has loaded, before generating, with the seconds the load took
     * ({@code : fornax loaded 3.214}): {@link #loadedComment}.
     */
    public static final String LOADED_COMMENT = "fornax loaded";

    private static final Pattern SECONDS = Pattern.compile("\\d{1,9}(\\.\\d{1,9})?");

    /** {@link #LOADED_COMMENT} with the seconds the load took, to the millisecond, as a server writes it. */
    public static String loadedComment(Duration took) {
        return String.format(Locale.ROOT, "%s %.3f", LOADED_COMMENT, took.toNanos() / 1e9);
    }

    /**
     * A comment a stream had (its text, after the colon), as the load's delta if it is a server's load comment: the one
     * place the client reads what {@link #LOADING_COMMENT} and {@link #loadedComment} write. A load time it can't read
     * makes it no load's comment, rather than a load of a time made up; so is any other comment (a keep-alive).
     *
     * A load's report ({@link LoadReports#comment}), which a server sends just before its load's comment, is kept, and
     * given on with the load's {@link ChatDelta.Kind#LOADING}; one that doesn't read is passed over.
     *
     * @return whether it was a load's comment, given on as {@link #loading} or {@link #loaded}
     */
    public synchronized boolean comment(String comment) {
        if (comment.startsWith(LoadReports.PREFIX)) {
            reported = LoadReports.fromComment(comment);
            return false;
        }
        String seconds = comment.startsWith(LOADED_COMMENT + " ")
                ? comment.substring(LOADED_COMMENT.length() + 1) : null;
        if (comment.equals(LOADING_COMMENT)) loading(reported);
        else if (seconds != null && SECONDS.matcher(seconds).matches())
            loaded(Duration.ofNanos(Math.round(Double.parseDouble(seconds) * 1e9)));
        else return false;
        return true;
    }

    private void tell(ChatDelta load) {
        if (cancelled || failed != null) return;   // a callback that threw has stopped the reply: tell it nothing more
        try { onDelta.accept(load); }
        catch (RuntimeException | Error e) { failed = e; }
    }

    /** Whether any reasoning has come as pieces: an engine that sends it whole at the end hasn't. */
    public synchronized boolean reasoningStreamed() { return !reasoning.isEmpty(); }

    /** The answer so far. */
    public synchronized String text() { return text.toString(); }

    /**
     * A piece of tool call {@code index}, in OpenAI's shape ({@code {"id", "function": {"name", "arguments"}}}), as a
     * stream's delta has it: its id and name, where this piece has them, and more of its arguments. It goes on to the
     * callback as a {@link ChatDelta.Kind#TOOL_CALL} with the call so far. The call's id is its first piece's, or one of
     * its own ({@link Requests#toolCallId}), kept from then on.
     */
    public synchronized void toolCall(int index, Object call) {
        String[] c = calls.computeIfAbsent(index, i -> new String[] {null, null, ""});
        boolean more = false;
        if (Json.get(call, "function", "name") instanceof String name && !name.isEmpty() && !name.equals(c[1])) {
            c[1] = name;
            more = true;
        }
        String arguments = arguments(Json.get(call, "function", "arguments"));
        if (arguments != null && !arguments.isEmpty()) {
            c[2] += arguments;
            more = true;
        }
        if (c[0] == null) c[0] = Requests.toolCallId(Json.get(call, "id") instanceof String id ? id : null);
        if (more && !cancelled) {
            if (first == 0) first = System.nanoTime();
            try { onDelta.accept(ChatDelta.toolCall(new ToolCall(c[0], c[1] == null ? "" : c[1], c[2]))); }
            catch (RuntimeException | Error e) { failed = e; throw e; }
        }
    }

    /**
     * A piece of a tool call as the native engine streams it, after its mark ({@code JsonChat.TOOL_CALL_MARK}):
     * {@code {"index", "name", "arguments"}} for a call's first, {@code {"index", "arguments"}} for the rest. One that
     * is neither (no index, a call before the one under way, or a new call with no name) is dropped, as a Fornax4j
     * Server drops it, so that one call's deltas stay before the next's.
     */
    public synchronized void enginePiece(String json) {
        EnginePiece p = EnginePiece.of(json, calls.size());
        if (p != null) toolCall(p.index(), Json.obj("function", Json.obj("name", p.name(), "arguments", p.arguments())));
    }

    /**
     * A tool call's piece as the native engine streams it ({@link #enginePiece}), read as both this and a Fornax4j
     * Server's stream take it, so that a call reads the same in-process and from a server.
     *
     * @param index     the call's
     * @param name      for a piece that opens a call, its name; null for more of the call under way's arguments
     * @param arguments more of its arguments, perhaps empty
     */
    public record EnginePiece(int index, String name, String arguments) {
        /**
         * The piece, given the calls {@code opened} so far; null for one dropped: no index, a call before the one under
         * way, or a new call with no name.
         */
        public static EnginePiece of(String json, int opened) {
            Object p = Json.parse(json);
            if (!(Json.get(p, "index") instanceof Number n)) return null;
            int index = n.intValue();
            String args = Json.get(p, "arguments") instanceof String s ? s : "";
            if (index == opened && Json.get(p, "name") instanceof String name && !name.isEmpty())
                return new EnginePiece(index, name, args);
            return opened > 0 && index == opened - 1 ? new EnginePiece(index, null, args) : null;
        }
    }

    /** Why the reply ended, once known; null says nothing. */
    public synchronized void finish(String reason) { if (reason != null) finish = reason; }

    /** The tokens the prompt and the reply took. */
    public synchronized void usage(int prompt, int completion) {
        promptTokens = prompt;
        completionTokens = completion;
    }

    /**
     * An engine's whole reply ({@code chatJson}'s {@code {"message", "finish_reason", "usage", "logprobs"}}) after its
     * pieces: the content it has beyond the pieces streamed (none, unless the engine streamed less), with its tokens
     * that weren't streamed, its reasoning if none came as pieces (an engine that doesn't stream it, as a server sends
     * it then), its tool calls, finish reason and usage.
     */
    public synchronized void engineReply(String json) {
        Object r = Json.parse(json);
        List<Object> tokens = Json.list(Json.get(r, "logprobs"));   // the streamed ones first, then those that weren't
        if (tokens != null && tokens.size() > engineTokens.added())
            engineTokens.add(new ArrayList<>(tokens.subList(engineTokens.added(), tokens.size())));
        if (Json.get(r, "message", "content") instanceof String content && content.startsWith(text.toString()))
            content(content.substring(text.length()));
        if (!reasoningStreamed() && Json.get(r, "message", "reasoning_content") instanceof String thought) reasoning(thought);
        List<Object> toolCalls = Json.list(Json.get(r, "message", "tool_calls"));
        int last = calls.isEmpty() ? -1 : calls.lastKey();   // the last call streamed, which may not be whole yet
        if (toolCalls != null) for (int i = 0; i < toolCalls.size(); i++) {
            // a call that wasn't streamed comes whole; of those that were, only the last can have more, as the engine
            // ends each before the next begins: as a server streams them, so a call reads the same from one
            Object call = toolCalls.get(i);
            if (!calls.containsKey(i)) toolCall(i, call);
            else if (i == last)
                toolCall(i, Json.obj("function", Json.obj("arguments",
                        argumentsBeyond(calls.get(i)[2], Json.get(call, "function", "arguments")))));
        }
        finish(Json.get(r, "finish_reason") instanceof String f ? f : null);
        usage(Json.whole(Json.get(r, "usage", "prompt_tokens")), Json.whole(Json.get(r, "usage", "completion_tokens")));
    }

    /**
     * What a streamed call's whole arguments (a string, or an object from an engine that parsed them) have beyond the
     * {@code streamed}: the rest, or nothing when they don't go on from them (an engine's partial parse only extends
     * them), as what was streamed has gone to the caller. {@link #engineReply} and a Fornax4j Server's stream both
     * finish the last streamed call with it, so that it reads the same in-process and from a server.
     */
    public static String argumentsBeyond(String streamed, Object whole) {
        String w = arguments(whole);
        return w != null && w.startsWith(streamed) ? w.substring(streamed.length()) : "";
    }

    /** A call's arguments as the model wrote them: a string, or (from an engine that parsed them) an object, written. */
    private static String arguments(Object arguments) {
        return arguments == null ? null : arguments instanceof String s ? s : Json.write(arguments);
    }

    /**
     * The reply, timed now; each tool call with an id of its own ({@link Requests#toolCallId}), and the tokens that
     * went on with the pieces: a token no piece finished (of an answer cut short) isn't among them.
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
                Duration.ofNanos(generating - start),
                Duration.ofNanos(Math.max(0, (first == 0 ? end : first) - generating)),   // 0 for a piece before a load
                Duration.ofNanos(end - start), logprobs);
    }

    /** Throws the callback's exception, if it threw one: what stopped the reply, rather than what the engine made of that. */
    public void rethrow() {
        Throwable t = failed;
        if (t instanceof RuntimeException e) throw e;
        if (t instanceof Error e) throw e;
    }

}
