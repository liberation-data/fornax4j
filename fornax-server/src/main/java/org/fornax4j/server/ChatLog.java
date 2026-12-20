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
 * caller or its key. Its figures, and the reply's {@code timings} ({@link #timings}), come from the request's
 * {@link CallTally}, which the engine call tells when its work starts and when it gives its first output, and from the
 * engine's usage.
 *
 * <p>The parts, in order: the model; the class its call ran at; how it ended ({@code finished}; {@code gone while
 * queued}, {@code reading}, {@code generating} or {@code sending}, for a client that left; {@code refused 400}, with
 * the status, for a request the server or the model refused; {@code failed 500}, with the status, for a failure, a
 * streamed reply's mid-stream one too); when it arrived
 * (UTC); then, each only where known: {@code queued}, its wait for its model and its turn of the GPU, and {@code load},
 * its model's load, if it loaded one; {@code prompt}, its prompt's tokens, {@code kept}, those kept from the model's
 * last chat ({@code usage.prompt_tokens_details.cached_tokens}); {@code read}, from its work's start to its first
 * output; {@code first}, from its arrival to its first output; {@code generated}, its reply's tokens; {@code total},
 * from its arrival to its end; and its parks at the GPU's gate and starved steps, as the request line has them.
 */
final class ChatLog {
    private final Instant arrived = Instant.now();
    private final long arrivedAt = System.nanoTime();
    private String model;
    private Object usage;          // the engine's, once it replied
    private long repliedAt = -1;   // when the engine's call returned (System.nanoTime)
    private Throwable failure;     // the first that ended it, if any

    /** The model the request named, once read; the log has it with spaces and control characters cut. */
    void model(String model) { this.model = model; }

    /** The engine's call has returned now, with its usage ({@code prompt_tokens} and so on). */
    void replied(Object usage) {
        this.usage = usage;
        repliedAt = System.nanoTime();
    }

    /** What ended it, the first said: a client gone, a refusal or a failure. */
    void failed(Throwable e) {
        if (failure == null) failure = e;
    }

    /**
     * llama-server's {@code timings} for the reply, from the tally and the engine's usage: {@code cache_n} (the
     * prompt's tokens kept), {@code prompt_n} (those read), {@code prompt_ms} (from the work's start to the first
     * output), {@code prompt_per_token_ms}, {@code prompt_per_second}, {@code predicted_n} (the reply's tokens),
     * {@code predicted_ms} (from the first output to the end), {@code predicted_per_token_ms} and
     * {@code predicted_per_second} (over the tokens after the first, which comes with the prompt's read). Null where
     * they aren't known: no engine call started, none gave an output, or it hasn't replied.
     */
    Map<String, Object> timings(CallTally tally) {
        if (tally == null || usage == null || tally.startedAt() < 0 || tally.firstOutputAt() < 0) return null;
        long prompt = count("prompt_tokens"), cached = Math.max(0, count("prompt_tokens_details", "cached_tokens"));
        long read = Math.max(0, prompt - cached), generated = Math.max(0, count("completion_tokens"));
        double promptMs = Math.max(0, tally.firstOutputAt() - tally.startedAt()) / 1e6;
        double predictedMs = Math.max(0, repliedAt - tally.firstOutputAt()) / 1e6;
        long steps = Math.max(0, generated - 1);
        return Json.obj("cache_n", cached, "prompt_n", read, "prompt_ms", promptMs,
                "prompt_per_token_ms", read > 0 ? promptMs / read : 0.0,
                "prompt_per_second", promptMs > 0 ? read * 1e3 / promptMs : 0.0,
                "predicted_n", generated, "predicted_ms", predictedMs,
                "predicted_per_token_ms", steps > 0 ? predictedMs / steps : 0.0,
                "predicted_per_second", predictedMs > 0 ? steps * 1e3 / predictedMs : 0.0);
    }

    /** The line, now: its end. */
    String line(CallTally tally) {
        long now = System.nanoTime();
        Priority ran = tally != null && tally.priority() != null ? tally.priority()
                : Priority.forCall(GpuClasses.priority(Capability.CHAT));
        StringBuilder b = new StringBuilder("chat ").append(name(model)).append(' ').append(ran.wire()).append(' ')
                .append(ending(failure, tally)).append(" arrived ").append(arrived.truncatedTo(ChronoUnit.MILLIS));
        boolean started = tally != null && tally.startedAt() >= 0, output = tally != null && tally.firstOutputAt() >= 0;
        if (started) {
            b.append(" queued ").append(seconds(tally.queued().toNanos()));
            if (!tally.loaded().isZero()) b.append(" load ").append(seconds(tally.loaded().toNanos()));
        }
        if (usage != null) {
            b.append(" prompt ").append(Math.max(0, count("prompt_tokens")));
            long kept = count("prompt_tokens_details", "cached_tokens");
            if (kept >= 0) b.append(" kept ").append(kept);
        }
        if (started && output) b.append(" read ").append(seconds(tally.firstOutputAt() - tally.startedAt()));
        if (output) b.append(" first ").append(seconds(tally.firstOutputAt() - arrivedAt));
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
     * or failed, one of 500 or more.
     */
    static String ending(Throwable failure, CallTally tally) {
        if (failure == null) return "finished";
        if (failure instanceof CancellationException)
            return "gone while " + (tally == null || tally.startedAt() < 0 ? "queued"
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
        model.codePoints().limit(200).forEach(c -> b.appendCodePoint(Character.isWhitespace(c)
                || Character.isISOControl(c) || Character.getType(c) == Character.FORMAT ? '_' : c));
        return b.toString();
    }

    /** A count from the engine's usage, -1 where it has none. */
    private long count(String... path) {
        return org.fornax4j.Json.get(usage, (Object[]) path) instanceof Number n ? n.longValue() : -1;
    }

    private static String seconds(long nanos) { return String.format(Locale.ROOT, "%.2fs", Math.max(0, nanos) / 1e9); }
}
