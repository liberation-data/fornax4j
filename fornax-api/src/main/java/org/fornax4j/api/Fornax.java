package org.fornax4j.api;

import org.fornax4j.api.internal.Hosting;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.api.internal.SharedState;
import org.fornax4j.api.spi.LocalProvider;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Ask for a capability, not an engine. One per application: thread-safe, and closing it unloads what it loaded.
 *
 * <pre>{@code
 * try (Fornax fornax = Fornax.open()) {
 *     Chat chat = fornax.chat("qwen3-4b");       // in-process, or on a Fornax4j Server: the config decides
 *     String answer = chat.chat(List.of(Message.user("Why is the sky blue?"))).text();
 * }
 * }</pre>
 *
 * Where each model runs, and how long a server is waited for, is {@link FornaxConfig}'s. In-process models come from the engine modules on the classpath
 * ({@link LocalProvider}): {@code org.fornax4j:fornax} for every engine, or an engine's own module, such as
 * {@code org.fornax4j:fornax-llama} (chat, deciding, embeddings, reranking and Qwen3-ASR's transcription),
 * {@code org.fornax4j:fornax-whisper} (Whisper's transcription), {@code org.fornax4j:fornax-sd} (images, their
 * edits and video), {@code org.fornax4j:fornax-tts} (speech), {@code org.fornax4j:fornax-acestep} or
 * {@code org.fornax4j:fornax-yue2} (songs) or {@code org.fornax4j:fornax-demucs} (stems), for an app that carries
 * only what it uses. Its engines share one memory budget for the models they load ({@link LocalProvider.Shared});
 * another {@code Fornax} has its own.
 *
 * <p>A model loads on its first call, and may be unloaded to make room or once idle. {@link #load} loads one ahead of
 * time, {@link #pin} keeps one loaded, {@link #unload} and {@link #unpin} let it go, and {@link #models} says what each
 * holds: in-process, or on a Fornax4j Server, alike. {@link #idleTimeout} says how long an idle model stays loaded.
 */
public final class Fornax implements AutoCloseable {

    private final FornaxConfig config;
    private final Map<FornaxConfig.Target, RemoteServer> servers = new LinkedHashMap<>();   // one per server and key
    private final ClassLoader loader;
    private List<LocalProvider> providers;   // found on first in-process use
    private SharedState shared;   // what those providers share: made with them, closed after them
    private volatile boolean closed;   // read unsynchronized by takesContextSizes and reportsIdleTimeout
    /** Over a host's providers ({@link Hosting}), which {@link #close} leaves to the host. */
    private final boolean hosted;
    /** How {@link #shared} joins its server again once it is found gone; null for every other {@code Fornax}. */
    private final RemoteServer.Rejoin rejoin;
    /** The client of {@link #shared}'s server, once a call has made it; kept after {@link #close}, for {@link #server}. */
    private volatile RemoteServer onShared;

    static {
        Hosting.install(new Hosting.Access() {
            @Override public Fornax over(List<? extends LocalProvider> providers) { return new Fornax(providers); }

            @Override public void end(Fornax fornax) {
                if (!fornax.hosted) throw new IllegalArgumentException("not a hosted Fornax");
                synchronized (fornax) { fornax.closed = true; }
            }
        });
    }

    private Fornax(FornaxConfig config, ClassLoader loader, RemoteServer.Rejoin rejoin) {
        this.config = Objects.requireNonNull(config, "config");
        this.loader = loader;
        this.hosted = false;
        this.rejoin = rejoin;
    }

    /** In-process, over the providers a host made and closes ({@link Hosting#over}). */
    private Fornax(List<? extends LocalProvider> providers) {
        this.config = FornaxConfig.local();
        this.loader = null;
        this.providers = List.copyOf(providers);
        this.hosted = true;
        this.rejoin = null;
    }

    /** Configured from system properties and the environment ({@link FornaxConfig#fromEnvironment()}). */
    public static Fornax open() { return open(FornaxConfig.fromEnvironment()); }

    /** Configured by {@code config}: for tests, and for apps that keep their settings elsewhere. */
    public static Fornax open(FornaxConfig config) {
        return new Fornax(config, Thread.currentThread().getContextClassLoader(), null);
    }

    /**
     * On the Fornax4j Server this user's apps share on this machine, found or started ({@link SharedServer#connect()}),
     * every model on it, given its token. The server outlives this {@code Fornax} and the app: closing this cuts off
     * its calls under way, as on any server, and leaves the server and its models to the next app; models nobody
     * pinned unload once idle.
     *
     * <p>Any app may stop or restart the shared server, and a restarted server has a new token, and may have a new
     * port. So this {@code Fornax} joins it again ({@link SharedServer#connect}, with the same options) when a request
     * finds it gone, and goes on there: its models, opened before, and a download it follows, included. A request is
     * sent again, once, to the server joined, only when its failure proves that no server acted on it: a 401 (the
     * old token refused) or a connection never made ({@link ServerUnreachableException#neverConnected}). One lost once
     * sent (a connection lost, a reply not begun in time, a stream cut off) may have done its work, so it is never sent
     * again, whatever it was: it fails as it did, and the next request finds the server gone and joins it again. One
     * join serves every request that finds the server gone at once, and a call joins at most once, however many
     * requests it makes. A request whose second sending fails too fails so, with no third. A model opened before asks
     * the server joined for its traits at its first use there, {@link Model#capabilities}, {@link Model#is} and
     * {@link Model#as} included, as that server may be another version: so those can fail as a request does, and a
     * model it doesn't have is {@link UnknownModelException}. {@link SharedServer.Options.Builder#onRejoin} is told of
     * each server joined so, and {@link #server} says which server it is on now. Once this is closed it never joins again, so nothing starts the shared server for an app
     * that has closed.
     *
     * <p>A download and a video are work on the server that answered their first request, and their follow-ups (a
     * poll, a clip, a cancel, a DELETE, and those {@link #close} sends) go to that server alone and never join, so
     * they never start a server someone stopped, nor take another server's "not found" for the work stopped. Each
     * follow-up challenges that server to prove it holds the token it was joined with, as {@link SharedServer#connect}
     * does: the token is fresh at each start, and the server proves it on every reply. So the work's server is still
     * there when it proves it, whatever it answers (a 404 then is the work stopped there); it is gone when a reply
     * doesn't prove it (another run of the server, or another program, on its port), unless that reply is a proxy's
     * or the server's own uncoded 502, 503 or 504, which a poll asks again. With no reply at all, the server's process
     * and the discovery file decide: the server is gone if its process is dead (whatever file a crash left), or the
     * file names another run; otherwise it may be alive but busy, and a poll asks again. Once that server is gone, a
     * download is asked after once of the shared server as it is now, joining a running one but never starting one:
     * followed there if it is downloading the model, done if it has the model whole on disk, else failed as a
     * {@link ServerUnreachableException} saying so; a cancel then sends nothing and throws nothing. A video's job
     * lives in its server's memory alone, so it is lost with it, failing as a {@link ServerUnreachableException},
     * never as cancelled, with nothing sent to the server joined.
     * Nor is a load made again there: a model loaded, pinned or sized on the server before is the new server's to
     * load as it does, so an app that needs it loaded so loads it again in
     * {@link SharedServer.Options.Builder#onRejoin}.
     *
     * @throws SharedServerException         when there is no server to join, as
     *                                       {@link SharedServer#connect(SharedServer.Options)} says
     * @throws UnsupportedOperationException on Windows with no server running, as starting one isn't available
     *                                       there yet
     */
    public static Fornax shared() { return shared(SharedServer.Options.defaults()); }

    /**
     * {@link #shared()} as {@code options} say ({@link SharedServer#connect(SharedServer.Options)}). For timeouts or
     * other settings of the config's own, connect, then
     * {@code FornaxConfig.builder().server(s.url(), s.token().reveal())}.
     */
    public static Fornax shared(SharedServer.Options options) {
        Objects.requireNonNull(options, "options");
        SharedServer.Options found = options.notStarting();
        return shared(() -> SharedServer.connect(options), () -> SharedServer.connect(found),
                () -> SharedServer.listed(options), options.onRejoin(), options.clientId());
    }

    /**
     * {@link #shared(SharedServer.Options)}, joined, at first and again, by {@code join}, its discovery file read by
     * {@code listed}: for tests.
     */
    static Fornax shared(Supplier<ServerDiscovery.RunningServer> join,
                         Supplier<Optional<ServerDiscovery.RunningServer>> listed,
                         Consumer<ServerDiscovery.RunningServer> told) {
        return shared(join, join, listed, told);
    }

    /**
     * {@link #shared(SharedServer.Options)}, joined, at first and again, by {@code join}, and, where a join must never
     * start a server (a download's adoption), by {@code find}, its discovery file read by {@code listed} (where a
     * follow-up that got no reply looks to tell its server gone from busy): for tests.
     */
    static Fornax shared(Supplier<ServerDiscovery.RunningServer> join, Supplier<ServerDiscovery.RunningServer> find,
                         Supplier<Optional<ServerDiscovery.RunningServer>> listed,
                         Consumer<ServerDiscovery.RunningServer> told) {
        return shared(join, find, listed, told, null);
    }

    /** {@link #shared(Supplier, Supplier, Supplier, Consumer)}, naming the app {@code client} on every request. */
    static Fornax shared(Supplier<ServerDiscovery.RunningServer> join, Supplier<ServerDiscovery.RunningServer> find,
                         Supplier<Optional<ServerDiscovery.RunningServer>> listed,
                         Consumer<ServerDiscovery.RunningServer> told, String client) {
        ServerDiscovery.RunningServer s = join.get();
        return new Fornax(FornaxConfig.builder().serverWithToken(s.url(), s.token()).build(),
                Thread.currentThread().getContextClassLoader(),
                new RemoteServer.Rejoin(s, join, find, listed, told, client));
    }

    /**
     * The shared server this {@code Fornax} is on now, as its discovery file named it when it was joined: for a
     * {@code Fornax} from {@link #shared}, the server first joined, then each server joined again after a restart;
     * empty for every other {@code Fornax} ({@link #open}, on a server the config names or in-process, and one over a
     * host's providers), which never joins one. It is the server as of now, and it changes when the shared server
     * restarts and is joined again: read it again in {@link SharedServer.Options.Builder#onRejoin}, which is told once
     * this already gives the new one (read there, it may even be a later one than the listener was told of, should
     * two joins follow close on each other), rather than keep the one read once. After {@link #close}, the last one.
     * It asks no server, and never joins one.
     *
     * <p>It carries the server's token ({@link ServerDiscovery.RunningServer#token}), for an app's own requests to
     * that server. {@code RunningServer}'s {@code toString} prints the token as {@link Secret} does, hidden, never its
     * value, but callers mustn't log or show {@code token().reveal()}, nor send it anywhere but that server.
     */
    public Optional<ServerDiscovery.RunningServer> server() {
        if (rejoin == null) return Optional.empty();
        RemoteServer s = onShared;   // read without the lock: a call under way, or a close, holds it
        return Optional.of(s == null ? rejoin.first() : s.endpoint().running());
    }

    /**
     * The model by this name, where the config puts it, as every interface its traits allow ({@link Model#as}).
     * Nothing loads yet; a server is asked for the model's traits.
     *
     * @throws UnknownModelException if no server or engine here has a model by this name
     * @throws IllegalStateException if it would run in-process and no engine module is here
     * @throws ServerRefusedException from a server that refuses the key (a 401 or 403)
     * @throws ServerFailedException from a server that fails otherwise, in its own words
     * @throws UnexpectedReplyException from a server that answers with something that isn't a model
     * @throws ServerUnreachableException for a server that can't be reached, naming it
     */
    public Model open(String id) {
        Objects.requireNonNull(id, "id");
        FornaxConfig.Target target = config.target(id);
        if (target.server() != null) return server(target).open(id);
        for (LocalProvider p : providers()) {
            Model m = p.open(id);
            if (m != null) return m;
        }
        if (providers().isEmpty()) throw noProvider(null);
        throw noModel(id);
    }

    private static UnknownModelException noModel(String id) {
        return new UnknownModelException("no model " + id + " here (models() lists them)");
    }

    /**
     * {@code open(id).as(Chat.class)}, but an {@link IllegalStateException} saying which module to add, before
     * anything else, if it would run in-process and no engine here chats. Each of these refuses alike, before any
     * request, a trait that would run on a Fornax4j Server and that no server serves.
     */
    public Chat chat(String id) { return open(id, Chat.class); }

    /** {@code open(id).as(Embedder.class)}, refused first as {@link #chat} is. */
    public Embedder embedder(String id) { return open(id, Embedder.class); }

    /** {@code open(id).as(Transcriber.class)}, refused first as {@link #chat} is. */
    public Transcriber transcriber(String id) { return open(id, Transcriber.class); }

    /** {@code open(id).as(ImageMaker.class)}, refused first as {@link #chat} is. */
    public ImageMaker imageMaker(String id) { return open(id, ImageMaker.class); }

    /** {@code open(id).as(Speaker.class)}, refused first as {@link #chat} is. */
    public Speaker speaker(String id) { return open(id, Speaker.class); }

    /** {@code open(id).as(Reranker.class)}, refused first as {@link #chat} is. */
    public Reranker reranker(String id) { return open(id, Reranker.class); }

    /** {@code open(id).as(Decider.class)}, refused first as {@link #chat} is. */
    public Decider decider(String id) { return open(id, Decider.class); }

    /** {@code open(id).as(ImageEditor.class)}, refused first as {@link #chat} is. */
    public ImageEditor imageEditor(String id) { return open(id, ImageEditor.class); }

    /** {@code open(id).as(SongMaker.class)}, refused first as {@link #chat} is. */
    public SongMaker songMaker(String id) { return open(id, SongMaker.class); }

    /**
     * {@code open(id).as(VideoMaker.class)}, refused first as {@link #chat} is. On a Fornax4j Server, a clip is a job
     * there ({@code POST /v1/videos}), polled until it is done.
     */
    public VideoMaker videoMaker(String id) { return open(id, VideoMaker.class); }

    /** {@code open(id).as(StemSeparator.class)}, refused first as {@link #chat} is. */
    public StemSeparator stemSeparator(String id) { return open(id, StemSeparator.class); }

    /** {@code open(id).as(Detector.class)}, refused first as {@link #chat} is. */
    public Detector detector(String id) { return open(id, Detector.class); }

    /**
     * {@code open(id).as(api)}, refused before anything else: in-process, where no engine here has the trait
     * ({@link #noProvider}); on a server, where no Fornax4j Server serves it ({@link RemoteServer#serves}), without
     * asking the server, whose answer for the model couldn't make it one.
     */
    private <T> T open(String id, Class<T> api) {
        Capability c = Capability.of(api);
        if (config.serverFor(id) != null) {
            if (!RemoteServer.serves(api)) throw notServed(c, id);
        } else if (providers().stream().noneMatch(p -> p.capabilities().contains(c))) throw noProvider(c);
        return open(id).as(api);
    }

    /**
     * The models that have every one of {@code traits} (all of them with none), from the default server or, with no
     * default server, from the engines here. With a default server, the models a per-model setting runs in-process (or
     * on another server) aren't among them: a setting from the environment names one model, and can't be listed.
     * In-process, a model whose information the host's gate refuses is left out, as a server's listing leaves it out.
     *
     * @throws RefusedException in-process, where the host's gate couldn't decide on a model ({@link
     *         RefusedException#isUndecided}, a 503): rather than leaving it out as refused, as a server's listing fails
     * @throws ServerRefusedException from a default server that refuses the key (a 401 or 403)
     * @throws ServerFailedException from a default server that fails, in its own words
     * @throws UnexpectedReplyException from a default server that answers with something that isn't a list of models,
     *         rather than taking it for none
     * @throws ServerUnreachableException for a default server that can't be reached, naming it
     */
    public List<ModelInfo> models(Capability... traits) {
        Set<Capability> want = traits.length == 0 ? EnumSet.noneOf(Capability.class) : EnumSet.copyOf(Arrays.asList(traits));
        List<ModelInfo> all = new ArrayList<>();
        if (config.server() != null) all.addAll(server(config.fallback()).models());
        else for (LocalProvider p : providers()) all.addAll(p.models());
        return all.stream().filter(m -> m.capabilities().containsAll(want)).toList();
    }

    /**
     * Loads the model, where the config puts it, unless it is loaded, and gives it as {@link #models} lists it after:
     * so that the first call doesn't wait for it. It makes room as a call's load does: idle models that aren't pinned are
     * unloaded for it, least recently used first, never one in use. Nothing is downloaded: it must be
     * on disk. A load under way is waited for. In-process and on a Fornax4j Server ({@code POST /v1/models/{id}/load})
     * alike; idempotent.
     *
     * @throws UnknownModelException  for a name that names nothing there, or a model not on disk
     * @throws ModelRefusedException  for a model there that nothing there runs (a reranker where nothing reranks)
     * @throws NoRoomException        if, even with the idle unpinned models unloaded, it would leave the machine less
     *                                free memory than its floor (within the memory budget or over it), or would go over
     *                                the budget where it may not, or at all while macOS says its memory is under
     *                                pressure: it names the models in use and pinned that hold the
     *                                memory
     * @throws ServerRefusedException from a server that refuses the key (a 401 or 403)
     * @throws ServerFailedException  from a server that fails otherwise, in its own words
     * @throws UnexpectedReplyException from a server that answers with something that isn't a model
     * @throws ServerUnreachableException for a server that can't be reached
     * @throws IllegalStateException  if it would run in-process and no engine module is here, and as the model's load
     *                                throws
     */
    public ModelInfo load(String id) { return manage(id, LocalProvider.Action.LOAD, 0); }

    /**
     * {@link #load(String)} with a context of {@code contextLength} tokens (each slot's, where a server runs several
     * requests at once on the model), rather than the default (a server's {@code --ctx}, 8192 in-process): for a
     * client that lets its user trade memory for longer conversations. Only a language model takes a size. The model's
     * KV cache for it counts against the memory budget ({@link #estimate} says how much). A model loaded already with
     * that size is left as it is. In-process and on a Fornax4j Server ({@code POST /v1/models/{id}/load} with
     * {@code {"context_length": N}}) alike.
     *
     * @throws ContextLengthException   for a size past the context the model was trained for
     *                                  ({@link ModelInfo#maxContextLength}), or a model that takes no context size
     * @throws ContextMismatchException if the model is loaded, or being loaded, with another size: unload it first
     * @throws NoRoomException          if it doesn't fit with that size, as {@link #load(String)} throws it
     * @throws UnsupportedByServerException from a server that doesn't say it takes a size
     *                                  ({@link #takesContextSizes}), which would load the model at its own and not
     *                                  say so: nothing is sent
     * @throws IllegalArgumentException for a size below 1
     * @throws UnknownModelException    as {@link #load(String)} throws it, and the rest likewise
     */
    public ModelInfo load(String id, int contextLength) {
        return manage(id, LocalProvider.Action.LOAD, Requests.contextLength(contextLength));
    }

    /**
     * Unloads the model once the calls running on it are done (a reply under way runs to its end), and unpins it if it
     * was pinned, and gives it as {@link #models} lists it after. A call that comes meanwhile waits, and then loads it
     * again as a call would. Unloading a model not loaded does nothing.
     *
     * @throws UnknownModelException for a name that names nothing there, or a model neither in memory nor on disk
     * @throws ServerRefusedException as {@link #load} throws it
     * @throws ServerFailedException as {@link #load} throws it
     * @throws UnexpectedReplyException as {@link #load} throws it
     * @throws ServerUnreachableException as {@link #load} throws it
     * @throws IllegalStateException as {@link #load} throws it
     */
    public ModelInfo unload(String id) { return manage(id, LocalProvider.Action.UNLOAD, 0); }

    /**
     * Keeps the model loaded, loading it first as {@link #load} does unless it is loaded: a pinned model is never
     * unloaded to make room or for being idle, only by {@link #unpin} or {@link #unload}. Pinning a pinned model does
     * nothing. Gives it as {@link #models} lists it after.
     *
     * @throws NoRoomException as {@link #load} throws it, or if the pinned models with it would be over the pin cap
     * @throws UnknownModelException as {@link #load} throws it
     * @throws ModelRefusedException as {@link #load} throws it
     * @throws ServerRefusedException as {@link #load} throws it
     * @throws ServerFailedException as {@link #load} throws it
     * @throws UnexpectedReplyException as {@link #load} throws it
     * @throws ServerUnreachableException as {@link #load} throws it
     * @throws IllegalStateException as {@link #load} throws it
     */
    public ModelInfo pin(String id) { return manage(id, LocalProvider.Action.PIN, 0); }

    /**
     * {@link #pin(String)} with a context of {@code contextLength} tokens, as {@link #load(String, int)} loads it. A
     * Fornax4j Server with a data directory remembers the size with the pin, and pins the model again with it when it
     * restarts.
     *
     * @throws ContextLengthException   as {@link #load(String, int)} throws it
     * @throws ContextMismatchException as {@link #load(String, int)} throws it
     * @throws NoRoomException          as {@link #pin(String)} throws it
     * @throws UnsupportedByServerException as {@link #load(String, int)} throws it
     * @throws IllegalArgumentException for a size below 1
     */
    public ModelInfo pin(String id, int contextLength) {
        return manage(id, LocalProvider.Action.PIN, Requests.contextLength(contextLength));
    }

    /**
     * What loading the model with each of these context sizes would take of the memory budget, and whether each would
     * fit now, in the order asked, as a load and as a pin ({@link ContextEstimate#pinFits}, within the pin cap too): so
     * that a client can offer sizes with their cost before {@link #load(String, int)} or {@link #pin(String, int)}.
     * Each figure is the one that load or pin would be held to, worked out by the same code. Nothing is loaded or
     * downloaded. A catalogue model not downloaded yet is sized from the catalogue instead, and each estimate says what
     * its download would take of the disk and whether it would fit there, so that an app can tell, before offering a
     * model, whether this computer can run it ({@link ContextEstimate#sized}, {@link ContextEstimate#diskFits}).
     * In-process and on a Fornax4j Server ({@code GET /v1/models/{id}/estimate?context_length=N&context_length=M})
     * alike.
     *
     * @param contextLengths at least one size, at most {@value Requests#MAX_CONTEXT_ESTIMATES}, each 1 or more
     * @throws UnknownModelException    for a name that names nothing there, or a model not on disk that isn't a
     *                                  catalogue model (one from a server before 0.4.11, whatever it is)
     * @throws ContextLengthException   for a model that takes no context size
     * @throws UnsupportedByServerException as {@link #load(String, int)} throws it
     * @throws IllegalArgumentException for no sizes, too many, or one below 1
     * @throws ServerRefusedException   as {@link #load(String)} throws it
     * @throws IllegalStateException    as {@link #load(String)} throws it
     */
    public List<ContextEstimate> estimate(String id, int... contextLengths) {
        Objects.requireNonNull(id, "id");
        List<Integer> sizes = Requests.contextLengths(Arrays.stream(contextLengths).boxed().toList());
        FornaxConfig.Target target = config.target(id);
        if (target.server() != null) return server(target).estimate(id, sizes);
        for (LocalProvider p : providers()) {
            List<ContextEstimate> e = p.estimate(id, sizes);
            if (e != null) return e;
        }
        if (providers().isEmpty()) throw noProvider(null);
        throw noModel(id);
    }

    /**
     * Whether {@link #load(String, int)}, {@link #pin(String, int)} and {@link #estimate} can be asked for the model
     * where the config puts it: so that a client offers a context size only where one is taken, rather than finding out
     * from {@link UnsupportedByServerException}. Always in-process; on a Fornax4j Server, as its {@code GET /health}
     * says ({@code "context_sizes": true}), asked once for each server and key and kept, as what a server takes doesn't
     * change while it runs. Whether the model itself takes a size is its own: a language model does
     * ({@link ModelInfo#maxContextLength}), others refuse one ({@link ContextLengthException}).
     *
     * @throws ServerRefusedException from a server that refuses the key (a 401 or 403)
     * @throws IllegalStateException  from a server that fails
     * @throws java.io.UncheckedIOException for a server that can't be reached; asked again next time
     * @throws IllegalStateException  once this Fornax is closed, in-process too
     */
    public boolean takesContextSizes(String id) {
        Objects.requireNonNull(id, "id");
        checkOpen();
        FornaxConfig.Target target = config.target(id);
        return target.server() == null || server(target).takesContextSizes();
    }

    /**
     * Whether {@link #idleTimeout} can be asked for the model where the config puts it: so that a client shows how long
     * an idle model stays loaded only where that is known, rather than finding out from
     * {@link UnsupportedByServerException}. Always in-process; on a Fornax4j Server, as its {@code GET /health} says
     * (an {@code idle_minutes} field, a number or null), asked once for each server and key and kept, as
     * {@link #takesContextSizes} is.
     *
     * @throws ServerRefusedException as {@link #takesContextSizes} throws it, and the rest likewise
     */
    public boolean reportsIdleTimeout(String id) {
        Objects.requireNonNull(id, "id");
        checkOpen();
        FornaxConfig.Target target = config.target(id);
        return target.server() == null || server(target).reportsIdleTimeout();
    }

    /**
     * How long a model stays loaded unused, where the config puts this one, before it is unloaded; empty where models
     * are never unloaded for being idle (only to make room, or by {@link #unload}). A pinned model stays loaded however
     * long it is idle. In-process, the pool's idle timeout ({@code Fornax.open()}'s is 15 minutes); on a Fornax4j
     * Server, its {@code --idle-minutes}, as its {@code GET /health} says it ({@code "idle_minutes": N}, or {@code null}
     * for {@code --idle-minutes 0}), asked once for each server and key and kept.
     *
     * @throws UnsupportedByServerException from a server that doesn't say ({@link #reportsIdleTimeout}), as one from
     *                                      before it doesn't: its feature is {@code idle_minutes}
     * @throws UnexpectedReplyException     from a server whose {@code idle_minutes} isn't a number or null
     * @throws IllegalStateException        if it would run in-process and no engine module is here, and as
     *                                      {@link #takesContextSizes} throws it, and the rest likewise
     */
    public Optional<Duration> idleTimeout(String id) {
        Objects.requireNonNull(id, "id");
        checkOpen();
        FornaxConfig.Target target = config.target(id);
        if (target.server() != null) return server(target).idleTimeout();
        if (providers().isEmpty()) throw noProvider(null);
        return providers().get(0).idleTimeout();   // they keep their models in one pool: its timeout is each one's
    }

    /**
     * Lets a pinned model go: it stays loaded, and is unloaded as any other is, to make room or once idle. Unpinning a
     * model not pinned does nothing. Gives it as {@link #models} lists it after.
     *
     * @throws UnknownModelException as {@link #unload} throws it
     * @throws ServerRefusedException as {@link #load} throws it
     * @throws ServerFailedException as {@link #load} throws it
     * @throws UnexpectedReplyException as {@link #load} throws it
     * @throws ServerUnreachableException as {@link #load} throws it
     * @throws IllegalStateException as {@link #load} throws it
     */
    public ModelInfo unpin(String id) { return manage(id, LocalProvider.Action.UNPIN, 0); }

    /** {@link #download(String, Consumer)}, not told how far it has got. */
    public Download download(String id) { return download(id, p -> {}); }

    /**
     * Downloads the model to the cache, where the config puts it, in the background, and doesn't load it: on a Fornax4j
     * Server ({@code POST /v1/models/{id}/download}), whose own cache it fills, or in-process. Takes what
     * {@code fornax pull} takes: a catalogue alias, an {@code org/name:TAG} reference or {@code org/name@<commit>:TAG};
     * never a path or a URL. {@code progress} hears how far it has got, from another thread, until it is done (or it
     * throws: then it is told no more, and the download goes on). A model on disk already is done at once, with nothing
     * downloaded; a download of a model under way (by another call, or another client of the same server) is joined,
     * not started again. The free disk is checked before it starts. A model downloaded so is served after, as one a
     * server was started with is, without {@code --allow-downloads}.
     * {@link #models} lists it as {@link ModelInfo.State#DOWNLOADING} meanwhile.
     *
     * @throws UnknownModelException  for a name that names nothing there, or a reference the Hub hasn't
     * @throws ModelRefusedException  for a model there that nothing there runs
     * @throws NoDiskSpaceException   if the disk hasn't room for it
     * @throws HubAccessDeniedException if Hugging Face won't give the downloader the repo (gated or private)
     * @throws ServerRefusedException from a server that refuses the key (a 401 or 403)
     * @throws IllegalArgumentException for a path or a URL
     * @throws ServerFailedException  from a server that turns downloads off ({@code --no-download-route}, its
     *                                {@code download_route_off}) or fails otherwise, in its own words
     * @throws UnexpectedReplyException from a server that answers with something that isn't a model
     * @throws ServerUnreachableException for a server that can't be reached
     * @throws IllegalStateException  if it would run in-process and no engine module is here, and as the Hub refuses
     *                                otherwise (offline, rate limited)
     */
    public Download download(String id, Consumer<DownloadProgress> progress) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(progress, "progress");
        FornaxConfig.Target target = config.target(id);
        if (target.server() != null) return server(target).download(id, progress);
        for (LocalProvider p : providers()) {
            Download d = p.download(id, progress);
            if (d != null) return d;
        }
        if (providers().isEmpty()) throw noProvider(null);
        throw noModel(id);
    }

    /** {@link #importModel(String, Path, boolean)}, without pinning it. */
    public ModelImport importModel(String id, Path file) { return importModel(id, file, false); }

    /**
     * Puts a model file the app has on disk (one it ships in its bundle, say) into the Hugging Face cache, where the
     * config puts the model: on a Fornax4j Server ({@code POST /v1/models/{id}/import}), into its own cache, which reads
     * the file at that path on its machine; or in-process. So the shared server, {@code fornax} and other apps find the
     * model without downloading it again. {@code id} is a catalogue id ({@code all-minilm-l6-v2}) or a pinned reference
     * to one of the catalogue's files ({@code org/name@<commit>:<file>}): the repo, commit, path and sha256 the file must
     * have are always the catalogue's, never the caller's. The file is cloned into the cache where its file system can
     * (a reflink, a clone on APFS), else copied; hashed either way, and placed only when its sha256 is the catalogue's,
     * else nothing is left of it. Never a hard link: the app's file stays its own. What the cache had decides the
     * {@link ModelImport.Outcome}: {@code PRESENT} (found with a few stats, nothing read: cheap enough to call at every
     * start), {@code WRITTEN}, or {@code WRONG} or {@code OTHER}, where something else is in its place, which is left as
     * it is. With {@code pin}, the model is pinned after ({@link #pin}), whatever was found. Blocks until it is in place;
     * {@link #models} lists it as {@link ModelInfo.State#DOWNLOADING} while bytes are placed, and a failure of it as a
     * download's ({@link ModelInfo#downloadError}).
     *
     * @throws IllegalArgumentException  in-process, for a file that isn't named by an absolute path, isn't a regular
     *                                   file or can't be read, or whose bytes aren't the catalogue's, and a name the
     *                                   catalogue doesn't pin
     * @throws ServerInvalidRequestException from a server, for those (its {@code code}: {@code invalid_path},
     *                                   {@code checksum_mismatch}, {@code model_not_importable})
     * @throws UnknownModelException     for a name that names no model there
     * @throws NoDiskSpaceException      if the disk hasn't room for a copy
     * @throws NoRoomException           for a pin that doesn't fit, as {@link #pin} throws
     * @throws ServerRefusedException    from a server that refuses the key (a 401 or 403)
     * @throws ServerFailedException     from a server that turns downloads off ({@code download_route_off}), one from
     *                                   before imports ({@code POST /v1/models/{id}/import} unknown to it), or one that
     *                                   fails otherwise (a folder in its cache that is a link), in its own words
     * @throws UnexpectedReplyException  from a server that answers with something that isn't an import
     * @throws ServerUnreachableException for a server that can't be reached
     * @throws IllegalStateException     if it would run in-process and no engine module is here, and as the cache
     *                                   refuses it in-process
     * @throws java.util.concurrent.CancellationException if a cancel of the model's download stops it, in-process or
     *                                   on a server ({@code import_cancelled})
     */
    public ModelImport importModel(String id, Path file, boolean pin) {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(file, "file");
        FornaxConfig.Target target = config.target(id);
        if (target.server() != null) return server(target).importModel(id, file, pin);
        for (LocalProvider p : providers()) {
            ModelImport m = p.importModel(id, file, pin);
            if (m != null) return m;
        }
        if (providers().isEmpty()) throw noProvider(null);
        throw noModel(id);
    }

    /**
     * {@code action} on the model, on its server or by the first engine here that runs it, with a context of
     * {@code contextLength} tokens (0 for the default).
     */
    private ModelInfo manage(String id, LocalProvider.Action action, int contextLength) {
        Objects.requireNonNull(id, "id");
        FornaxConfig.Target target = config.target(id);
        if (target.server() != null) return server(target).manage(id, action, contextLength);
        for (LocalProvider p : providers()) {
            ModelInfo m = p.manage(id, action, contextLength);
            if (m != null) return m;
        }
        if (providers().isEmpty()) throw noProvider(null);
        throw noModel(id);
    }

    private synchronized RemoteServer server(FornaxConfig.Target target) {
        checkOpen();
        RemoteServer s = servers.computeIfAbsent(target,
                t -> new RemoteServer(t.server(), t.key(), config.timeouts(), config.maxStreamEvent(), rejoin));
        if (rejoin != null) onShared = s;
        return s;
    }

    private synchronized List<LocalProvider> providers() {
        checkOpen();
        if (providers == null) {
            List<LocalProvider> found = new ArrayList<>();
            SharedState state = new SharedState();
            try {
                for (LocalProvider.Factory f : ServiceLoader.load(LocalProvider.Factory.class, loader)) found.add(f.create(config, state));
            } catch (RuntimeException | ServiceConfigurationError e) {   // else those made already stay open, unclosable
                RuntimeException c = state.closeAfter(found);
                if (c != null) e.addSuppressed(c);
                throw e;
            }
            providers = List.copyOf(found);
            shared = state;
        }
        return providers;
    }

    /**
     * What to add when no engine here runs a model in-process: the trait's own module (both, for a trait two modules
     * split by engine: {@link #otherModule}), for an app that carries only what it uses, or org.fornax4j:fornax, which
     * brings every engine but fornax-onnx: that one has ONNX Runtime's library to carry besides, in a natives jar of its
     * own, so an app adds it by name.
     */
    static IllegalStateException noProvider(Capability c) {
        if (c == null)
            return new IllegalStateException("No engine here to run a model in-process: add org.fornax4j:fornax (every "
                    + "engine) or an engine's own module (such as org.fornax4j:fornax-llama), or set fornax.server to use a "
                    + "Fornax4j Server");
        if (c.module() == null)
            return new IllegalStateException(c + " isn't available in-process yet: set fornax.server to use a Fornax4j Server that has it");
        String every = c.module().equals("fornax-onnx") ? "" : " (or org.fornax4j:fornax, every engine)";
        return new IllegalStateException("No local provider for " + c + ": add org.fornax4j:" + c.module() + otherModule(c)
                + every + ", or set fornax.server to use a Fornax4j Server");
    }

    /**
     * For a trait two modules split by engine, what follows {@link Capability#module}'s name in the message: which models
     * that one runs, and the second module and its models (fornax-api has no catalogue to tell which a model needs, so
     * the message names both, #580); else nothing.
     */
    private static String otherModule(Capability c) {
        return switch (c) {
            case TRANSCRIPTION -> " for Whisper or org.fornax4j:fornax-llama for Qwen3-ASR";
            case SONG -> " for ACE-Step or org.fornax4j:fornax-yue2 for YuE2";
            default -> "";
        };
    }

    /** For a trait whose interface no Fornax4j Server serves: where it runs instead, as {@link #noProvider} says. */
    static IllegalStateException notServed(Capability c, String id) {
        if (c.module() == null)
            return new IllegalStateException(c + " isn't served by a Fornax4j Server, nor available in-process yet");
        return new IllegalStateException(c + " isn't served by a Fornax4j Server; run it in-process with org.fornax4j:"
                + c.module() + " (or org.fornax4j:fornax, every engine) and fornax.model." + id + ".server=local");
    }

    private void checkOpen() {
        if (closed) throw new IllegalStateException("this Fornax is closed");
    }

    /**
     * Closes the engines here, which cuts off their calls under way, then what they share (their models' pool, which
     * unloads what they loaded), and cuts off calls under way on servers. Models opened from it can't be used after.
     * One a Fornax4j Server gives a plugin ({@code PluginContext.fornax()}), or the app it runs in
     * ({@code FornaxServer.fornax()}), is the server's: closing it does nothing.
     */
    @Override public synchronized void close() {
        if (closed || hosted) return;   // a host's: it closes the providers, and ends this (Hosting.end)
        closed = true;
        RuntimeException first = providers == null ? null : shared.closeAfter(providers);
        for (RemoteServer s : servers.values()) s.close();
        servers.clear();
        if (first != null) throw first;
    }

    @Override public String toString() {
        return "Fornax[" + config + ", local providers: " + (providers == null ? "not looked for"
                : providers.stream().map(p -> p.getClass().getSimpleName()).collect(Collectors.joining(", "))) + "]";
    }
}
