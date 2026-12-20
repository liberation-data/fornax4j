package org.fornax4j.server;

import org.fornax4j.GpuClasses;
import org.fornax4j.api.Capability;
import org.fornax4j.api.Priority;
import org.fornax4j.internal.CallTally;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;

/**
 * One chat request's line in the server's log, said when it ends, for telling why a turn was slow (#1086):
 * {@code chat qwen3-4b interactive finished arrived 2026-12-21T09:14:03.120Z queued 0.00s prompt 25830 kept 25000
 * read 4.21s first 4.35s generated 312 total 9.80s parked 3.0s/2 starved 1}. Never the request's content, its
 * caller or its key.
 *
 * <p>What the engine measures comes from the engine: its usage's token counts, and its {@code timings}, llama-server's
 * (fornax-llama's engine times a request's prompt read and its generation as llama-server's slots do), which the reply
 * carries on as they are. What only the server knows is the server's: when the request arrived, its wait for its
 * model and its turn of the GPU, and its model's load, from the request's {@link CallTally}, which also tells, for a
 * client that went away, where its call was then.
 *
 * <p>The parts, in order: the model; the class its call ran at; how it ended ({@code finished}; {@code gone while
 * queued}, {@code reading}, {@code generating} or {@code sending}, for a client that left; {@code refused 400}, with
 * the status, for a request the server or the model refused; {@code failed 500}, with the status, for a failure, a
 * streamed reply's mid-stream one too); when it arrived (UTC); then, each only where known: {@code queued}, its wait
 * for its model and its turn of the GPU, and {@code load}, its model's load, if it loaded one; {@code prompt}, its
 * prompt's tokens, {@code kept}, those kept from the model's last chat
 * ({@code usage.prompt_tokens_details.cached_tokens}); {@code read}, the engine's {@code prompt_ms}; {@code first},
 * from its arrival to its first token (its end less the engine's {@code predicted_ms}); {@code generated}, its reply's
 * tokens; {@code total}, from its arrival to its end; and its parks at the GPU's gate and starved steps, as the request
 * line has them. {@code first} less {@code queued}, {@code load} and {@code read} is the time before the engine began
 * to read the prompt: the template's rendering, and on a model with slots its wait for one.
 */
final class ChatLog {
    private final Instant arrived = Instant.now();
    private final long arrivedAt = System.nanoTime();
    private String model;
    private Object usage;          // the engine's, once it replied
    private Map<String, Object> timings;   // the engine's, if it gave them
    private long repliedAt = -1;   // when the engine's call returned (System.nanoTime)
    private Throwable failure;     // the first that ended it, if any

    /** The model the request named, once read; the log has it with spaces and control characters cut. */
    void model(String model) { this.model = model; }

    /**
     * The engine's call has returned now, with its reply: its usage ({@code prompt_tokens} and so on) and, from an
     * engine that times its requests, its {@code timings}.
     */
    void replied(Map<String, Object> reply) {
        usage = reply.get("usage");
        timings = Json.map(reply.get("timings"));
        repliedAt = System.nanoTime();
    }

    /** What ended it, the first said: a client gone, a refusal or a failure. */
    void failed(Throwable e) {
        if (failure == null) failure = e;
    }

    /**
     * The reply's {@code timings}, llama-server's: the engine's, as it measured them (fornax_llama.cpp:
     * {@code cache_n}, {@code prompt_n}, {@code prompt_ms}, {@code predicted_n}, {@code predicted_ms} and their rates).
     * Null for an engine that gives none (jitllm), or before it replied.
     */
    Map<String, Object> timings() { return timings; }

    /** The line, now: its end. */
    String line(CallTally tally) {
        long now = System.nanoTime();
        Priority ran = tally != null && tally.priority() != null ? tally.priority()
                : Priority.forCall(GpuClasses.priority(Capability.CHAT));
        StringBuilder b = new StringBuilder("chat ").append(name(model)).append(' ').append(ran.wire()).append(' ')
                .append(ending(failure, tally, repliedAt >= 0)).append(" arrived ").append(arrived.truncatedTo(ChronoUnit.MILLIS));
        boolean started = tally != null && tally.startedAt() >= 0;
        double readMs = millis("prompt_ms"), predictedMs = millis("predicted_ms");
        if (started) {
            b.append(" queued ").append(seconds(tally.queued().toNanos()));
            if (!tally.loaded().isZero()) b.append(" load ").append(seconds(tally.loaded().toNanos()));
        }
        if (usage != null) {
            b.append(" prompt ").append(Math.max(0, count("prompt_tokens")));
            long kept = count("prompt_tokens_details", "cached_tokens");
            if (kept >= 0) b.append(" kept ").append(kept);
        }
        if (readMs >= 0) b.append(" read ").append(seconds((long) (readMs * 1e6)));
        if (predictedMs >= 0) b.append(" first ").append(seconds(repliedAt - arrivedAt - (long) (predictedMs * 1e6)));
        if (usage != null) b.append(" generated ").append(Math.max(0, count("completion_tokens")));
        b.append(" total ").append(seconds(now - arrivedAt));
        if (tally != null) {
            if (tally.parks() > 0)
                b.append(String.format(Locale.ROOT, " parked %.1fs/%d", tally.parked().toNanos() / 1e9, tally.parks()));
            if (tally.starvedSteps() > 0) b.append(" starved ").append(tally.starvedSteps());
        }
        return b.toString();
    }

    /**
     * How it ended: finished; a client gone, and where its call was then (queued, before its work started; reading,
     * before its first output; generating; or sending, its reply made, as it went out); refused, a status under 500;
     * or failed, one of 500 or more. {@code replied}: the engine had replied, so a client gone then (a stream's last
     * chunks) was gone while its reply went out.
     */
    static String ending(Throwable failure, CallTally tally, boolean replied) {
        if (failure == null) return "finished";
        if (failure instanceof CancellationException)
            return "gone while " + (replied ? "sending" : tally == null || tally.startedAt() < 0 ? "queued"
                    : tally.firstOutputAt() < 0 ? "reading" : "generating");
        // the reply made, but the client gone as it went out: a write that failed
        if (failure instanceof java.io.IOException
                || failure instanceof Base64Json.Cut c && c.getCause() instanceof java.io.IOException)
            return "gone while sending";
        int status = (failure instanceof ApiError a ? a : ApiError.server(failure)).status;
        return (status < 500 ? "refused " : "failed ") + status;
    }

    /** The model's name for the log: the request's own text, so no spaces or control characters, and not too long. */
    static String name(String model) {
        if (model == null || model.isEmpty()) return "-";
        StringBuilder b = new StringBuilder();
        // a no-break space too, which isWhitespace leaves
        model.codePoints().limit(200).forEach(c -> b.appendCodePoint(Character.isWhitespace(c) || Character.isSpaceChar(c)
                || Character.isISOControl(c) || Character.getType(c) == Character.FORMAT ? '_' : c));
        return b.toString();
    }

    /** One of the engine's timings, in milliseconds, -1 where it gave none. */
    private double millis(String name) {
        return timings != null && timings.get(name) instanceof Number n ? n.doubleValue() : -1;
    }

    /** A count from the engine's usage, -1 where it has none. */
    private long count(String... path) {
        return org.fornax4j.Json.get(usage, (Object[]) path) instanceof Number n ? n.longValue() : -1;
    }

    private static String seconds(long nanos) { return String.format(Locale.ROOT, "%.2fs", Math.max(0, nanos) / 1e9); }
}
