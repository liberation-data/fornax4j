package org.fornax4j.api;

import org.fornax4j.api.internal.ChatAssembly;
import org.fornax4j.api.internal.ContentTokens;
import org.fornax4j.api.internal.Decisions;
import org.fornax4j.api.internal.DownloadFailures;
import org.fornax4j.api.internal.Json;
import org.fornax4j.api.internal.Languages;
import org.fornax4j.api.internal.ProgressComments;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.api.internal.SpeechStream;
import org.fornax4j.api.internal.Wav;
import org.fornax4j.api.spi.LocalProvider;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * A Fornax4j Server, through its OpenAI-compatible routes: the remote side of each capability interface, and of
 * {@link Fornax#load} and the other model routes. Its errors become the local side's exceptions, by their status and
 * code, never by their words: a 404 {@code model_not_found} is {@link UnknownModelException}, a 400 on {@code model}
 * {@link ModelRefusedException}, a 400 {@code context_too_large} or {@code context_length_unsupported}
 * {@link ContextLengthException}, a 400 {@code context_length_exceeded} (a request longer than the model's context;
 * from a streamed chat, an error event with that code too) {@link ContextFullException}, any other 400 or 404
 * {@link ServerInvalidRequestException} (an {@link IllegalArgumentException}), a 409 {@code insufficient_memory}
 * {@link NoRoomException}, a 409 {@code model_not_loaded} {@link NotLoadedException} and a 409 {@code context_mismatch}
 * {@link ContextMismatchException}, a 429 {@link ServerBusyException} (with its {@code Retry-After}), a 401 or 403
 * {@link ServerRefusedException} (from every call, a streamed chat's included), a model that failed (a 503
 * or an error event with code {@code model_failed}) {@link ModelFailedException} with the server's message, which is
 * the in-process one, and an error event of type {@code invalid_request_error}
 * {@link ServerInvalidRequestException}. Any other error of the server's (another status, a 404
 * {@code download_route_off}, another error event) is {@link ServerFailedException}, carrying its status, code and
 * words; a success that isn't what was asked for (not
 * JSON, not a model, a chat completion, embeddings, a ranking, decisions or a transcription, not the images, the
 * speech, the song, the stems or the detections asked for) {@link UnexpectedReplyException}, in this client's words;
 * and a server that can't be reached, or is lost during a call, {@link ServerUnreachableException} (an
 * {@link UncheckedIOException}). Each names the server as {@link #shown} has it. The fields beside an error are read
 * where they are there, and are -1, 0 or null where they aren't: the code alone picks the exception. A load, pin or
 * estimate with a context size is asked only of a server whose {@code /health} says it takes one
 * ({@link #takesContextSizes}), else it is {@link UnsupportedByServerException} with nothing sent. A server from
 * before deciding lists no {@code decide} for its models, so a decision is refused as any missing trait is; one asked
 * of a model listed as deciding whose {@code POST /v1/decide} is a 404 (not {@code model_not_found}: a server without
 * the route) is an {@link UnsupportedByServerException} too. Once the
 * {@link Fornax} is closed, its models' calls, and calls it cut off, are a plain {@link IllegalStateException}.
 * An async chat is streamed, so that cancelling it stops the answer on the server, as it does in-process. An async
 * image, edit or song isn't (their routes have no stream), so cancelling it hangs up but leaves the server at work. A
 * video is a job on the server ({@code POST /v1/videos}), polled until it is done: cancelling it deletes the job, which
 * stops the server's work; so does fetching its clip, which frees the job's place and storage there at once rather than
 * an hour later, and so does {@link #close} for a job still followed. Every request is waited for as its
 * {@link FornaxConfig} says: to connect, for its reply to begin, and, once it has, for each read of its body to get a
 * byte, every body being read as a stream ({@link IdleBound}), which is what bounds a streamed chat; a bound run out is
 * {@link ServerUnreachableException}, naming it.
 */
final class RemoteServer {

    /**
     * The error code of a model that failed (a 503, or an error event mid-stream): {@link ModelFailedException}, with
     * the server's message as it is, which is the in-process one ({@link ModelFailedException#of}).
     */
    private static final String MODEL_FAILED = "model_failed";

    /** The error codes of a 404 for a model that isn't there, and the 409s for want of memory and of a load. */
    private static final String MODEL_NOT_FOUND = "model_not_found", INSUFFICIENT_MEMORY = "insufficient_memory",
            MODEL_NOT_LOADED = "model_not_loaded", DOWNLOAD_ROUTE_OFF = "download_route_off";

    /**
     * The error code of a context size other than the one the model is loaded with (a 409). Those of a size the model
     * can't have (a 400) are {@link ContextLengthException.Reason}'s.
     */
    private static final String CONTEXT_MISMATCH = "context_mismatch";

    /**
     * The error code of a request longer than the context its model was loaded with (OpenAI's, for a prompt too long):
     * {@link ContextFullException}, from a 400 or from an error event in a streamed chat, by the code alone, whatever
     * {@code param} says (a chat's is {@code messages}, a song's none).
     */
    private static final String CONTEXT_LENGTH_EXCEEDED = "context_length_exceeded";

    /**
     * {@code /health}'s flag for a server that takes a context size with a load or pin ({@code {"context_length": N}})
     * and answers an estimate: {@code "context_sizes": true}. A server from before sizes doesn't say it, and would load
     * the model at its {@code --ctx} and answer 200 to a sized load, the size silently dropped.
     */
    static final String CONTEXT_SIZES = "context_sizes";

    /**
     * {@code /health}'s field for how long the server keeps a model loaded unused: {@code "idle_minutes": N}, or
     * {@code null} for a server that never unloads one for being idle. A server from before it leaves the key out.
     */
    static final String IDLE_MINUTES = "idle_minutes";

    /**
     * What a server would say to offer live transcription ({@link Transcriber#listen}), which none does yet: the
     * feature an {@link UnsupportedByServerException} names for it.
     */
    static final String LISTEN = "listen";

    /**
     * What an {@link UnsupportedByServerException} names for {@link Decider#decide}, against a server that lists a model
     * as deciding but has no {@code POST /v1/decide}: it says so by answering the route with a 404 that isn't
     * {@code model_not_found}, as its health says nothing of routes. (A server from before deciding lists no
     * {@code decide}, so its models are refused as any missing trait is, before anything is sent.)
     */
    static final String DECIDE = "decide";

    /** How often a download under way is asked after ({@code GET /v1/models/{id}}). */
    static final Duration DOWNLOAD_POLL = Duration.ofMillis(500);

    /**
     * How many polls of a download in a row may fail as a passing fault before its follower says so ({@link #follow}):
     * the server lost for a moment (an I/O error, a timeout) or a proxy's 502, 503 or 504. Each waits twice as long as
     * the last, from {@link #DOWNLOAD_POLL}: some 15 seconds in all before the fourth retry's failure stands (#466).
     */
    static final int DOWNLOAD_POLL_RETRIES = 4;

    /** How often a video job is asked after ({@code GET /v1/videos/{id}}): a clip takes minutes. */
    static final Duration VIDEO_POLL = Duration.ofSeconds(1);

    /** The most of a video job's reply read: a job is a few hundred bytes of JSON. */
    static final int MAX_VIDEO_JOB_BYTES = 64 << 10;

    /**
     * The largest clip taken from a server, in bytes: 1 GiB, far more than an H.264 clip of LTX's lengths takes, so that
     * a server (or something at its address) can't make this client hold more.
     */
    static final long MAX_VIDEO_BYTES = 1L << 30;

    /**
     * The most a server's stream may send in one event, or in one line, in bytes, unless {@link FornaxConfig} sets it
     * ({@code fornax.stream.max.event.mb}): 64 MiB. The largest event a Fornax4j Server sends is a piece of streamed
     * speech, its audio as base64 16-bit PCM: some 8 minutes of one unsplit piece at 48 kHz, where a piece is a sentence
     * or a clause. An older server's whole speech in place of a stream is held to it too: some 11 minutes at 48 kHz.
     */
    static final long MAX_EVENT_BYTES = 64L << 20;

    /** The most of an error's body read where a reply is read bounded: an error is a few hundred bytes. */
    private static final int MAX_ERROR_BYTES = 64 << 10;

    /**
     * How long a video job's {@code DELETE} may take, or the config's request timeout if that is shorter: it is sent for
     * a job no one waits for any more, so it mustn't hold anything up. {@link #close} waits at most this long for all of
     * its own together.
     */
    static final Duration VIDEO_DELETE_TIMEOUT = Duration.ofSeconds(2);

    /**
     * How long {@code /health} may take to begin its reply, or the config's request timeout if that is shorter: it is a
     * few fields the server has at hand, so a server that takes longer has stalled, whatever a long request timeout
     * allows the work routes.
     */
    static final Duration HEALTH_TIMEOUT = Duration.ofMinutes(1);

    /** The error code of a video job deleted, or expired, on the server: its {@code GET} a 404. */
    private static final String VIDEO_NOT_FOUND = "video_not_found";

    private final URI base;   // ends in /v1
    /** {@link #base} as messages show it: never its user info, query or fragment ({@link FornaxConfig#shown}). */
    private final String shown;
    private final Secret apiKey;
    /** How long to wait to connect, for a reply to begin, and between a reply's bytes ({@link FornaxConfig}). */
    private final FornaxConfig.Timeouts timeouts;
    private final HttpClient http;
    /**
     * The server's {@code /health}, as it answered ({@link #health()}): empty for a server without one; null until it
     * has answered. Asked once, not before each sized call: what a server takes, and its idle timeout, are fixed for as
     * long as it runs, and a client that offers a size asks before each offer. Only an answer is kept, never a failure
     * to ask.
     */
    private volatile Map<String, Object> health;
    private volatile boolean closed;
    /** The most a stream may send in one event or line, and an older server's whole speech: {@link #MAX_EVENT_BYTES}, or set. */
    private final long maxEvent;
    /** How often a video job is asked after: {@link #VIDEO_POLL}, or a test's. */
    private volatile Duration videoPoll = VIDEO_POLL;
    /**
     * The video jobs posted and not yet let go of ({@link #letGo}): followed, or being deleted. {@link #close} deletes
     * those left, so that a client closed mid-clip doesn't leave the server making it.
     */
    private final Set<String> videoJobs = ConcurrentHashMap.newKeySet();

    /** With the default timeouts ({@link FornaxConfig.Timeouts#DEFAULT}) and stream cap ({@link #MAX_EVENT_BYTES}). */
    RemoteServer(URI server, Secret apiKey) { this(server, apiKey, FornaxConfig.Timeouts.DEFAULT, MAX_EVENT_BYTES); }

    /** {@code maxEvent} is the most a stream may send in one event or line, in bytes ({@link #MAX_EVENT_BYTES}). */
    RemoteServer(URI server, Secret apiKey, FornaxConfig.Timeouts timeouts, long maxEvent) {
        if (maxEvent <= 0) throw new IllegalArgumentException("a stream's cap must be positive, not " + maxEvent);
        this.maxEvent = maxEvent;
        String s = server.toString().replaceAll("/+$", "");
        this.base = URI.create(s.endsWith("/v1") ? s : s + "/v1");
        this.shown = FornaxConfig.shown(base.toString());
        this.apiKey = apiKey;
        this.timeouts = Objects.requireNonNull(timeouts, "timeouts");
        this.http = HttpClient.newBuilder().connectTimeout(timeouts.connect()).build();
    }

    URI base() { return base; }

    /** The timeouts it waits by, as its config gave them: for tests. */
    FornaxConfig.Timeouts timeouts() { return timeouts; }

    /** How often a video job is asked after: for tests, which don't wait a second a poll. */
    void videoPoll(Duration every) { this.videoPoll = Objects.requireNonNull(every, "every"); }

    /**
     * For {@link Fornax#close}: its models refuse calls from now on, the video jobs it still follows are deleted on the
     * server (best effort, waited for at most {@link #videoDeleteTimeout}), and calls under way are cut off.
     */
    void close() {
        if (closed) return;
        closed = true;
        CompletableFuture<?>[] deletes = videoJobs.stream()
                .map(id -> http.sendAsync(videoDelete(id), HttpResponse.BodyHandlers.discarding()))
                .toArray(CompletableFuture<?>[]::new);
        try { CompletableFuture.allOf(deletes).get(videoDeleteTimeout().toMillis(), TimeUnit.MILLISECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        catch (ExecutionException | TimeoutException e) { /* gone or unreachable: the server expires it in an hour */ }
        http.shutdownNow();
    }

    private void checkOpen() {
        if (closed) throw new IllegalStateException("this Fornax is closed");
    }

    /** The model by this name on the server, its traits asked for now: a name it doesn't have fails here. */
    Model open(String id) {
        Map<String, Object> m = Json.map(json(get(modelPath(id))));
        if (info(m) == null) throw notA("a model");
        return new RemoteModel(id, traits(m));
    }

    /**
     * {@code models/{id}}, the id encoded whole, its slashes too ({@code org%2Fname%3ATAG}): the server decodes the
     * path before it reads the id, as everything after {@code /v1/models/} (and, for a model route, before its last
     * segment), so a reference's slashes and colons, and anything else, come through as they were.
     */
    static String modelPath(String id) {
        return "models/" + URLEncoder.encode(id, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /**
     * {@code action} on the model, through the server's model routes ({@code POST /v1/models/{id}/load}, {@code /unload}
     * and {@code /pin}, and {@code DELETE /v1/models/{id}/pin}), with this server's key: the model as the route's 200
     * gives it, which is as {@code GET /v1/models} lists it. A load or pin with a context size sends it as the body's
     * {@code context_length}, to a server that says it takes one ({@link #needContextSizes}); without one, no body, as
     * a server from before sizes takes it.
     */
    ModelInfo manage(String id, LocalProvider.Action action, int contextLength) {
        if (contextLength > 0) needContextSizes();
        String path = modelPath(id) + switch (action) {
            case LOAD -> "/load";
            case UNLOAD -> "/unload";
            case PIN, UNPIN -> "/pin";
        };
        var req = contextLength > 0 ? post(path, Json.obj("context_length", contextLength))
                : request(path).method(action == LocalProvider.Action.UNPIN ? "DELETE" : "POST",
                        HttpRequest.BodyPublishers.noBody()).build();
        ModelInfo m = info(Json.map(json(req)));
        if (m == null) throw notA("a model");
        return m;
    }

    /**
     * What the server says loading the model with each size would take ({@code GET /v1/models/{id}/estimate}, each size
     * a {@code context_length} parameter), in the order asked, of a server that says it takes sizes
     * ({@link #needContextSizes}). An answer that isn't one estimate a size, in order, each saying whether a load and a
     * pin fit, is the server's fault.
     */
    List<ContextEstimate> estimate(String id, List<Integer> contextLengths) {
        needContextSizes();
        StringBuilder query = new StringBuilder();
        for (int n : contextLengths) query.append(query.isEmpty() ? "?" : "&").append("context_length=").append(n);
        List<Object> answer = Json.list(json(get(modelPath(id) + "/estimate" + query)));
        if (answer == null || answer.size() != contextLengths.size())
            throw notA("an estimate for each size");
        List<ContextEstimate> out = new ArrayList<>();
        for (int i = 0; i < answer.size(); i++) {
            Map<String, Object> e = Json.map(answer.get(i));
            if (e == null || !(e.get("context_length") instanceof Number n) || n.intValue() != contextLengths.get(i)
                    || !(e.get("fits") instanceof Boolean fits) || !(e.get("pin_fits") instanceof Boolean pinFits))
                throw notA("an estimate for each size");
            // the totals a server may leave out (a caller its policy doesn't let observe it): -1, never 0
            out.add(new ContextEstimate(n.intValue(), size(e.get("memory_bytes")), fits, total(e.get("budget_bytes")),
                    total(e.get("available_bytes")), fits ? null : reason(e.get("reason")), pinFits,
                    pinFits ? null : reason(e.get("pin_reason")), total(e.get("pin_cap_bytes")),
                    total(e.get("pinned_bytes"))));
        }
        return List.copyOf(out);
    }

    /** An estimate's reason by the code a server gave, or null for one this client doesn't know (or none). */
    private static ContextEstimate.Reason reason(Object code) {
        return code instanceof String c ? ContextEstimate.Reason.of(c) : null;
    }

    /**
     * Whether the server takes a context size with a load or pin, and answers an estimate: its {@code GET /health}
     * says {@code "context_sizes": true}. A server without the flag, or without a health route, is older than sizes.
     *
     * @throws ServerRefusedException as {@link #health()} throws it, and the rest likewise
     */
    boolean takesContextSizes() { return Boolean.TRUE.equals(health().get(CONTEXT_SIZES)); }

    /**
     * Whether the server's {@code GET /health} says its idle timeout ({@code idle_minutes}, a number or null): false
     * for a server from before it, or without a health route.
     *
     * @throws ServerRefusedException as {@link #health()} throws it, and the rest likewise
     */
    boolean reportsIdleTimeout() { return health().containsKey(IDLE_MINUTES); }

    /**
     * How long the server keeps a model loaded unused, as its {@code /health} says ({@code "idle_minutes": N}); empty
     * for a server that never unloads one for being idle ({@code null}).
     *
     * @throws UnsupportedByServerException for a server that doesn't say ({@link #reportsIdleTimeout})
     * @throws UnexpectedReplyException     for a value that isn't a positive number or null
     * @throws ServerRefusedException       as {@link #health()} throws it, and the rest likewise
     */
    Optional<Duration> idleTimeout() {
        Map<String, Object> h = health();
        if (!h.containsKey(IDLE_MINUTES))
            throw new UnsupportedByServerException(shown + " doesn't say how long it keeps an idle model loaded: its "
                    + "/health has no \"" + IDLE_MINUTES + "\", as a Fornax4j Server from before it hasn't. Upgrade the "
                    + "server, or ask reportsIdleTimeout() first", shown, IDLE_MINUTES);
        Object minutes = h.get(IDLE_MINUTES);
        if (minutes == null) return Optional.empty();
        if (!(minutes instanceof Number n) || !(n.doubleValue() > 0) || Double.isInfinite(n.doubleValue()))
            throw notA("an idle timeout in minutes");
        return Optional.of(Duration.ofMillis(Math.round(n.doubleValue() * 60_000)));
    }

    /**
     * The server's {@code GET /health}, asked with this server's key the first time and its answer kept
     * ({@link #health}): empty for a server without a health route (a 404), which is older than every field in it.
     *
     * @throws ServerRefusedException   for a health refused for the key
     * @throws UnexpectedReplyException for a health that isn't a JSON object
     * @throws UncheckedIOException     for a server that can't be reached; nothing is kept, so the next call asks again
     */
    private Map<String, Object> health() {
        Map<String, Object> known = health;
        if (known != null) return known;
        Answer res = send(request(healthUri()).timeout(shorter(HEALTH_TIMEOUT)).GET().build());
        Map<String, Object> said = res.statusCode() == 404 ? Map.of() : object(reply(res), "a health");
        health = said;
        return said;
    }

    /** The server's {@code /health}: beside {@link #base}'s {@code /v1}, under the same path. */
    private URI healthUri() {
        String b = base.toString();
        return URI.create(b.substring(0, b.length() - "/v1".length()) + "/health");
    }

    /**
     * Refuses a call with a context size, before anything is sent, on a server that doesn't say it takes one
     * ({@link #takesContextSizes}): it would drop the size and load the model at its own, and say nothing.
     */
    private void needContextSizes() {
        if (!takesContextSizes())
            throw new UnsupportedByServerException(shown + " takes no context size with a load, pin or estimate: its "
                    + "/health doesn't say \"" + CONTEXT_SIZES + "\": true, as a Fornax4j Server from before sizes "
                    + "doesn't. Load or pin without a size, or upgrade the server", shown, CONTEXT_SIZES);
    }

    /**
     * Downloads the model on the server ({@code POST /v1/models/{id}/download}), with this server's key: done at once
     * for its 200 (on disk already), failed at once where its answer already says why (a download that failed before
     * the server answered), else followed by asking for the model ({@code GET /v1/models/{id}}) every
     * {@link #DOWNLOAD_POLL} on a virtual thread, {@code progress} told what its listing says, until it is no longer
     * downloading: then done, or failed as its {@code state.error} says ({@link DownloadFailures}). A poll that fails
     * as a passing fault ({@link #passing}) is asked again, up to {@link #DOWNLOAD_POLL_RETRIES} times in a row, the
     * server's download going on meanwhile; past that, the download's result is that failure. Cancelling it is a
     * {@code DELETE /v1/models/{id}/download}, which stops the server's download and deletes its partial files. A
     * {@code progress} that throws is told no more, as in-process: its failure isn't the download's.
     */
    Download download(String id, Consumer<DownloadProgress> listener) {
        Consumer<DownloadProgress> progress = untilItThrows(listener);
        var req = request(modelPath(id) + "/download").POST(HttpRequest.BodyPublishers.noBody()).build();
        Map<String, Object> started = Json.map(json(req));
        ModelInfo m = info(started);
        if (m == null) throw notA("a model");
        var result = new CompletableFuture<ModelInfo>();
        RuntimeException failed = failure(started, m.id());   // it failed before the server answered
        if (failed != null) result.completeExceptionally(failed);
        else if (m.state() != ModelInfo.State.DOWNLOADING) return Download.done(m);
        else {
            tell(progress, m.id(), started);
            Thread.ofVirtual().name("fornax-download-" + m.id()).start(() -> follow(m.id(), progress, result));
        }
        return new Download(m.id(), result, () -> {
            // cancelled before the DELETE, so a poll that sees the download stopped by it doesn't take it for done
            result.completeExceptionally(new CancellationException(m.id() + "'s download was cancelled"));
            json(request(modelPath(m.id()) + "/download").DELETE().build());
        });
    }

    /** What a model's listing says its last download failed with ({@code state.error}), else null. */
    private static RuntimeException failure(Map<String, Object> listed, String id) {
        ModelInfo.DownloadError error = downloadError(listed, id);
        return error == null ? null : error.failure(id);
    }

    /**
     * Why a model's last download failed, as its listing says ({@code state.error}: {@code code} and {@code message}),
     * else null. A code the server leaves out is {@code download_failed}, and a message, that the download failed.
     */
    private static ModelInfo.DownloadError downloadError(Map<String, Object> listed, String id) {
        Map<String, Object> error = Json.map(Json.get(listed, "state", "error"));
        if (error == null) return null;
        return new ModelInfo.DownloadError(error.get("code") instanceof String c ? c : "download_failed",
                error.get("message") instanceof String msg ? msg : id + "'s download failed");
    }

    /** Asks after a download under way until it is done, failed or cancelled, or this is closed. */
    private void follow(String id, Consumer<DownloadProgress> progress, CompletableFuture<ModelInfo> result) {
        try {
            int failures = 0;
            while (!result.isDone()) {
                // a retry's longer wait in steps of one poll's, so a cancel or a close ends it as promptly as a poll's
                for (long n = 1L << failures; n > 0 && !result.isDone() && !closed; n--) Thread.sleep(DOWNLOAD_POLL);
                if (result.isDone()) return;   // cancelled while waiting
                Map<String, Object> listed;
                try { listed = Json.map(json(get(modelPath(id)))); }
                catch (UnknownModelException gone) {   // stopped by another client, and nothing of it on disk to list
                    result.completeExceptionally(new CancellationException(id + "'s download was cancelled"));
                    return;
                } catch (RuntimeException e) {
                    // the server's download goes on: a passing fault is asked again, a little later each time
                    if (passing(e) && failures < DOWNLOAD_POLL_RETRIES) { failures++; continue; }
                    throw e;
                }
                failures = 0;
                ModelInfo m = info(listed);
                if (m == null) throw notA("a model");
                RuntimeException failed = failure(listed, id);
                if (failed != null) { result.completeExceptionally(failed); return; }
                if (m.state() != ModelInfo.State.DOWNLOADING) { result.complete(m); return; }
                tell(progress, id, listed);
            }
        } catch (InterruptedException e) {
            result.completeExceptionally(new CancellationException("interrupted while following " + id + "'s download"));
        } catch (RuntimeException e) {
            result.completeExceptionally(e);
        }
    }

    /**
     * Whether a poll's failure may pass if asked again: the server not reached or lost on the way (not this closed), or
     * a gateway's 502, 503 or 504 without an error code, a proxy's answer for a server behind it it couldn't reach for a
     * moment (or a Fornax4j Server's own uncoded 503, its keys file unreadable for a moment). Anything else the server
     * says (a 500, an error with a code, such as {@code model_failed} or {@code server_busy}) is its answer.
     */
    static boolean passing(RuntimeException e) {
        if (e instanceof ServerUnreachableException) return true;
        return e instanceof ServerFailedException f && f.code() == null && (f.status() == 502 || f.status() == 503 || f.status() == 504);
    }

    /**
     * {@code progress}, told no more once it throws: the download goes on, and its result is the server's, as an
     * in-process download's is ({@code Downloads}), rather than failing for its listener, or, on the caller's thread,
     * leaving a download started on the server with no {@link Download} to cancel it.
     */
    private static Consumer<DownloadProgress> untilItThrows(Consumer<DownloadProgress> progress) {
        var threw = new AtomicBoolean();
        return p -> {
            if (threw.get()) return;
            try { progress.accept(p); }
            catch (RuntimeException e) { threw.set(true); }
        };
    }

    /** Tells {@code progress} what a listing of a model downloading says. */
    private static void tell(Consumer<DownloadProgress> progress, String id, Map<String, Object> listed) {
        Object done = Json.get(listed, "state", "downloaded_bytes"), total = Json.get(listed, "state", "total_bytes");
        progress.accept(new DownloadProgress(id, done instanceof Number n ? n.longValue() : -1,
                total instanceof Number n ? n.longValue() : -1));
    }

    /**
     * The server's models. A reply that isn't a list of them, or a list with an entry that isn't a model (one with an
     * id), is the server's fault, not a list of none or fewer: an app that runs here what a server doesn't serve would
     * otherwise run here what the server may serve, as if the server had answered.
     */
    List<ModelInfo> models() {
        List<ModelInfo> out = new ArrayList<>();
        List<Object> data = Json.list(Json.get(json(get("models")), "data"));
        if (data == null) throw notA("a list of models");
        for (Object o : data) {
            ModelInfo m = info(Json.map(o));
            if (m == null) throw notA("a list of models");
            out.add(m);
        }
        return out;
    }

    /**
     * A model as the server lists it, or null for something that isn't one (no id): its traits, its state
     * ({@code state.status}, else the older {@code loaded}), its {@code resident_bytes}, {@code size_bytes} and
     * {@code disk_bytes}, whether it is {@code pinned}, why its last download failed ({@code state.error}), and its
     * {@code context_length} and {@code max_context_length}, its {@code kind}, its {@code title} (its id, from a
     * server from before titles were listed) and a speech model's {@code voices} (none, not known, from a server from
     * before voices were listed). What a server doesn't say is the not-loaded model's: an older
     * server, without the model routes, holds nothing it can say; a size it leaves out (a model not wholly on disk, or a
     * server from before sizes were listed) is -1, not known.
     */
    private static ModelInfo info(Map<String, Object> m) {
        if (m == null || !(m.get("id") instanceof String id)) return null;
        ModelInfo.State state = switch (Json.get(m, "state", "status") instanceof String s ? s : "") {
            case "loaded" -> ModelInfo.State.LOADED;
            case "loading" -> ModelInfo.State.LOADING;
            case "downloading" -> ModelInfo.State.DOWNLOADING;
            case "not_loaded" -> ModelInfo.State.NOT_LOADED;
            default -> Boolean.TRUE.equals(m.get("loaded")) ? ModelInfo.State.LOADED : ModelInfo.State.NOT_LOADED;
        };
        return new ModelInfo(id, traits(m), state, bytes(m.get("resident_bytes")), size(m.get("size_bytes")),
                size(m.get("disk_bytes")), Boolean.TRUE.equals(m.get("pinned")), downloadError(m, id),
                tokens(m.get("context_length")), tokens(m.get("max_context_length")),
                m.get("kind") instanceof String kind && !kind.isBlank() ? kind : null,
                m.get("title") instanceof String title ? title : null, voices(m.get("voices")));
    }

    /**
     * A speech model's voices as the server lists them, in its order: each with its {@code id}, and its
     * {@code language} and {@code gender} where the server gives them (left out, or blank, is null: the model doesn't
     * say). One without an id isn't a voice, and is left out; none listed is none known.
     */
    private static List<Voice> voices(Object listed) {
        List<Object> list = Json.list(listed);
        if (list == null) return List.of();
        List<Voice> out = new ArrayList<>();
        for (Object o : list) {
            Map<String, Object> v = Json.map(o);
            if (v != null && v.get("id") instanceof String id && !id.isBlank())
                out.add(new Voice(id, text(v.get("language")), text(v.get("gender"))));
        }
        return out;
    }

    /** A string the server gave, or null for none, a blank one, or something that isn't one. */
    private static String text(Object s) { return s instanceof String t && !t.isBlank() ? t : null; }

    /** A count of tokens the server gave, or -1, not known, for none (or for something that isn't one). */
    private static int tokens(Object n) {
        return n instanceof Number t && t.longValue() > 0 && t.longValue() <= Integer.MAX_VALUE ? t.intValue() : -1;
    }

    /** A count of bytes the server gave, or 0 for none (or for something that isn't one). */
    private static long bytes(Object n) { return n instanceof Number b ? Math.max(0, b.longValue()) : 0; }

    /**
     * A total of bytes the server gave, never negative, or -1, not said, for none (or for something that isn't one): a
     * server leaves its totals out for a caller its access policy doesn't let observe it, and that isn't 0 free.
     */
    private static long total(Object n) { return n instanceof Number b ? Math.max(0, b.longValue()) : -1; }

    /** A size the server gave, or -1, not known, for none (or for something that isn't one), as {@link ModelInfo} says it. */
    private static long size(Object n) { return n instanceof Number b && b.longValue() >= 0 ? b.longValue() : -1; }

    /**
     * Whether a model on a Fornax4j Server can be called as {@code api}: whether {@link RemoteModel} implements it.
     * The one rule {@link #traits} and {@code Fornax}'s typed opens go by, so that a trait a server lists that this
     * client can't call there (none now) is refused as a missing trait rather than cast.
     */
    static boolean serves(Class<?> api) { return api.isAssignableFrom(RemoteModel.class); }

    /**
     * The traits the server lists that this client can call there: one it doesn't know is left out, as is one whose
     * interface this client can't call on a server ({@link #serves}), so that {@code as} refuses it as a missing trait
     * rather than casting.
     */
    private static Set<Capability> traits(Map<String, Object> model) {
        Set<Capability> out = EnumSet.noneOf(Capability.class);
        List<Object> caps = model == null ? null : Json.list(model.get("capabilities"));
        if (caps != null) for (Object c : caps) {
            Capability t = c instanceof String s ? Capability.fromWire(s) : null;
            if (t != null && (t.api() == null || serves(t.api()))) out.add(t);
        }
        return out;
    }

    // ---- requests ----

    private HttpRequest.Builder request(String path) { return request(URI.create(base + "/" + path)); }

    /**
     * A request to {@code uri} with this server's key, waited for as long as the config says
     * ({@link FornaxConfig#requestTimeout}): every request is built here, so every route is bounded alike. A key no
     * header can carry is refused with a message of our own: the JDK's repeats the header's value. The class asked for
     * on this thread ({@link Priority#where}) goes as {@value Priority#HEADER}, for the server to run the request's work
     * at, as an in-process call would; a server older than the header ignores it.
     */
    private HttpRequest.Builder request(URI uri) {
        var b = HttpRequest.newBuilder(uri).timeout(timeouts.request());
        Priority.requested().ifPresent(p -> b.header(Priority.HEADER, p.wire()));
        if (apiKey != null) {
            try { b.header("Authorization", "Bearer " + apiKey.reveal()); }
            catch (IllegalArgumentException e) {   // not as the cause, which would print it too
                throw new IllegalArgumentException("the API key for " + shown + " can't be sent: it has a character that no HTTP header can carry");
            }
        }
        return b;
    }

    /** {@code limit}, or the config's request timeout where that is shorter: a route's own bound never outlasts it. */
    private Duration shorter(Duration limit) {
        return limit.compareTo(timeouts.request()) < 0 ? limit : timeouts.request();
    }

    /**
     * A reply's body as a stream whose reads fail once one has waited the config's read timeout for a byte
     * ({@link IdleBound}): every reply's body is read through it, as the client's own request timeout ends with the
     * headers.
     */
    private HttpResponse.BodyHandler<InputStream> idleBound() {
        return IdleBound.handler(timeouts.read(), "nothing from it for " + FornaxConfig.span(timeouts.read())
                + " mid-reply; FornaxConfig.Builder.readTimeout sets how long to wait");
    }

    /** A reply read whole: its status, its headers and its body, as UTF-8, as JSON is. */
    private record Answer(int statusCode, HttpHeaders headers, String body) {}

    private HttpRequest get(String path) { return request(path).GET().build(); }

    private HttpRequest post(String path, Object body) {
        return request(path).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(body))).build();
    }

    /** The reply's JSON, or the exception its error status stands for. */
    private Object json(HttpRequest req) { return reply(send(req)); }

    /**
     * The reply's bytes for a 2xx, at most {@code max} of them ({@code what} is what was asked for), else the exception
     * its status stands for, its body read up to {@link #MAX_ERROR_BYTES}: a reply that says, or turns out, larger is the
     * server's fault, refused before more of it is read.
     */
    private byte[] bounded(HttpRequest req, long max, String what) {
        checkOpen();
        HttpResponse<InputStream> res = open(req);
        try (InputStream in = res.body()) {
            if (res.statusCode() / 100 != 2) {
                byte[] b = in.readNBytes(MAX_ERROR_BYTES);
                reply(res.statusCode(), new String(b, StandardCharsets.UTF_8), res.headers().firstValue("Retry-After").orElse(null));
            }
            return bounded(res, in, max, what);
        } catch (IOException e) { throw lost(req, e); }
    }

    /**
     * A 2xx reply's body, at most {@code max} bytes of it ({@code what} is what was asked for): a reply that says, or
     * turns out, larger is the server's fault, refused before more of it is read.
     */
    private byte[] bounded(HttpResponse<?> res, InputStream in, long max, String what) throws IOException {
        if (res.headers().firstValueAsLong("Content-Length").orElse(-1) > max) throw tooLarge(what, max);
        byte[] b = in.readNBytes((int) Math.min(max + 1, Integer.MAX_VALUE - 8));
        if (b.length > max) throw tooLarge(what, max);
        return b;
    }

    /** A video job's reply, read bounded ({@link #MAX_VIDEO_JOB_BYTES}): a job, or the server's fault. */
    private Map<String, Object> videoJob(HttpRequest req) {
        String what = "a video job";
        Map<String, Object> job = object(reply(200, new String(bounded(req, MAX_VIDEO_JOB_BYTES, what), StandardCharsets.UTF_8)), what);
        if (!(job.get("id") instanceof String id) || id.isEmpty() || !(job.get("status") instanceof String)) throw notA(what);
        return job;
    }

    private UnexpectedReplyException tooLarge(String what, long max) {
        return new UnexpectedReplyException(shown, "answered with " + what + " of more than " + max
                + " bytes, more than this client takes");
    }

    /** {@code req} sent, and its reply begun: its status and headers, its body ({@link #idleBound}) still to be read. */
    private HttpResponse<InputStream> open(HttpRequest req) {
        checkOpen();
        try { return http.send(req, idleBound()); }
        catch (IOException e) { throw unreachable(req, e); }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw interrupted();
        }
    }

    /** The reply, whatever its status, read whole. */
    private Answer send(HttpRequest req) {
        HttpResponse<InputStream> res = open(req);
        return new Answer(res.statusCode(), res.headers(), new String(whole(req, res), StandardCharsets.UTF_8));
    }

    /**
     * {@code res}'s bytes (a WAV, from the speech route) for a 2xx status, else the exception its error status stands
     * for.
     */
    private byte[] bytes(HttpRequest req, HttpResponse<InputStream> res) {
        byte[] b = whole(req, res);
        if (res.statusCode() / 100 != 2) reply(res.statusCode(), new String(b, StandardCharsets.UTF_8));
        return b;
    }

    /** A speech reply's WAV as {@link Speech}, with the {@link SpeedMethod} its header says, or its error status's exception. */
    private Speech speechReply(HttpRequest req) {
        HttpResponse<InputStream> res = open(req);
        return wavSpeech(bytes(req, res)).withSpeedMethod(speedMethod(res));
    }

    /** The {@link SpeedMethod} a speech reply's header says; null without one (a server from before it said). */
    private static SpeedMethod speedMethod(HttpResponse<?> res) {
        return res.headers().firstValue(SpeedMethod.HEADER).flatMap(SpeedMethod::fromWire).orElse(null);
    }

    /** {@code res}'s body read whole, and closed. */
    private byte[] whole(HttpRequest req, HttpResponse<InputStream> res) {
        try (InputStream in = res.body()) { return in.readAllBytes(); }
        catch (IOException e) { throw lost(req, e); }
    }

    /**
     * A reply's body that couldn't be read ({@link #unreachable}), or, where the reading thread was interrupted, which
     * the JDK's body stream says as an {@code IOException}, a {@link CancellationException} as for a reply not begun.
     */
    private RuntimeException lost(HttpRequest req, IOException e) {
        if (!Thread.currentThread().isInterrupted()) return unreachable(req, e);
        RuntimeException c = interrupted();
        c.initCause(e);
        return c;
    }

    private CancellationException interrupted() { return new CancellationException("interrupted while waiting for " + shown); }

    /**
     * {@link #json} off the calling thread, its JSON read by {@code read}, its body on a virtual thread of its own, as a
     * read blocks. Cancelling the future aborts the exchange and closes the body; a server that writes nothing until it
     * is done (an image's reply) goes on with the work, as it can't tell.
     */
    private <R> CompletableFuture<R> jsonAsync(HttpRequest req, Function<Object, R> read) {
        checkOpen();
        var out = new CompletableFuture<R>();
        var body = new AtomicReference<InputStream>();
        var sent = http.sendAsync(req, idleBound());
        sent.whenComplete((res, e) -> {
            Throwable c = e instanceof CompletionException && e.getCause() != null ? e.getCause() : e;
            if (c != null) { out.completeExceptionally(c instanceof IOException io ? unreachable(req, io) : c); return; }
            body.set(res.body());
            if (out.isDone()) { quietlyClose(res.body()); return; }   // cancelled while the headers came
            Thread.ofVirtual().name("fornax-reply").start(() -> {
                try {
                    String text = new String(whole(req, res), StandardCharsets.UTF_8);
                    out.complete(read.apply(reply(res.statusCode(), text, res.headers().firstValue("Retry-After").orElse(null))));
                } catch (RuntimeException | Error x) { out.completeExceptionally(x); }
            });
        });
        out.whenComplete((r, e) -> {
            if (!(e instanceof CancellationException)) return;
            sent.cancel(true);
            InputStream in = body.get();
            if (in != null) quietlyClose(in);
        });
        return out;
    }

    /**
     * A chat's reply streamed as server-sent events ({@code stream: true}), read off the calling thread on a virtual
     * thread of its own and put together into one {@link Reply} by {@code into}, which hands the caller each piece as it
     * comes, and then by {@code finish}. Streamed so that it can be stopped: a server notices a client has gone only
     * when it next writes to it, and a reply that isn't streamed writes nothing until it is done. Cancelling the future
     * leaves it cancelled, gives no new piece on, aborts the exchange and closes the response's body, so the server's next
     * chunk fails to go out and it stops the generation; so does an exception from the caller's callback, which the
     * future fails with.
     */
    private CompletableFuture<Reply> chatStream(HttpRequest req, ChatAssembly into, UnaryOperator<Reply> finish) {
        return streamed(req, new CompletableFuture<>(), "fornax-chat-stream", into::cancel,
                (res, in) -> finish.apply(events(in, into)));
    }

    /** How {@link #streamed} reads a 2xx reply's body into its future's value. */
    private interface StreamReader<T> {
        T read(HttpResponse<InputStream> res, InputStream in) throws IOException;
    }

    /**
     * A streamed exchange, a chat's, speech's or images': sent, and its 2xx reply read by {@code read} on a virtual thread
     * of its own, named {@code thread}, into {@code out}; another status is the exception it stands for (a 429's with its
     * {@code Retry-After}), its body read up to {@link #MAX_ERROR_BYTES}. Cancelling {@code out} runs {@code onCancel}, aborts the exchange and closes the response's
     * body, whether the headers have come yet or not, so the server's next write fails and it stops; a body still being
     * read then fails, which leaves {@code out} cancelled.
     */
    private <T> CompletableFuture<T> streamed(HttpRequest req, CompletableFuture<T> out, String thread, Runnable onCancel,
            StreamReader<T> read) {
        checkOpen();
        var body = new AtomicReference<InputStream>();
        var sent = http.sendAsync(req, idleBound());
        sent.whenComplete((res, e) -> {
            Throwable c = e instanceof CompletionException && e.getCause() != null ? e.getCause() : e;
            if (c != null) { out.completeExceptionally(c instanceof IOException io ? unreachable(req, io) : c); return; }
            body.set(res.body());
            if (out.isDone()) { quietlyClose(res.body()); return; }   // cancelled while the headers came
            Thread.ofVirtual().name(thread).start(() -> {
                try (InputStream in = res.body()) {
                    if (res.statusCode() / 100 != 2)
                        reply(res.statusCode(), new String(in.readNBytes(MAX_ERROR_BYTES), StandardCharsets.UTF_8),
                                res.headers().firstValue("Retry-After").orElse(null));
                    out.complete(read.read(res, in));
                } catch (IOException x) { out.completeExceptionally(out.isDone() ? x : unreachable(req, x)); }
                catch (RuntimeException | Error x) { out.completeExceptionally(x); }
            });
        });
        out.whenComplete((r, e) -> {
            if (!(e instanceof CancellationException)) return;
            onCancel.run();
            sent.cancel(true);
            InputStream in = body.get();
            if (in != null) quietlyClose(in);
        });
        return out;
    }

    /**
     * Images streamed by a Fornax4j Server ({@code stream: true} on an image route), read as {@link #progressStream}
     * reads a stream: each event of type {@code <type>.completed} kept as an image; then checked as a whole reply's
     * images are ({@link #images(Object, int)}: the {@code n} asked for, each a PNG). A server too old to stream images
     * answers with JSON, read as a whole reply.
     */
    private CompletableFuture<List<Image>> imagesStream(HttpRequest req, int n, String type, Consumer<Progress> progress) {
        return progressStream(req, "fornax-images-stream", type + ".completed", progress, r -> images(r, n),
                data -> images(Json.obj("data", data), n));
    }

    /**
     * A reply that a Fornax4j Server streams with its progress (images, a transcription), read on a virtual thread of
     * its own named {@code thread} ({@link #streamed}): each progress comment ({@link ProgressComments}) told to
     * {@code progress}, each event of type {@code type} kept, up to {@code data: [DONE]}; then those events read by
     * {@code done}. An error event is the exception it stands for, as a chat's; other events and comments (keep-alives)
     * are passed over; and a stream that ends before {@code [DONE]} lost its connection. A server from before the
     * stream ignores {@code stream} and answers with JSON, read by {@code unstreamed}. An exception from
     * {@code progress} fails the future and closes the stream, so the server stops at its next write.
     */
    private <T> CompletableFuture<T> progressStream(HttpRequest req, String thread, String type,
            Consumer<Progress> progress, Function<Object, T> unstreamed, Function<List<Object>, T> done) {
        return streamed(req, new CompletableFuture<>(), thread, () -> {}, (res, in) -> {
            if (!res.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream"))
                return unstreamed.apply(reply(res.statusCode(), new String(whole(req, res), StandardCharsets.UTF_8),
                        res.headers().firstValue("Retry-After").orElse(null)));
            var events = sse(in);
            List<Object> kept = new ArrayList<>();
            Consumer<String> comment = c -> {
                Progress p = ProgressComments.parse(c);
                if (p != null) progress.accept(p);
            };
            for (String d; (d = events.next(comment)) != null; ) {
                if (d.equals("[DONE]")) return done.apply(kept);
                Map<String, Object> event = eventJson(d);
                if (event != null && type.equals(event.get("type"))) kept.add(event);
            }
            throw new IOException("the reply ended before data: [DONE]");
        });
    }

    /** {@link #events(InputStream, ChatAssembly)}, as {@link Chat#chatAsync(List)} gives it: text, finish and tokens. */
    Reply events(InputStream in) throws IOException { return plain(events(in, new ChatAssembly(d -> {}))); }

    private static Reply plain(Reply r) { return new Reply(r.text(), r.finishReason(), r.promptTokens(), r.completionTokens()); }

    /**
     * The reply that a stream of chat completion chunks makes, put together by {@code into}: the content and reasoning
     * ({@code reasoning_content}) deltas in order, the content's with each chunk's {@code logprobs.content}, the tool
     * calls' pieces by their index, the finish reason, and the usage chunk's token counts, up to {@code data: [DONE]}. An event's data may span lines, which it joins, as
     * server-sent events do; it ends at a blank line. A Fornax4j Server's load comments ({@link ChatAssembly#comment})
     * are the load's deltas; other lines (other comments, keep-alives among them, and other fields) are
     * passed over, as other clients pass these over. An error
     * event is the exception its code stands for ({@code model_failed}, {@code context_length_exceeded}), else its
     * type, as an error status is; data that isn't JSON is the server's fault;
     * and a stream that ends before {@code [DONE]} lost its connection, rather than being an answer.
     */
    Reply events(InputStream in, ChatAssembly into) throws IOException {
        var events = sse(in);
        // the callback's exception stops it at a load's comment
        for (String data; (data = events.next(c -> { if (into.comment(c)) into.rethrow(); })) != null; ) {
            if (data.equals("[DONE]")) return into.reply();
            Map<String, Object> chunk = eventJson(data);
            if (chunk == null) continue;
            Object delta = Json.get(chunk, "choices", 0, "delta");
            if (Json.get(delta, "reasoning_content") instanceof String thought) into.reasoning(thought);
            // with the tokens it finishes, as the server lines them up with the content it sends (#683)
            into.content(Json.get(delta, "content") instanceof String piece ? piece : null,
                    ContentTokens.of(Json.get(chunk, "choices", 0, "logprobs", "content")));
            List<Object> calls = Json.list(Json.get(delta, "tool_calls"));
            if (calls != null)
                for (Object c : calls) into.toolCall(Json.whole(Json.get(c, "index")), c);
            into.finish(Json.get(chunk, "choices", 0, "finish_reason") instanceof String f ? f : null);
            Map<String, Object> usage = Json.map(chunk.get("usage"));
            if (usage != null) into.usage(Json.whole(usage.get("prompt_tokens")), Json.whole(usage.get("completion_tokens")));
        }
        throw new IOException("the reply ended before data: [DONE]");
    }

    /**
     * A stream's server-sent events, a chat's or speech's, each event and line at most {@link #maxEvent} bytes: one
     * larger is the server's fault ({@link #tooLarge}), and the stream is read no further.
     */
    private ServerSentEvents sse(InputStream in) {
        return new ServerSentEvents(in, maxEvent, max -> tooLarge("a streamed event", max));
    }

    /**
     * An event's data as JSON (null for JSON's null), or the exception an error event stands for ({@link #streamError});
     * data that isn't JSON is the server's fault.
     */
    private Map<String, Object> eventJson(String data) {
        Map<String, Object> event;
        try { event = Json.map(Json.parse(data)); }
        catch (IllegalArgumentException e) { throw new UnexpectedReplyException(shown, "streamed something that isn't JSON: " + e.getMessage()); }
        if (event != null && event.get("error") instanceof Map<?, ?> error) throw streamError(error);
        return event;
    }

    /**
     * An error event in a stream, a chat's or speech's, as the exception its code stands for ({@code model_failed},
     * {@code context_length_exceeded}), else its type, as an error status is read.
     */
    private RuntimeException streamError(Map<?, ?> error) {
        String said = error.get("message") instanceof String m ? m : null;
        String message = said != null ? said : "an error mid-stream";
        // by its code first, as an error status is read; then by its type
        if (MODEL_FAILED.equals(error.get("code"))) return new ModelFailedException(message);
        if (CONTEXT_LENGTH_EXCEEDED.equals(error.get("code"))) return new ContextFullException(message);
        if ("invalid_request_error".equals(error.get("type")))
            return new ServerInvalidRequestException(shown, ServerFailedException.IN_STREAM, error.get("code") instanceof String c ? c : null, said);
        return new ServerFailedException(shown, ServerFailedException.IN_STREAM, error.get("code") instanceof String c ? c : null, said);
    }

    /**
     * Speech streamed as server-sent events ({@code stream_format: "sse"}), read off the calling thread on a virtual
     * thread of its own, each chunk given on ({@link SpeechStream#give}) as its event comes, as {@link #chatStream} reads
     * a chat's. A reply that isn't an event stream is a server from before streamed speech, which ignores
     * {@code stream_format} and sends the whole WAV: that is given as one chunk, its text the whole {@code text}, piece 1
     * of 1.
     * Cancelling the future aborts the exchange and closes the response's body, so the server's next chunk fails to go
     * out and it speaks no more; so does an exception from the caller's callback, which the future fails with.
     */
    private CompletableFuture<Void> speechStream(HttpRequest req, String text, SpeechStream out) {
        return streamed(req, out, "fornax-speech-stream", () -> {}, (res, in) -> {
            if (res.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream")) {
                speechEvents(in, sampleRate(res), speedMethod(res), out);
            } else {
                Speech whole = wavSpeech(bounded(res, in, maxEvent, "speech"));
                out.give(new SpeechChunk(whole.samples(), whole.sampleRate(), text.strip(), 1, 1, speedMethod(res)));
            }
            return null;
        });
    }

    /** The rate a speech stream says its samples are at ({@link SpeechStream#SAMPLE_RATE_HEADER}); without one, it isn't speech. */
    private int sampleRate(HttpResponse<?> res) {
        String said = res.headers().firstValue(SpeechStream.SAMPLE_RATE_HEADER).orElse("");
        try {
            int rate = Integer.parseInt(said.strip());
            if (rate > 0) return rate;
        } catch (NumberFormatException ignored) { /* refused below */ }
        throw new UnexpectedReplyException(shown, "streamed speech without its rate (" + SpeechStream.SAMPLE_RATE_HEADER + ")");
    }

    /**
     * The chunks of a speech stream, given on as they come: each {@code speech.audio.delta}'s {@code audio} (base64
     * 16-bit little-endian PCM, at {@code rate}), and Fornax4j's own beside OpenAI's event: {@code text} (the piece it
     * speaks) and {@code piece} and {@code pieces} (which piece it is, of how many), up to {@code speech.audio.done}. An
     * event's data may span lines, as {@link #events} reads them; other events and comments (keep-alives) are passed
     * over, an error event is the exception it stands for ({@link #streamError}), data that isn't JSON or audio is the
     * server's fault, and a stream that ends before {@code speech.audio.done} lost its connection. A server from before
     * pieces were numbered leaves them out: each chunk's are 0, unknown. Numbers that aren't a progress (not whole, out
     * of range, a count that changes, a piece that doesn't follow the one before) are the server's fault too, as a
     * caller's progress bar must never go back. Returns early once the future is done (cancelled, or failed by the
     * callback).
     */
    void speechEvents(InputStream in, int rate, SpeedMethod method, SpeechStream out) throws IOException {
        var events = sse(in);
        int last = 0;
        int count = -1;   // the stream's number of pieces, once its first delta says it
        for (String data; (data = events.next(c -> {})) != null; ) {
            Map<String, Object> e = eventJson(data);
            if (e == null) continue;
            if ("speech.audio.done".equals(e.get("type"))) return;
            if (!"speech.audio.delta".equals(e.get("type"))) continue;
            if (!(e.get("audio") instanceof String audio))
                throw new UnexpectedReplyException(shown, "streamed a speech.audio.delta without its audio");
            float[] samples;
            try { samples = Wav.pcm16le(Base64.getDecoder().decode(audio)); }
            catch (IllegalArgumentException x) { throw new UnexpectedReplyException(shown, "streamed audio that isn't 16-bit PCM: " + x.getMessage()); }
            int piece = pieceNumber(e.get("piece"), "piece");
            int pieces = pieceNumber(e.get("pieces"), "pieces");
            if (count >= 0 && pieces != count)
                throw new UnexpectedReplyException(shown, "streamed speech whose number of pieces changed part-way");
            if (pieces > 0 && (piece < 1 || piece > pieces) || last > 0 && piece <= last)
                throw new UnexpectedReplyException(shown, "streamed a piece of speech out of order or out of range");
            count = pieces;
            last = piece;
            // each delta's own method, else the stream's header's
            SpeedMethod m = e.get("speed_method") instanceof String w ? SpeedMethod.fromWire(w).orElse(method) : method;
            if (!out.give(new SpeechChunk(samples, rate, e.get("text") instanceof String t ? t : "", piece, pieces, m))) return;
        }
        throw new IOException("the speech ended before speech.audio.done");
    }

    /** A speech event's {@code piece} or {@code pieces}: a whole number, 0 or more, or 0 where it is left out. */
    private int pieceNumber(Object v, String name) {
        if (v == null) return 0;
        if (v instanceof Number n && n.doubleValue() >= 0 && n.doubleValue() <= Integer.MAX_VALUE
                && n.doubleValue() == Math.rint(n.doubleValue())) return n.intValue();
        throw new UnexpectedReplyException(shown, "streamed speech whose " + name + " isn't a whole number, 0 or more");
    }

    /**
     * A reply of the wrong shape ({@code what} is what was asked for: {@code "a model"}, say), as every reply's reader
     * says it: {@link UnexpectedReplyException}, in this client's words, never the reply's.
     */
    private UnexpectedReplyException notA(String what) {
        return new UnexpectedReplyException(shown, "answered with something that isn't " + what);
    }

    /** {@code v} as a JSON object, else the reply isn't {@code what} ({@link #notA}). */
    private Map<String, Object> object(Object v, String what) {
        Map<String, Object> m = Json.map(v);
        if (m == null) throw notA(what);
        return m;
    }

    /** {@code v} as a JSON array, else the reply isn't {@code what} ({@link #notA}). */
    private List<Object> list(Object v, String what) {
        List<Object> l = Json.list(v);
        if (l == null) throw notA(what);
        return l;
    }

    private static void quietlyClose(InputStream in) {
        try { in.close(); } catch (IOException ignored) { /* closing it is all that is asked */ }
    }

    /**
     * A server that can't be reached, or was lost: {@link ServerUnreachableException}, unless this is closed. A bound
     * that ran out is said in this client's words, naming the bound and the setting for it, as the JDK's
     * ({@code HTTP connect timed out}, {@code request timed out}) say neither; the JDK's exception is the cause's cause.
     */
    private RuntimeException unreachable(HttpRequest req, IOException e) {
        if (closed) return new IllegalStateException("this Fornax is closed", e);
        return new ServerUnreachableException(shown, timedOut(req, e));
    }

    /** {@code e}, or, for a bound that ran out, an exception of its type that says which and how to change it. */
    private IOException timedOut(HttpRequest req, IOException e) {
        HttpTimeoutException jdk = null;   // the client's own, which may come wrapped
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof IdleBound.ReadTimeoutException idle) return idle;   // in its own words already
            if (jdk == null && t instanceof HttpTimeoutException h) jdk = h;
        }
        if (jdk == null) return e;
        Duration bound = req.timeout().orElse(timeouts.request());
        // the request's bound runs from the start, the connect's included: the JDK says a connect it ends is a connect timeout
        IOException said = !(jdk instanceof HttpConnectTimeoutException)
                ? new HttpTimeoutException("no reply within " + FornaxConfig.span(bound) + requestSetting(bound))
                : timeouts.connect().compareTo(bound) <= 0
                ? new HttpConnectTimeoutException("not connected within " + FornaxConfig.span(timeouts.connect())
                        + "; FornaxConfig.Builder.connectTimeout sets how long to wait")
                : new HttpConnectTimeoutException("not connected within " + FornaxConfig.span(bound) + requestSetting(bound));
        said.initCause(e);
        return said;
    }

    /**
     * The request timeout's setting, named only when it set {@code bound}: a call with a shorter one of its own
     * ({@link #HEALTH_TIMEOUT}, {@link #VIDEO_DELETE_TIMEOUT}) isn't lengthened by it.
     */
    private String requestSetting(Duration bound) {
        return bound.equals(timeouts.request()) ? "; FornaxConfig.Builder.requestTimeout sets how long to wait" : "";
    }

    private Object reply(Answer res) {
        return reply(res.statusCode(), res.body(), res.headers().firstValue("Retry-After").orElse(null));
    }

    /** {@link #reply(int, String, String)}, of a reply whose {@code Retry-After} isn't read. */
    private Object reply(int status, String body) { return reply(status, body, null); }

    /**
     * A reply's JSON for a 2xx status, else the exception its status and error body stand for; a 429's with its
     * {@code Retry-After} ({@code retryAfter}, the header, or null), where it is a number of seconds.
     */
    private Object reply(int status, String body, String retryAfter) {
        if (status / 100 == 2) {
            try { return Json.parse(body); }
            catch (IllegalArgumentException e) { throw new UnexpectedReplyException(shown, "answered with something that isn't JSON: " + e.getMessage()); }
        }
        String said = null;   // the server's own words, where it gave them
        Map<String, Object> reply = null, error = null;
        try {
            reply = Json.map(Json.parse(body));
            error = reply == null ? null : Json.map(reply.get("error"));
            if (error != null && error.get("message") instanceof String m) said = m;
        } catch (RuntimeException notJson) { /* the status says it */ }
        String message = said != null ? said : "HTTP " + status;
        Object code = error == null ? null : error.get("code");
        if (status == 503 && MODEL_FAILED.equals(code)) throw new ModelFailedException(message);
        if (status == 404 && MODEL_NOT_FOUND.equals(code)) throw new UnknownModelException(message);
        // by the code alone, before the param: the window beside it may be missing (a model whose header gives none, a
        // proxy that drops fields), and is then -1, not a model that takes no size
        var sizeRefused = code instanceof String c ? ContextLengthException.Reason.of(c) : null;
        if (status == 400 && sizeRefused != null)
            throw new ContextLengthException(message, sizeRefused, tokens(reply.get("max_context_length")));
        if (status == 400 && CONTEXT_LENGTH_EXCEEDED.equals(code)) throw new ContextFullException(message);
        if (status == 400 && error != null && "model".equals(error.get("param"))) throw new ModelRefusedException(message);
        if (status == 409 && CONTEXT_MISMATCH.equals(code))
            throw new ContextMismatchException(message, reply.get("id") instanceof String id ? id : null,
                    tokens(reply.get("context_length")));
        if (status == 409 && INSUFFICIENT_MEMORY.equals(code)) throw noRoom(message, reply);
        if (status == 409 && MODEL_NOT_LOADED.equals(code))
            throw new NotLoadedException(message, reply.get("id") instanceof String id ? id : null, bytes(reply.get("size_bytes")));
        if (status == 409 && DownloadFailures.INSUFFICIENT_DISK.equals(code))
            throw new NoDiskSpaceException(message, reply.get("id") instanceof String id ? id : null);
        if (status == 502 && DownloadFailures.HUB_ACCESS_DENIED.equals(code))
            throw new HubAccessDeniedException(shown + ": " + message, reply.get("id") instanceof String id ? id : null);
        if (status == 404 && DOWNLOAD_ROUTE_OFF.equals(code)) throw new ServerFailedException(shown, status, DOWNLOAD_ROUTE_OFF, said);
        if (status == ServerBusyException.STATUS)
            throw new ServerBusyException(shown, code instanceof String c ? c : null, said, seconds(retryAfter));
        if (status == 404 && VIDEO_NOT_FOUND.equals(code)) throw new CancellationException(message);
        if (status == 400 || status == 404) throw new ServerInvalidRequestException(shown, status, code instanceof String c ? c : null, said);
        // the status alone: the server's words for a refusal are its own, and a proxy's page may be anything
        if (status == 401 || status == 403) throw new ServerRefusedException(shown, status);
        throw new ServerFailedException(shown, status, code instanceof String c ? c : null, said);
    }

    /** An error reply's {@code error.code}, or null for a body without one (not JSON, a proxy's page). */
    private static Object errorCode(String body) {
        try { return Json.get(Json.parse(body), "error", "code"); }
        catch (RuntimeException notJson) { return null; }
    }

    /** A {@code Retry-After} of whole seconds (at most a day) as a duration; null for none, or for an HTTP date. */
    private static Duration seconds(String retryAfter) {
        if (retryAfter == null || !retryAfter.strip().matches("[0-9]{1,5}")) return null;
        return Duration.ofSeconds(Math.min(Long.parseLong(retryAfter.strip()), 86_400));
    }

    /**
     * A 409 {@code insufficient_memory} as {@link NoRoomException}: the model ({@code id}), what it needs and what is
     * free ({@code needed_bytes}, {@code available_bytes}), the budget ({@code budget_bytes}), the model's trained
     * window for a language model's load ({@code max_context_length}), the pin cap for a pin refused by it
     * ({@code pin_cap_bytes}), what it was refused by ({@code limit}), and the models holding the memory
     * ({@code holders}, each with its {@code id}, {@code resident_bytes}, {@code pinned} and {@code in_use}) from the
     * body beside the error, where the server gives them; never read from the message. A server from before
     * {@code limit} gave {@code pin_cap_bytes} for the pin cap's refusals alone, so without it the limit is worked out
     * from that ({@link NoRoomException#limit}).
     */
    private static NoRoomException noRoom(String message, Map<String, Object> reply) {
        List<NoRoomException.Holder> holders = new ArrayList<>();
        List<Object> listed = Json.list(reply.get("holders"));
        if (listed != null) for (Object o : listed) {
            Map<String, Object> h = Json.map(o);
            if (h != null && h.get("id") instanceof String id)
                holders.add(new NoRoomException.Holder(id, bytes(h.get("resident_bytes")), Boolean.TRUE.equals(h.get("pinned")),
                        Boolean.TRUE.equals(h.get("in_use"))));
        }
        return new NoRoomException(message, reply.get("id") instanceof String id ? id : null, bytes(reply.get("needed_bytes")),
                total(reply.get("available_bytes")), reply.get("budget_bytes") instanceof Number b ? b.longValue() : -1,
                tokens(reply.get("max_context_length")), size(reply.get("pin_cap_bytes")),
                reply.get("limit") instanceof String limit ? limit : null, holders, null);
    }

    // ---- the capabilities ----

    final class RemoteModel implements Chat, Embedder, Reranker, Transcriber, ImageMaker, ImageEditor, Speaker, SongMaker,
            StemSeparator, VideoMaker, Detector, Decider {
        private final String id;
        private final Set<Capability> traits;

        RemoteModel(String id, Set<Capability> traits) {
            this.id = id;
            this.traits = Set.copyOf(traits);
        }

        @Override public String id() { return id; }

        @Override public Set<Capability> capabilities() { return traits; }

        /** For a call on a handle cast rather than given by {@link #as}: it implements every interface. */
        private void need(Capability c) {
            if (!traits.contains(c)) throw new UnsupportedCapabilityException(id, c, traits);
        }

        @Override public Reply chat(List<Message> messages) {
            Requests.chat(ChatRequest.of(messages), this::need);
            return reply(json(post("chat/completions", chatBody(messages))));
        }

        /** Streamed ({@link #chatStream}), so that cancelling the future stops the answer on the server too. */
        @Override public CompletableFuture<Reply> chatAsync(List<Message> messages) {
            Requests.chat(ChatRequest.of(messages), this::need);
            Map<String, Object> body = new LinkedHashMap<>(chatBody(messages));
            body.put("stream", true);
            body.put("stream_options", Map.of("include_usage", true));
            return chatStream(post("chat/completions", body), new ChatAssembly(d -> {}), RemoteServer::plain);
        }

        /**
         * Streamed, as {@link #chatAsync(List)} is; checked first as in-process ({@link Requests#chat}), so that a
         * request either side refuses never reaches the server.
         */
        @Override public CompletableFuture<Reply> chatAsync(ChatRequest request, Consumer<ChatDelta> onDelta) {
            Requests.chat(request, this::need);
            var into = new ChatAssembly(onDelta);
            return chatStream(post("chat/completions", Requests.chatCompletion(id, request)), into, r -> r);
        }

        private Map<String, Object> chatBody(List<Message> messages) {
            return Map.of("model", id, "messages", Requests.messages(messages));
        }

        /** A chat completion's reply; one without a choice, or with one that has no message, isn't one. */
        private Reply reply(Object json) {
            String what = "a chat completion";
            Map<String, Object> r = object(json, what);
            List<Object> choices = list(r.get("choices"), what);
            if (choices.isEmpty()) throw notA(what);
            Map<String, Object> choice = object(choices.getFirst(), what);
            Map<String, Object> message = object(choice.get("message"), what);
            Map<String, Object> usage = Json.map(r.get("usage"));
            return new Reply(message.get("content") instanceof String s ? s : "", "", List.of(),
                    choice.get("finish_reason") instanceof String f ? f : null,
                    usage == null ? 0 : Json.whole(usage.get("prompt_tokens")),
                    usage == null ? 0 : Json.whole(usage.get("completion_tokens")), Duration.ZERO, Duration.ZERO,
                    Duration.ZERO, ContentTokens.of(Json.get(choice, "logprobs", "content")));
        }

        @Override public Embeddings embed(List<String> texts) {
            need(Capability.EMBEDDING);
            // one vector of numbers for each text, by its index: anything else (one missing, out of range or twice, or
            // not a vector) isn't the embeddings asked for, as other than the n images isn't
            String what = "an embedding for each text";
            Map<String, Object> r = object(json(post("embeddings", Map.of("model", id, "input", Requests.texts(texts)))), what);
            List<Object> data = list(r.get("data"), what);
            float[][] vectors = new float[texts.size()][];
            for (Object o : data) {
                Map<String, Object> d = object(o, what);
                List<Object> e = list(d.get("embedding"), what);
                float[] v = new float[e.size()];
                for (int i = 0; i < v.length; i++) {
                    if (!(e.get(i) instanceof Number n)) throw notA(what);
                    v[i] = n.floatValue();
                }
                int index = Json.whole(d.get("index"));
                if (index < 0 || index >= vectors.length || vectors[index] != null) throw notA(what);
                vectors[index] = v;
            }
            for (float[] v : vectors) if (v == null) throw notA(what);
            Map<String, Object> usage = Json.map(r.get("usage"));
            return new Embeddings(vectors, usage == null ? 0 : Json.whole(usage.get("prompt_tokens")));
        }

        @Override public Transcription transcribe(float[] samples, int sampleRate, String language) {
            need(Capability.TRANSCRIPTION);
            return transcription(json(transcriptionForm(samples, sampleRate, language, false)));
        }

        /**
         * Checked as {@link #transcribe(float[], int, String)} is, before anything is sent; then streamed
         * ({@link #progressStream}): {@code progress} is told the seconds of audio the server has heard, and the
         * transcription is its {@code transcript.text.done} event, verbose_json's fields. Cancelling the future hangs
         * up, which stops the server's transcription. A server from before streamed transcriptions answers whole: then
         * {@code progress} is told nothing, and the server transcribes on after a cancel.
         */
        @Override public CompletableFuture<Transcription> transcribeAsync(float[] samples, int sampleRate,
                                                                         String language, Consumer<Progress> progress) {
            need(Capability.TRANSCRIPTION);
            Objects.requireNonNull(progress, "progress");
            return progressStream(transcriptionForm(samples, sampleRate, language, true), "fornax-transcription-stream",
                    "transcript.text.done", progress, this::transcription,
                    done -> transcription(done.size() == 1 ? done.getFirst() : null));
        }

        /**
         * The audio as {@code /v1/audio/transcriptions} takes it, checked first: a WAV, for verbose_json's words;
         * {@code stream} {@code true} where the reply is to be streamed.
         */
        private HttpRequest transcriptionForm(float[] samples, int sampleRate, String language, boolean stream) {
            Requests.audio(samples, sampleRate);
            language = Requests.language(language);
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put("model", id);
            fields.put("response_format", "verbose_json");
            if (language != null) fields.put("language", language);
            if (stream) fields.put("stream", "true");
            return form("audio/transcriptions", fields, List.of(FilePart.wav("file", Wav.write(sampleRate, samples))));
        }

        /** A verbose_json reply, or a streamed one's last event, as a {@link Transcription}, else the server's fault. */
        private Transcription transcription(Object reply) {
            Map<String, Object> r = object(reply, "a transcription");
            if (!(r.get("text") instanceof String t)) throw notA("a transcription");
            String text = t.strip();
            return new Transcription(text, r.get("language") instanceof String l ? Languages.code(l) : null,
                    words(r.get("words"), text));
        }

        /**
         * No Fornax4j Server transcribes live audio yet, so this refuses before anything is sent, as a feature a server
         * doesn't have is refused; the options were checked as they were made, as in-process.
         *
         * @throws UnsupportedCapabilityException for a model that doesn't transcribe
         * @throws UnsupportedByServerException   for one that does
         */
        @Override public TranscriptionStream listen(ListenOptions options, Consumer<ListenEvent> onEvent) {
            need(Capability.TRANSCRIPTION);
            Objects.requireNonNull(options, "options");
            Objects.requireNonNull(onEvent, "onEvent");
            throw new UnsupportedByServerException(shown + " has no live transcription: transcribe whole audio with "
                    + "transcribe(), or listen with the model in-process", shown, LISTEN);
        }

        /**
         * verbose_json's {@code words}, {@code [{word, start, end, probability}]} in seconds, which the server fills for
         * a model that times its words (Whisper's) with nothing more asked for; none, for one that gives text alone
         * (Qwen3-ASR) or a server from before words, is no words. A word without {@code probability} (a server from
         * before it) has none. A word is a piece of the text, so more words than the text has characters isn't a
         * transcription, nor is a word that isn't one ({@link Transcription.Word}'s checks: a time negative or not
         * finite, an end before its start, or a probability outside 0 to 1).
         */
        private List<Transcription.Word> words(Object words, String text) {
            if (words == null) return List.of();
            String what = "a transcription";
            List<Object> given = list(words, what);   // read already: what is made from it is sized by the reply itself
            if (given.size() > text.length()) throw notA(what);
            List<Transcription.Word> out = new ArrayList<>(given.size());
            for (Object o : given) {
                Map<String, Object> w = object(o, what);
                if (!(w.get("word") instanceof String word) || !(w.get("start") instanceof Number start)
                        || !(w.get("end") instanceof Number end)) throw notA(what);
                Object p = w.get("probability");
                if (p != null && !(p instanceof Number)) throw notA(what);
                Double probability = p == null ? null : ((Number) p).doubleValue();
                try { out.add(new Transcription.Word(word, start.doubleValue(), end.doubleValue(), probability)); }
                catch (IllegalArgumentException e) { throw notA(what); }
            }
            return out;
        }

        /**
         * {@code /v1/rerank}'s reply: one score for each document, by its index, which this hands back best first, as the
         * server orders them (and as in-process). One missing, out of range or twice isn't the ranking asked for, as
         * other than the n images isn't.
         */
        @Override public Ranking rerank(String query, List<String> documents) {
            need(Capability.RERANK);
            String q = Requests.rerankQuery(query);
            List<String> docs = Requests.documents(documents);
            String what = "a score for each document";
            Map<String, Object> r = object(json(post("rerank", Map.of("model", id, "query", q, "documents", docs))), what);
            List<Object> results = list(r.get("results"), what);
            Ranking.Score[] scores = new Ranking.Score[docs.size()];
            for (Object o : results) {
                Map<String, Object> s = object(o, what);
                if (!(s.get("relevance_score") instanceof Number score)) throw notA(what);
                int index = Json.whole(s.get("index"));
                if (index < 0 || index >= scores.length || scores[index] != null) throw notA(what);
                scores[index] = new Ranking.Score(index, score.floatValue());
            }
            for (Ranking.Score s : scores) if (s == null) throw notA(what);
            Map<String, Object> usage = Json.map(r.get("usage"));
            return new Ranking(Arrays.stream(scores).sorted(Ranking.BEST_FIRST).toList(),
                    usage == null ? 0 : Json.whole(usage.get("prompt_tokens")));
        }

        @Override public Decision decide(DecideRequest request) { return decide(List.of(request)).getFirst(); }

        /**
         * Each run of requests with one instruction, labels and system prompt ({@link Decisions#runs}) as one
         * {@code POST /v1/decide} with its {@code inputs}, checked first as in-process ({@link Requests#decide}), so
         * that a request either side refuses never reaches the server.
         */
        @Override public List<Decision> decide(List<DecideRequest> requests) {
            List<DecideRequest> checked = Requests.decide(requests, this::need);
            List<Decision> out = new ArrayList<>(checked.size());
            for (List<DecideRequest> run : Decisions.runs(checked)) out.addAll(decideRun(run));
            return out;
        }

        /**
         * {@code /v1/decide}'s reply: a decision for each input, by its index, each label's logprob in the labels'
         * order. The probabilities are worked out here from the logprobs, as the server and in-process work them out
         * ({@link Decisions#decision}). One missing, out of range or twice, or a label other than the one asked for in
         * its place, isn't the decisions asked for.
         */
        private List<Decision> decideRun(List<DecideRequest> run) {
            DecideRequest first = run.getFirst();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", id);
            body.put("instruction", first.instruction());
            body.put("labels", first.labels());
            if (first.system() != null) body.put("system", first.system());
            body.put("inputs", run.stream().map(r -> r.images().isEmpty() ? (Object) r.input() : Json.obj("text", r.input(),
                    "images", r.images().stream().map(Decisions::dataUrl).toList())).toList());
            Answer res = send(post("decide", body));
            if (res.statusCode() == 404 && !MODEL_NOT_FOUND.equals(errorCode(res.body())))
                throw new UnsupportedByServerException(shown + " has no POST /v1/decide, as a Fornax4j Server from before "
                        + "deciding hasn't: upgrade the server, or decide with the model in-process", shown, DECIDE);
            String what = "a decision for each input";
            Map<String, Object> r = object(RemoteServer.this.reply(res), what);
            List<Object> data = list(r.get("data"), what);
            Decision[] decisions = new Decision[run.size()];
            for (Object o : data) {
                Map<String, Object> d = object(o, what);
                int index = Json.whole(d.get("index"));
                if (index < 0 || index >= decisions.length || decisions[index] != null) throw notA(what);
                List<Object> labels = list(d.get("labels"), what);
                if (labels.size() != first.labels().size()) throw notA(what);
                double[] logprobs = new double[labels.size()];
                for (int i = 0; i < logprobs.length; i++) {
                    Map<String, Object> l = object(labels.get(i), what);
                    if (!first.labels().get(i).equals(l.get("label")) || !(l.get("logprob") instanceof Number lp))
                        throw notA(what);
                    logprobs[i] = lp.doubleValue();
                }
                int tokens = Json.whole(d.get("prompt_tokens"));
                try { decisions[index] = Decisions.decision(first.labels(), logprobs, tokens); }
                catch (IllegalStateException e) { throw notA(what); }
            }
            for (Decision d : decisions) if (d == null) throw notA(what);
            return List.of(decisions);
        }

        @Override public List<Image> edit(ImageEditRequest request) {
            need(Capability.IMAGE_EDIT);
            return images(json(editForm(Requests.imageEdit(request), false)), request.n());
        }

        /** Streamed, told and cancelled as {@link #generateAsync(ImageRequest, Consumer)} is. */
        @Override public CompletableFuture<List<Image>> editAsync(ImageEditRequest request,
                                                                  Consumer<Progress> progress) {
            need(Capability.IMAGE_EDIT);
            Objects.requireNonNull(progress, "progress");
            return imagesStream(editForm(Requests.imageEdit(request), true), request.n(), "image_edit", progress);
        }

        /**
         * The request as {@code /v1/images/edits} takes it, OpenAI's multipart form: each image a PNG file under
         * {@code image}, and the fields as {@link #imageBody} sends a draw's, the size left out for the first image's.
         */
        private HttpRequest editForm(ImageEditRequest r, boolean stream) {
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put("model", id);
            fields.put("prompt", r.prompt());
            fields.put("n", String.valueOf(r.n()));
            if (r.width() != 0) fields.put("size", r.width() + "x" + r.height());
            fields.put("response_format", "b64_json");
            if (r.steps() != null) fields.put("steps", String.valueOf(r.steps()));
            if (r.cfgScale() != null) fields.put("cfg_scale", String.valueOf(r.cfgScale()));
            if (r.seed() != null) fields.put("seed", String.valueOf(r.seed()));
            if (r.textEncoder() != null) fields.put("text_encoder", r.textEncoder());
            if (r.upsample()) fields.put("upsample", "true");
            if (stream) fields.put("stream", "true");
            List<FilePart> images = new ArrayList<>();
            for (Image i : r.images()) images.add(new FilePart("image", "image.png", "image/png", i.png()));
            return form("images/edits", fields, images);
        }

        @Override public Song song(SongRequest request) {
            need(Capability.SONG);
            return song(json(post("audio/songs", songBody(Requests.song(request)))));
        }

        /** Hangs up when cancelled, but the server goes on with the song: its reply isn't streamed ({@link #jsonAsync}). */
        @Override public CompletableFuture<Song> songAsync(SongRequest request) {
            need(Capability.SONG);
            return jsonAsync(post("audio/songs", songBody(Requests.song(request))), this::song);
        }

        /** The request as {@code /v1/audio/songs} takes it: what is left out the server chooses, as in-process. */
        private Map<String, Object> songBody(SongRequest r) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", id);
            body.put("prompt", r.prompt());
            if (r.lyrics() != null) body.put("lyrics", r.lyrics());
            body.put("duration", r.seconds());
            if (r.seed() != null) body.put("seed", r.seed());
            if (r.steps() != null) body.put("steps", r.steps());
            body.put("response_format", "wav");
            return body;
        }

        /** {@code /v1/audio/songs}' reply: its {@code audio}, a base64 WAV, and the {@code seed} it was made with. */
        private Song song(Object json) {
            String what = "a song";
            Map<String, Object> r = object(json, what);
            if (!(r.get("seed") instanceof Number seed)) throw notA(what);
            return new Song(track(r.get("audio"), what), seed.longValue());
        }

        /**
         * {@code /v1/audio/stems}' reply: each stem by its name, a base64 WAV, in the server's order (the model's). The
         * song goes as the 16-bit WAV a form's {@code file} takes; the stems come back at its rate and length, and one at
         * another isn't one of this song's stems.
         */
        @Override public Stems separate(Track song) {
            need(Capability.STEMS);
            Requests.stems(song);
            var req = form("audio/stems", Map.of("model", id, "response_format", "wav"),
                    List.of(FilePart.wav("file", song.wav())));
            String what = "stems";
            Map<String, Object> stems = object(object(json(req), what).get("stems"), what);
            if (stems.isEmpty()) throw notA(what);
            Map<String, Track> out = new LinkedHashMap<>();
            stems.forEach((name, wav) -> {
                Track stem = track(wav, what);
                // a stem at another rate or length isn't one of this song's, as other than the n images isn't
                if (stem.sampleRate() != song.sampleRate() || stem.left().length != song.left().length) throw notA(what);
                out.put(name, stem);
            });
            return new Stems(out);
        }

        /**
         * {@code POST /v1/detections}: the image as base64 in a JSON body, with the labels (an empty array for a model
         * that names what it finds itself), and what the request leaves to the model left out for the server's model to
         * choose, as in-process. The reply's {@code timings} aren't read: {@link Detections} carries none.
         */
        @Override public Detections detect(DetectRequest request) {
            need(Capability.DETECTION);
            Requests.detect(request);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", id);
            body.put("image", Base64.getEncoder().encodeToString(request.image()));
            body.put("labels", request.labels());
            if (request.threshold() != null) body.put("threshold", request.threshold());
            if (request.maxDetections() != null) body.put("max_detections", request.maxDetections());
            if (request.nmsIou() != null) body.put("nms_iou", request.nmsIou());
            return detections(json(post("detections", body)), request.labels());
        }

        /**
         * {@code /v1/detections}' reply: the image's {@code width} and {@code height}, and each detection's
         * {@code label}, {@code score} and {@code box} ({@code [x0, y0, x1, y1]}), in the server's order (and as
         * in-process). A label not among those asked for, or a box with its corners the wrong way round, isn't one of this
         * request's detections, as a stem at another rate isn't one of the song's; a request with no labels takes the
         * model's own. A score is null from a model that gives none (Florence-2).
         */
        private Detections detections(Object json, List<String> labels) {
            String what = "detections";
            Map<String, Object> r = object(json, what);
            if (!(r.get("width") instanceof Number w) || !(r.get("height") instanceof Number h)) throw notA(what);
            List<Detections.Detection> out = new ArrayList<>();
            for (Object o : list(r.get("detections"), what)) {
                Map<String, Object> d = object(o, what);
                if (!(d.get("label") instanceof String label) || !labels.isEmpty() && !labels.contains(label)) throw notA(what);
                Object score = d.get("score");
                if (score != null && !(score instanceof Number)) throw notA(what);
                List<Object> box = list(d.get("box"), what);
                if (box.size() != 4) throw notA(what);
                float[] c = new float[4];
                for (int i = 0; i < 4; i++) {
                    if (!(box.get(i) instanceof Number n)) throw notA(what);
                    c[i] = n.floatValue();
                }
                try { out.add(new Detections.Detection(label, score == null ? null : ((Number) score).floatValue(), c[0], c[1], c[2], c[3])); }
                catch (IllegalArgumentException e) { throw notA(what); }
            }
            // a size that isn't a whole number of pixels, or none, isn't an image's
            if (w.doubleValue() != w.intValue() || h.doubleValue() != h.intValue()) throw notA(what);
            try { return new Detections(w.intValue(), h.intValue(), out); }
            catch (IllegalArgumentException e) { throw notA(what); }
        }

        @Override public List<Image> generate(ImageRequest request) {
            need(Capability.IMAGE);
            return images(json(post("images/generations", imageBody(Requests.image(request)))), request.n());
        }

        /**
         * Streamed ({@link #imagesStream}): {@code progress} is told what the server tells as it draws, and cancelling
         * the future hangs up, which stops the drawing at its next step. A server too old to stream images answers
         * whole: then {@code progress} is told nothing, and the server draws on after a cancel.
         */
        @Override public CompletableFuture<List<Image>> generateAsync(ImageRequest request,
                                                                      Consumer<Progress> progress) {
            need(Capability.IMAGE);
            Objects.requireNonNull(progress, "progress");
            Map<String, Object> body = imageBody(Requests.image(request));
            body.put("stream", true);
            return imagesStream(post("images/generations", body), request.n(), "image_generation", progress);
        }

        /** The request as {@code /v1/images/generations} takes it: what is left out the server chooses, as in-process. */
        private Map<String, Object> imageBody(ImageRequest r) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", id);
            body.put("prompt", r.prompt());
            body.put("n", r.n());
            body.put("size", r.width() + "x" + r.height());
            body.put("response_format", "b64_json");
            if (r.steps() != null) body.put("steps", r.steps());
            if (r.cfgScale() != null) body.put("cfg_scale", r.cfgScale());
            if (r.seed() != null) body.put("seed", r.seed());
            if (r.textEncoder() != null) body.put("text_encoder", r.textEncoder());
            if (r.upsample()) body.put("upsample", true);
            return body;
        }

        /**
         * The server's WAV read as an in-process {@link Speaker}'s speech is ({@link Wav#speech}), 16-bit alike. The body
         * carries what {@link Requests} hands back, not the arguments, so that what is sent is what the in-process side
         * uses: a check that one day changes a value changes it on both sides. A voice or speed left to the model (null,
         * or a speed of 0, -0 included) is left out, for the server to choose, as in-process.
         */
        @Override public Speech speak(String text, String voice, float speed) { return speak(text, voice, speed, 0); }

        /** Resampled by the server, which sends the samples at that rate; a rate of 0 is left out, for the model's own. */
        @Override public Speech speak(String text, String voice, float speed, int sampleRate) {
            need(Capability.SPEECH);
            Map<String, Object> body = speechBody(text, voice, speed, sampleRate);
            body.put("response_format", "wav");
            return speechReply(post("audio/speech", body));
        }

        /**
         * Streamed by the server ({@code stream_format: "sse"}, {@link #speechStream}), which cuts the text and speaks
         * it as the in-process default does, its PCM given on as each event comes; checked first as in-process. A server
         * from before streamed speech sends the whole WAV instead, given as one chunk of the whole text: the speech
         * still comes, only not sooner. Cancelling the future hangs up, which stops the server at its next piece.
         */
        @Override public CompletableFuture<Void> speakAsync(String text, String voice, float speed, int sampleRate,
                Consumer<SpeechChunk> onChunk) {
            need(Capability.SPEECH);
            SpeechStream.check(text, voice, speed, sampleRate);
            var out = new SpeechStream(onChunk);
            // no response_format: the stream's is PCM, and a server from before streams answers a request without one
            // with its WAV
            Map<String, Object> body = speechBody(text, voice, speed, sampleRate);
            body.put("stream_format", "sse");
            return speechStream(post("audio/speech", body), text, out);
        }

        /**
         * A speech request's body: what {@link Requests} hands back, not the arguments, as {@link #speak(String,
         * String, float)} says; a voice, speed or rate left to the model is left out.
         */
        private Map<String, Object> speechBody(String text, String voice, float speed, int sampleRate) {
            String checkedVoice = Requests.voice(voice);
            float checkedSpeed = Requests.speed(speed);
            int checkedRate = Requests.speechRate(sampleRate);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", id);
            body.put("input", Requests.speechText(text, "text"));
            if (checkedVoice != null) body.put("voice", checkedVoice);
            if (checkedSpeed != 0) body.put("speed", checkedSpeed);
            if (checkedRate != 0) body.put("sample_rate", checkedRate);
            return body;
        }

        /** {@link #videoAsync}, waited for: interrupted, it deletes the job, as a cancel does. */
        @Override public Video video(VideoRequest request) {
            CompletableFuture<Video> clip = videoAsync(request, p -> {});
            try { return clip.get(); }
            catch (InterruptedException e) {
                clip.cancel(true);
                Thread.currentThread().interrupt();
                throw new CancellationException("interrupted while waiting for " + shown);
            } catch (ExecutionException e) {
                if (e.getCause() instanceof RuntimeException r) throw r;
                if (e.getCause() instanceof Error err) throw err;
                throw new IllegalStateException(e.getCause());
            }
        }

        /**
         * A job on the server ({@code POST /v1/videos}), checked first as in-process ({@link Requests#video}), so that a
         * request either side refuses never reaches the server; the server's refusals of it (its model, ffmpeg, a full
         * line: {@link ServerBusyException}) are thrown here, before a future is made. Then the job is asked after every
         * {@link #VIDEO_POLL} on a virtual thread ({@link #follow}), {@code progress} told what it says, until it is
         * completed, when its mp4 is fetched ({@code GET /v1/videos/{id}/content}), or failed. Cancelling the future, a
         * {@code progress} that throws, or a poll or fetch that fails deletes the job ({@code DELETE /v1/videos/{id}}),
         * which stops the server's work. Once its mp4 is fetched the job is deleted too: this client has its clip, and
         * the server's job slot and storage are freed now rather than when the job expires, an hour later. A job the
         * server failed, or deleted, is left as it is.
         */
        @Override public CompletableFuture<Video> videoAsync(VideoRequest request, Consumer<VideoProgress> progress) {
            need(Capability.VIDEO);
            Objects.requireNonNull(progress, "progress");
            Map<String, Object> job = videoJob(post("videos", videoBody(Requests.video(request))));
            String jobId = (String) job.get("id");
            videoJobs.add(jobId);
            var out = new CompletableFuture<Video>();
            var ended = new AtomicBoolean();   // the server ended the job itself: completed (and fetched), failed, or deleted
            out.whenComplete((v, e) -> {
                if (e == null) return;   // its clip fetched: follow lets go of it
                if (ended.get()) videoJobs.remove(jobId);
                else Thread.ofVirtual().name("fornax-video-delete").start(() -> letGo(jobId));
            });
            Thread.ofVirtual().name("fornax-video-" + jobId).start(() -> follow(jobId, job, progress, out, ended));
            return out;
        }

        /** The request as {@code /v1/videos} takes it: what is left out the server chooses, as in-process. */
        private Map<String, Object> videoBody(VideoRequest r) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", id);
            body.put("prompt", r.prompt());
            body.put("size", r.width() + "x" + r.height());
            body.put("frames", r.frames());
            body.put("fps", r.fps());
            if (r.steps() != null) body.put("steps", r.steps());
            if (r.cfgScale() != null) body.put("cfg_scale", r.cfgScale());
            if (r.seed() != null) body.put("seed", r.seed());
            if (r.image() != null) body.put("input_reference", Base64.getEncoder().encodeToString(r.image().png()));
            if (r.endImage() != null) body.put("end_image", Base64.getEncoder().encodeToString(r.endImage().png()));
            body.put("audio", r.audio());
            return body;
        }
    }

    /**
     * Asks after a video job until it is done, failed or gone, or the future is done otherwise (cancelled, or failed by
     * {@code progress}): {@code progress} told each change of what it says ({@link #videoProgress}), the clip fetched
     * once it is completed ({@link #clip}), and its failure thrown as the route's error would be ({@link #videoFailure}).
     */
    private void follow(String id, Map<String, Object> job, Consumer<VideoProgress> progress, CompletableFuture<Video> out,
                        AtomicBoolean ended) {
        try {
            VideoProgress told = null;
            while (!out.isDone()) {
                switch (String.valueOf(job.get("status"))) {
                    case "completed" -> {
                        Video clip = clip(id, job);   // a fetch that fails deletes the job, as a poll that fails does
                        ended.set(true);
                        out.complete(clip);
                        letGo(id);   // fetched: the server needn't keep it its hour
                        return;
                    }
                    case "failed" -> {
                        ended.set(true);
                        out.completeExceptionally(videoFailure(job));
                        return;
                    }
                    case "queued", "in_progress" -> {
                        VideoProgress p = videoProgress(job);
                        if (!p.equals(told)) progress.accept(told = p);
                    }
                    default -> throw notA("a video job");
                }
                Thread.sleep(videoPoll);
                try { job = videoJob(get("videos/" + pathSegment(id))); }
                catch (CancellationException gone) {   // deleted on the server, by another client, or expired
                    ended.set(true);
                    throw gone;
                }
            }
        } catch (InterruptedException e) {
            out.completeExceptionally(new CancellationException("interrupted while following " + id));
        } catch (RuntimeException | Error e) {
            out.completeExceptionally(e);
        }
    }

    /**
     * {@code DELETE /v1/videos/{id}}, for a job no one waits for, then forgets it: whatever it answers, there is no one
     * to tell.
     */
    private void letGo(String id) {
        try { send(videoDelete(id)); }
        catch (RuntimeException e) { /* gone, closed, or unreachable: the server expires it in an hour */ }
        finally { videoJobs.remove(id); }
    }

    /** A video job's {@code DELETE}, bounded by {@link #videoDeleteTimeout}. */
    private HttpRequest videoDelete(String id) {
        return request("videos/" + pathSegment(id)).timeout(videoDeleteTimeout()).DELETE().build();
    }

    /** {@link #VIDEO_DELETE_TIMEOUT}, or the config's request timeout if that is shorter. */
    private Duration videoDeleteTimeout() { return shorter(VIDEO_DELETE_TIMEOUT); }

    /** {@code id} as one path segment, encoded whole. */
    private static String pathSegment(String id) { return URLEncoder.encode(id, StandardCharsets.UTF_8).replace("+", "%20"); }

    /**
     * What a job queued or in progress says, as {@link VideoProgress}: queued, its {@code queue_position}; in progress,
     * its {@code phase} ({@code loading}, {@code generating} or {@code encoding}), its {@code step} and {@code steps},
     * {@code stage} and {@code stages}, its {@code progress} as the fraction done, and its {@code remaining_seconds} as
     * the time left (none where it is missing or isn't from 0 to a year). A number missing or out of range is 0 (and a
     * stage 1).
     */
    private static VideoProgress videoProgress(Map<String, Object> job) {
        int stages = Math.max(1, count(job.get("stages"))), stage = Math.clamp(count(job.get("stage")), 1, stages);
        if ("queued".equals(job.get("status"))) {
            int place = count(job.get("queue_position"));
            return new VideoProgress(VideoProgress.Phase.QUEUED, place > 0 ? place : -1, 0, 0, 1, stages, 0);
        }
        double done = job.get("progress") instanceof Number n ? Math.clamp(n.doubleValue() / 100, 0, 1) : 0;
        java.time.Duration left = ProgressComments.remaining(job.get("remaining_seconds"));
        return switch (String.valueOf(job.get("phase"))) {
            case "loading" -> new VideoProgress(VideoProgress.Phase.LOADING, 0, 0, 0, 1, stages, 0, left);
            case "encoding" -> new VideoProgress(VideoProgress.Phase.ENCODING, 0, count(job.get("steps")),
                    count(job.get("steps")), stage, stages, 1, left);
            default -> new VideoProgress(VideoProgress.Phase.GENERATING, 0, count(job.get("step")),
                    count(job.get("steps")), stage, stages, done, left);
        };
    }

    /** A count a job gave, or 0 for none (or for one that isn't a count). */
    private static int count(Object n) {
        return n instanceof Number c && c.longValue() >= 0 && c.longValue() <= Integer.MAX_VALUE ? c.intValue() : 0;
    }

    /**
     * A completed job's clip: its mp4 ({@code GET /v1/videos/{id}/content}, at most {@link #MAX_VIDEO_BYTES}, and an
     * mp4 by its {@code ftyp} box), with what the job says of it: its {@code size} (the clip's), {@code frames},
     * {@code fps}, {@code seconds}, {@code seed} and {@code audio}. A job without them, or an mp4 that isn't one, is the
     * server's fault.
     */
    private Video clip(String id, Map<String, Object> job) {
        String what = "a video job";
        var wh = job.get("size") instanceof String s ? s.split("x", -1) : new String[0];
        if (wh.length != 2 || !wh[0].matches("[0-9]{1,5}") || !wh[1].matches("[0-9]{1,5}")
                || !(job.get("frames") instanceof Number frames) || !(job.get("fps") instanceof Number fps)
                || !(job.get("seconds") instanceof Number seconds) || !(job.get("seed") instanceof Number seed)
                || !(job.get("audio") instanceof Boolean audio)) throw notA(what);
        byte[] mp4 = bounded(get("videos/" + pathSegment(id) + "/content"), MAX_VIDEO_BYTES, "a video");
        if (mp4.length < 12 || !new String(mp4, 4, 4, StandardCharsets.ISO_8859_1).equals("ftyp"))
            throw notA("an mp4");
        try {
            return new Video(mp4, Integer.parseInt(wh[0]), Integer.parseInt(wh[1]), count(frames), count(fps),
                    seconds.doubleValue(), seed.longValue(), audio);
        } catch (IllegalArgumentException e) { throw notA(what); }
    }

    /**
     * A failed job's {@code error}, as the route's own error would be thrown: {@code model_not_loaded} (a model
     * unloaded while it waited, where models load only when told to) {@link NotLoadedException},
     * {@code insufficient_memory} {@link NoRoomException}, {@code model_failed} {@link ModelFailedException},
     * {@code invalid_request} (a first frame that doesn't decode, say) {@link ServerInvalidRequestException}, and any
     * other {@link ServerFailedException}, with the status 500 the server's own failure has.
     */
    private RuntimeException videoFailure(Map<String, Object> job) {
        Map<String, Object> error = Json.map(job.get("error"));
        String code = error != null && error.get("code") instanceof String c ? c : null;
        String said = error != null && error.get("message") instanceof String m ? m : null;
        String message = said != null ? said : "the clip failed on " + shown;
        String model = job.get("model") instanceof String m ? m : null;
        return switch (code == null ? "" : code) {
            case MODEL_NOT_LOADED -> new NotLoadedException(message, model, 0);
            case INSUFFICIENT_MEMORY -> new NoRoomException(message, model, 0, 0, List.of());
            case MODEL_FAILED -> new ModelFailedException(message);
            case "invalid_request" -> new ServerInvalidRequestException(message, shown, ServerFailedException.IN_STREAM, code, said);
            default -> new ServerFailedException(shown, 500, code, said);
        };
    }

    /**
     * {@code /v1/images/generations}' reply: each image's PNG, its size read from the PNG itself, and the prompt it was
     * drawn from where the server says (its {@code revised_prompt}: an upsampled request's). It must hold exactly the
     * {@code n} images asked for, as in-process: a short or empty list would pass for an answer (and {@code getFirst()}
     * would fail far from the cause), and a surplus isn't what was asked for, so rather than drop images a server should
     * never have sent, both are the server's fault.
     */
    List<Image> images(Object json, int n) {
        Map<String, Object> reply = Json.map(json);
        List<Object> data = reply == null ? null : Json.list(reply.get("data"));
        int count = data == null ? 0 : data.size();
        if (count != n) throw new UnexpectedReplyException(shown, "answered with " + (count == 0 ? "no images"
                : count < n ? count + " of the " + n + " images asked for" : count + " images, not the " + n + " asked for"));
        List<Image> out = new ArrayList<>();
        for (Object o : data) {
            Map<String, Object> image = Json.map(o);
            if (image == null || !(image.get("b64_json") instanceof String b64))
                throw new UnexpectedReplyException(shown, "answered with an image that isn't b64_json");
            Object revised = image.get("revised_prompt");
            if (revised != null && !(revised instanceof String))
                throw new UnexpectedReplyException(shown, "answered with a revised_prompt that isn't a string");
            out.add(png(base64(b64, "an image")).withRevisedPrompt((String) revised));
        }
        return out;
    }

    /** A speech reply's WAV, a whole one or an older server's answer to a stream, as {@link Speech}, else the server's fault. */
    private Speech wavSpeech(byte[] wav) {
        try { return Wav.speech(wav); }
        catch (IllegalArgumentException e) {
            throw new UnexpectedReplyException(shown, "answered with something that isn't speech: " + e.getMessage());
        }
    }

    /** A base64 WAV of a reply ({@code what} is what was asked for) as a {@link Track}, else the server's fault. */
    private Track track(Object b64, String what) {
        try { return Wav.track(base64(b64, what)); }
        catch (IllegalArgumentException e) {
            throw new UnexpectedReplyException(shown, "answered with something that isn't " + what + ": " + e.getMessage());
        }
    }

    /** A reply's base64 string ({@code what} is what was asked for) as its bytes, else the server's fault. */
    private byte[] base64(Object b64, String what) {
        if (!(b64 instanceof String s)) throw notA(what);
        try { return Base64.getDecoder().decode(s); }
        catch (IllegalArgumentException e) {
            throw new UnexpectedReplyException(shown, "answered with " + what + " that isn't base64: " + e.getMessage());
        }
    }

    /** A PNG with its size, from its header ({@link Image#of}): the server sends no size of its own for each image. */
    private Image png(byte[] png) {
        try { return Image.of(png); }
        catch (IllegalArgumentException e) { throw new UnexpectedReplyException(shown, "answered with an image that isn't a PNG"); }
    }


    /** A file in a multipart form: its field's name, its file name, its type and its bytes. */
    private record FilePart(String name, String fileName, String type, byte[] bytes) {
        /** A WAV file under this field's name, as the audio routes take one. */
        static FilePart wav(String name, byte[] wav) { return new FilePart(name, "audio.wav", "audio/wav", wav); }
    }

    /**
     * A {@code multipart/form-data} POST to {@code path}, the fields first, then the files, with this server's key: the
     * form OpenAI's upload routes take (transcriptions, image edits) and Fornax4j's stems route takes as they do.
     */
    private HttpRequest form(String path, Map<String, String> fields, List<FilePart> files) {
        String boundary = "fornax" + HexFormat.of().formatHex(randomBytes());
        return request(path).header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(multipart(boundary, fields, files))).build();
    }

    private static byte[] randomBytes() {
        byte[] b = new byte[12];
        ThreadLocalRandom.current().nextBytes(b);
        return b;
    }

    private static byte[] multipart(String boundary, Map<String, String> fields, List<FilePart> files) {
        var out = new ByteArrayOutputStream();
        for (var f : fields.entrySet()) {
            out.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + f.getKey() + "\"\r\n\r\n"
                    + f.getValue() + "\r\n").getBytes(StandardCharsets.UTF_8));
        }
        for (FilePart f : files) {
            out.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + f.name() + "\"; filename=\""
                    + f.fileName() + "\"\r\nContent-Type: " + f.type() + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.writeBytes(f.bytes());
            out.writeBytes("\r\n".getBytes(StandardCharsets.UTF_8));
        }
        out.writeBytes(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }
}
