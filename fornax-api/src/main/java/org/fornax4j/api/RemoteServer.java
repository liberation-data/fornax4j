package org.fornax4j.api;

import org.fornax4j.api.ServerDiscovery.RunningServer;
import org.fornax4j.api.internal.ChatAssembly;
import org.fornax4j.api.internal.Clients;
import org.fornax4j.api.internal.ContentTokens;
import org.fornax4j.api.internal.Decisions;
import org.fornax4j.api.internal.DirectHere;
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
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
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
 *
 * <p>Requests go to its {@link Endpoint}, the server's address and key, which each request reads once and uses
 * throughout, so that its messages name the server it asked. On the shared server ({@link Fornax#shared}), whose
 * address and token change when any app restarts it, the endpoint is replaced when a request finds the server gone
 * ({@link #refresh}), through the one {@link HttpClient}, so its models, opened from it before, go on: a request is
 * sent once more, there, only when its failure proves no server acted on it ({@link #neverActedOn}). What a server
 * says of itself is kept with the endpoint it was asked of, and a model's traits with the join they were read on, so
 * that the server joined, which may be an upgrade or a downgrade, is asked afresh rather than taken for the last.
 *
 * <p>Work a request leaves on a server (a download, a video job) is {@link Held} by the server that answered it, and
 * its follow-ups are fenced to it ({@link #on}): sent there alone, never joining, and {@link Lost} only once that
 * server is gone. On a shared server, which server answers is told by one signal: the token in its discovery file,
 * fresh at each start, which the server proves it holds on every reply ({@link ServerDiscovery.Challenge}). A reply
 * that proves it is home, whatever its status; one that doesn't is another server, unless it is a passing fault; and
 * no reply at all is settled by the discovery file and home's process. So another server's 404 can never be taken for
 * the work stopped, no follow-up starts a server, and what was lost to a restart is decided in that one place; what
 * a lost download then does, adopted by the server joined or not ({@link #adopt}), is its own follower's choice, and
 * a video job, which no other server has, is simply over.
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
     * How many polls in a row, of a download or a video job, may fail as a passing fault before their follower says so
     * ({@link #poll}): the server lost for a moment (an I/O error, a timeout) or a proxy's 502, 503 or 504. Each waits
     * twice as long as the last, from the poll's own wait: for a download ({@link #DOWNLOAD_POLL}) some 15 seconds in
     * all before the fourth retry's failure stands (#466), for a video job ({@link #VIDEO_POLL}) some 30.
     */
    static final int POLL_RETRIES = 4;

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

    /** The error code of an import stopped by a cancel of the model's download: a 409, thrown as in-process. */
    private static final String IMPORT_CANCELLED = "import_cancelled";

    /**
     * Where requests go now: read once by each request, which then uses it throughout, its messages included, so that
     * each names the server it asked. Replaced only by {@link #refresh}, once a shared server is joined again.
     */
    private volatile Endpoint endpoint;
    /** How a shared server is joined again ({@link Rejoin}), or null for a server the config names, never rejoined. */
    private final Rejoin rejoin;
    /**
     * Held by {@link #refresh} while it joins: requests that find the server gone at once make one join, and those
     * that wait for it then take what it joined. A lock rather than {@code synchronized}, as a join waits for a
     * launcher, which would pin a virtual thread to its carrier on a JDK before 24.
     */
    private final ReentrantLock rejoining = new ReentrantLock();
    /** How long to wait to connect, for a reply to begin, and between a reply's bytes ({@link FornaxConfig}). */
    private final FornaxConfig.Timeouts timeouts;
    /** The one client every request goes through, whichever server it goes to: so {@link #close} cuts off them all. */
    private final HttpClient http;
    private volatile boolean closed;
    /** The most a stream may send in one event or line, and an older server's whole speech: {@link #MAX_EVENT_BYTES}, or set. */
    private final long maxEvent;
    /** How often a video job is asked after: {@link #VIDEO_POLL}, or a test's. */
    private volatile Duration videoPoll = VIDEO_POLL;
    /**
     * The video jobs posted and not yet let go of ({@link #letGo}), each with the server that holds it: followed, or
     * being deleted. {@link #close} deletes those left on a server still current, so that a client closed mid-clip
     * doesn't leave the server making it.
     */
    private final Set<Held> videoJobs = ConcurrentHashMap.newKeySet();

    /** With the default timeouts ({@link FornaxConfig.Timeouts#DEFAULT}) and stream cap ({@link #MAX_EVENT_BYTES}). */
    RemoteServer(URI server, Secret apiKey) { this(server, apiKey, FornaxConfig.Timeouts.DEFAULT, MAX_EVENT_BYTES); }

    /**
     * {@code maxEvent} is the most a stream may send in one event or line, in bytes ({@link #MAX_EVENT_BYTES}). A
     * server on this machine ({@link DirectHere}), as the shared server always is, is talked to directly, never through
     * the JVM's proxy selector, as discovery's own checks are made. A server elsewhere may need a proxy, and goes
     * through the selector.
     */
    RemoteServer(URI server, Secret apiKey, FornaxConfig.Timeouts timeouts, long maxEvent) {
        this(server, apiKey, timeouts, maxEvent, null);
    }

    /** On a shared server, joined again as {@code rejoin} says once it is found gone; null for one never rejoined. */
    RemoteServer(URI server, Secret apiKey, FornaxConfig.Timeouts timeouts, long maxEvent, Rejoin rejoin) {
        if (maxEvent <= 0) throw new IllegalArgumentException("a stream's cap must be positive, not " + maxEvent);
        this.maxEvent = maxEvent;
        this.endpoint = rejoin == null ? Endpoint.of(server, apiKey) : Endpoint.of(server, apiKey, rejoin.first());
        this.rejoin = rejoin;
        this.timeouts = Objects.requireNonNull(timeouts, "timeouts");
        this.http = HttpClient.newBuilder().connectTimeout(timeouts.connect()).proxy(DirectHere.SELECTOR).build();
    }

    /**
     * The server requests go to: its API base (ending in {@code /v1}), that base as messages show it (never its user
     * info, query or fragment: {@link FornaxConfig#shown}), the key sent, the process of the shared server it was
     * joined as ({@code pid}, from its discovery file; {@link #NO_PID} for a server the config names, whose process
     * this client doesn't know), and its {@code /health} as it answered ({@code said}: null until it has;
     * {@link #health(Endpoint)}), and, on a shared server, the server as its discovery file named it when it was
     * joined ({@code running}: null for a server the config names; {@link Fornax#server}). On a shared server, the key is the discovery token, fresh at each start, so it is
     * which run of the server this is: a join that finds the same run again makes a new endpoint with the same key.
     * The health answer is kept on the endpoint that gave it, not on the {@link RemoteServer}, so that what one server
     * said can never stand for another's: a shared server joined again is a new endpoint, asked afresh. It is asked
     * once for each, not before each sized call, as what a server takes, and its idle timeout, are fixed for as long
     * as it runs. Only an answer is kept, never a failure to ask. Prints as messages show the server, never with the
     * key.
     */
    record Endpoint(URI base, String shown, Secret key, long pid, AtomicReference<Map<String, Object>> said,
                    RunningServer running) {
        /** The {@code pid} of an endpoint whose process isn't known: a server the config names. */
        static final long NO_PID = 0;

        /** {@code server}'s endpoint, its health not asked yet, its process not known ({@link #NO_PID}). */
        static Endpoint of(URI server, Secret key) { return of(server, key, null); }

        /** The endpoint of the shared server {@code s}, as its discovery file names it. */
        static Endpoint of(RunningServer s) { return of(s.url(), s.token(), s); }

        /**
         * {@code server}'s endpoint, its health not asked yet: its URL with {@code /v1} added unless it ends in it; on
         * the shared server {@code running} (its process, {@code pid}, from it), else null ({@link #NO_PID}).
         */
        static Endpoint of(URI server, Secret key, RunningServer running) {
            String s = server.toString().replaceAll("/+$", "");
            URI base = URI.create(s.endsWith("/v1") ? s : s + "/v1");
            return new Endpoint(base, FornaxConfig.shown(base.toString()), key,
                    running == null ? NO_PID : running.pid(), new AtomicReference<>(), running);
        }

        /** The server's {@code /health}: beside {@link #base}'s {@code /v1}, under the same path. */
        URI health() {
            String b = base.toString();
            return URI.create(b.substring(0, b.length() - "/v1".length()) + "/health");
        }

        @Override public String toString() { return shown; }
    }

    /**
     * How {@link Fornax#shared} is on its shared server: the server it joined first ({@code first}, whose process the
     * first endpoint keeps); how it joins one again ({@code join}: {@link SharedServer#connect}, with its options); how
     * it joins one only if one is running ({@code find}: the same, never starting one), for a follow-up's adoption
     * ({@link #adopt}), which must never start a server the user stopped; what the discovery file names now
     * ({@code listed}: {@link SharedServer#listed}, unchecked, asking no server), for a follow-up that got no reply
     * ({@link #gone}); and whom it tells of each server it joins again ({@code told}:
     * {@link SharedServer.Options.Builder#onRejoin}); and the app it names on every request ({@code client}, the
     * registered id of {@link SharedServer.Options.Builder#client}), null for none.
     */
    record Rejoin(RunningServer first, Supplier<RunningServer> join, Supplier<RunningServer> find,
                  Supplier<Optional<RunningServer>> listed, Consumer<RunningServer> told, String client) {
        Rejoin {
            Objects.requireNonNull(first, "first");
            Objects.requireNonNull(join, "join");
            Objects.requireNonNull(find, "find");
            Objects.requireNonNull(listed, "listed");
            Objects.requireNonNull(told, "told");
        }

        /** Naming no app. */
        Rejoin(RunningServer first, Supplier<RunningServer> join, Supplier<RunningServer> find,
               Supplier<Optional<RunningServer>> listed, Consumer<RunningServer> told) {
            this(first, join, find, listed, told, null);
        }

        /**
         * Joined, and found, the same way, and no discovery file: for tests whose join never starts a server, and
         * whose follow-ups aren't asked after.
         */
        Rejoin(RunningServer first, Supplier<RunningServer> join, Consumer<RunningServer> told) {
            this(first, join, join, Optional::empty, told);
        }
    }

    /**
     * Work a request made on a server, which lives there alone (a download, a video job): the endpoint that answered
     * the request that made it ({@code home}: the server joined, for a request sent once more after a 401), and its id
     * there. {@code home} is also who that server is: on a shared server, its discovery token ({@link Endpoint#key})
     * and its process ({@link Endpoint#pid}), by which {@link #on} tells it from another run of the shared server.
     * Its follow-ups go to {@code home} alone: another server has none of the work, and its 404 for it would read as
     * the work stopped.
     */
    record Held(Endpoint home, String id) {}

    /**
     * What {@link #on} throws for work whose server, on a shared server, is gone: a reply that doesn't prove it holds
     * the work's token (another run of the server, or another program, on its port), and isn't a passing fault; or no
     * reply, with the work's server's process dead, or the discovery file naming another run ({@link #gone}). Nothing
     * of it is sent anywhere else. Its follower decides what that means: a download tries adopting it ({@link #adopt}),
     * a video job is over ({@link #as}). It never reaches an app: {@link #as} makes it the
     * {@link ServerUnreachableException} it stands for. {@code now} is the endpoint current when it was found, which
     * its message names; {@code why}, the failure or reply that showed it.
     */
    private static final class Lost extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final transient Endpoint now;

        Lost(Endpoint now, RuntimeException why) {
            super(null, why, false, false);
            this.now = now;
        }

        /** As the app sees it ({@link #restartedDuring}), with what proved it beside it. */
        ServerUnreachableException as(String doing, String again) {
            ServerUnreachableException e = restartedDuring(now, doing, again);
            if (getCause() != null) e.addSuppressed(getCause());
            return e;
        }
    }

    /** A {@code /health} answer ({@code said}), and the endpoint that gave it, for messages that name it. */
    private record Health(Endpoint at, Map<String, Object> said) {}

    /** The base of the server requests go to now. */
    URI base() { return endpoint.base(); }

    /** The endpoint requests go to now: for tests, and {@link Fornax#server}. */
    Endpoint endpoint() { return endpoint; }

    /** The timeouts it waits by, as its config gave them: for tests. */
    FornaxConfig.Timeouts timeouts() { return timeouts; }

    /** How often a video job is asked after: for tests, which don't wait a second a poll. */
    void videoPoll(Duration every) { this.videoPoll = Objects.requireNonNull(every, "every"); }

    /**
     * For {@link Fornax#close}: its models refuse calls from now on, the video jobs it still follows are deleted on the
     * server that holds each (best effort, waited for at most {@link #videoDeleteTimeout}), and calls under way are cut
     * off. A job whose server is no longer the shared server is gone with it: nothing is sent for it, and nothing
     * joins, so a close never starts a server, nor sends another server a DELETE for a job it never had. Which jobs
     * those are is told by the token alone, a cheap test that needs no reply: the endpoint now holds the job's token
     * ({@link Endpoint#key}) only if no other run of the server has been joined since.
     */
    void close() {
        if (closed) return;
        closed = true;
        Endpoint now = endpoint;
        CompletableFuture<?>[] deletes = videoJobs.stream()
                .filter(h -> Objects.equals(h.home().key(), now.key()))
                .map(h -> http.sendAsync(build(videoDelete(h.id()), h.home()), HttpResponse.BodyHandlers.discarding()))
                .toArray(CompletableFuture<?>[]::new);
        try { CompletableFuture.allOf(deletes).get(videoDeleteTimeout().toMillis(), TimeUnit.MILLISECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        catch (ExecutionException | TimeoutException e) { /* gone or unreachable: the server expires it in an hour */ }
        http.shutdownNow();
    }

    private void checkOpen() {
        if (closed) throw new IllegalStateException("this Fornax is closed");
    }

    /**
     * The model by this name on the server, its traits asked for now ({@link #listed}): a name it doesn't have fails
     * here.
     */
    Model open(String id) { return new RemoteModel(id, listed(id)); }

    /**
     * The model's traits as the server lists them now ({@code GET /v1/models/{id}}), with the key of the server that
     * listed them: a name it doesn't have fails, as {@link UnknownModelException}.
     */
    private Traits listed(String id) {
        Replied r = json(get(modelPath(id)));
        Map<String, Object> m = Json.map(r.json());
        if (info(m) == null) throw notA(r.at(), "a model");
        return new Traits(r.at().key(), Set.copyOf(traits(m)));
    }

    /**
     * A model's traits ({@code set}), as the server whose key is {@code key} listed them: a shared server restarted
     * has a new token, and may be another version, with other traits; one joined again as it was has the same token,
     * and the same traits, so it isn't asked again.
     */
    private record Traits(Secret key, Set<Capability> set) {}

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
     * {@code context_length}, to a server that says it takes one ({@link #needContextSizes}), a shared server joined
     * again before it is sent once more there included; without one, no body, as a server from before sizes takes it.
     */
    ModelInfo manage(String id, LocalProvider.Action action, int contextLength) {
        String path = modelPath(id) + switch (action) {
            case LOAD -> "/load";
            case UNLOAD -> "/unload";
            case PIN, UNPIN -> "/pin";
        };
        String method = action == LocalProvider.Action.UNPIN ? "DELETE" : "POST";
        Call c = contextLength > 0
                ? post(path, Json.obj("context_length", contextLength)).checked(this::needContextSizes)
                : call(path, b -> b.method(method, HttpRequest.BodyPublishers.noBody()));
        Replied r = json(c);
        ModelInfo m = info(Json.map(r.json()));
        if (m == null) throw notA(r.at(), "a model");
        return m;
    }

    /**
     * What the server says loading the model with each size would take ({@code GET /v1/models/{id}/estimate}, each size
     * a {@code context_length} parameter), in the order asked, of a server that says it takes sizes
     * ({@link #needContextSizes}). An answer that isn't one estimate a size, in order, each saying whether a load and a
     * pin fit, is the server's fault.
     */
    List<ContextEstimate> estimate(String id, List<Integer> contextLengths) {
        StringBuilder query = new StringBuilder();
        for (int n : contextLengths) query.append(query.isEmpty() ? "?" : "&").append("context_length=").append(n);
        Replied r = json(get(modelPath(id) + "/estimate" + query).checked(this::needContextSizes));
        List<Object> answer = Json.list(r.json());
        if (answer == null || answer.size() != contextLengths.size())
            throw notA(r.at(), "an estimate for each size");
        List<ContextEstimate> out = new ArrayList<>();
        for (int i = 0; i < answer.size(); i++) {
            Map<String, Object> e = Json.map(answer.get(i));
            if (e == null || !(e.get("context_length") instanceof Number n) || n.intValue() != contextLengths.get(i)
                    || !(e.get("fits") instanceof Boolean fits) || !(e.get("pin_fits") instanceof Boolean pinFits))
                throw notA(r.at(), "an estimate for each size");
            // the totals a server may leave out (a caller its policy doesn't let observe it): -1, never 0. A server
            // from before the disk fields answers only for a model on disk: sized from its files, nothing to download
            out.add(new ContextEstimate(n.intValue(), size(e.get("memory_bytes")), fits, total(e.get("budget_bytes")),
                    total(e.get("available_bytes")), fits ? null : reason(e.get("reason")), pinFits,
                    pinFits ? null : reason(e.get("pin_reason")), total(e.get("pin_cap_bytes")),
                    total(e.get("pinned_bytes")), sized(e.get("sized")),
                    e.get("download_bytes") == null ? 0 : size(e.get("download_bytes")), total(e.get("disk_free_bytes")),
                    !(e.get("disk_fits") instanceof Boolean diskFits) || diskFits));
        }
        return List.copyOf(out);
    }

    /**
     * How a server says it sized an estimate, or null for a way this client doesn't know; {@code files} where it says
     * none, as a server from before it answered only for a model on disk.
     */
    private static ContextEstimate.Sizing sized(Object code) {
        if (code == null) return ContextEstimate.Sizing.FILES;
        return code instanceof String c ? ContextEstimate.Sizing.of(c) : null;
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
    boolean takesContextSizes() { return Boolean.TRUE.equals(health().said().get(CONTEXT_SIZES)); }

    /**
     * Whether the server's {@code GET /health} says its idle timeout ({@code idle_minutes}, a number or null): false
     * for a server from before it, or without a health route.
     *
     * @throws ServerRefusedException as {@link #health()} throws it, and the rest likewise
     */
    boolean reportsIdleTimeout() { return health().said().containsKey(IDLE_MINUTES); }

    /**
     * How long the server keeps a model loaded unused, as its {@code /health} says ({@code "idle_minutes": N}); empty
     * for a server that never unloads one for being idle ({@code null}).
     *
     * @throws UnsupportedByServerException for a server that doesn't say ({@link #reportsIdleTimeout})
     * @throws UnexpectedReplyException     for a value that isn't a positive number or null
     * @throws ServerRefusedException       as {@link #health()} throws it, and the rest likewise
     */
    Optional<Duration> idleTimeout() {
        Health health = health();
        Map<String, Object> h = health.said();
        String shown = health.at().shown();
        if (!h.containsKey(IDLE_MINUTES))
            throw new UnsupportedByServerException(shown + " doesn't say how long it keeps an idle model loaded: its "
                    + "/health has no \"" + IDLE_MINUTES + "\", as a Fornax4j Server from before it hasn't. Upgrade the "
                    + "server, or ask reportsIdleTimeout() first", shown, IDLE_MINUTES);
        Object minutes = h.get(IDLE_MINUTES);
        if (minutes == null) return Optional.empty();
        if (!(minutes instanceof Number n) || !(n.doubleValue() > 0) || Double.isInfinite(n.doubleValue()))
            throw notA(health.at(), "an idle timeout in minutes");
        return Optional.of(Duration.ofMillis(Math.round(n.doubleValue() * 60_000)));
    }

    /**
     * The current endpoint's {@code /health} ({@link #health(Endpoint)}), with the endpoint that answered. On a shared
     * server, a failure that proves no server acted on it ({@link #neverActedOn(RuntimeException)}: the server
     * restarted) has it asked once more of the server joined again, as any request is sent once more.
     */
    private Health health() {
        checkOpen();
        Endpoint at = endpoint;
        try { return new Health(at, health(at)); }
        catch (RuntimeException e) {
            if (rejoin == null || !neverActedOn(e)) throw e;
            Endpoint fresh = rejoined(at, e, true);
            return new Health(fresh, health(fresh));
        }
    }

    /**
     * {@code at}'s {@code GET /health}, asked of it with its key the first time and its answer kept on it
     * ({@link Endpoint#said}): empty for a server without a health route (a 404), which is older than every field in
     * it. Sent to {@code at} alone, once, with no join and no second sending of its own: a failure is the failure of
     * the call that asked, whose own one sending more ({@link #open}) is the only one, so a call joins at most once.
     *
     * @throws ServerRefusedException     for a health refused for the key
     * @throws UnexpectedReplyException   for a health that isn't a JSON object
     * @throws ServerUnreachableException for a server that can't be reached: nothing is kept, so the next call asks
     */
    private Map<String, Object> health(Endpoint at) {
        Map<String, Object> known = at.said().get();
        if (known != null) return known;
        Duration bound = shorter(HEALTH_TIMEOUT);
        Call call = call(Endpoint::health, b -> b.timeout(bound).GET());
        HttpRequest req = build(call, at);
        HttpResponse<InputStream> res;
        try { res = http.send(req, idleBound()); }
        catch (IOException e) { throw unreachable(at, req, e); }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw interrupted(at);
        }
        Opened o = new Opened(at, req, res);
        Answer answer = new Answer(at, res.statusCode(), res.headers(), whole(o));
        Map<String, Object> said = answer.statusCode() == 404 ? Map.of() : object(at, reply(answer), "a health");
        at.said().compareAndSet(null, said);
        return at.said().get();
    }

    /**
     * Refuses a call with a context size, before it is sent to {@code at}, where {@code at} doesn't say it takes one
     * ({@link #takesContextSizes}): it would drop the size and load the model at its own, and say nothing. Asked of
     * the endpoint the call is about to be sent to, each time it is, so a call sent once more to a shared server
     * joined again is checked there.
     */
    private void needContextSizes(Endpoint at) {
        if (!Boolean.TRUE.equals(health(at).get(CONTEXT_SIZES)))
            throw new UnsupportedByServerException(at.shown() + " takes no context size with a load, pin or estimate: "
                    + "its /health doesn't say \"" + CONTEXT_SIZES + "\": true, as a Fornax4j Server from before sizes "
                    + "doesn't. Load or pin without a size, or upgrade the server", at.shown(), CONTEXT_SIZES);
    }

    /**
     * Downloads the model on the server ({@code POST /v1/models/{id}/download}), with this server's key: done at once
     * for its 200 (on disk already), failed at once where its answer already says why (a download that failed before
     * the server answered), else followed by asking for the model ({@code GET /v1/models/{id}}) every
     * {@link #DOWNLOAD_POLL} on a virtual thread, {@code progress} told what its listing says, until it is no longer
     * downloading: then done, or failed as its {@code state.error} says ({@link DownloadFailures}). A poll that fails
     * as a passing fault ({@link #passing}) is asked again ({@link #poll}), the server's download going on meanwhile.
     * Cancelling it is a {@code DELETE /v1/models/{id}/download}, which stops the server's download and deletes its
     * partial files. A {@code progress} that throws is told no more, as in-process: its failure isn't the download's.
     *
     * <p>The download is the server's that answered the POST ({@link Held}), and its polls and its cancel go to that
     * server alone ({@link #on}), never joining: so a 404 there is the download stopped there (by another client), and
     * none of them starts a shared server the user stopped. Once that server is gone, the download is lost with it,
     * unless the shared server joined has it ({@link #adopt}). A cancel of a download whose server is gone sends
     * nothing and throws nothing: the result is cancelled, and nothing is left to stop. Otherwise the DELETE's failure
     * is thrown to the caller, as from a server the config names, as its partial files may be left there.
     */
    Download download(String id, Consumer<DownloadProgress> listener) {
        Consumer<DownloadProgress> progress = untilItThrows(listener);
        Replied r = json(call(modelPath(id) + "/download", b -> b.POST(HttpRequest.BodyPublishers.noBody())));
        Map<String, Object> started = Json.map(r.json());
        ModelInfo m = info(started);
        if (m == null) throw notA(r.at(), "a model");
        var result = new CompletableFuture<ModelInfo>();
        var held = new AtomicReference<>(new Held(r.at(), m.id()));   // moved only by an adoption
        RuntimeException failed = failure(started, m.id());   // it failed before the server answered
        if (failed != null) result.completeExceptionally(failed);
        else if (m.state() != ModelInfo.State.DOWNLOADING) return Download.done(m);
        else {
            tell(progress, m.id(), started);
            Thread.ofVirtual().name("fornax-download-" + m.id()).start(() -> follow(held, progress, result));
        }
        return new Download(m.id(), result, () -> {
            // cancelled before the DELETE, so a poll that sees the download stopped by it doesn't take it for done
            result.completeExceptionally(new CancellationException(m.id() + "'s download was cancelled"));
            try { json(on(held.get(), call(modelPath(m.id()) + "/download", HttpRequest.Builder::DELETE))); }
            catch (Lost gone) { /* gone with its server: nothing there to stop */ }
        });
    }

    /**
     * Imports a file on the server's machine into the server's cache ({@code POST /v1/models/{id}/import}, its body
     * {@code {"path": "<absolute path>", "pin": <pin>}}), with this server's key: the reply once the file is in place (or
     * found, or refused), the model as {@code GET /v1/models} lists it with the import's {@code outcome} and
     * {@code message} in its {@code import} field. A reply without them, or with an outcome this client doesn't know, is
     * the server's fault.
     */
    ModelImport importModel(String id, java.nio.file.Path file, boolean pin) {
        Replied r = json(post(modelPath(id) + "/import", Json.obj("path", file.toString(), "pin", pin)));
        Map<String, Object> listed = Json.map(r.json());
        ModelInfo m = info(listed);
        Map<String, Object> told = listed == null ? null : Json.map(listed.get("import"));
        if (m == null || told == null || !(told.get("outcome") instanceof String o)) throw notA(r.at(), "an import");
        ModelImport.Outcome outcome;
        try { outcome = ModelImport.Outcome.valueOf(o.toUpperCase(java.util.Locale.ROOT)); }
        catch (IllegalArgumentException e) { throw notA(r.at(), "an import (its outcome is " + o + ")"); }
        return new ModelImport(m.id(), outcome, m, told.get("message") instanceof String msg ? msg : "");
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

    /**
     * Asks after a download under way on the server that holds it ({@code held}, {@link #on}), until it is done,
     * failed or cancelled, or this is closed. A 404 there is the download stopped there by another client, with
     * nothing of it on disk to list: cancelled. That server gone ({@link Lost}), the download is adopted by the shared
     * server joined, if it has it ({@link #adopt}), and followed there; else it is lost with its server.
     */
    private void follow(AtomicReference<Held> held, Consumer<DownloadProgress> progress,
                        CompletableFuture<ModelInfo> result) {
        String id = held.get().id();
        try {
            while (!result.isDone()) {
                Replied r;
                try {
                    r = poll(DOWNLOAD_POLL, result, () -> json(on(held.get(), get(modelPath(id)))));
                    if (r == null) return;   // cancelled, or closed, while waiting
                } catch (UnknownModelException gone) {
                    result.completeExceptionally(new CancellationException(id + "'s download was cancelled"));
                    return;
                } catch (Lost lost) {
                    r = adopt(held, lost);
                }
                Map<String, Object> listed = Json.map(r.json());
                ModelInfo m = info(listed);
                if (m == null) throw notA(r.at(), "a model");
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
     * A download whose server is gone ({@code lost}), asked after once of the shared server as it is now
     * ({@code GET /v1/models/{id}}), joined by a join that never starts one ({@link Rejoin#find}): the listing of the
     * server that answered, if it is downloading the model (another client started it there again), its download then
     * followed there ({@code held} moved to it), or has the model whole on disk, when the download is done. Anything
     * else (the model not whole there, unknown there, or no server to ask) is the download lost with the server it
     * ran on ({@link #restartedDuring}), never taken for done or for cancelled, as a 404 from the server joined isn't
     * the download stopped.
     *
     * <p>Where the endpoint is still the gone server's run (it has the download's token: no request has joined
     * another since), it is joined again first ({@link #refresh}, never starting one), as that server is gone, and one
     * restarted on its port without keys would take the old token, unproved; the GET is then sent once. Where another
     * request has joined another run already, the GET goes there, sent once more to the server found if it fails as
     * no server acted on it ({@link #open(Call, Resend)}), so the follower joins nothing of its own.
     */
    private Replied adopt(AtomicReference<Held> held, Lost lost) {
        String id = held.get().id();
        String doing = "downloaded " + id + ", and the download", again = "download it again";
        Answer a;
        try {
            Resend resend = new Resend(false);
            Endpoint now = endpoint;
            if (Objects.equals(now.key(), held.get().home().key())) {   // the endpoint is still the gone run's
                resend.spent = true;
                refresh(now, false);
            }
            a = send(get(modelPath(id)), resend);
        } catch (RuntimeException e) {
            if (closed) throw e;
            ServerUnreachableException gone = lost.as(doing, again);
            gone.addSuppressed(e);
            throw gone;
        }
        if (a.statusCode() == 404 && MODEL_NOT_FOUND.equals(errorCode(a.body())))
            throw restartedDuring(a.at(), doing, again);
        Replied r = new Replied(a.at(), reply(a));
        Map<String, Object> listed = Json.map(r.json());
        ModelInfo m = info(listed);
        if (m == null) throw notA(r.at(), "a model");
        if (m.state() == ModelInfo.State.DOWNLOADING) {
            held.set(new Held(r.at(), id));
            return r;
        }
        if (m.diskBytes() >= 0 && downloadError(listed, id) == null) return r;
        throw restartedDuring(r.at(), doing, again);
    }

    /**
     * Work lost with the server it ran on, a shared server stopped or restarted: a {@link ServerUnreachableException},
     * as for a server lost during any call, naming {@code at} (the server requests go to now, or the one that said it
     * has no such work), rather than the server's word that it has no such work, which reads as cancelled, or unknown,
     * and an app may take for its own cancel. {@code doing} is what it was doing and the work's name, {@code again} how
     * to have it done on the server joined.
     */
    private static ServerUnreachableException restartedDuring(Endpoint at, String doing, String again) {
        return new ServerUnreachableException(at.shown(), new IOException("the shared server stopped or restarted "
                + "while it " + doing + " stopped with it; " + again));
    }

    /**
     * The next answer of a poll ({@code ask}) of work a server does, after waiting {@code every}, or, for each
     * passing fault in a row before it ({@link #passing}), twice as long as the last wait, up to {@link #POLL_RETRIES}
     * of them, past which the fault stands: so the server lost for a moment, or a proxy's 502, doesn't end work that
     * goes on there. A wait is slept in steps of {@code every}, so a cancel or a close ends it as promptly as a poll's:
     * null once {@code until} is done. Shared by a download's follower and a video job's. Anything else {@code ask}
     * throws, {@link Lost} included, is thrown at once.
     */
    private <T> T poll(Duration every, CompletableFuture<?> until, Supplier<T> ask) throws InterruptedException {
        for (int failures = 0; ; failures++) {
            for (long n = 1L << failures; n > 0 && !until.isDone() && !closed; n--) Thread.sleep(every);
            if (until.isDone()) return null;
            try { return ask.get(); }
            catch (RuntimeException e) {
                if (!passing(e) || failures == POLL_RETRIES) throw e;
            }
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
        Replied r = json(get("models"));
        List<Object> data = Json.list(Json.get(r.json(), "data"));
        if (data == null) throw notA(r.at(), "a list of models");
        for (Object o : data) {
            ModelInfo m = info(Json.map(o));
            if (m == null) throw notA(r.at(), "a list of models");
            out.add(m);
        }
        return out;
    }

    /**
     * A model as the server lists it, or null for something that isn't one (no id): its traits, its state
     * ({@code state.status}, else the older {@code loaded}), its {@code resident_bytes}, {@code size_bytes} and
     * {@code disk_bytes}, whether it is {@code pinned}, why its last download failed ({@code state.error}), and its
     * {@code context_length} and {@code max_context_length}, its {@code kind}, its {@code title} (its id, from a
     * server from before titles were listed), a speech model's {@code voices} (none, not known, from a server from
     * before voices were listed) and where a loaded model runs, {@code runs_on} (null, not known, where left out).
     * What a server doesn't say is the not-loaded model's: an older server, without the model routes, holds nothing it
     * can say; a size it leaves out (a model not wholly on disk, or a server from before sizes were listed) is -1, not
     * known.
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
                m.get("title") instanceof String title ? title : null, voices(m.get("voices")),
                m.get("runs_on") instanceof String on && !on.isBlank() ? on : null);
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

    /**
     * A request as it is built for whichever endpoint it goes to ({@link #build}): its URI there ({@code where}), and
     * the rest ({@code how}: its method, its body and headers, and any bound of its own), with the {@link Priority}
     * asked for on the thread that made it. So a request sent once more, to a shared server joined again
     * ({@link #open}), is the same request, built again for the new endpoint, whichever thread sends it. Each body is
     * made from what was made once, as {@link #post} makes it. {@code check} is what the request needs of a server
     * ({@link #needContextSizes}), asked of the very endpoint it is about to be sent to before each sending, the one
     * sent once more included, so that a join by another request between the check and the sending can't send it to
     * a server never asked; null for none.
     */
    private record Call(Function<Endpoint, URI> where, UnaryOperator<HttpRequest.Builder> how, Priority priority,
                        Consumer<Endpoint> check) {
        /** This call, sent to an endpoint only once {@code check} has passed it. */
        Call checked(Consumer<Endpoint> check) { return new Call(where, how, priority, check); }

        /** Asks {@link #check} of {@code at}, which the call is about to be sent to: it throws for one it refuses. */
        void check(Endpoint at) { if (check != null) check.accept(at); }
    }

    /** A call to {@code path} under the endpoint's {@code /v1}, its method and the rest as {@code how} sets them. */
    private Call call(String path, UnaryOperator<HttpRequest.Builder> how) {
        return call(at -> URI.create(at.base() + "/" + path), how);
    }

    /** A call to where {@code where} says on the endpoint, with the {@link Priority} asked for on this thread. */
    private static Call call(Function<Endpoint, URI> where, UnaryOperator<HttpRequest.Builder> how) {
        return new Call(where, how, Priority.requested().orElse(null), null);
    }

    /**
     * {@code call} as it goes to {@code at}, with its key, waited for as long as the config says
     * ({@link FornaxConfig#requestTimeout}) unless the call bounds itself: every request is built here, so every route
     * is bounded alike. A key no header can carry is refused with a message of our own: the JDK's repeats the header's
     * value. The class asked for ({@link Priority#where}) goes as {@value Priority#HEADER}, for the server to run the
     * request's work at, as an in-process call would; a server older than the header ignores it. On a shared server
     * joined for an app ({@link SharedServer.Options.Builder#client}), its id goes as {@value Clients#HEADER}
     * (#1450): a label, which a server that hasn't it registered, or is from before registration, ignores.
     */
    private HttpRequest build(Call call, Endpoint at) {
        var b = HttpRequest.newBuilder(call.where().apply(at)).timeout(timeouts.request());
        if (call.priority() != null) b.header(Priority.HEADER, call.priority().wire());
        if (rejoin != null && rejoin.client() != null) b.header(Clients.HEADER, rejoin.client());
        if (at.key() != null) {
            try { b.header("Authorization", "Bearer " + at.key().reveal()); }
            catch (IllegalArgumentException e) {   // not as the cause, which would print it too
                throw new IllegalArgumentException("the API key for " + at.shown() + " can't be sent: it has a character that no HTTP header can carry");
            }
        }
        return call.how().apply(b).build();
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

    /** A reply read whole: the endpoint that gave it, its status, its headers and its body. */
    private record Answer(Endpoint at, int statusCode, HttpHeaders headers, byte[] bytes) {
        /** Its body as UTF-8, as JSON is. */
        String body() { return new String(bytes, StandardCharsets.UTF_8); }
    }

    /** A reply's JSON, and the endpoint that gave it, for what its reader says of it. */
    private record Replied(Endpoint at, Object json) {}

    /** A request, as built for the endpoint it went to, and its reply begun: its body still to be read. */
    private record Opened(Endpoint at, HttpRequest req, HttpResponse<InputStream> res) {}

    private Call get(String path) { return call(path, HttpRequest.Builder::GET); }

    private Call post(String path, Object body) {
        String json = Json.write(body);
        return call(path, b -> b.header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json)));
    }

    /** The reply's JSON, or the exception its error status stands for. */
    private Replied json(Call call) { return json(open(call)); }

    /** {@code o}'s JSON, read whole, or the exception its error status stands for. */
    private Replied json(Opened o) {
        Answer res = answer(o);
        return new Replied(res.at(), reply(res));
    }

    /**
     * The reply's bytes for a 2xx, at most {@code max} of them ({@code what} is what was asked for), else the exception
     * its status stands for, its body read up to {@link #MAX_ERROR_BYTES}: a reply that says, or turns out, larger is the
     * server's fault, refused before more of it is read.
     */
    private Answer bounded(Opened o, long max, String what) {
        HttpResponse<InputStream> res = o.res();
        try (InputStream in = res.body()) {
            if (res.statusCode() / 100 != 2) {
                byte[] b = in.readNBytes(MAX_ERROR_BYTES);
                reply(o.at(), res.statusCode(), new String(b, StandardCharsets.UTF_8),
                        res.headers().firstValue("Retry-After").orElse(null));
            }
            return new Answer(o.at(), res.statusCode(), res.headers(), bounded(o.at(), res, in, max, what));
        } catch (IOException e) { throw lost(o, e); }
    }

    /**
     * A 2xx reply's body, at most {@code max} bytes of it ({@code what} is what was asked for): a reply that says, or
     * turns out, larger is the server's fault, refused before more of it is read.
     */
    private byte[] bounded(Endpoint at, HttpResponse<?> res, InputStream in, long max, String what) throws IOException {
        if (res.headers().firstValueAsLong("Content-Length").orElse(-1) > max) throw tooLarge(at, what, max);
        byte[] b = in.readNBytes((int) Math.min(max + 1, Integer.MAX_VALUE - 8));
        if (b.length > max) throw tooLarge(at, what, max);
        return b;
    }

    /**
     * A video job's reply, read bounded ({@link #MAX_VIDEO_JOB_BYTES}): a job, with the endpoint that answered, or the
     * server's fault.
     */
    private Replied videoJob(Opened o) {
        String what = "a video job";
        Answer res = bounded(o, MAX_VIDEO_JOB_BYTES, what);
        Map<String, Object> job = object(res.at(), reply(res.at(), 200, res.body(), null), what);
        if (!(job.get("id") instanceof String id) || id.isEmpty() || !(job.get("status") instanceof String))
            throw notA(res.at(), what);
        return new Replied(res.at(), job);
    }

    private static UnexpectedReplyException tooLarge(Endpoint at, String what, long max) {
        return new UnexpectedReplyException(at.shown(), "answered with " + what + " of more than " + max
                + " bytes, more than this client takes");
    }

    /** {@link #open(Call, Resend)}, for a call of one request, whose join may start the shared server. */
    private Opened open(Call call) { return open(call, new Resend(true)); }

    /**
     * {@code call} checked against the current endpoint ({@link Call#check}) and sent there, and its reply begun: its
     * status and headers, its body ({@link #idleBound}) still to be read. On a shared server ({@link #rejoin}), a
     * request whose failure, or its check's, proves that no server acted on it ({@link #neverActedOn}) is checked
     * against the server joined again ({@link #rejoined}) and sent once more, there, if its call hasn't sent once more
     * already ({@code resend}): whatever that one answers, or however it or its check fails, is the request's. So a
     * call sends at most once more, and joins at most once, however many requests it makes. Any other failure is the
     * request's at once.
     */
    private Opened open(Call call, Resend resend) {
        checkOpen();
        Endpoint at = endpoint;
        for (boolean last = rejoin == null || resend.spent; ; last = true) {
            RuntimeException failure;
            try {
                call.check(at);
                HttpRequest req = build(call, at);
                try {
                    HttpResponse<InputStream> res = http.send(req, idleBound());
                    if (last || !neverActedOn(res, null)) return new Opened(at, req, res);
                    quietlyClose(res.body());
                    failure = refused(at, res);
                } catch (IOException e) {
                    throw unreachable(at, req, e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw interrupted(at);
                }
            } catch (RuntimeException e) {
                if (last || !neverActedOn(e)) throw e;
                failure = e;
            }
            resend.spent = true;
            at = rejoined(at, failure, resend.mayStart);
        }
    }

    /**
     * What a call may still do to reach the shared server joined again ({@link #open(Call, Resend)}): send once more,
     * once for the whole call, though it makes several requests ({@link RemoteModel#decide(List)}'s runs), so that it
     * joins at most once; and whether that join may start the server ({@code mayStart}), which a follow-up's adoption
     * ({@link #adopt}) may not, as it must never start a server the user stopped. Used on the call's own thread only.
     */
    private static final class Resend {
        private final boolean mayStart;
        private boolean spent;

        Resend(boolean mayStart) { this.mayStart = mayStart; }
    }

    /**
     * {@code call} sent to the server that holds the work ({@code held}, {@link Held#home}) alone, and its reply
     * begun: a follow-up of a call of several requests (a download's poll and cancel, a video job's poll, clip and
     * DELETE). It never joins, so it never starts a server, and never reaches another server, whose 404 for the work
     * would read as the work stopped.
     *
     * <p>On a shared server, each one challenges its server to prove it holds home's token
     * ({@link ServerDiscovery.Challenge}), which is fresh at each start of the shared server, and which the server
     * attests on every reply, a refusal or an error included. That is the one test of whether home is still there, as
     * a shared server without keys takes any token, its last run's included, and a 401 or a refused connection says
     * nothing a reply can't say better. So, in this one place:
     * <ul>
     *   <li>a reply that proves it is home's, whatever its status: a 404 there is the work stopped there</li>
     *   <li>a reply that doesn't is another server's, and the work {@link Lost}, unless it is a passing fault
     *       ({@link #passing}: a proxy's, or the server's own, uncoded 502, 503 or 504), which is the request's error,
     *       asked again by a poll</li>
     *   <li>no reply at all (a connection refused, timed out or lost, a reply not begun in time) is settled by
     *       home's process and the discovery file ({@link #gone}): lost if home is gone, else the request's error, a
     *       passing fault, as home may be alive and busy</li>
     * </ul>
     * A server the config names is never lost: its follow-ups carry no challenge, and their errors are their own.
     */
    private Opened on(Held held, Call call) {
        checkOpen();
        Endpoint home = held.home();
        HttpRequest req = build(call, home);
        ServerDiscovery.Challenge challenge = rejoin != null && home.key() != null
                ? ServerDiscovery.Challenge.of(home.key()) : null;
        if (challenge != null)
            req = HttpRequest.newBuilder(req, (name, value) -> true)
                    .header(ServerDiscovery.CHALLENGE_HEADER, challenge.header()).build();
        HttpResponse<InputStream> res;
        try { res = http.send(req, idleBound()); }
        catch (IOException e) {
            RuntimeException failure = unreachable(home, req, e);
            if (challenge != null && !closed && gone(home, rejoin.listed())) throw new Lost(endpoint, failure);
            throw failure;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw interrupted(home);
        }
        Opened o = new Opened(home, req, res);
        if (challenge == null || challenge.answeredBy(res)) return o;
        int status = res.statusCode();
        if (status == 502 || status == 503 || status == 504) {
            try { bounded(o, 0, "a reply"); }   // an error status: throws what it stands for, its body read bounded
            catch (RuntimeException e) { if (passing(e)) throw e; }
        } else {
            quietlyClose(res.body());
        }
        throw new Lost(endpoint, new UnexpectedReplyException(home.shown(), "answered HTTP " + status + " without "
                + "proving it holds the token it was joined with: another run of the shared server, or another "
                + "program, on its port"));
    }

    /**
     * Whether {@code home}, which gave no reply to a follow-up, is gone, by its process and by what its shared
     * server's discovery file names now ({@code listed}, read unchecked, and only while the process lives:
     * {@link Rejoin#listed}): its process dead, whatever the file says, or the file naming another run (another
     * token). A dead process is proof: home was joined through {@link ServerDiscovery#find}, which saw it alive, so
     * this client sees its pid (it isn't in another pid namespace), and a file naming a dead pid is one a crash left,
     * which {@code find} itself takes for stale. A file that names home, or none (a server writing its file again),
     * while home's process lives may be home alive but busy: not gone, and asked again, up to a poll's retries, as a
     * live pid may also be another process's that took the number. Neither the reply's absence nor how it failed
     * says more: a refused connection may be a full backlog, and a timeout a stopped server.
     */
    static boolean gone(Endpoint home, Supplier<Optional<RunningServer>> listed) {
        if (!ServerDiscovery.alive(home.pid())) return true;
        Optional<RunningServer> named = listed.get();
        return named.isPresent() && !named.get().token().equals(home.key());
    }

    /**
     * Whether a request's reply, {@code res}, or its failure, proves that no server acted on it, so that it may be sent
     * once more to the shared server joined again: a 401, which a server answers before any work, and a shared server
     * gives a request sent with the token of the one before it (a restarted server has a new token, and may have the
     * old one's port); or a connection never made ({@link ServerUnreachableException#neverConnected}: refused, or not
     * connected in time), when nothing was sent. Nothing else does: a connection lost once made, a reply not begun in
     * time, or one cut off may have followed work done, which sending it again would do twice (a second load, a second
     * download, a second song).
     */
    private static boolean neverActedOn(HttpResponse<?> res, RuntimeException failure) {
        if (res != null) return res.statusCode() == 401;
        return neverActedOn(failure);
    }

    /**
     * {@link #neverActedOn(HttpResponse, RuntimeException)} for a failure thrown: a 401 refusal (a check's
     * {@code /health} refused for the old token, as {@link #reply} throws it), or a connection never made.
     */
    private static boolean neverActedOn(RuntimeException failure) {
        return failure instanceof ServerRefusedException r && r.status() == 401
                || failure instanceof ServerUnreachableException u && u.neverConnected();
    }

    /** A 401 or 403 from {@code at}: the status alone, as {@link #reply} says it. */
    private static ServerRefusedException refused(Endpoint at, HttpResponse<?> res) {
        return new ServerRefusedException(at.shown(), res.statusCode());
    }

    /**
     * The endpoint to send a request once more to, after {@code failure} on {@code used} proved that no server acted on
     * it ({@link #refresh}), joined by a join that may start the server only if {@code mayStart}. A join that fails
     * leaves the request's own failure as the one thrown, with the join's added as suppressed; once this is closed,
     * the closed one's, as a request on a closed {@code Fornax} fails.
     */
    private Endpoint rejoined(Endpoint used, RuntimeException failure, boolean mayStart) {
        try { return refresh(used, mayStart); }
        catch (RuntimeException e) {
            if (closed) throw closedException(failure);
            failure.addSuppressed(e);
            throw failure;
        }
    }

    /**
     * The endpoint after {@code used}, single-flight: the current one, with no join, if it isn't {@code used} itself
     * (another request found the server gone, and joined it again, since {@code used} was read); else the shared
     * server joined again ({@link Rejoin#join}), installed as a new {@link Endpoint}, with no {@code /health} asked of
     * it yet, even where the join found the same run of the server. A request that finds the server gone while
     * another joins waits for that join, and takes what it joined: requests that fail at once make one join. The
     * listener ({@link Rejoin#told}) is told of the server joined once it is installed, holding no lock, on this
     * thread; what it throws is dropped. Never once this is closed: no join starts, and none that ends after the close
     * is installed, so nothing starts the shared server for an app that has closed its {@code Fornax}.
     *
     * @throws IllegalStateException once this is closed
     * @throws RuntimeException      as the join fails ({@link SharedServer#connect}'s)
     */
    Endpoint refresh(Endpoint used) { return refresh(used, true); }

    /**
     * {@link #refresh(Endpoint)}, joining by {@link Rejoin#join}, which may start the shared server, if
     * {@code mayStart}, else by {@link Rejoin#find}, which joins only a server running.
     */
    private Endpoint refresh(Endpoint used, boolean mayStart) {
        RunningServer joined;
        Endpoint fresh;
        rejoining.lock();
        try {
            checkOpen();
            Endpoint now = endpoint;
            if (now != used) return now;   // another request joined since used was read: take what it joined
            joined = (mayStart ? rejoin.join() : rejoin.find()).get();
            checkOpen();   // closed while it joined: the server it found stays, but this has done with it
            fresh = Endpoint.of(joined);
            endpoint = fresh;
        } finally {
            rejoining.unlock();
        }
        try { rejoin.told().accept(joined); }
        catch (RuntimeException e) { /* the app's: the request goes on */ }
        return fresh;
    }

    /** The reply, whatever its status, read whole. */
    private Answer send(Call call) { return answer(open(call)); }

    /** {@link #send(Call)}, sent once more only as {@code resend} still allows. */
    private Answer send(Call call, Resend resend) { return answer(open(call, resend)); }

    /** {@code o}'s reply, whatever its status, read whole. */
    private Answer answer(Opened o) {
        return new Answer(o.at(), o.res().statusCode(), o.res().headers(), whole(o));
    }

    /**
     * {@code o}'s bytes (a WAV, from the speech route) for a 2xx status, else the exception its error status stands
     * for.
     */
    private byte[] bytes(Opened o) {
        byte[] b = whole(o);
        if (o.res().statusCode() / 100 != 2) reply(o.at(), o.res().statusCode(), new String(b, StandardCharsets.UTF_8));
        return b;
    }

    /** A speech reply's WAV as {@link Speech}, with the {@link SpeedMethod} its header says, or its error status's exception. */
    private Speech speechReply(Call call) {
        Opened o = open(call);
        return wavSpeech(o.at(), bytes(o)).withSpeedMethod(speedMethod(o.res()));
    }

    /** The {@link SpeedMethod} a speech reply's header says; null without one (a server from before it said). */
    private static SpeedMethod speedMethod(HttpResponse<?> res) {
        return res.headers().firstValue(SpeedMethod.HEADER).flatMap(SpeedMethod::fromWire).orElse(null);
    }

    /** {@code o}'s body read whole, and closed. */
    private byte[] whole(Opened o) {
        try (InputStream in = o.res().body()) { return in.readAllBytes(); }
        catch (IOException e) { throw lost(o, e); }
    }

    /**
     * A reply's body that couldn't be read ({@link #unreachable}), or, where the reading thread was interrupted, which
     * the JDK's body stream says as an {@code IOException}, a {@link CancellationException} as for a reply not begun.
     */
    private RuntimeException lost(Opened o, IOException e) {
        if (!Thread.currentThread().isInterrupted()) return unreachable(o.at(), o.req(), e);
        RuntimeException c = interrupted(o.at());
        c.initCause(e);
        return c;
    }

    private static CancellationException interrupted(Endpoint at) {
        return new CancellationException("interrupted while waiting for " + at.shown());
    }

    /**
     * {@link #json} off the calling thread, its JSON read by {@code read}, its body on a virtual thread of its own, as a
     * read blocks ({@link #streamed}). Cancelling the future aborts the exchange and closes the body; a server that
     * writes nothing until it is done (an image's reply) goes on with the work, as it can't tell.
     */
    private <R> CompletableFuture<R> jsonAsync(Call call, Function<Replied, R> read) {
        return streamed(call, new CompletableFuture<>(), "fornax-reply", () -> {},
                (o, in) -> read.apply(new Replied(o.at(), reply(o.at(), o.res().statusCode(),
                        new String(in.readAllBytes(), StandardCharsets.UTF_8), null))));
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
    private CompletableFuture<Reply> chatStream(Call call, ChatAssembly into, UnaryOperator<Reply> finish) {
        return streamed(call, new CompletableFuture<>(), "fornax-chat-stream", into::cancel,
                (o, in) -> finish.apply(events(o.at(), in, into)));
    }

    /** How {@link #streamed} reads a 2xx reply's body into its future's value. */
    private interface StreamReader<T> {
        T read(Opened o, InputStream in) throws IOException;
    }

    /**
     * A streamed exchange, a chat's, speech's or images', or a reply read whole off the calling thread
     * ({@link #jsonAsync}): sent ({@link #openAsync}), and its 2xx reply read by {@code read} on a virtual thread of
     * its own, named {@code thread}, into {@code out}; another status is the exception it stands for (a 429's with its
     * {@code Retry-After}), its body read up to {@link #MAX_ERROR_BYTES}. Cancelling {@code out} runs
     * {@code onCancel}, aborts the exchange and closes the response's body, whether the headers have come yet or not,
     * so the server's next write fails and it stops; a body still being read then fails, which leaves {@code out}
     * cancelled. A reply cut off once it has begun is lost ({@link #unreachable}), and never sent again.
     */
    private <T> CompletableFuture<T> streamed(Call call, CompletableFuture<T> out, String thread, Runnable onCancel,
            StreamReader<T> read) {
        checkOpen();
        var body = new AtomicReference<InputStream>();
        var sent = new AtomicReference<CompletableFuture<?>>();
        out.whenComplete((r, e) -> {
            if (!(e instanceof CancellationException)) return;
            onCancel.run();
            CompletableFuture<?> s = sent.get();
            if (s != null) s.cancel(true);
            InputStream in = body.get();
            if (in != null) quietlyClose(in);
        });
        openAsync(call, endpoint, rejoin == null, out, sent, o -> {
            HttpResponse<InputStream> res = o.res();
            body.set(res.body());
            if (out.isDone()) { quietlyClose(res.body()); return; }   // cancelled while the headers came
            Thread.ofVirtual().name(thread).start(() -> {
                try (InputStream in = res.body()) {
                    if (res.statusCode() / 100 != 2)
                        reply(o.at(), res.statusCode(), new String(in.readNBytes(MAX_ERROR_BYTES), StandardCharsets.UTF_8),
                                res.headers().firstValue("Retry-After").orElse(null));
                    out.complete(read.read(o, in));
                } catch (IOException x) { out.completeExceptionally(out.isDone() ? x : lost(o, x)); }
                catch (RuntimeException | Error x) { out.completeExceptionally(x); }
            });
        });
        return out;
    }

    /**
     * {@link #open}, off the calling thread: {@code call} checked against {@code at} ({@link Call#check}) and sent
     * there, and its reply, once begun, handed to {@code onReply} on the client's thread; or {@code out} failed as the
     * request did. The exchange under way is kept in {@code sent}, so cancelling {@code out} aborts it, the one sent
     * once more included. Sent once more as {@link #open} sends it, unless {@code last}: the join it waits for on a
     * virtual thread of its own ({@link #resendAfter}), so that no client thread waits for a launcher, and nothing is
     * sent once {@code out} is done. The first request is checked and built on the calling thread, so a key no header
     * can carry, or a server that refuses the call, is refused there, as {@link #open} refuses it.
     */
    private void openAsync(Call call, Endpoint at, boolean last, CompletableFuture<?> out,
                           AtomicReference<CompletableFuture<?>> sent, Consumer<Opened> onReply) {
        try { call.check(at); }
        catch (RuntimeException e) {
            if (last || !neverActedOn(e)) throw e;
            resendAfter(call, at, e, out, sent, onReply);
            return;
        }
        HttpRequest req = build(call, at);
        var exchange = http.sendAsync(req, idleBound());
        sent.set(exchange);
        if (out.isDone()) exchange.cancel(true);   // cancelled as it was sent
        exchange.whenComplete((res, e) -> {
            Throwable c = e instanceof CompletionException && e.getCause() != null ? e.getCause() : e;
            RuntimeException failure = c instanceof IOException io ? unreachable(at, req, io) : null;
            if (last || !neverActedOn(res, failure)) {
                if (c == null) onReply.accept(new Opened(at, req, res));
                else out.completeExceptionally(failure != null ? failure : c);
                return;
            }
            RuntimeException why = res != null ? refused(at, res) : failure;
            if (res != null) quietlyClose(res.body());
            resendAfter(call, at, why, out, sent, onReply);
        });
    }

    /**
     * {@link #openAsync}'s one sending more, after {@code why} on {@code used} proved that no server acted on the call:
     * the server joined again on a virtual thread of its own, and the call checked and sent there, for the last time,
     * unless {@code out} is done by then. A failure of either is {@code out}'s.
     */
    private void resendAfter(Call call, Endpoint used, RuntimeException why, CompletableFuture<?> out,
                             AtomicReference<CompletableFuture<?>> sent, Consumer<Opened> onReply) {
        Thread.ofVirtual().name("fornax-rejoin").start(() -> {
            try {
                Endpoint fresh = rejoined(used, why, true);
                if (!out.isDone()) openAsync(call, fresh, true, out, sent, onReply);
            } catch (RuntimeException | Error x) { out.completeExceptionally(x); }
        });
    }

    /**
     * Images streamed by a Fornax4j Server ({@code stream: true} on an image route), read as {@link #progressStream}
     * reads a stream: each event of type {@code <type>.completed} kept as an image; then checked as a whole reply's
     * images are ({@link #images(Object, int)}: the {@code n} asked for, each a PNG). A server too old to stream images
     * answers with JSON, read as a whole reply.
     */
    private CompletableFuture<List<Image>> imagesStream(Call call, int n, String type, Consumer<Progress> progress) {
        return progressStream(call, "fornax-images-stream", type + ".completed", progress,
                r -> images(r.at(), r.json(), n), (at, data) -> images(at, Json.obj("data", data), n));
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
    private <T> CompletableFuture<T> progressStream(Call call, String thread, String type,
            Consumer<Progress> progress, Function<Replied, T> unstreamed, BiFunction<Endpoint, List<Object>, T> done) {
        return streamed(call, new CompletableFuture<>(), thread, () -> {}, (o, in) -> {
            HttpResponse<InputStream> res = o.res();
            if (!res.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream"))
                return unstreamed.apply(new Replied(o.at(), reply(o.at(), res.statusCode(),
                        new String(whole(o), StandardCharsets.UTF_8), res.headers().firstValue("Retry-After").orElse(null))));
            var events = sse(o.at(), in);
            List<Object> kept = new ArrayList<>();
            Consumer<String> comment = c -> {
                Progress p = ProgressComments.parse(c);
                if (p != null) progress.accept(p);
            };
            for (String d; (d = events.next(comment)) != null; ) {
                if (d.equals("[DONE]")) return done.apply(o.at(), kept);
                Map<String, Object> event = eventJson(o.at(), d);
                if (event != null && type.equals(event.get("type"))) kept.add(event);
            }
            throw new IOException("the reply ended before data: [DONE]");
        });
    }

    /** {@link #events(InputStream, ChatAssembly)}, as {@link Chat#chatAsync(List)} gives it: text, finish and tokens. */
    Reply events(InputStream in) throws IOException { return plain(events(in, new ChatAssembly(d -> {}))); }

    /** {@link #events(Endpoint, InputStream, ChatAssembly)}, its messages naming the current endpoint: for tests. */
    Reply events(InputStream in, ChatAssembly into) throws IOException { return events(endpoint, in, into); }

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
    private Reply events(Endpoint at, InputStream in, ChatAssembly into) throws IOException {
        var events = sse(at, in);
        // the callback's exception stops it at a load's comment
        for (String data; (data = events.next(c -> { if (into.comment(c)) into.rethrow(); })) != null; ) {
            if (data.equals("[DONE]")) return into.reply();
            Map<String, Object> chunk = eventJson(at, data);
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
    private ServerSentEvents sse(Endpoint at, InputStream in) {
        return new ServerSentEvents(in, maxEvent, max -> tooLarge(at, "a streamed event", max));
    }

    /**
     * An event's data as JSON (null for JSON's null), or the exception an error event stands for ({@link #streamError});
     * data that isn't JSON is the server's fault.
     */
    private static Map<String, Object> eventJson(Endpoint at, String data) {
        Map<String, Object> event;
        try { event = Json.map(Json.parse(data)); }
        catch (IllegalArgumentException e) { throw new UnexpectedReplyException(at.shown(), "streamed something that isn't JSON: " + e.getMessage()); }
        if (event != null && event.get("error") instanceof Map<?, ?> error) throw streamError(at, error);
        return event;
    }

    /**
     * An error event in a stream, a chat's or speech's, as the exception its code stands for ({@code model_failed},
     * {@code context_length_exceeded}), else its type, as an error status is read.
     */
    private static RuntimeException streamError(Endpoint at, Map<?, ?> error) {
        String shown = at.shown();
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
    private CompletableFuture<Void> speechStream(Call call, String text, SpeechStream out) {
        return streamed(call, out, "fornax-speech-stream", () -> {}, (o, in) -> {
            HttpResponse<InputStream> res = o.res();
            if (res.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream")) {
                speechEvents(o.at(), in, sampleRate(o.at(), res), speedMethod(res), out);
            } else {
                Speech whole = wavSpeech(o.at(), bounded(o.at(), res, in, maxEvent, "speech"));
                out.give(new SpeechChunk(whole.samples(), whole.sampleRate(), text.strip(), 1, 1, speedMethod(res)));
            }
            return null;
        });
    }

    /** The rate a speech stream says its samples are at ({@link SpeechStream#SAMPLE_RATE_HEADER}); without one, it isn't speech. */
    private static int sampleRate(Endpoint at, HttpResponse<?> res) {
        String said = res.headers().firstValue(SpeechStream.SAMPLE_RATE_HEADER).orElse("");
        try {
            int rate = Integer.parseInt(said.strip());
            if (rate > 0) return rate;
        } catch (NumberFormatException ignored) { /* refused below */ }
        throw new UnexpectedReplyException(at.shown(), "streamed speech without its rate (" + SpeechStream.SAMPLE_RATE_HEADER + ")");
    }

    /** {@link #speechEvents(Endpoint, InputStream, int, SpeedMethod, SpeechStream)}, naming the current endpoint. */
    void speechEvents(InputStream in, int rate, SpeedMethod method, SpeechStream out) throws IOException {
        speechEvents(endpoint, in, rate, method, out);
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
    private void speechEvents(Endpoint at, InputStream in, int rate, SpeedMethod method, SpeechStream out)
            throws IOException {
        String shown = at.shown();
        var events = sse(at, in);
        int last = 0;
        int count = -1;   // the stream's number of pieces, once its first delta says it
        for (String data; (data = events.next(c -> {})) != null; ) {
            Map<String, Object> e = eventJson(at, data);
            if (e == null) continue;
            if ("speech.audio.done".equals(e.get("type"))) return;
            if (!"speech.audio.delta".equals(e.get("type"))) continue;
            if (!(e.get("audio") instanceof String audio))
                throw new UnexpectedReplyException(shown, "streamed a speech.audio.delta without its audio");
            float[] samples;
            try { samples = Wav.pcm16le(Base64.getDecoder().decode(audio)); }
            catch (IllegalArgumentException x) { throw new UnexpectedReplyException(shown, "streamed audio that isn't 16-bit PCM: " + x.getMessage()); }
            int piece = pieceNumber(at, e.get("piece"), "piece");
            int pieces = pieceNumber(at, e.get("pieces"), "pieces");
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
    private static int pieceNumber(Endpoint at, Object v, String name) {
        if (v == null) return 0;
        if (v instanceof Number n && n.doubleValue() >= 0 && n.doubleValue() <= Integer.MAX_VALUE
                && n.doubleValue() == Math.rint(n.doubleValue())) return n.intValue();
        throw new UnexpectedReplyException(at.shown(), "streamed speech whose " + name + " isn't a whole number, 0 or more");
    }

    /**
     * A reply of the wrong shape ({@code what} is what was asked for: {@code "a model"}, say), as every reply's reader
     * says it: {@link UnexpectedReplyException}, in this client's words, never the reply's.
     */
    private static UnexpectedReplyException notA(Endpoint at, String what) {
        return new UnexpectedReplyException(at.shown(), "answered with something that isn't " + what);
    }

    /** {@code v} as a JSON object, else {@code at}'s reply isn't {@code what} ({@link #notA}). */
    private static Map<String, Object> object(Endpoint at, Object v, String what) {
        Map<String, Object> m = Json.map(v);
        if (m == null) throw notA(at, what);
        return m;
    }

    /** {@code v} as a JSON array, else {@code at}'s reply isn't {@code what} ({@link #notA}). */
    private static List<Object> list(Endpoint at, Object v, String what) {
        List<Object> l = Json.list(v);
        if (l == null) throw notA(at, what);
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
    private RuntimeException unreachable(Endpoint at, HttpRequest req, IOException e) {
        if (closed) return closedException(e);
        return new ServerUnreachableException(at.shown(), timedOut(req, e));
    }

    /** What a call cut off by {@link #close}, or made after it, is: as a closed {@code Fornax}'s calls are. */
    private static IllegalStateException closedException(Throwable cause) {
        return new IllegalStateException("this Fornax is closed", cause);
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

    private static Object reply(Answer res) {
        return reply(res.at(), res.statusCode(), res.body(), res.headers().firstValue("Retry-After").orElse(null));
    }

    /** {@link #reply(Endpoint, int, String, String)}, of a reply whose {@code Retry-After} isn't read. */
    private static Object reply(Endpoint at, int status, String body) { return reply(at, status, body, null); }

    /**
     * A reply's JSON for a 2xx status, else the exception its status and error body stand for; a 429's with its
     * {@code Retry-After} ({@code retryAfter}, the header, or null), where it is a number of seconds.
     */
    private static Object reply(Endpoint at, int status, String body, String retryAfter) {
        String shown = at.shown();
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
        if (status == 409 && IMPORT_CANCELLED.equals(code)) throw new CancellationException(message);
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
        /**
         * Its traits, as listed by the server they were read on, with its key. Read again ({@link #traits()}) once
         * another run of a shared server has been joined since: the server joined may be an upgrade or a downgrade,
         * so the old server's traits would allow what the new one lacks, or refuse what it has. A server the config
         * names is never joined again, so its model's are read once, at {@link #open}. A call that itself finds the
         * server gone, and is sent once more to the one joined ({@link RemoteServer#open(Call)}), was checked against
         * the old traits, not read again: the server joined refuses, in its own words, what its model can't do, so
         * nothing runs twice.
         */
        private volatile Traits traits;

        RemoteModel(String id, Traits traits) {
            this.id = id;
            this.traits = traits;
        }

        /** With {@code traits} as the server requests go to now lists them: for tests. */
        RemoteModel(String id, Set<Capability> traits) {
            this(id, new Traits(endpoint.key(), Set.copyOf(traits)));
        }

        @Override public String id() { return id; }

        /** Its traits on the server requests go to now ({@link #traits()}). */
        @Override public Set<Capability> capabilities() { return traits().set(); }

        /**
         * Its traits on the server requests go to now: as read, unless another run of a shared server (another
         * token) has been joined since they were, when the model is asked for again ({@code GET /v1/models/{id}}) of
         * the server joined, once for each run, and what that server lists kept. A join that finds the same run again
         * keeps them. A model the server joined doesn't have is {@link UnknownModelException}, as opening it there
         * would be.
         */
        private Traits traits() {
            Traits known = traits;
            if (Objects.equals(known.key(), endpoint.key())) return known;
            Traits fresh = listed(id);
            traits = fresh;
            return fresh;
        }

        /**
         * For a call on a handle cast rather than given by {@link #as}: it implements every interface. Asked of the
         * traits of the server requests go to now ({@link #traits()}).
         */
        private void need(Capability c) {
            Set<Capability> has = traits().set();
            if (!has.contains(c)) throw new UnsupportedCapabilityException(id, c, has);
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
        private Reply reply(Replied got) {
            String what = "a chat completion";
            Endpoint at = got.at();
            Map<String, Object> r = object(at, got.json(), what);
            List<Object> choices = list(at, r.get("choices"), what);
            if (choices.isEmpty()) throw notA(at, what);
            Map<String, Object> choice = object(at, choices.getFirst(), what);
            Map<String, Object> message = object(at, choice.get("message"), what);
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
            Replied got = json(post("embeddings", Map.of("model", id, "input", Requests.texts(texts))));
            Endpoint at = got.at();
            Map<String, Object> r = object(at, got.json(), what);
            List<Object> data = list(at, r.get("data"), what);
            float[][] vectors = new float[texts.size()][];
            for (Object o : data) {
                Map<String, Object> d = object(at, o, what);
                List<Object> e = list(at, d.get("embedding"), what);
                float[] v = new float[e.size()];
                for (int i = 0; i < v.length; i++) {
                    if (!(e.get(i) instanceof Number n)) throw notA(at, what);
                    v[i] = n.floatValue();
                }
                int index = Json.whole(d.get("index"));
                if (index < 0 || index >= vectors.length || vectors[index] != null) throw notA(at, what);
                vectors[index] = v;
            }
            for (float[] v : vectors) if (v == null) throw notA(at, what);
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
                    (at, done) -> transcription(new Replied(at, done.size() == 1 ? done.getFirst() : null)));
        }

        /**
         * The audio as {@code /v1/audio/transcriptions} takes it, checked first: a WAV, for verbose_json's words;
         * {@code stream} {@code true} where the reply is to be streamed.
         */
        private Call transcriptionForm(float[] samples, int sampleRate, String language, boolean stream) {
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
        private Transcription transcription(Replied got) {
            Map<String, Object> r = object(got.at(), got.json(), "a transcription");
            if (!(r.get("text") instanceof String t)) throw notA(got.at(), "a transcription");
            String text = t.strip();
            return new Transcription(text, r.get("language") instanceof String l ? Languages.code(l) : null,
                    words(got.at(), r.get("words"), text));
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
            String shown = endpoint.shown();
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
        private List<Transcription.Word> words(Endpoint at, Object words, String text) {
            if (words == null) return List.of();
            String what = "a transcription";
            List<Object> given = list(at, words, what);   // read already: what is made from it is sized by the reply itself
            if (given.size() > text.length()) throw notA(at, what);
            List<Transcription.Word> out = new ArrayList<>(given.size());
            for (Object o : given) {
                Map<String, Object> w = object(at, o, what);
                if (!(w.get("word") instanceof String word) || !(w.get("start") instanceof Number start)
                        || !(w.get("end") instanceof Number end)) throw notA(at, what);
                Object p = w.get("probability");
                if (p != null && !(p instanceof Number)) throw notA(at, what);
                Double probability = p == null ? null : ((Number) p).doubleValue();
                try { out.add(new Transcription.Word(word, start.doubleValue(), end.doubleValue(), probability)); }
                catch (IllegalArgumentException e) { throw notA(at, what); }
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
            Replied got = json(post("rerank", Map.of("model", id, "query", q, "documents", docs)));
            Endpoint at = got.at();
            Map<String, Object> r = object(at, got.json(), what);
            List<Object> results = list(at, r.get("results"), what);
            Ranking.Score[] scores = new Ranking.Score[docs.size()];
            for (Object o : results) {
                Map<String, Object> s = object(at, o, what);
                if (!(s.get("relevance_score") instanceof Number score)) throw notA(at, what);
                int index = Json.whole(s.get("index"));
                if (index < 0 || index >= scores.length || scores[index] != null) throw notA(at, what);
                scores[index] = new Ranking.Score(index, score.floatValue());
            }
            for (Ranking.Score s : scores) if (s == null) throw notA(at, what);
            Map<String, Object> usage = Json.map(r.get("usage"));
            return new Ranking(Arrays.stream(scores).sorted(Ranking.BEST_FIRST).toList(),
                    usage == null ? 0 : Json.whole(usage.get("prompt_tokens")));
        }

        @Override public Decision decide(DecideRequest request) { return decide(List.of(request)).getFirst(); }

        /**
         * Each run of requests with one instruction, labels and system prompt ({@link Decisions#runs}) as one
         * {@code POST /v1/decide} with its {@code inputs}, checked first as in-process ({@link Requests#decide}), so
         * that a request either side refuses never reaches the server. The runs share one sending more
         * ({@link Resend}), so the call joins a restarted shared server at most once, as a call of one request does:
         * a run that finds the server gone again after that fails, with the request's own error.
         */
        @Override public List<Decision> decide(List<DecideRequest> requests) {
            List<DecideRequest> checked = Requests.decide(requests, this::need);
            List<Decision> out = new ArrayList<>(checked.size());
            var resend = new Resend(true);
            for (List<DecideRequest> run : Decisions.runs(checked)) out.addAll(decideRun(run, resend));
            return out;
        }

        /**
         * {@code /v1/decide}'s reply: a decision for each input, by its index, each label's logprob in the labels'
         * order. The probabilities are worked out here from the logprobs, as the server and in-process work them out
         * ({@link Decisions#decision}). One missing, out of range or twice, or a label other than the one asked for in
         * its place, isn't the decisions asked for.
         */
        private List<Decision> decideRun(List<DecideRequest> run, Resend resend) {
            DecideRequest first = run.getFirst();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", id);
            body.put("instruction", first.instruction());
            body.put("labels", first.labels());
            if (first.system() != null) body.put("system", first.system());
            body.put("inputs", run.stream().map(r -> r.images().isEmpty() ? (Object) r.input() : Json.obj("text", r.input(),
                    "images", r.images().stream().map(Decisions::dataUrl).toList())).toList());
            Answer res = send(post("decide", body), resend);
            Endpoint at = res.at();
            String shown = at.shown();
            if (res.statusCode() == 404 && !MODEL_NOT_FOUND.equals(errorCode(res.body())))
                throw new UnsupportedByServerException(shown + " has no POST /v1/decide, as a Fornax4j Server from before "
                        + "deciding hasn't: upgrade the server, or decide with the model in-process", shown, DECIDE);
            String what = "a decision for each input";
            Map<String, Object> r = object(at, RemoteServer.reply(res), what);
            List<Object> data = list(at, r.get("data"), what);
            Decision[] decisions = new Decision[run.size()];
            for (Object o : data) {
                Map<String, Object> d = object(at, o, what);
                int index = Json.whole(d.get("index"));
                if (index < 0 || index >= decisions.length || decisions[index] != null) throw notA(at, what);
                List<Object> labels = list(at, d.get("labels"), what);
                if (labels.size() != first.labels().size()) throw notA(at, what);
                double[] logprobs = new double[labels.size()];
                for (int i = 0; i < logprobs.length; i++) {
                    Map<String, Object> l = object(at, labels.get(i), what);
                    if (!first.labels().get(i).equals(l.get("label")) || !(l.get("logprob") instanceof Number lp))
                        throw notA(at, what);
                    logprobs[i] = lp.doubleValue();
                }
                int tokens = Json.whole(d.get("prompt_tokens"));
                try { decisions[index] = Decisions.decision(first.labels(), logprobs, tokens); }
                catch (IllegalStateException e) { throw notA(at, what); }
            }
            for (Decision d : decisions) if (d == null) throw notA(at, what);
            return List.of(decisions);
        }

        @Override public List<Image> edit(ImageEditRequest request) {
            need(Capability.IMAGE_EDIT);
            Replied r = json(editForm(Requests.imageEdit(request), false));
            return images(r.at(), r.json(), request.n());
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
        private Call editForm(ImageEditRequest r, boolean stream) {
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
        private Song song(Replied got) {
            String what = "a song";
            Map<String, Object> r = object(got.at(), got.json(), what);
            if (!(r.get("seed") instanceof Number seed)) throw notA(got.at(), what);
            return new Song(track(got.at(), r.get("audio"), what), seed.longValue());
        }

        /**
         * {@code /v1/audio/stems}' reply: each stem by its name, a base64 WAV, in the server's order (the model's). The
         * song goes as the 16-bit WAV a form's {@code file} takes; the stems come back at its rate and length, and one at
         * another isn't one of this song's stems.
         */
        @Override public Stems separate(Track song) {
            need(Capability.STEMS);
            Requests.stems(song);
            Replied got = json(form("audio/stems", Map.of("model", id, "response_format", "wav"),
                    List.of(FilePart.wav("file", song.wav()))));
            Endpoint at = got.at();
            String what = "stems";
            Map<String, Object> stems = object(at, object(at, got.json(), what).get("stems"), what);
            if (stems.isEmpty()) throw notA(at, what);
            Map<String, Track> out = new LinkedHashMap<>();
            stems.forEach((name, wav) -> {
                Track stem = track(at, wav, what);
                // a stem at another rate or length isn't one of this song's, as other than the n images isn't
                if (stem.sampleRate() != song.sampleRate() || stem.left().length != song.left().length) throw notA(at, what);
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
        private Detections detections(Replied got, List<String> labels) {
            String what = "detections";
            Endpoint at = got.at();
            Map<String, Object> r = object(at, got.json(), what);
            if (!(r.get("width") instanceof Number w) || !(r.get("height") instanceof Number h)) throw notA(at, what);
            List<Detections.Detection> out = new ArrayList<>();
            for (Object o : list(at, r.get("detections"), what)) {
                Map<String, Object> d = object(at, o, what);
                if (!(d.get("label") instanceof String label) || !labels.isEmpty() && !labels.contains(label)) throw notA(at, what);
                Object score = d.get("score");
                if (score != null && !(score instanceof Number)) throw notA(at, what);
                List<Object> box = list(at, d.get("box"), what);
                if (box.size() != 4) throw notA(at, what);
                float[] c = new float[4];
                for (int i = 0; i < 4; i++) {
                    if (!(box.get(i) instanceof Number n)) throw notA(at, what);
                    c[i] = n.floatValue();
                }
                try { out.add(new Detections.Detection(label, score == null ? null : ((Number) score).floatValue(), c[0], c[1], c[2], c[3])); }
                catch (IllegalArgumentException e) { throw notA(at, what); }
            }
            // a size that isn't a whole number of pixels, or none, isn't an image's
            if (w.doubleValue() != w.intValue() || h.doubleValue() != h.intValue()) throw notA(at, what);
            try { return new Detections(w.intValue(), h.intValue(), out); }
            catch (IllegalArgumentException e) { throw notA(at, what); }
        }

        @Override public List<Image> generate(ImageRequest request) {
            need(Capability.IMAGE);
            Replied r = json(post("images/generations", imageBody(Requests.image(request))));
            return images(r.at(), r.json(), request.n());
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
                throw interrupted(endpoint);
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
         *
         * <p>The job is the server's that answered the POST ({@link Held}: the server joined, for a POST sent once more
         * after a 401), and its polls, its clip and its DELETE go to that server alone ({@link #on}), never joining, so
         * none of them starts a shared server the user stopped. A job lives in its server's memory alone, so one whose
         * server is gone is gone with it: it fails as a {@link ServerUnreachableException} saying so, with nothing
         * sent to the server joined and no DELETE, rather than as cancelled, which an app may take for its own cancel.
         */
        @Override public CompletableFuture<Video> videoAsync(VideoRequest request, Consumer<VideoProgress> progress) {
            need(Capability.VIDEO);
            Objects.requireNonNull(progress, "progress");
            Replied job = videoJob(open(post("videos", videoBody(Requests.video(request)))));
            Held held = new Held(job.at(), (String) Json.map(job.json()).get("id"));
            videoJobs.add(held);
            var out = new CompletableFuture<Video>();
            var ended = new AtomicBoolean();   // it ended on its own: completed (and fetched), failed, deleted or lost
            out.whenComplete((v, e) -> {
                if (e == null) return;   // its clip fetched: follow lets go of it
                if (ended.get()) videoJobs.remove(held);
                else Thread.ofVirtual().name("fornax-video-delete").start(() -> letGo(held));
            });
            Thread.ofVirtual().name("fornax-video-" + held.id()).start(() -> follow(held, job, progress, out, ended));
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
     * Each poll goes to the server that holds the job alone ({@link #on}), a passing fault asked again ({@link #poll}),
     * so a 404 is the job deleted there, by another client, or expired. A job whose server is gone ({@link Lost}) is
     * over, adopted by no other server, as none has it: lost, with no DELETE, as there is no server to send it to.
     */
    private void follow(Held held, Replied got, Consumer<VideoProgress> progress, CompletableFuture<Video> out,
                        AtomicBoolean ended) {
        String id = held.id();
        try {
            VideoProgress told = null;
            while (!out.isDone()) {
                Map<String, Object> job = Json.map(got.json());
                switch (String.valueOf(job.get("status"))) {
                    case "completed" -> {
                        Video clip = clip(held, job);   // a fetch that fails deletes the job, as a poll that fails does
                        ended.set(true);
                        out.complete(clip);
                        letGo(held);   // fetched: the server needn't keep it its hour
                        return;
                    }
                    case "failed" -> {
                        ended.set(true);
                        out.completeExceptionally(videoFailure(got.at(), job));
                        return;
                    }
                    case "queued", "in_progress" -> {
                        VideoProgress p = videoProgress(job);
                        if (!p.equals(told)) progress.accept(told = p);
                    }
                    default -> throw notA(got.at(), "a video job");
                }
                try { got = poll(videoPoll, out, () -> videoJob(on(held, get("videos/" + pathSegment(id))))); }
                catch (CancellationException gone) {   // deleted on the server, by another client, or expired
                    ended.set(true);
                    throw gone;
                }
                if (got == null) return;   // cancelled, or closed, while waiting
            }
        } catch (Lost lost) {
            ended.set(true);
            out.completeExceptionally(lost.as("made video " + id + ", and the job", "ask for it again"));
        } catch (InterruptedException e) {
            out.completeExceptionally(new CancellationException("interrupted while following " + id));
        } catch (RuntimeException | Error e) {
            out.completeExceptionally(e);
        }
    }

    /**
     * {@code DELETE /v1/videos/{id}} on the server that holds the job ({@link #on}), for a job no one waits for, then
     * forgets it: whatever it answers, there is no one to tell. A job whose server is gone is sent nothing.
     */
    private void letGo(Held held) {
        try { answer(on(held, videoDelete(held.id()))); }
        catch (RuntimeException e) { /* gone, closed, lost or unreachable: the server expires it in an hour */ }
        finally { videoJobs.remove(held); }
    }

    /** A video job's {@code DELETE}, bounded by {@link #videoDeleteTimeout}. */
    private Call videoDelete(String id) {
        Duration bound = videoDeleteTimeout();
        return call("videos/" + pathSegment(id), b -> b.timeout(bound).DELETE());
    }

    /** {@link #VIDEO_DELETE_TIMEOUT}, or the config's request timeout if that is shorter. */
    private Duration videoDeleteTimeout() { return shorter(VIDEO_DELETE_TIMEOUT); }

    /** {@code id} as one path segment, encoded whole. */
    private static String pathSegment(String id) { return URLEncoder.encode(id, StandardCharsets.UTF_8).replace("+", "%20"); }

    /**
     * What a job queued or in progress says, as {@link VideoProgress}: queued, its {@code queue_position}; in progress,
     * its {@code phase} ({@code loading}, {@code generating} or {@code encoding}), its {@code step} and {@code steps},
     * {@code stage} and {@code stages}, its {@code progress} as the fraction done, and its {@code remaining_seconds} as
     * the time left (none where it is missing or isn't from 0 to a year), and while loading its {@code loading}, what the
     * load unloaded and about how long it takes ({@link LoadReport}; none where it is missing or doesn't read). A number
     * missing or out of range is 0 (and a stage 1).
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
            case "loading" -> new VideoProgress(VideoProgress.Phase.LOADING, 0, 0, 0, 1, stages, 0, left,
                    org.fornax4j.api.internal.LoadReports.parse(job.get("loading")));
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
    private Video clip(Held held, Map<String, Object> job) {
        String id = held.id();
        Endpoint at = held.home();
        String what = "a video job";
        var wh = job.get("size") instanceof String s ? s.split("x", -1) : new String[0];
        if (wh.length != 2 || !wh[0].matches("[0-9]{1,5}") || !wh[1].matches("[0-9]{1,5}")
                || !(job.get("frames") instanceof Number frames) || !(job.get("fps") instanceof Number fps)
                || !(job.get("seconds") instanceof Number seconds) || !(job.get("seed") instanceof Number seed)
                || !(job.get("audio") instanceof Boolean audio)) throw notA(at, what);
        Answer content = bounded(on(held, get("videos/" + pathSegment(id) + "/content")), MAX_VIDEO_BYTES, "a video");
        byte[] mp4 = content.bytes();
        if (mp4.length < 12 || !new String(mp4, 4, 4, StandardCharsets.ISO_8859_1).equals("ftyp"))
            throw notA(content.at(), "an mp4");
        try {
            return new Video(mp4, Integer.parseInt(wh[0]), Integer.parseInt(wh[1]), count(frames), count(fps),
                    seconds.doubleValue(), seed.longValue(), audio);
        } catch (IllegalArgumentException e) { throw notA(at, what); }
    }

    /**
     * A failed job's {@code error}, as the route's own error would be thrown: {@code model_not_loaded} (a model
     * unloaded while it waited, where models load only when told to) {@link NotLoadedException},
     * {@code insufficient_memory} {@link NoRoomException}, {@code model_failed} {@link ModelFailedException},
     * {@code invalid_request} (a first frame that doesn't decode, say) {@link ServerInvalidRequestException}, and any
     * other {@link ServerFailedException}, with the status 500 the server's own failure has.
     */
    private static RuntimeException videoFailure(Endpoint at, Map<String, Object> job) {
        String shown = at.shown();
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
    static List<Image> images(Endpoint at, Object json, int n) {
        String shown = at.shown();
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
            out.add(png(at, base64(at, b64, "an image")).withRevisedPrompt((String) revised));
        }
        return out;
    }

    /** A speech reply's WAV, a whole one or an older server's answer to a stream, as {@link Speech}, else the server's fault. */
    private static Speech wavSpeech(Endpoint at, byte[] wav) {
        try { return Wav.speech(wav); }
        catch (IllegalArgumentException e) {
            throw new UnexpectedReplyException(at.shown(), "answered with something that isn't speech: " + e.getMessage());
        }
    }

    /** A base64 WAV of a reply ({@code what} is what was asked for) as a {@link Track}, else the server's fault. */
    private static Track track(Endpoint at, Object b64, String what) {
        try { return Wav.track(base64(at, b64, what)); }
        catch (IllegalArgumentException e) {
            throw new UnexpectedReplyException(at.shown(), "answered with something that isn't " + what + ": " + e.getMessage());
        }
    }

    /** A reply's base64 string ({@code what} is what was asked for) as its bytes, else the server's fault. */
    private static byte[] base64(Endpoint at, Object b64, String what) {
        if (!(b64 instanceof String s)) throw notA(at, what);
        try { return Base64.getDecoder().decode(s); }
        catch (IllegalArgumentException e) {
            throw new UnexpectedReplyException(at.shown(), "answered with " + what + " that isn't base64: " + e.getMessage());
        }
    }

    /** A PNG with its size, from its header ({@link Image#of}): the server sends no size of its own for each image. */
    private static Image png(Endpoint at, byte[] png) {
        try { return Image.of(png); }
        catch (IllegalArgumentException e) { throw new UnexpectedReplyException(at.shown(), "answered with an image that isn't a PNG"); }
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
    private Call form(String path, Map<String, String> fields, List<FilePart> files) {
        String boundary = "fornax" + HexFormat.of().formatHex(randomBytes());
        byte[] body = multipart(boundary, fields, files);
        return call(path, b -> b.header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)));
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
