package org.fornax4j.server;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.fornax4j.Audio;
import org.fornax4j.Budget;
import org.fornax4j.api.plugin.Caller;
import org.fornax4j.api.plugin.Event;
import org.fornax4j.api.plugin.RequestHead;
import org.fornax4j.gpu.GpuGate;
import org.fornax4j.internal.CallScope;
import org.fornax4j.LocalModels;
import org.fornax4j.LocalRuntime;
import org.fornax4j.ModelPool;
import org.fornax4j.api.CallTiming;
import org.fornax4j.api.Capability;
import org.fornax4j.api.CompatibilityLine;
import org.fornax4j.api.Decision;
import org.fornax4j.api.DetectRequest;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.Image;
import org.fornax4j.api.LabelScore;
import org.fornax4j.api.Model;
import org.fornax4j.api.Priority;
import org.fornax4j.api.Secret;
import org.fornax4j.api.Speech;
import org.fornax4j.api.SpeedMethod;
import org.fornax4j.api.VideoRequest;
import org.fornax4j.api.Voice;
import org.fornax4j.api.internal.ChatAssembly;
import org.fornax4j.api.internal.Clients;
import org.fornax4j.api.internal.LoadReports;
import org.fornax4j.api.internal.ContentTokens;
import org.fornax4j.api.internal.Decisions;
import org.fornax4j.api.internal.Hosting;
import org.fornax4j.api.internal.InstallRecord;
import org.fornax4j.api.internal.Languages;
import org.fornax4j.api.internal.ProgressComments;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.api.internal.Resampling;
import org.fornax4j.api.internal.SpeechPieces;
import org.fornax4j.api.internal.SpeechStream;
import org.fornax4j.api.internal.Wav;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.demucs.Stems;
import org.fornax4j.http.ClientWatch;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.PullListener;
import org.fornax4j.internal.CallTally;
import org.fornax4j.internal.Songs;
import org.fornax4j.internal.JsonChat;
import org.fornax4j.internal.LoadListener;
import org.fornax4j.internal.WarmListener;
import org.fornax4j.internal.StoppedWaiting;
import org.fornax4j.internal.Stopper;
import org.fornax4j.llama.Devices;
import org.fornax4j.llama.SpeechRecognition;
import org.fornax4j.sd.ImageGeneration;
import org.fornax4j.server.Engines.EditJob;
import org.fornax4j.server.Engines.ImageJob;
import org.fornax4j.whisper.Transcript;
import org.fornax4j.whisper.internal.Transcripts;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * An OpenAI-compatible HTTP server over Fornax's engines, on the JDK's {@code com.sun.net.httpserver} with no framework
 * (its one other dependency is {@code org.tukaani:xz}, through fornax-core, to unpack the natives jar), so any OpenAI
 * client, agent framework or tool can use local models with no Java code of its own:
 *
 * <pre>{@code
 * try (var server = FornaxServer.builder().port(54154).model("qwen3-4b").build().start()) {
 *     // POST http://127.0.0.1:54154/v1/chat/completions ...
 *     server.await();
 * }
 * }</pre>
 *
 * <ul>
 *   <li>{@code POST /v1/chat/completions}: messages, tools and {@code tool_calls}, {@code response_format} (a JSON
 *       schema), {@code temperature}, {@code top_p}, {@code seed}, {@code max_tokens}, {@code stop}, images as
 *       {@code image_url} data: URIs for a vision model, and {@code stream: true} as server-sent events</li>
 *   <li>{@code GET /v1/models}: the models it was started with, those loaded, and those downloaded, a language
 *       model's with the context it has ({@code context_length}) and the longest it was trained for
 *       ({@code max_context_length})</li>
 *   <li>{@code POST /v1/models/{id}/load}, {@code /unload} and {@code /pin}, and {@code DELETE /v1/models/{id}/pin}:
 *       a model on disk loaded as a request loads it (idle unpinned models unloaded to make room, least recently used
 *       first, never one in use; a pin within the pin cap too), unloaded once its requests are done, pinned or
 *       unpinned ({@link LocalProvider.Action}), a load or pin with the body's {@code context_length} if it has one;
 *       the pins saved in the {@link Builder#dataDir}, if any, with their sizes, and restored at start, before the
 *       models it starts with; a model named by reference that loads or pins is served from then on, as one
 *       downloaded is</li>
 *   <li>{@code GET /v1/models/{id}/estimate?context_length=N}: what loading a language model with each size asked
 *       about would take of the memory budget, and whether it would fit now ({@link #estimate})</li>
 *   <li>{@code POST /v1/models/{id}/download} and {@code DELETE /v1/models/{id}/download}: a model downloaded to the
 *       cache in the background, by {@code fornax pull}'s names and checks, its progress in {@code GET /v1/models};
 *       or its download stopped, its partial files deleted ({@link Builder#downloadRoute}); a model named by reference
 *       served from then on, and saved in the {@link Builder#dataDir}, if any, to be served again at start while its
 *       files are in the cache ({@link SavedRequested})</li>
 *   <li>{@code POST /v1/models/{id}/import}: a model file on this machine ({@code {"path", "pin"}}) put into the cache
 *       only as the bytes the catalogue pins for the model, and pinned after if asked; its {@code outcome}
 *       ({@code written}, {@code present}, {@code wrong}, {@code other}) in the reply, its progress in
 *       {@code GET /v1/models}; behind the same key and switch as a download ({@link #importModel})</li>
 *   <li>{@code POST /v1/embeddings}: a string or an array of them, as floats or base64</li>
 *   <li>{@code POST /v1/rerank}: documents scored against a query by a reranker, best first, in the shape llama-server,
 *       Jina and Cohere use ({@code query}, {@code documents}, {@code top_n}; {@code results} of {@code index} and
 *       {@code relevance_score})</li>
 *   <li>{@code POST /v1/decide}: a chat model's choice among labels for each input, each label's probability as the
 *       model's whole answer, scored in one pass rather than sampled ({@link #decide})</li>
 *   <li>{@code POST /v1/images/generations}: PNGs as {@code b64_json}; {@code size}, {@code n}, and {@code seed},
 *       {@code steps}, {@code cfg_scale}, {@code text_encoder} (another text encoder in the server's cache, in
 *       place of the model's own) and {@code upsample} (the prompt rewritten by the model's prompt upsampler first, as
 *       each image's {@code revised_prompt}) beyond OpenAI's; {@code stream: true} for server-sent events, with
 *       progress comments ({@link #streamImages})</li>
 *   <li>{@code POST /v1/images/edits}: the images sent (multipart, PNG or JPEG) edited as the prompt says by an image
 *       set that edits (Qwen-Image-Edit, FLUX.2 [klein], FLUX 3 Image Klein), answered as {@code /v1/images/generations} is</li>
 *   <li>{@code POST /v1/audio/speech} (WAV, at {@code sample_rate} beyond OpenAI's if asked; streamed a sentence at a
 *       time with {@code stream_format}, as server-sent events or raw audio: {@link #speechStream}) and
 *       {@code POST /v1/audio/transcriptions} (a WAV file, multipart): by a Whisper model, with times (verbose_json's
 *       segments and words, srt, vtt), or a Qwen3-ASR or LFM3-Audio set, as text alone, LFM3-Audio's with a language if
 *       asked ({@code refuseTimes}); {@code stream} {@code true} for server-sent events, with progress comments in
 *       seconds of the audio heard ({@link #transcriptions})</li>
 *   <li>{@code POST /v1/audio/stems}: a song (a WAV file, multipart, at most {@link #MAX_STEMS_SECONDS} long) split into
 *       its stems by a stems.cpp model such as HTDemucs, each a base64 WAV, in the model's order</li>
 *   <li>{@code POST /v1/audio/songs}: a song from a prompt (its style) and lyrics, by a catalogue song set
 *       (ACE-Step, YuE2), as a base64 WAV ({@link #songs})</li>
 *   <li>{@code POST /v1/videos}, {@code GET /v1/videos}, {@code GET} and {@code DELETE /v1/videos/{id}}, and
 *       {@code GET /v1/videos/{id}/content}: a clip with sound by a catalogue video set (LTX-2.5), made as a job that
 *       is polled, then fetched as an mp4, as OpenAI's videos API has it ({@link #createVideo}, {@link VideoJobs})</li>
 *   <li>{@code POST /v1/detections}: the things in a PNG or JPEG (base64, or a data: URL) found by a catalogue
 *       detection set, each a label, a score and a box in the image's pixels: what labels name, best first (Grounding
 *       DINO), or with no labels what the model finds and names itself, unscored (Florence-2) ({@link #detections})</li>
 *   <li>{@code POST /v1/shutdown}: stops the server, for the discovery token in its {@code server.json} alone: a 202,
 *       then closed as at Ctrl-C, at once or once its work under way has ended; {@code DELETE} cancels a stop still
 *       waiting for that ({@link #shutdownRequest})</li>
 * </ul>
 *
 * A request may name the models given to {@link Builder#model}, which are downloaded and loaded at {@link #start}
 * (the first chat one answers a request that names no model), catalogue models already downloaded, and GGUF models
 * in the Hugging Face cache by {@code org/name:TAG} reference (pulled with {@code fornax pull} or any Hugging Face
 * tool), which {@code GET /v1/models} lists too (#747); any other is a 404 ({@code model_not_found}) unless {@link Builder#allowDownloads} lets a request name any model Fornax can load
 * (a catalogue alias, an {@code org/name[:TAG]} reference or a path), downloaded the first time. Models are kept
 * loaded in a {@link ModelPool} (least recently used unloaded to stay within the budget, and idle ones after the idle
 * timeout). With {@link Builder#loading} {@link LocalRuntime.Loading#EXPLICIT}, a request loads nothing: one for a
 * model that isn't loaded is a 409 ({@code model_not_loaded}), and only the model routes load one.
 *
 * <p>Who may call it: it listens on 127.0.0.1 unless told otherwise; on loopback, it refuses a request whose
 * {@code Host} isn't a loopback name or address with its port (DNS rebinding); it refuses a request from a web page
 * (an {@code Origin}) unless that origin is allowed with {@link Builder#corsOrigin}; and with an {@link Builder#apiKey}
 * or a {@link Builder#keysFile}, it refuses a request without {@code Authorization: Bearer <key>} for one of them. With
 * keys, it also answers a key holder's {@code X-Desk-Challenge} on every response to a request past the Host and
 * Origin checks ({@code X-Desk-Attestation}, with {@code Cache-Control: no-store}), so that a client can tell it from
 * another process that took its port before sending its key; with {@link Builder#discovery}, the discovery file's
 * token answers too, keys or not. Errors are OpenAI's: {@code {"error": {"message",
 * "type", "param", "code"}}} with the HTTP status; a 500's message has each local path cut to its file name (the
 * {@link Builder#log} keeps it). A refused request's body is read first, up to 64 KB more of it, so that its client
 * gets the error rather than a reset; past that, the error says {@code Connection: close}.
 *
 * <p>Callers: with a plugin that identifies callers ({@link Builder#callerFrom}), a request runs as the caller it names;
 * otherwise, with keys, each key is a caller of its own; without, every request is the one caller. What a model keeps
 * from one call for the next (a chat's kept prompt start) is kept for the same caller alone: a request from another
 * caller reads its prompt whole ({@code cached_tokens} 0). The app's own routes ({@link Builder#route}) run as their
 * request's caller too.
 *
 * <p>Slow clients: the JDK HTTP server never times out a client that sends its request a byte at a time. Its limits
 * are JVM-wide system properties, read when its classes load, so this class leaves them to the application: pass
 * {@code -Dsun.net.httpserver.maxReqTime=120} (seconds to send a request) and {@code -Djdk.httpserver.maxConnections=512}
 * to {@code java}, as {@code fornax server} sets them. Not {@code sun.net.httpserver.maxRspTime}, which would cut off
 * a long stream.
 *
 * <p>One property it does set, unless given: {@code sun.net.httpserver.nodelay=true} (see {@link #NODELAY}).
 */
public final class FornaxServer implements AutoCloseable {
    /**
     * Before JDK 25, the JDK HTTP server writes a reply's headers and its body in two writes, and with Nagle's algorithm
     * on (its default) the body waits for the client to acknowledge the headers, which a client delays by up to 40 ms:
     * every reply took 40 ms more, a stream's pieces were held back, and a reply sent before the request was read whole
     * (a 413) could be lost to the reset as the connection closed, its body still unsent. TCP_NODELAY sends each write
     * at once; JDK 25 buffers the headers with the body, and loses nothing by it. The JDK reads it once per JVM, when its
     * server classes load, so it is set as this class loads; an explicit {@code -Dsun.net.httpserver.nodelay} wins.
     */
    static final String NODELAY = "sun.net.httpserver.nodelay";

    static {
        if (System.getProperty(NODELAY) == null) System.setProperty(NODELAY, "true");
    }

    /** The port it listens on unless told otherwise. */
    public static final int DEFAULT_PORT = 54154;
    /**
     * The embedding model {@code /v1/embeddings} uses when a request names none (Qwen3-Embedding 0.6B), one of those it
     * knows by name ({@link LocalRuntime#EMBEDDINGS}).
     */
    public static final String EMBEDDING_MODEL = ProviderEngines.EMBEDDING;
    /**
     * The reranker {@code /v1/rerank} uses when a request names none (Qwen3-Reranker 0.6B), as
     * {@link #EMBEDDING_MODEL} is for embeddings: one it knows by name ({@link LocalRuntime#RERANKERS}).
     */
    public static final String RERANK_MODEL = ProviderEngines.RERANK;
    /**
     * How long {@link #start} waits, at most, for its first listing of the devices before it announces the server
     * (writes its discovery file and returns): once listed, {@code /health} answers at once, within a client's time to
     * find the server. A GPU driver that hangs mustn't keep the server from being found, so past this it is announced
     * without them (#1280).
     */
    static final Duration ANNOUNCE_WAIT = Duration.ofSeconds(10);

    private final HttpServer http;
    private final ExecutorService executor;
    private final Engines engines;
    /**
     * Its extension points for an organisation's own rules and records ({@link Builder#callerFrom} and the rest), which
     * set its runtime's gate where they decide or record ({@link Access#gates}); {@link Access#NONE} for none.
     */
    private final Access access;
    /** Whether a request loads the model it names, or only the model routes load one: what {@code /health} says. */
    private final LocalRuntime.Loading loading;
    /** Whether {@code POST /v1/models/{id}/download} downloads ({@link Builder#downloadRoute}). */
    private final boolean downloadRoute;
    /** How long a model stays loaded unused, as {@code /health} says it ({@link #idleMinutes}); null for never. */
    private final Duration idleTimeout;
    private final Budget budget;
    private final Guard guard;
    /** The keys a request must carry one of, read as each is checked; null for none. Its plugins check them too. */
    private final java.util.function.Supplier<KeySet> keys;
    /** The origins a web page may call from ({@link Builder#corsOrigin}): its plugins' listeners take them too. */
    private final Set<String> origins;
    /** Its plugins ({@link Builder#plugins}), started after its models load and stopped before they unload. */
    private final Plugins plugins;
    /** The audio decoder plugins share ({@code PluginContext.audioDecoder()}): its worker starts on the first decode. */
    final PluginAudio pluginAudio;   // package-private for tests
    /** The embedding app's own routes ({@link Builder#route}), by path. */
    private final Map<String, AppRoute> appRoutes;
    /** Whether models run on a GPU here, for the voice routes: read in the background from {@link #start}; null before. */
    private volatile java.util.concurrent.CompletableFuture<Boolean> gpu;
    /**
     * {@code /health}'s devices, listed in the background: first as {@link #start} begins, then after each
     * {@code /health}, and each model's load and unload ({@link Engines#onLoadsChanged}).
     */
    private final DeviceListing listing;
    /** How long {@link #start} waits for the first listing before it announces the server ({@link #ANNOUNCE_WAIT}). */
    private final Duration announceWait;
    /** Whether it serves the voice routes ({@link Builder#voicePlugin}). */
    private final boolean voice;
    /** {@link #fornax()}: over the engines' providers, ended as it closes. */
    private final Fornax fornax;
    /**
     * The discovery token alone, the one key {@code POST /v1/shutdown} takes ({@link #shutdownRequest}): null for a
     * server that writes no discovery file, which nothing stops over HTTP.
     */
    private final KeySet shutdownKey;
    /** How long a close {@code POST /v1/shutdown} starts waits for loads and calls ({@link Builder#shutdownTimeout}). */
    private final Duration shutdownTimeout;
    /** How long stopping waits for the plugins, at most ({@link Plugins#STOP_TIMEOUT}). */
    private final Duration pluginStopTimeout;
    private final Consumer<String> log;
    /** The discovery file's lock, token and file ({@link Builder#discovery}); null without one. */
    private final Discovery discovery;
    /**
     * The shared server's locations and hub when this is the shared server ({@link Builder#effectiveHub}), whose start
     * makes this JVM's natives the backend its config names ({@link Shared#requireNatives}); null for a server of its own.
     */
    private final Shared shared;
    /** How {@link #start} asks the shared server's natives of this JVM: {@link org.fornax4j.NativeLibrary#require}. */
    private final NativesRequirement natives;
    /** Whether a discovery file that can't be written stops the start ({@link Builder#requireDiscovery}). */
    private final boolean discoveryRequired;
    /** How it was installed, as {@code GET /v1/info} says it ({@link Builder#installed}). */
    private final String installed;
    /** The version a fresh start would run, asked at each {@code GET /v1/info} ({@link Builder#installedVersion}). */
    private final java.util.function.Supplier<String> installedVersion;
    /** What the discovery file's {@code started} is read from. */
    private final java.time.InstantSource clock;
    private final long maxBody;
    /** The request bodies held at once, in KB: past it, a request is answered 503 rather than buffered too. */
    private final java.util.concurrent.Semaphore buffering;
    /** All of {@link #buffering}'s room, in KB. */
    private final int bufferingKb;
    /** The KB of {@link #buffering} each request in hand holds, given back when it is answered. */
    private final Map<HttpExchange, Integer> held = new java.util.concurrent.ConcurrentHashMap<>();
    private final Runnable warm;
    /** {@link Builder#warmUp}: a small request on each model it starts with, once loaded, before it answers. */
    private final boolean warmUp;
    /** The pins saved in the data directory ({@link Builder#dataDir}), restored at start; null for none. */
    private final SavedPins pins;
    /**
     * The models named by reference served because they were asked for, saved in the data directory and served again
     * at start; null for none (no data directory, or engines of a test's own).
     */
    private final SavedRequested requested;
    /** Held while a transcription's audio is decoded and transcribed: one at a time (see {@link #transcriptions}). */
    private final java.util.concurrent.Semaphore transcribing = new java.util.concurrent.Semaphore(1);
    /** Held while a song is decoded, separated and its stems sent: one at a time (see {@link #stems}). */
    private final java.util.concurrent.Semaphore separating = new java.util.concurrent.Semaphore(1);
    /** Held while an edit's images are decoded and edited: one at a time (see {@link #edits}). */
    private final java.util.concurrent.Semaphore editing = new java.util.concurrent.Semaphore(1);
    /** Held while a song is made and sent: one at a time (see {@link #songs}). */
    private final java.util.concurrent.Semaphore singing = new java.util.concurrent.Semaphore(1);
    /** Held while an image is decoded and looked through: one at a time (see {@link #detections}). */
    private final java.util.concurrent.Semaphore detecting = new java.util.concurrent.Semaphore(1);
    /** The video jobs, made one at a time in the order asked, their clips kept for an hour ({@link #createVideo}). */
    private final VideoJobs videos;
    /** The requests of work under way, and a stop asked for that waits for them ({@link #shutdownRequest}, #1449). */
    private final Underway underway;
    /** The apps registered with {@code POST /v1/clients} (#1450), in {@link Builder#clientsFile} or in memory. */
    private final ClientRegistry clients;
    /** The chat generations running, which {@link #close} stops. */
    private final Set<Stopper> generating = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final Object stopped = new Object();
    private boolean running, started;
    /** Held through a close, so a second, on another thread, waits for the first, and doesn't close a second time. */
    private final Object closing = new Object();
    private boolean closed, unloaded;   // guarded by closing

    private FornaxServer(Builder b, Discovery discovery, Shared shared) throws IOException {
        InetAddress address = InetAddress.getByName(b.host);
        this.log = b.log;
        this.discovery = discovery;
        this.shared = shared;
        this.natives = b.natives;
        this.discoveryRequired = b.requireDiscovery;
        this.installed = b.installed;
        this.installedVersion = b.installedVersion;
        this.clock = b.clock;
        this.underway = new Underway(b.clock);
        this.clients = new ClientRegistry(b.clientsFile, b.clock, log);
        this.pluginAudio = new PluginAudio(log);
        // a test's own ProviderEngines (TestEngines): its runtime's settings, not the builder's, as /health says them
        LocalRuntime.Settings own = b.engines instanceof ProviderEngines provided ? provided.runtime().settings() : null;
        this.loading = own != null ? own.loading() : b.loading;
        this.downloadRoute = b.downloadRoute;
        this.pins = b.dataDir == null ? null : new SavedPins(b.dataDir, log);
        // a bad keys file: before the port is taken
        var given = keys(b.apiKey, b.keysFile, log, b.nanos);
        this.keys = discovery == null ? given : discovery.admitting(given);
        this.origins = Set.copyOf(b.cors);
        // a keyless server answers a challenge with the token too, so a client can prove it before joining; it still
        // lets every request in (with keys, the token is one of them, which answers as the others do, and answers
        // alone while the keys file can't be read, so a client's work here isn't taken for another server's)
        this.guard = new Guard(address.isLoopbackAddress(), b.cors, keys,
                discovery != null ? discovery.attesting() : null);
        this.pluginStopTimeout = b.pluginStopTimeout;
        this.shutdownKey = discovery != null ? discovery.attesting() : null;
        this.shutdownTimeout = b.shutdownTimeout;
        Map<String, AppRoute> routes = new LinkedHashMap<>(b.appRoutes);
        this.voice = b.voicePlugin != null;
        // as a plugin's own listener (Plugins.load): with no keys, the plugin admits everyone, so other machines mustn't
        // reach its key routes through these
        if (voice && keys == null && !address.isLoopbackAddress())
            throw new IllegalArgumentException("the voice plugin " + b.voicePlugin + " would make and revoke its keys for "
                    + "any caller on " + address.getHostAddress() + ", which other machines can reach: give the server an API "
                    + "key (--api-key or --keys), or let it listen on loopback");
        if (voice) routes.put(VoiceRoutes.PATH, new VoiceRoutes(b.voicePlugin, this::pluginUrl, this::gpuHere));
        this.appRoutes = Map.copyOf(routes);
        // a plugin refused (its jar not the one pinned, a name taken twice): before the port is taken and the pool made
        List<Plugins.Spec> wanted = new ArrayList<>();
        Access.Settings accessSettings = b.access;
        Access.Settings fromFile = null;   // the plugins file's points, said apart from the builder's in checkRequired
        if (b.pluginsFile != null) {
            var contents = PluginsFile.contents(b.pluginsFile);
            contents.entries().forEach(e -> wanted.add(Plugins.Spec.of(e)));
            fromFile = contents.access();
            accessSettings = accessSettings.with(fromFile);
        }
        wanted.addAll(b.given);
        this.plugins = Plugins.load(wanted, keys != null, log);
        // the voice routes' "isn't running" sends the caller here: a name none of the plugins has is said
        if (voice && plugins.loaded().stream().noneMatch(l -> l.name().equals(b.voicePlugin)))
            log.accept("warning: the voice plugin " + b.voicePlugin + " is none of this server's plugins: voice isn't available");
        Engines made = null;   // the engines made here, closed if the build fails after them (a test's own are its own)
        Access madeAccess = null;
        try {
            // a required plugin not loaded, or not the one named for a point it is required for: before any plugin is
            // asked for a point or starts, and before the pool is made
            checkRequired(b.required, plugins.loaded(), accessSettings, fromFile);
            // a supplier named that no plugin supplies, or an allowed-models file refused: before the pool is made
            this.access = madeAccess = Access.of(accessSettings, plugins.loaded(), b.clock, log);
            this.maxBody = Math.min(b.maxBodyBytes, Integer.MAX_VALUE - 8);   // an array's most
            if (b.maxBufferedBytes < b.maxBodyBytes)
                throw new IllegalArgumentException("maxBufferedBytes (" + b.maxBufferedBytes + ") must be at least maxBodyBytes ("
                        + b.maxBodyBytes + "), or a body that large could never be taken");
            this.bufferingKb = (int) Math.min(Integer.MAX_VALUE, kb(b.maxBufferedBytes));
            this.buffering = new java.util.concurrent.Semaphore(bufferingKb);
            // said at start, as /health says it: a budget not set is worked out from this machine
            this.budget = own != null ? Budget.set(own.budgetBytes()) : b.budget();
            log.accept((budget.source() == Budget.Source.DEFAULT ? "warning: " : "") + budget.describe());
            // stand-ins: no engine at all, so nothing native loads; the routes serve no model, the plugins the stand-ins
            this.engines = b.engines != null ? b.engines : (made = b.standInProvider != null ? new NoEngines(List.of(b.standInProvider))
                    : new ProviderEngines(b.settings(), b.languageEngine));
            // the shared server's workers given its locations by its runtime, not the environment's (#1273): a test's
            // own engines' too
            if (shared != null && engines instanceof ProviderEngines provided)
                provided.runtime().workerEnvironment(shared::workerEnvironment);
            // listed first as the start begins, then again after each /health, load and unload, never on a request
            this.listing = new DeviceListing(engines::devices, b.clock);
            this.announceWait = b.announceWait;
            engines.onLoadsChanged(listing::refresh);
            // the gate, before the runtime's first model loads (LocalRuntime#gate): what decides on every model it runs
            if (access.gates()) {
                if (!(engines instanceof ProviderEngines provided))
                    throw new IllegalArgumentException("an allowed-models file, or a plugin's rules or records, needs the "
                            + "server's own engines" + (b.standInProvider == null ? "" : ", not stand-ins: a plugin's test can "
                            + "run them on TestEngines, from fornax-server's test fixtures"));
                // a listing's models decided on at once where the policy decides them together (a BatchAccessPolicy):
                // one call to it, not one per model; else each its own call, as ever
                provided.gate(access::check, access.decidesTogether() ? access::decideAll : null);
                access.knows(provided::mayKnow);   // a call's errors name only the models its caller may know of
                // and so does a load's report of what it unloaded, as the 409's holders are weighed (Access#knowing)
                // one predicate a report, so that a policy that fails on one model is asked of no more
                // and with no call bound, none: whoever hears it isn't known, so nothing is told rather than everything
                provided.reportsUnloaded(() -> {
                    if (Access.current() == null) return key -> false;
                    java.util.function.Predicate<String> knowing = Access.knowing();
                    return knowing == null ? key -> true : knowing;
                });
            }
            // the pool's own, which a test's engines set apart from the builder's
            this.idleTimeout = own != null ? own.idleTimeout() : b.idleTimeout;
            // a test's own ProviderEngines too, with the models its settings start with, as the server's own are
            this.warm = engines instanceof ProviderEngines provided
                    ? () -> provided.warm(b.preloading == null ? WarmListener.NONE : b.preloading::loading) : () -> {};
            this.warmUp = b.warmUp;
            // a request's load of a model saved as pinned is a pin, wherever the request comes in (InProcessProvider.call)
            // and with the context it was pinned with, if any: the size the pin is honoured with; decided as the
            // server's own work, as the pin is its setting, not the caller's (Access#savedPin)
            if (pins != null && engines instanceof ProviderEngines provided)
                provided.runtime().savedPins(pins::saved, pins::context, access::savedPin);
            this.requested = b.dataDir != null && engines instanceof ProviderEngines provided
                    ? new SavedRequested(b.dataDir, provided.runtime(), provided::startedWith, log) : null;
            this.videos = new VideoJobs(engines, b.dataDir, b.clock, b.videoStorageBytes, log);
            videos.access = access;
            this.http = HttpServer.create(new InetSocketAddress(address, b.port), 0);   // binds now: a port in use fails here
            // Platform threads: a generation is one long native call, which would pin a virtual thread's carrier throughout.
            this.executor = Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "fornax-server-http");
                t.setDaemon(true);
                return t;
            });
            http.setExecutor(executor);
            http.createContext("/", this::handle);
            this.fornax = Hosting.over(engines.providers());
        } catch (IOException | RuntimeException | Error e) {   // the plugins' jars' copies, else left behind
            // and the model pool's reaper thread: a port in use fails here, and a caller that tries another port
            // (Fornax4j Studio's server in its backend, #734) would leave one behind for each port it tried
            try { if (made != null) made.close(); }
            finally {
                try { if (madeAccess != null) madeAccess.close(); }
                finally { plugins.close(); }
            }
            throw e;
        }
    }

    public static Builder builder() { return new Builder(); }

    /**
     * Checks that each plugin {@code required} names is loaded, and named for each point it is required for
     * ({@link Builder#requirePlugin}).
     *
     * @param named    the points named, by the plugins file and the builder together
     * @param fromFile the points the plugins file names; null for a server without one, whose points are the builder's
     * @throws IllegalArgumentException naming the first plugin that isn't, and what is missing
     */
    static void checkRequired(Map<String, Set<Point>> required, List<Plugins.Loaded> loaded, Access.Settings named,
                              Access.Settings fromFile) {
        for (var e : required.entrySet()) {
            String name = e.getKey();
            if (loaded.stream().noneMatch(l -> l.name().equals(name)))
                throw new IllegalArgumentException("plugin " + name + " is required, but " + (fromFile != null
                        ? "the plugins file names no plugin " + name : "the server has no plugins file"));
            for (Point p : e.getValue()) {
                String point = p.name().toLowerCase(Locale.ROOT);
                String at = p.of(named);
                if (name.equals(at)) continue;
                // said as where it was named: the builder's own (decisionFrom) when the file names none for it
                String by = fromFile != null && (at == null || p.of(fromFile) != null) ? "the plugins file names "
                        : at == null ? "the server's settings name " : "the builder's " + point + "From names ";
                throw new IllegalArgumentException("plugin " + name + " is required for " + point + ", but " + by
                        + (at == null ? "no " + point : "plugin " + at + (by.startsWith("the builder") ? "" : " for " + point)));
            }
        }
    }

    /**
     * What a request's key is checked against: the API key's SHA-256 as {@value ApiKeys#DEFAULT_NAME} (the key itself
     * isn't kept), and the keys file's, looked at again as requests come ({@link KeysFile}); null for neither.
     */
    private static java.util.function.Supplier<KeySet> keys(Secret apiKey, java.nio.file.Path file, Consumer<String> log,
            java.util.function.LongSupplier nanos) {
        byte[] main = apiKey == null ? null : ApiKeys.digest(apiKey);
        if (file != null) return new KeysFile(file, main, log, nanos)::current;
        if (main == null) return null;
        KeySet fixed = KeySet.of(main, List.of());
        return () -> fixed;
    }

    /** What it runs requests on: for tests, to see the runtime a server made from its Builder. */
    Engines engines() { return engines; }

    /** Its extension points: for tests. */
    Access access() { return access; }

    /** Its plugins: for tests. */
    Plugins plugins() { return plugins; }

    /** Told which of the models given to {@link Builder#model} {@link #start} loads next: {@link Builder#preloading}. */
    @FunctionalInterface
    public interface Preloading {
        /**
         * {@code model}, the {@code index}th (from 0) of {@code count}, loads now. {@code fraction} says, from any thread
         * until the next call, how far its load has got, from 0 to 1, or NaN where its engine doesn't say. A model not
         * here yet is downloaded before this is called: {@link Builder#pullListener} hears that.
         */
        void loading(String model, int index, int count, java.util.function.DoubleSupplier fraction);
    }

    /**
     * Serves again the models named by reference that were downloaded or loaded when asked and are still on disk
     * ({@link SavedRequested}), and pins again the models saved as pinned in the {@link Builder#dataDir} (one that
     * can't be is logged and kept, never stopping the start), then downloads and loads the models given to
     * {@link Builder#model}, then answers requests.
     * The pins first: they are absolute, so they win the memory budget, and a model given to start with that doesn't fit
     * beside them fails the start, its message naming the pinned models that hold the memory; as does one saved as
     * pinned whose pin couldn't be honoured and still can't be once it is loaded (over the pin cap): its load is a pin.
     * With {@link Builder#warmUp}, it then runs a small request on each of those models ({@link ProviderEngines#warmUp}),
     * one that fails failing the start. Then it starts its plugins ({@link Builder#plugins}, {@link Builder#plugin}), in
     * the order of their names; but those that supply an identifier, a decision or a record start before all of this,
     * the decision's first, then the record's, then the identifier's, so that the server's own work is decided on and
     * recorded by plugins that have started. It lists the devices models run on in the background from its outset, and
     * once it answers, writes its discovery file and returns when that listing has returned, so that {@code /health}
     * answers at once: or after {@link #ANNOUNCE_WAIT} (10 seconds) without it, for a listing stuck in a GPU driver,
     * saying so in the log. Returns this.
     *
     * @throws RuntimeException as the engines throw, when a model won't download or load (the server is closed then)
     * @throws IllegalStateException naming the plugin, for one whose {@code start} throws (the server is closed then,
     *                               the plugins started before it stopped); and, with
     *                               {@link Builder#requireDiscovery}, for a discovery file it couldn't write (the
     *                               server is closed then too); and for the shared server, first, where this JVM's
     *                               natives already load with another backend than its config sets, or its config
     *                               sets {@code allow-cpu=false} where a GPU build already ran on the CPU
     *                               ({@link org.fornax4j.NativeLibrary#require}; closed then too)
     */
    public FornaxServer start() {
        try {
            // before anything here touches the natives, which load once a JVM: the shared server's backend and CPU
            // opt-in, from its config, for good, or refused where the JVM's natives already have another backend, or
            // a GPU build already ran on the CPU and the config says allow-cpu=false (#1273). Here, not in build(), so
            // that a build that fails changes nothing
            if (shared != null) shared.requireNatives(natives);
            // first: listing the devices loads the engine library, which takes a while, so alongside the models' loads,
            // and never on a request's time: /health and the voice routes answer from this listing
            listing.start();
            if (voice && gpu == null) gpu = listing.first().thenApply(FornaxServer::anyGpu);
            videos.start();   // the clips of earlier servers no longer running: their jobs went with them
            // each plugin's start runs as its own caller, (plugin NAME); one that fails stops the start. Those that
            // supply an extension point first, ready for the server's own work, which they decide on and record; the
            // rest once the models it starts with are loaded, before requests come
            plugins.around = (name, work) -> {
                access.runAs(Caller.of("(plugin " + name + ")"), null, work);
                access.started(name);
            };
            // its own work, decided on and recorded as the server's where it has a gate: one refused stops the start
            var host = new Plugins.Host(engines.providers(), origins, keys, log, pluginAudio::decoder);
            plugins.start(host, access.suppliers(), () -> access.runAs(Access.SERVER, null, () -> {
                if (requested != null) requested.restore();   // first: a saved pin of one needs it served
                if (pins != null) pins.restore(engines);
                warm.run();
                if (pins != null) pins.pinLoaded(engines);   // a model it starts with that is saved as pinned loads as a pin
                if (warmUp && engines instanceof ProviderEngines provided)
                    provided.warmUp(pins == null ? List.of() : pins.pinned(engines), log);
            }));
        }
        catch (ApiError e) { close(); throw new IllegalStateException(e.getMessage(), e); }
        catch (RuntimeException | Error e) { close(); throw e; }
        synchronized (stopped) {
            http.start();
            started = running = true;
        }
        // announced once /health answers at once: a client gives it 2 s (ServerDiscovery.find), and the first listing
        // takes longer when it loads the engine library on a request's time (#1280). Not for ever: a stuck GPU driver
        // mustn't keep the server from being found, or from answering /health, with no devices until they are listed
        if (!listing.awaitFirst(announceWait))
            log.accept("warning: the device list isn't ready after " + seconds(announceWait) + " s (a GPU driver may "
                    + "be stuck): this server is announced without it, and /health lists the devices once the listing "
                    + "returns");
        // under the close's lock: a close on another thread either comes after, and deletes the file, or came before,
        // and let the lock go, when the file isn't this server's to write (the next server's may be there)
        String unwritten = null;
        if (discovery != null) synchronized (closing) { if (!closed) unwritten = publish(); }
        if (unwritten != null) {   // closed outside the lock, as a close on another thread takes it too
            close();
            throw new IllegalStateException("couldn't write " + discovery.file() + " (" + unwritten + "), and this "
                    + "server is to be found by it (requireDiscovery): stopped rather than serve where no client "
                    + "looks");
        }
        return this;
    }

    /** {@code d} in seconds, as the log says it: 10, or 0.3. */
    static String seconds(Duration d) {
        return java.math.BigDecimal.valueOf(d.toMillis(), 3).stripTrailingZeros().toPlainString();
    }

    /**
     * Writes the discovery file, now that the server answers ({@link Builder#discovery}). One that can't be written is
     * logged, and the server serves on: its clients are those told its URL, as without one. With
     * {@link Builder#requireDiscovery}, nothing is logged, and the reason is returned, for {@link #start} to stop.
     *
     * @return null once written; else, with {@link Builder#requireDiscovery}, why it couldn't be
     */
    private String publish() {
        try {
            discovery.write(origin(), port(), version(), clock.instant());
            log.accept("wrote " + discovery.file() + ", where clients on this machine find this server");
        } catch (IOException | RuntimeException e) {
            if (discoveryRequired) return DataFiles.reason(e);
            log.accept("warning: couldn't write " + discovery.file() + " (" + DataFiles.reason(e)
                    + "): clients can't find this server by it");
        }
        return null;
    }

    /**
     * The models it serves, to the process it runs in, in-process: the same pool, models and memory budget as its
     * routes and its plugins ({@code PluginContext.fornax()}), without HTTP or keys. For an app that runs the server
     * inside itself and calls its models too, so that it doesn't load a second copy of them. The same one each time,
     * there from {@link Builder#build} (a model is loaded by the first call that needs it, as through a route). Closing
     * it does nothing: the server's {@link #close} ends it, after its plugins stop and before the models unload, and a
     * call on it throws from then on. One under way isn't stopped, as a route's chat is: unloading waits for it, as for
     * a plugin's ({@link #close(Duration)} at most its timeout).
     */
    public Fornax fornax() { return fornax; }

    /**
     * Where the plugin named {@code name} serves its own listener, as {@code /health} lists it: its
     * {@code ServerPlugin.url()} once it has started; empty before then, once it is stopping, for one whose start
     * failed or that has no listener, and for a name no plugin has.
     */
    public java.util.Optional<java.net.URI> pluginUrl(String name) {
        return java.util.Optional.ofNullable(plugins.url(Objects.requireNonNull(name, "name")));
    }

    /**
     * Whether models run on a GPU here, for the voice routes: what {@link #start} read, waited for a little (2 seconds,
     * inside a voice request's {@link VoiceRoutes#BUDGET}); false while it isn't known, or when it couldn't be read.
     */
    boolean gpuHere() {
        var g = gpu;
        if (g == null) return false;
        try { return g.get(2, java.util.concurrent.TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) { return false; }
    }

    /** Whether any of {@code devices} isn't the CPU: a GPU, an integrated one or an accelerator. */
    static boolean anyGpu(List<Devices.Device> devices) {
        return devices.stream().anyMatch(d -> d.type() != Devices.Type.CPU);
    }

    /** The port it listens on (the one chosen, for port 0). */
    public int port() { return http.getAddress().getPort(); }

    /** The API's base URL, as an OpenAI client's base URL: {@code http://127.0.0.1:54154/v1}. */
    public String url() { return origin() + "/v1"; }

    /**
     * Its scheme, host and port, {@code http://127.0.0.1:54154}: the discovery file's {@code url}. Listening on every
     * interface, it answers on 127.0.0.1 too, so that is the address given.
     */
    private String origin() {
        InetAddress a = http.getAddress().getAddress();
        // ::1 as [::1], not [0:0:0:0:0:0:0:1]: the Host check takes the short form
        String host = a.isAnyLocalAddress() ? "127.0.0.1" : a.isLoopbackAddress() && a instanceof java.net.Inet6Address ? "[::1]"
                : a instanceof java.net.Inet6Address ? "[" + a.getHostAddress() + "]" : a.getHostAddress();
        return "http://" + host + ":" + port();
    }

    /** Waits until the server is closed (from another thread, or a shutdown hook). */
    public void await() throws InterruptedException {
        synchronized (stopped) { while (running) stopped.wait(); }
    }

    /**
     * Stops answering, waits a moment for requests in flight, stops its plugins (10 seconds at most), stops the
     * generations still running (chats, images,
     * transcriptions, separations and songs; speech, which the engine decodes in one go, is waited for), stops the clip
     * being made between its steps and drops the video jobs, those waiting with it, and their mp4s ({@link VideoJobs}),
     * and unloads every model.
     */
    @Override public void close() { stop(null); }

    /**
     * {@link #close()}, but waiting at most {@code timeout} in all for the models' loads and calls under way, as for a
     * process about to exit: {@code fornax server} stops so (its {@code --shutdown-seconds}). A load stuck in native
     * code can't be cancelled, and would keep {@code close()} waiting for ever; when the time runs out, each model still
     * loading or in use is named in the log, and left: the process's end frees its memory. The models it couldn't
     * unload in time are unloaded later, should their loads or calls end.
     *
     * A second close, on another thread, waits for the first, past its own {@code timeout}, and returns what it did.
     *
     * @return whether every model was unloaded in time
     */
    public boolean close(Duration timeout) { return stop(Objects.requireNonNull(timeout, "timeout")); }

    /** {@link #close(Duration)}, or with a null {@code timeout}, {@link #close()}: once. */
    private boolean stop(Duration timeout) {
        synchronized (closing) {   // a start whose plugin saw the close closes too: it waits here for this one
            if (closed) return unloaded;
            closed = true;
            return unloaded = stopOnce(timeout);
        }
    }

    private boolean stopOnce(Duration timeout) {
        long t0 = System.nanoTime();
        underway.now();   // no more work is taken, and a wait for idle ends
        if (discovery != null) discovery.withdraw(log);   // first: no client is sent to a server on its way out
        listing.close();   // no listing starts from now on; one under way, perhaps stuck in a driver, isn't waited for
        if (pins != null) pins.close();   // first: nothing is saved of what the engines refuse as they close
        clients.close();   // the apps' lastSeen kept in memory since the last save
        // the listening socket is only released by the server's dispatcher, so one never started (a model that
        // wouldn't load) is started to be stopped, or its port stays taken
        synchronized (stopped) { if (!started) { started = true; http.start(); } }
        http.stop(timeout == null ? 1 : Math.clamp(timeout.toSeconds(), 0, 1));   // stop() refuses a negative delay
        // before the models unload, as their calls may be on them; within their own deadline, and the shutdown's
        Duration pluginTime = pluginStopTimeout;
        if (timeout != null) {
            Duration left = timeout.minusNanos(System.nanoTime() - t0);
            if (left.compareTo(pluginTime) < 0) pluginTime = left.isNegative() ? Duration.ZERO : left;
        }
        access.close();   // the records still queued given to their plugin before it stops; again below, for a throw
        plugins.stop(pluginTime);
        pluginAudio.close();   // once the plugins have stopped: none decodes after it
        Hosting.end(fornax);   // as the plugins' own are: before the models unload
        generating.forEach(Stopper::stop);   // else unloading waits for each to run to its end
        videos.close();   // the clip being made too, and the clips kept
        executor.shutdownNow();
        try {
            if (timeout == null) {
                engines.close();
                return true;
            }
            Duration left = timeout.minusNanos(System.nanoTime() - t0);
            List<ModelPool.Entry> stuck = engines.close(left.isNegative() ? Duration.ZERO : left);
            for (ModelPool.Entry e : stuck) log.accept(stuckWords(e, timeout.isNegative() ? Duration.ZERO : timeout));
            return stuck.isEmpty();
        } finally {   // await() returns whatever the engines' close threw, or a caller waiting on it would wait for ever
            try { plugins.close(); }
            finally {
                try { access.close(); }   // closed above already, but for a throw before it
                finally {
                    // last, once the models are unloaded: the next server for the data directory starts with their
                    // memory free
                    try { if (discovery != null) discovery.release(); }
                    finally { synchronized (stopped) { running = false; stopped.notifyAll(); } }
                }
            }
        }
    }

    /**
     * An idle timeout as {@code /health}'s {@code idle_minutes} says it: whole minutes as an integer, as
     * {@code --idle-minutes} sets them, else a fraction of one (a timeout set in seconds through the builder); null for
     * a server that never unloads a model for being idle ({@code --idle-minutes 0}). By seconds, not milliseconds,
     * which a "forever" ({@code ChronoUnit.FOREVER}) has too many of for a long.
     */
    static Number idleMinutes(Duration idleTimeout) {
        if (idleTimeout == null) return null;
        long seconds = idleTimeout.getSeconds();
        return seconds % 60 == 0 && idleTimeout.getNano() == 0 ? (Number) (seconds / 60)
                : (Number) (seconds / 60.0 + idleTimeout.getNano() / 60e9);
    }

    /**
     * {@code /health}'s {@code devices}: each device models run on ({@link Devices#list}), with its name, description,
     * backend, type ({@code gpu}, {@code integrated_gpu}, {@code cpu}, {@code accelerator}, {@code other}), driver
     * ({@code {"name", "info"}}, or null where the backend can't say), memory in bytes ({@code memory_total},
     * {@code memory_free}) and a one-line {@code label}. {@code devices} are those of the last listing
     * ({@link DeviceListing}), which {@code /health} starts again in the background after each request, as each model's
     * load and unload does: so {@code memory_free} is as it was then, at {@code memory_checked_at}. Not
     * {@code observes} ({@link #health}), each without {@code memory_free}, which says how much the models loaded for
     * other callers hold, and without its total, from which the budget is worked out: no {@code memory_total}, and a
     * {@code label} without the memory. What a device is stays.
     */
    static List<Map<String, Object>> deviceList(List<Devices.Device> devices, boolean observes) {
        return devices.stream().map(d -> {
            if (observes) return Json.obj("name", d.name(), "description", d.description(), "backend", d.backend(),
                    "type", d.type().name().toLowerCase(Locale.ROOT), "driver", driver(d),
                    "memory_total", d.totalBytes(), "memory_free", d.freeBytes(), "label", d.label());
            return Json.obj("name", d.name(), "description", d.description(), "backend", d.backend(),
                    "type", d.type().name().toLowerCase(Locale.ROOT), "driver", driver(d), "label", d.label(false));
        }).toList();
    }

    private static Object driver(Devices.Device d) {
        return d.driver().map(v -> (Object) Json.obj("name", v.name(), "info", v.info())).orElse(null);
    }

    /** What the log says of a model a bounded close left: its id and use, and whether it was loading or in use. */
    static String stuckWords(ModelPool.Entry e, Duration timeout) {
        String key = e.key();
        int colon = key.indexOf(':');
        String model = colon < 0 ? key
                : key.substring(colon + 1) + " (" + key.substring(0, colon).toLowerCase(Locale.ROOT) + ")";
        return StoppedWaiting.words(model, e.loading(), timeout);
    }

    // ---- routing ----

    private interface Route { void handle(HttpExchange ex) throws IOException; }

    /**
     * A route of the embedding app's own, on the server's listener ({@link Builder#route}): given every request to its
     * path, or under it, that the server's checks let in, whatever its method, and answers it.
     */
    @FunctionalInterface
    public interface AppRoute {
        /**
         * Answers the request: its status and body sent through {@code exchange}, and any method it doesn't take
         * answered (a 405 with {@code Allow}, say). Its body is the route's to read, and to bound. What it throws is
         * answered as the server's own routes' errors are: a 500, its message kept to the server's log.
         */
        void handle(HttpExchange exchange) throws IOException;
    }

    private Route route(String method, String path) {
        AppRoute app = appRoute(appRoutes, path);
        if (app != null) return app::handle;
        boolean get = method.equals("GET") || method.equals("HEAD"), post = method.equals("POST");
        // context_sizes: a load or pin takes a context size, and the estimate route answers; a server from before them
        // doesn't say it, and drops a size it is sent, so a client asks here first (fornax-api's takesContextSizes).
        // cpu_light: on a machine with no GPU, a CPU-light model (an embedding model or reranker of at most 1 GB) loads on
        // the CPU rather than being refused, as from 0.4.13 (#1436); true whatever this machine has, so a client joining
        // a server asks this rather than its version (#1465), and reads devices for whether there's a GPU
        // stop_when_idle: POST /v1/shutdown takes "when": "idle" (#1449); a server from before it ignores the body and
        // stops at once, so a client asks here first (fornax-api's SharedServer.stop with Stop.whenIdle). stopping,
        // only once a stop is asked for: how, its deadline, and what it waits for (shutdownRequest)
        // clients: the client registry's routes, GET and POST /v1/clients, and the Fornax4j-Client label (#1450); a
        // server from before them answers the route 404, as fornax-api's connect takes it
        // idle_minutes: how long a model stays loaded unused, null for never (fornax-api's idleTimeout)
        // devices: what models run on (deviceList), as last listed, and memory_checked_at: when that was
        // video: whether a clip can be made here, which takes ffmpeg as well as the route (POST /v1/videos)
        // detection: whether a detection can run here, which takes ONNX Runtime's library (POST /v1/detections)
        // budget: the model pool's, and where it came from (set, worked out from the machine, or the default)
        // plugins: each one's name, version and the URL of its own listener (null for none)
        // gpu: each device's GPU gate (GpuGate): what runs now, how often and how long batch and background work parked
        // for live work, and the last such call's yields
        // a caller the access policy doesn't let observe the server gets less of them (health)
        if (path.equals("/health")) return get ? this::health : null;
        if (path.equals("/v1/info"))
            return get ? ex -> json(ex, 200, info(version(), plugins.list(), installed, installedVersion())) : null;
        if (path.equals("/v1/models")) return get ? this::models : null;
        if (path.equals(CLIENTS_PATH)) return get ? this::listClients : post ? this::registerClient : null;
        if (path.startsWith("/v1/models/")) {
            String rest = path.substring("/v1/models/".length());
            if (rest.endsWith("/download") && rest.length() > "/download".length()) {
                String id = rest.substring(0, rest.length() - "/download".length());
                if (post) return ex -> download(ex, id);
                if (method.equals("DELETE")) return ex -> cancelDownload(ex, id);
            }
            if (rest.endsWith("/import") && rest.length() > "/import".length() && post)
                return ex -> importModel(ex, rest.substring(0, rest.length() - "/import".length()));
            if (rest.endsWith("/estimate") && rest.length() > "/estimate".length() && get) {
                String id = rest.substring(0, rest.length() - "/estimate".length());
                return ex -> estimate(ex, id);
            }
            LocalProvider.Action action = action(method, rest);
            if (action != null) return ex -> manage(ex, rest.substring(0, rest.lastIndexOf('/')), action);
            return get ? ex -> model(ex, rest) : null;
        }
        if (path.startsWith("/v1/videos/")) {
            String rest = path.substring("/v1/videos/".length());
            if (rest.endsWith("/content") && rest.indexOf('/') == rest.length() - "/content".length() && rest.length() > "/content".length())
                return get ? ex -> videoContent(ex, rest.substring(0, rest.indexOf('/'))) : null;
            if (!rest.isEmpty() && rest.indexOf('/') < 0) {
                if (get) return ex -> json(ex, 200, videos.get(rest).json());
                return method.equals("DELETE") ? ex -> deleteVideo(ex, rest) : null;
            }
        }
        return switch (path) {
            case "/v1/videos" -> get ? this::listVideos : post ? this::createVideo : null;
            case "/v1/chat/completions" -> post ? this::chat : null;
            case "/v1/embeddings" -> post ? this::embeddings : null;
            case "/v1/rerank" -> post ? this::rerank : null;
            case "/v1/decide" -> post ? this::decide : null;
            case "/v1/images/generations" -> post ? this::images : null;
            case "/v1/images/edits" -> post ? this::edits : null;
            case "/v1/audio/speech" -> post ? this::speech : null;
            case "/v1/audio/transcriptions" -> post ? this::transcriptions : null;
            case "/v1/audio/stems" -> post ? this::stems : null;
            case "/v1/audio/songs" -> post ? this::songs : null;
            case "/v1/detections" -> post ? this::detections : null;
            default -> throw new ApiError(404, "invalid_request_error", "no such endpoint: " + method + " " + path, null, "not_found");
        };
    }

    private void handle(HttpExchange ex) {
        long t0 = System.nanoTime();
        String method = ex.getRequestMethod(), path = ex.getRequestURI().getPath();
        int[] status = {0};
        String key = null;
        Base64Json.Cut cut = null;
        Access.Call call = null, refusedCall = null;   // with access rules: who it is for, and what it decided
        CallScope.Bound[] bound = {null};   // what binds its work: bound again to tell a failure that escaped it
        Priority asked = null;
        CallTally tally = new CallTally();   // its engine calls' class and GPU parks, for its line
        try {
            var h = ex.getRequestHeaders();
            // before the keys, the identifier, the access policy and the app's routes: none of them grants it
            if (path.equals(SHUTDOWN_PATH)) {
                status[0] = shutdownRequest(ex, method);
                if (status[0] == 202 || status[0] == 200) key = Discovery.KEY_NAME;
                return;
            }
            boolean preflight = method.equals("OPTIONS") && h.containsKey("Origin") && h.containsKey("Access-Control-Request-Method");
            // CORS headers first, so a page from an allowed origin can read why it was refused (a missing API key)
            guard.cors(h, ex.getResponseHeaders(), preflight);
            // with a plugin that identifies callers, it does in place of the keys, below; the Host and Origin first
            Guard.Verdict verdict = access.identifies() ? guard.checkUnkeyed(h, port()) : guard.check(h, port(), preflight);
            // the answer to a challenge goes on every response to the request, so it is set before anything can send
            // one: a refusal, a preflight, an error, a stream. Every reply goes out through sendResponseHeaders (send,
            // the 204 below, EventStream), which writes the headers set by then, and nothing removes one. An answered
            // reply is never stored: a cached copy would carry the answer to a nonce already used, as Desk's rule says
            if (verdict.answer() != null) {
                ex.getResponseHeaders().set(Attestation.ANSWER, verdict.answer());
                ex.getResponseHeaders().set("Cache-Control", "no-store");
            }
            if (verdict.refusal() != null) {
                // the caller's address alone: never the header, the token, any of it or its hash
                if (verdict.badKey()) log.accept("refused: invalid API key from " + remote(ex));
                if (access.gates()) refusedCall = access.call(verdict.key() != null ? Caller.of(verdict.key()) : null);
                status[0] = error(ex, verdict.refusal());
                return;
            }
            key = verdict.key();
            if (preflight) {
                ex.sendResponseHeaders(status[0] = 204, -1);
                return;
            }
            Route r = route(method, path);
            if (r == null) {
                ex.getResponseHeaders().set("Allow", allowed(path));
                status[0] = error(ex, new ApiError(405, "invalid_request_error", method + " isn't allowed on " + path, null, "method_not_allowed"));
                return;
            }
            // work, once a stop has been asked for, is refused; reads go on (#1449). Before who it is for is asked: no
            // policy can let work in that the server won't wait for
            String kind = workKind(method, path);
            if (kind != null && !underway.admit(ex, kind, modelInPath(path)))
                throw new ApiError(503, "server_error", "the server is stopping: it takes no new work", null,
                        SERVER_STOPPING);
            Priority classAsked = asked = requestedPriority(h);
            // who it is for: after the Host and Origin, before the body is read; bound where its work runs, for the gate
            if (access.active()) {
                try { call = access.call(access.identifies() ? access.identify(head(ex)) : Caller.of(key != null ? key : Access.OPEN)); }
                catch (ApiError e) {
                    refusedCall = access.call(null);   // refused, or failed, before its caller was known
                    throw e;
                }
            }
            // the app it names (#1450), read once, for a request let in: a registered id, marked seen, or nothing. Any
            // other value goes nowhere, the log included
            String client = clients.label(h.get(Clients.HEADER));
            if (call != null) call.client = client;
            IOException[] failed = {null};
            // who its work is for (CallScope): with API keys, its key's caller (Guard.Verdict.caller), with the access
            // rules' call, named after the key's name, as its context; else the rules' caller, the one a plugin
            // identifies; without either, none: every request is one caller. What an engine keeps for a caller (a
            // chat's kept prompt start, #1130) is kept for that one alone, so a name given a new key is a new caller
            bound[0] = verdict.caller() != null ? new CallScope.Bound(verdict.caller(), call)
                    : call != null ? call.bound() : null;
            CallScope.call(bound[0], () -> CallTally.call(tally, () -> {
                try {
                    if (classAsked == null) r.handle(ex);
                    else Priority.where(classAsked, () -> {
                        r.handle(ex);
                        return null;
                    });
                } catch (IOException e) { failed[0] = e; }
                return null;
            }));
            if (failed[0] != null) throw failed[0];
            status[0] = ex.getResponseCode();
        } catch (Base64Json.Cut e) {
            // a 200 cut off mid-body: no error can follow it, so the connection is closed unended (below)
            cut = e;
            status[0] = e.getCause() instanceof IOException ? 499 : 500;
            if (status[0] == 500) log.accept("error mid-reply in " + method + " " + path + ": " + e.getCause());
        } catch (ApiError e) {
            // a 500's body has its paths cut (ApiError.body): the log keeps them for whoever runs the server. Logged
            // before the reply goes out, so that a client that has its error finds the detail in the log already.
            if (e.status == 500) log.accept("error in " + method + " " + path + ": " + e.getMessage());
            status[0] = error(ex, access.toldTo(call, e));
        } catch (CancellationException e) {
            status[0] = 499;   // the client went away mid-stream: there is no one to tell
        } catch (RuntimeException | IOException | Error e) {
            if (!(e instanceof IOException)) log.accept("error in " + method + " " + path + ": " + e);   // before the reply, as above
            // told as its call, which hasn't ended yet: a 409 names only the models its caller may know of
            // (Access#knowing), as it does when its route tells it, and leaves out the totals for one that may not
            // observe the server (Access#toldTo)
            status[0] = error(ex, access.toldTo(call, CallScope.call(bound[0], () -> ApiError.server(e))));
        } finally {
            release(ex);
            underway.end(ex);   // a stop waiting for idle may go on now
            // ended first, recorded or not: work it left running (a client that went) decides no more on it
            if (call != null) call.end();
            // a request that decided on no model and wasn't refused (/health, a model listing of none) isn't a record;
            // one answered in full is completed, though it left out a model refused (a listing)
            if (call != null && (call.refused || !call.actions.isEmpty()))
                access.record(call, status[0] == 499 ? Event.Outcome.CANCELLED
                        : status[0] > 0 && status[0] < 400 && !call.failedMidReply && !call.undecided()
                        ? Event.Outcome.COMPLETED
                        : call.refused ? Event.Outcome.REFUSED : Event.Outcome.FAILED, status[0]);
            else if (refusedCall != null) access.record(refusedCall, status[0] == 401 || status[0] == 403
                    ? Event.Outcome.REFUSED : Event.Outcome.FAILED, status[0]);
            if (cut == null) ex.close();   // its close would end a cut reply's chunks as if it were whole
            log.accept(String.format(Locale.ROOT, "%s %s %d %.2fs", method, path, status[0], (System.nanoTime() - t0) / 1e9)
                    + gpuWords(tally, asked) + (key != null ? " key=" + key : ""));
        }
        if (cut != null) throw cut;   // out of the handler: the JDK's server closes the connection
    }

    // ---- /v1/clients ----

    /** The client registry's route (#1450). */
    static final String CLIENTS_PATH = "/v1/clients";

    /** The most of a registration's body read: an id, a name, a range and a version take a few hundred bytes. */
    static final int MAX_CLIENT_BODY = 64 << 10;

    /**
     * {@code POST /v1/clients} (F4J-001 Rule 5.1, #1450): registers an app ({@code id}, {@code name}, {@code versions},
     * optional {@code appVersion}), or updates its own entry, keeping when it first registered; a 200 with the entry as
     * {@link #listClients} lists it. A 400 for a body that isn't a JSON object of at most {@link #MAX_CLIENT_BODY}
     * bytes, or a field that fails its check ({@link ClientRegistry#register}); a 409 for a new app past
     * {@value ClientRegistry#MAX_CLIENTS}. Behind the same checks as every route: any caller the keys and the access
     * policy let in may register.
     */
    private void registerClient(HttpExchange ex) throws IOException {
        byte[] bytes = ex.getRequestBody().readNBytes(MAX_CLIENT_BODY + 1);
        if (bytes.length > MAX_CLIENT_BODY)
            throw ApiError.badRequest("a registration's body is at most " + MAX_CLIENT_BODY + " bytes", null);
        json(ex, 200, clients.register(Json.object(new String(bytes, StandardCharsets.UTF_8))));
    }

    /**
     * {@code GET /v1/clients} (#1450): {@code {"clients": [...]}}, each app registered with its {@code id},
     * {@code name}, {@code versions}, {@code appVersion} (null for none), {@code registered}, {@code lastSeen} and
     * {@code connected}, seen in the last 5 minutes by this server's clock. No work, no usage. Where an access policy
     * doesn't let the caller observe the server ({@link Access#observes}), the list is empty: the apps on it are other
     * callers' too.
     */
    private void listClients(HttpExchange ex) throws IOException {
        json(ex, 200, Json.obj("clients", access.observes() ? clients.list() : List.of()));
    }

    /** The route that stops the server ({@link #shutdownRequest}). */
    static final String SHUTDOWN_PATH = "/v1/shutdown";

    /**
     * {@code POST /v1/shutdown} (#1383): stops the server for whoever holds the discovery token this server wrote to its
     * owner-only {@code server.json}, and for no one else. Answered here, ahead of the keys, the identifier plugin, the
     * access policy and the app's routes, so that none of them can grant it: an API key or a keys file's key, which
     * may be another caller's or another machine's, is refused (403), as is any token on a server without keys, which
     * lets every other request in, and every request to a server that writes no discovery file, which has no token.
     * The token is compared in constant time ({@link KeySet#match}). The Host is checked as for every request, and
     * a request with an {@code Origin} (a web page's, an allowed one's too) is refused. Its challenge is answered, so
     * the caller can tell this server's refusal from another program's. Accepted, it answers 202, then closes the
     * server as {@code fornax server}'s shutdown hook does ({@link #close(Duration)} with
     * {@link Builder#shutdownTimeout}; {@link #close()} without one), on a thread of its own, which logs a failure of the
     * close: the discovery file deleted, the models unloaded. {@link #await} then returns, which is how {@code fornax server} ends, exiting 0;
     * an app that embeds the server finds it closed.
     *
     * <p>Its body (#1449), optional, says when: {@code {"when": "now"}}, as with none, or
     * {@code {"when": "idle", "deadline": "2027-01-02T03:00:00Z"}} (the deadline optional, ISO-8601 with its offset,
     * and after now), which takes no new work from then on ({@code 503 server_stopping}; reads go on) and closes the
     * server once its work under way has ended ({@link #waitingFor}), or at the deadline, as {@code now} does. It
     * answers 202 with what it waits for. A second {@code POST}, {@code now}, hurries it; another {@code idle} keeps
     * the earlier deadline. {@code DELETE}, with the same token and checks, cancels the wait: 200, and the server takes
     * work again; a 409 once the close has begun. A body that isn't one of these is a 400, and stops nothing.
     *
     * @return the status answered
     */
    private int shutdownRequest(HttpExchange ex, String method) throws IOException {
        var h = ex.getRequestHeaders();
        Guard.Verdict where = guard.checkUnkeyed(h, port());   // the Host and Origin checks, and the challenge's answer
        if (where.answer() != null) {
            ex.getResponseHeaders().set(Attestation.ANSWER, where.answer());
            ex.getResponseHeaders().set("Cache-Control", "no-store");
        }
        if (where.refusal() != null) return error(ex, where.refusal());
        if (h.containsKey("Origin"))
            return error(ex, new ApiError(403, "permission_error", "a web page can't stop this server", null,
                    "forbidden"));
        boolean delete = method.equals("DELETE");
        if (!method.equals("POST") && !delete) {
            ex.getResponseHeaders().set("Allow", "POST, DELETE");
            return error(ex, new ApiError(405, "invalid_request_error", method + " isn't allowed on " + SHUTDOWN_PATH,
                    null, "method_not_allowed"));
        }
        if (shutdownKey == null)
            return error(ex, new ApiError(403, "permission_error", "this server wrote no discovery file, so it can't "
                    + "be stopped over HTTP: stop it where it runs", null, "forbidden"));
        String auth = h.getFirst("Authorization");
        String token = auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7) ? auth.substring(7).strip() : "";
        String name = shutdownKey.match(token);   // constant time; the empty token matches nothing
        if (name == null && token.isEmpty())
            return error(ex, new ApiError(401, "invalid_request_error", "stopping the server takes the token in its "
                    + "server.json (Authorization: Bearer <token>)", null, "invalid_api_key"));
        if (name == null) {
            log.accept("refused: a stop without the discovery token from " + remote(ex));
            return error(ex, new ApiError(403, "permission_error", "only the token in this server's server.json "
                    + "stops it", null, "forbidden"));
        }
        if (delete) return cancelStop(ex);
        Instant deadline;
        boolean idle;
        try {
            Map<String, Object> asked = stopAsked(ex);
            idle = IDLE.equals(asked.get("when"));
            deadline = (Instant) asked.get("deadline");
        } catch (ApiError e) { return error(ex, e); }
        if (idle) return stopWhenIdle(ex, deadline);
        Underway.Stopping before = underway.now();
        // on a thread of its own, once this reply is on its way, or has failed (a client gone): no work is taken from
        // now on, so the close goes ahead whatever. It waits a moment for requests in flight, this one among them
        try { json(ex, 202, Json.obj("status", "stopping")); }
        finally { if (before == null) stopThread(this::stopAsAsked).start(); }
        if (before != null) {   // the wait's own thread closes it; a close begun goes on
            if (before.idle()) log.accept("stopping now, no longer waiting for idle, as asked with the discovery token "
                    + "(POST " + SHUTDOWN_PATH + ")");
            return 202;
        }
        log.accept("stopping, as asked with the discovery token (POST " + SHUTDOWN_PATH + ")");
        return 202;
    }

    /** The code of the 503 for work asked of a server that is stopping ({@link #shutdownRequest}). */
    static final String SERVER_STOPPING = "server_stopping";

    private static final String IDLE = Underway.IDLE, NOW = Underway.NOW;

    /** The most of a stop request's body read: it has two short fields. */
    static final int MAX_STOP_BODY = 4096;

    /** How often a stop waiting for idle looks again, besides when a request ends. */
    private static final long IDLE_POLL_MILLIS = 100;

    /**
     * A stop request's body, checked: {@code when} ({@code now} or {@code idle}, {@code now} where the body or the
     * field is left out) and {@code deadline} (an {@link Instant} after now, for {@code idle} alone, or null). A 400
     * for anything else: a body that isn't a JSON object, or longer than {@link #MAX_STOP_BODY}, another field (a
     * client newer than this server, whose field this server would drop), another {@code when}, a deadline that isn't
     * an ISO-8601 time with its offset, or is past.
     */
    private Map<String, Object> stopAsked(HttpExchange ex) throws IOException {
        byte[] bytes = ex.getRequestBody().readNBytes(MAX_STOP_BODY + 1);
        if (bytes.length > MAX_STOP_BODY)
            throw ApiError.badRequest("a stop request's body is at most " + MAX_STOP_BODY + " bytes", null);
        String text = new String(bytes, StandardCharsets.UTF_8);
        Map<String, Object> out = new HashMap<>();
        out.put("when", NOW);
        if (text.isBlank()) return out;
        Map<String, Object> body = Json.object(text);
        for (String k : body.keySet())
            if (!k.equals("when") && !k.equals("deadline"))
                throw ApiError.badRequest("a stop request takes when and deadline, not " + k, k);
        Object when = body.getOrDefault("when", NOW);
        if (!NOW.equals(when) && !IDLE.equals(when))
            throw ApiError.badRequest("when must be \"now\" or \"idle\"", "when");
        out.put("when", when);
        if (body.containsKey("deadline")) {
            if (!IDLE.equals(when))
                throw ApiError.badRequest("a deadline is for \"when\": \"idle\" alone", "deadline");
            if (!(body.get("deadline") instanceof String d))
                throw ApiError.badRequest("deadline must be an ISO-8601 time, such as 2027-01-02T03:00:00Z",
                        "deadline");
            Instant t;
            try { t = java.time.OffsetDateTime.parse(d).toInstant(); }
            catch (java.time.format.DateTimeParseException e) {
                throw ApiError.badRequest("deadline must be an ISO-8601 time with its offset, such as "
                        + "2027-01-02T03:00:00Z, not " + d, "deadline");
            }
            if (!t.isAfter(clock.instant()))
                throw ApiError.badRequest("deadline " + d + " has passed", "deadline");
            out.put("deadline", t);
        }
        return out;
    }

    /**
     * {@code "when": "idle"}: from now on no work is taken, and once nothing is under way, or at the deadline, the
     * server closes as {@code now} closes it, on a thread of its own that waits for that. Answered 202 with what it
     * waits for.
     */
    private int stopWhenIdle(HttpExchange ex, Instant deadline) throws IOException {
        Underway.Idle asked = underway.idle(deadline);
        Underway.Stopping now = asked.stopping();
        if (!now.idle()) {   // the close has begun
            json(ex, 202, Json.obj("status", "stopping"));
            return 202;
        }
        List<Map<String, Object>> waiting;
        // one wait: a second POST only sets its deadline. Started once the reply is on its way, or has failed (a client
        // gone): no work is taken from now on, so the wait must go on whatever
        try {
            waiting = waitingJson();
            json(ex, 202, Json.obj("status", "stopping", "when", IDLE, "deadline", instant(now.deadline()),
                    "waiting_for", waiting));
        } finally { if (asked.began()) stopThread(this::stopOnceIdle).start(); }
        log.accept("stopping once idle" + (now.deadline() == null ? "" : ", or at " + now.deadline()) + ", as asked "
                + "with the discovery token (POST " + SHUTDOWN_PATH + "): " + waiting.size() + " under way");
        return 202;
    }

    /** {@code DELETE /v1/shutdown}: cancels a stop waiting for idle (200), or says the close has begun (409). */
    private int cancelStop(HttpExchange ex) throws IOException {
        Underway.Cancel c = underway.cancel();
        if (c == Underway.Cancel.TOO_LATE)
            return error(ex, new ApiError(409, "invalid_request_error", "the server is already stopping, and can't be "
                    + "kept", null, SERVER_STOPPING));
        if (c == Underway.Cancel.CANCELLED)
            log.accept("the stop when idle was cancelled, as asked with the discovery token (DELETE " + SHUTDOWN_PATH
                    + "): taking work again");
        json(ex, 200, Json.obj("status", "ok"));
        return 200;
    }

    /**
     * A thread for a close a stop request starts: not a daemon, so an app that embeds the server doesn't exit
     * halfway through the close.
     */
    private static Thread stopThread(Runnable r) {
        Thread t = new Thread(r, "fornax-server-shutdown-request");
        t.setDaemon(false);
        return t;
    }

    /**
     * The close a stop request asked for, logging a failure: it has ended all the same, and {@link #await} returns. An
     * interrupt of this thread (nothing here does, but an app that embeds the server can) is held off it and kept for
     * after: it would cut the close's waits short, and the discovery file's release with them.
     */
    private void stopAsAsked() {
        boolean interrupted = Thread.interrupted();
        try { stop(shutdownTimeout); }
        catch (RuntimeException | Error e) {
            log.accept("error stopping, as asked (POST " + SHUTDOWN_PATH + "): " + e);
        } finally { if (interrupted) Thread.currentThread().interrupt(); }
    }

    /**
     * A stop's wait for idle: until nothing is under way, the deadline passes, or it is hurried ({@code now}), then the
     * close; until it is cancelled, then nothing. A look that throws closes it at once.
     */
    private void stopOnceIdle() {
        try {
            while (true) {
                Underway.Stopping st = underway.stopping();
                if (st == null) return;   // cancelled
                if (!st.idle()) break;    // hurried, or closed meanwhile (the close is then a no-op)
                if (st.deadline() != null && !clock.instant().isBefore(st.deadline())) {
                    if (!underway.begin()) return;
                    log.accept("the stop's deadline, " + st.deadline() + ", has passed with " + waitingFor().size()
                            + " still under way: stopping now");
                    break;
                }
                if (waitingFor().isEmpty()) {
                    if (!underway.begin()) return;
                    log.accept("idle: stopping, as asked (POST " + SHUTDOWN_PATH + ")");
                    break;
                }
                underway.await(IDLE_POLL_MILLIS);
            }
        } catch (InterruptedException | RuntimeException | Error e) {
            // a look, or its log, that failed, or this thread interrupted (nothing here does, but an app that embeds the
            // server can): the server takes no work, and a now leaves the close to this thread, so it closes now rather
            // than leave the server refusing work with no one to close it; unless cancelled. The interrupt is kept for
            // after the close, whose waits it would cut short
            try {
                if (!underway.begin()) return;
                try { log.accept("error waiting for idle (POST " + SHUTDOWN_PATH + "): " + e + ": stopping now"); }
                finally { stopAsAsked(); }
            } finally { if (e instanceof InterruptedException) Thread.currentThread().interrupt(); }
            return;
        }
        stopAsAsked();
    }

    /**
     * The work under way, for a stop waiting for idle: the server's requests of work ({@link #workKind}), the clips
     * queued or being made, and the engines' own work ({@link Engines#underway}: a load, a plugin's call, a download),
     * but for the models a request or a clip already names, whose loads and calls those are.
     */
    List<Underway.Work> waitingFor() {
        List<Underway.Work> requests = underway.requests();
        List<Underway.Work> others = new ArrayList<>(videos.underway());
        Set<String> named = new HashSet<>();
        for (Underway.Work w : requests) if (w.model() != null) named.add(canonical(w.model()));
        for (Underway.Work w : others) named.add(canonical(w.model()));
        List<Engines.Underway> engineWork;
        try { engineWork = engines.underway(); }
        catch (RuntimeException e) { engineWork = List.of(); }   // engines closing: their close waits for their work
        for (Engines.Underway u : engineWork)
            if (!named.contains(canonical(u.model()))) others.add(new Underway.Work(u.kind(), u.model(), null));
        return underway.all(requests, others);   // the requests as first looked at, before the others (Underway#all)
    }

    private List<Map<String, Object>> waitingJson() {
        return waitingFor().stream().map(Underway.Work::json).toList();
    }

    /** The model's id, as the engines give it, or the name where they can't say. */
    private String canonical(String model) {
        try { return engines.canonical(model); }
        catch (RuntimeException e) { return model; }
    }

    private static String instant(Instant t) { return t == null ? null : t.toString(); }

    /**
     * What {@code waiting_for} calls the work a request starts ({@code POST} to a route that runs a model, loads or
     * pins one, downloads or imports one, or makes a clip), which a server stopping refuses; null for the rest: reads,
     * and what ends work (an unload, an unpin, a download's cancel, a clip's delete), which it goes on taking.
     */
    static String workKind(String method, String path) {
        if (!method.equals("POST")) return null;
        if (path.startsWith("/v1/models/")) {
            if (path.endsWith("/load") || path.endsWith("/pin")) return "load";
            if (path.endsWith("/download")) return "download";
            return path.endsWith("/import") ? "import" : null;
        }
        return switch (path) {
            case "/v1/chat/completions" -> "chat";
            case "/v1/embeddings" -> "embed";
            case "/v1/rerank" -> "rerank";
            case "/v1/decide" -> "decide";
            case "/v1/images/generations" -> "image";
            case "/v1/images/edits" -> "image_edit";
            case "/v1/audio/speech" -> "speech";
            case "/v1/audio/transcriptions" -> "transcription";
            case "/v1/audio/stems" -> "stems";
            case "/v1/audio/songs" -> "song";
            case "/v1/detections" -> "detection";
            case "/v1/videos" -> "video";
            default -> null;
        };
    }

    /** The model a model route names ({@code /v1/models/{id}/load}), else null: a body names the rest's. */
    static String modelInPath(String path) {
        if (!path.startsWith("/v1/models/")) return null;
        String rest = path.substring("/v1/models/".length());
        int slash = rest.lastIndexOf('/');
        return slash > 0 ? rest.substring(0, slash) : null;
    }

    /** The request's head, for an identifier: its method, path, headers and client address, and nothing of its body. */
    private static RequestHead head(HttpExchange ex) {
        return new RequestHead(ex.getRequestMethod(), ex.getRequestURI().getPath(), ex.getRequestHeaders(), ex.getRemoteAddress());
    }

    /**
     * A request line's GPU part, each with a space before it: the class its engine calls ran at (the lowest, if they
     * differ: their kind's, lowered to the one asked for), or with none the class asked for, if any; then
     * {@code parked 318.0s/12}, the time its calls spent parked at the GPU gate and over how many parks, if they ever
     * parked; then {@code starved 4}, the steps they ran starved, if any. Empty for a request that asked for no class
     * and made no engine call. A part left out is a zero: the line of a call that never waited stays as short as it was.
     */
    static String gpuWords(CallTally tally, Priority asked) {
        Priority ran = tally.priority() != null ? tally.priority() : asked;
        StringBuilder b = new StringBuilder();
        if (ran != null) b.append(' ').append(ran.wire());
        return b.append(parkWords(tally)).toString();
    }

    /**
     * {@code parked 318.0s/12} and {@code starved 4} of {@link #gpuWords}, each with a space before it and left out
     * where it is zero: a chat's own line ({@link ChatLog}) ends with them too.
     */
    static String parkWords(CallTally tally) {
        StringBuilder b = new StringBuilder();
        if (tally.parks() > 0)
            b.append(String.format(Locale.ROOT, " parked %.1fs/%d", tally.parked().toNanos() / 1e9, tally.parks()));
        if (tally.starvedSteps() > 0) b.append(" starved ").append(tally.starvedSteps());
        return b.toString();
    }

    /**
     * The class the request asked for in its {@value Priority#HEADER} header ({@code live}, {@code interactive},
     * {@code batch} or {@code background}, in any case), null for none; any other value is a 400 naming the header. The
     * route runs at it ({@link Priority#where}), so each engine call it makes runs at its own kind's class, lowered to
     * this one where this one is lower ({@link Priority#forCall}), never raised: one header can go on every request a
     * client makes, and only lowers what it may. The one place a request's class is decided, so a key's own class,
     * when keys carry one, lowers it here too. Sent more than once, or as a list ({@code live, background}), it is the
     * lowest of them, not the first: a proxy that adds the header to lower a client's requests adds it after the
     * client's own, which mustn't undo it.
     */
    static Priority requestedPriority(com.sun.net.httpserver.Headers h) {
        List<String> sent = h.get(Priority.HEADER);
        if (sent == null || sent.isEmpty()) return null;
        Priority asked = null;
        for (String line : sent)
            for (String v : line.split(",", -1)) {
                Priority p = Priority.fromWire(v).orElseThrow(() -> ApiError.badRequest(Priority.HEADER + " is "
                        + v.strip() + ": it takes live, interactive, batch or background", Priority.HEADER));
                asked = asked == null ? p : Priority.lower(asked, p);
            }
        return asked;
    }

    /** The app's route for {@code path}: the one whose path it is, or is under ({@code /api/voice/keys/k1} under {@code /api/voice/keys}); null for none. */
    static AppRoute appRoute(Map<String, AppRoute> routes, String path) {
        if (routes.isEmpty() || path == null || !path.startsWith("/")) return null;   // OPTIONS's *, say: no route's
        for (String p = path; !p.isEmpty(); p = p.substring(0, p.lastIndexOf('/'))) {
            AppRoute r = routes.get(p);
            if (r != null) return r;
        }
        return null;
    }

    /**
     * The methods a path takes, for a 405's {@code Allow}: a model's {@code /load} and {@code /unload} take POST, its
     * {@code /pin} and {@code /download} POST and DELETE, beside the GET every path under {@code /v1/models} takes;
     * {@code /v1/videos} GET and POST, a video GET and DELETE, and its {@code /content} GET.
     */
    static String allowed(String path) {
        if (path.startsWith("/v1/models/") && path.lastIndexOf('/') > "/v1/models/".length() - 1) {
            if (path.endsWith("/load") || path.endsWith("/unload") || path.endsWith("/import")) return "GET, HEAD, POST";
            if (path.endsWith("/pin") || path.endsWith("/download")) return "GET, HEAD, POST, DELETE";
        }
        if (path.equals("/v1/videos") || path.equals(CLIENTS_PATH)) return "GET, HEAD, POST";
        if (path.startsWith("/v1/videos/")) return path.endsWith("/content") ? "GET, HEAD" : "GET, HEAD, DELETE";
        return path.equals("/health") || path.equals("/v1/info") || path.startsWith("/v1/models") ? "GET, HEAD" : "POST";
    }

    /** The caller's IP address, without its port. */
    private static String remote(HttpExchange ex) {
        InetSocketAddress a = ex.getRemoteAddress();
        return a == null ? "?" : a.getAddress() != null ? a.getAddress().getHostAddress() : a.getHostString();
    }

    // ---- /v1/chat/completions ----

    /**
     * A chat completion, logged in a line of its own as it ends ({@link ChatLog}): its model, class, how it ended and
     * where its time went, never its content, caller or key.
     */
    private void chat(HttpExchange ex) throws IOException {
        ChatLog line = new ChatLog();
        try { chat(ex, line); }
        catch (Throwable e) {
            line.failed(e);
            throw e;
        } finally { log.accept(line.line(CallTally.current())); }
    }

    private void chat(HttpExchange ex, ChatLog line) throws IOException {
        ChatRequest req = ChatRequest.of(Json.object(body(ex)), engines.defaultModel(Capability.CHAT));
        line.model(req.model());
        underway.model(ex, req.model());
        String id = "chatcmpl-" + HexFormat.of().formatHex(randomBytes(12));
        long created = System.currentTimeMillis() / 1000;
        if (req.stream()) { stream(ex, req, id, created, line); return; }

        Stopper stopper = new Stopper();
        Stops stops = new Stops(req.stops(), piece -> {});
        String res;
        generating.add(stopper);
        // a client that closes the connection while it waits stops the work, as a streamed one's does (#1098)
        try (ClientWatch watch = ClientWatch.start(ex, stopper::stop)) {
            res = engines.chat(req.model(), req.engineJson(), req.images(), req.tools(),
                    req.stops().isEmpty() ? null : piece -> {   // the reply has the logprobs whole: their pieces aren't content
                        if (req.logprobs() && JsonChat.mark(piece) != 0) return;   // only logprobs mark pieces here
                        if (stops.accept(req.logprobs() ? JsonChat.unmarked(piece) : piece)) stopper.stop();
                    }, stopper,
                    LoadListener.NONE);
            if (watch.gone()) throw new CancellationException("the client has gone");
        } finally { generating.remove(stopper); }
        Map<String, Object> r = Json.map(org.fornax4j.Json.parse(res));
        line.replied(r);
        Map<String, Object> message = Json.map(r.get("message"));
        uniqueToolCallIds(message);
        Object finish = r.get("finish_reason");
        if (stops.stopped()) {
            message.put("content", stops.text());
            finish = "stop";
        }
        Object logprobs = req.logprobs()
                ? Logprobs.of(ContentTokens.within(r.get("logprobs"), message.get("content"))) : null;
        Map<String, Object> reply = Json.obj("id", id, "object", "chat.completion", "created", created, "model", req.model(),
                "choices", List.of(Json.obj("index", 0, "message", message, "logprobs", logprobs, "finish_reason", finish)),
                "usage", usage(r.get("usage")));
        Map<String, Object> timings = line.timings();
        if (timings != null) reply.put("timings", timings);   // as llama-server's
        json(ex, 200, reply);
    }

    /**
     * {@code stream: true}: the content, the reasoning ({@code reasoning_content}) and the tool calls as they are
     * generated, then the finish reason, then [DONE]. The engine marks a piece of reasoning
     * ({@link JsonChat#REASONING_MARK}) and of a tool call ({@link JsonChat#TOOL_CALL_MARK}); one that doesn't stream
     * them (jitllm) gives them whole, sent after the content. A tool call goes as OpenAI streams one: its index, id,
     * type and name first, then its {@code arguments} in pieces, each call's pieces before the next call's ({@link
     * StreamedCalls}). With {@code logprobs: true} each piece of content has its tokens' ({@link Logprobs}), which the
     * engine gives just before it ({@link JsonChat#LOGPROBS_MARK}).
     *
     * <p>A request that loads its model says so first, in comments, which OpenAI's clients skip:
     * {@code : fornax loading} as the load begins and {@code : fornax loaded 3.214} (its seconds) once it is done,
     * before any data ({@link ChatAssembly#LOADING_COMMENT}); just before the first, {@code : fornax load-report {...}},
     * what the load unloaded to make room and about how long it will take ({@link LoadReports}). fornax-api's client gives them to its caller as the load's deltas, as
     * in-process, for an application to say why nothing comes yet and to time the generation apart from the load. The
     * status goes out with the first comment, so a load that starts and then fails is an error event, as one after the
     * first keep-alive was already; a model the server won't load is still refused with a status.
     */
    private void stream(HttpExchange ex, ChatRequest req, String id, long created, ChatLog line) {
        engines.checkChat(req.model(), req.images(), req.tools());   // a name it won't serve is still an error status, not a stream
        Stopper stopper = new Stopper();
        generating.add(stopper);
        Sse sse = new Sse(ex, stopper::stop);
        boolean[] roleSent = {false};
        java.util.function.BiConsumer<Map<String, Object>, Object> send = (d, logprobs) -> {
            if (!roleSent[0]) {
                roleSent[0] = true;
                sse.data(chunk(id, created, req.model(), Json.obj("role", "assistant", "content", ""), null, null));
            }
            sse.data(chunk(id, created, req.model(), d, logprobs, null));
        };
        Consumer<Map<String, Object>> delta = d -> send.accept(d, null);
        try {
            ContentTokens logprobs = req.logprobs() ? new ContentTokens() : null;
            Stops stops = new Stops(req.stops(), piece -> send.accept(Json.obj("content", piece),
                    logprobs == null ? null : Logprobs.of(logprobs.sent(piece))));
            boolean[] reasoned = {false};
            StreamedCalls calls = new StreamedCalls(delta);
            String res = engines.chat(req.model(), req.engineJson(), req.images(), req.tools(), piece -> {
                char mark = JsonChat.mark(piece);
                String text = JsonChat.unmarked(piece);
                if (mark == JsonChat.REASONING_MARK) {
                    reasoned[0] = true;
                    delta.accept(Json.obj("reasoning_content", text));
                } else if (mark == JsonChat.TOOL_CALL_MARK) {
                    calls.piece(text);
                } else if (mark == JsonChat.LOGPROBS_MARK) {
                    if (logprobs != null) logprobs.add(text);
                } else if (stops.accept(text)) stopper.stop();
            }, stopper, LoadListener.reporting(report -> {
                if (report != null) sse.comment(LoadReports.comment(report));   // read with the load's comment, after
                sse.comment(ChatAssembly.LOADING_COMMENT);
            }, took -> {
                sse.comment(ChatAssembly.loadedComment(took));
                // gone while it loaded: a serial model's cancel() stops only a generation under way, so don't start one
                if (stopper.requested()) throw new CancellationException("the client has gone");
            }));
            stops.finish();
            if (stopper.requested() && !stops.stopped()) throw new CancellationException("the client has gone");
            Map<String, Object> r = Json.map(org.fornax4j.Json.parse(res));
            line.replied(r);
            Map<String, Object> message = Json.map(r.get("message"));
            uniqueToolCallIds(message);
            if (!reasoned[0] && message.get("reasoning_content") instanceof String s && !s.isEmpty())
                delta.accept(Json.obj("reasoning_content", s));
            calls.rest(Json.list(message.get("tool_calls")));
            if (!roleSent[0]) delta.accept(Json.obj("content", ""));
            // llama-server's timings on the last chunk: the usage's, if it is asked for, else the finish reason's
            Map<String, Object> timings = line.timings();
            Map<String, Object> last = chunk(id, created, req.model(), Json.obj(), null, stops.stopped() ? "stop" : r.get("finish_reason"));
            if (req.includeUsage()) {
                sse.data(last);
                last = Json.obj("id", id, "object", "chat.completion.chunk", "created", created, "model", req.model(),
                        "choices", List.of(), "usage", usage(r.get("usage")));
            }
            if (timings != null) last.put("timings", timings);
            sse.data(last);
            release(ex);   // held while it was generated (req holds the body still); free before the client has its end
            sse.done();
        } catch (ApiError | CancellationException e) {
            line.failed(e);
            if (!sse.abandon()) streamError(sse, e);
            else throw e;
        } catch (RuntimeException e) {
            line.failed(e);
            if (!sse.abandon()) streamError(sse, e);
            else throw e;
        } finally {
            generating.remove(stopper);
            release(ex);
            sse.close();
        }
    }

    /** A failure after the stream has started: an error event (if the client is still there), as OpenAI sends one. */
    private void streamError(Sse sse, RuntimeException e) {
        if (e instanceof CancellationException) throw e;
        Access.Call call = Access.current();
        if (call != null) call.failedMidReply = true;   // its 200 is gone already: recorded as failed, not completed
        // a SpeechSink's error event may run with no call bound (call null): toldTo then fails closed
        // (Access#observes), so an insufficient_memory there is the reduced one, even for a caller allowed observe
        ApiError a = access.toldTo(call, e instanceof ApiError x ? x : ApiError.server(e));
        try { sse.data(a.body()); } catch (CancellationException gone) { /* nobody to tell */ }
        log.accept("error mid-stream: " + e);
    }

    /**
     * Each tool call with an id of its own ({@link Requests#toolCallId}, which says why), as fornax-api's in-process
     * chat gives them too.
     */
    static void uniqueToolCallIds(Map<String, Object> message) {
        List<Object> calls = message == null ? null : Json.list(message.get("tool_calls"));
        if (calls == null) return;
        for (Object c : calls) {
            Map<String, Object> call = Json.map(c);
            if (call != null) call.put("id", Requests.toolCallId(call.get("id") instanceof String id ? id : null));
        }
    }

    private static Map<String, Object> chunk(String id, long created, String model, Map<String, Object> delta,
                                             Object logprobs, Object finish) {
        return Json.obj("id", id, "object", "chat.completion.chunk", "created", created, "model", model,
                "choices", List.of(Json.obj("index", 0, "delta", delta, "logprobs", logprobs, "finish_reason", finish)));
    }

    /**
     * OpenAI's usage from the engine's, for a chat reply and a streamed one's {@code include_usage} chunk alike: the
     * prompt and completion tokens, and {@code prompt_tokens_details.cached_tokens}, the prompt's tokens kept from the
     * model's last chat, when the engine counts them (llama's chats do). An engine that doesn't count them gives none,
     * and the reply has no {@code prompt_tokens_details} then rather than a 0 that would say nothing was reused.
     */
    private static Map<String, Object> usage(Object u) {
        long p = org.fornax4j.Json.get(u, "prompt_tokens") instanceof Number n ? n.longValue() : 0;
        long c = org.fornax4j.Json.get(u, "completion_tokens") instanceof Number n ? n.longValue() : 0;
        Map<String, Object> usage = Json.obj("prompt_tokens", p, "completion_tokens", c, "total_tokens", p + c);
        if (org.fornax4j.Json.get(u, "prompt_tokens_details", "cached_tokens") instanceof Number cached)
            usage.put("prompt_tokens_details", Json.obj("cached_tokens", cached.longValue()));
        return usage;
    }

    // ---- /v1/info ----

    /** {@code GET /v1/info}'s {@code installed} for a server that can't say how it was installed. */
    static final String UNKNOWN_INSTALL = "unknown";

    /**
     * This server's version, as its jar's manifest says it ({@code Implementation-Version}), else {@code dev}, a build
     * from source run without a jar: what {@code server.json} and {@code GET /v1/info} both say, so a client that read
     * the one finds the other agrees.
     */
    static String version() {
        String v = FornaxServer.class.getPackage().getImplementationVersion();
        return v == null ? "dev" : v;
    }

    /**
     * {@code GET /v1/info}: what a client that found this server ({@code ServerDiscovery}) needs to decide whether to
     * use it (#1187). The discovery file says a version too, but anyone who can write the file can write that; this is
     * the server's own answer, over the connection the client attested. So it says:
     * <ul>
     *   <li>{@code version}, as {@link #version()} gives it;</li>
     *   <li>{@code line}, its {@link CompatibilityLine}, by the rule clients check theirs with; null for a version that
     *       rule can't read ({@code dev}), as a line guessed for it would claim a compatibility nothing checked;</li>
     *   <li>{@code plugins}, each one's {@code name} and {@code version} (null where its jar doesn't say one), as
     *       {@code /health} lists them, without the URL of its listener, which a version check has no use for;</li>
     *   <li>{@code installed}, how it was installed, as {@link Builder#installed} says: {@code install.sh} for a
     *       server run by the launcher the install record names (#1189), else {@code unknown}, rather than a guess
     *       from where its jar is, which a client would then trust. Said as {@code unknown}, not left out, so a client
     *       has one case for a server that can't say. Installers to come (#1060) will add other values, so the guide
     *       tells clients to read a value they don't know as {@code unknown}.</li>
     *   <li>{@code installed_version}, the version a fresh start would run now, as {@link Builder#installedVersion}
     *       answers it at each request (#1451): {@code fornax server}'s is the version the install record gives
     *       for the launcher {@code SharedServer.installed} finds. So it changes when the install is updated while this
     *       server runs on, and a client that sees it differ from {@code version}, and in its own range, can offer
     *       a restart (F4J-001 Rule 4.4). It knows no client's range or {@code olderInstall}, so a client on
     *       fornax-api compares with its own {@code SharedServer.installed} instead. Null when nothing records one,
     *       what is recorded isn't a version, or it couldn't be read.</li>
     * </ul>
     * Behind the same checks as every route (its keys, the discovery file's token). Nothing in it is secret: no key or
     * token, and no path, which would name the user's home folder.
     */
    static Map<String, Object> info(String version, List<Map<String, Object>> plugins, String installed,
                                    String installedVersion) {
        return Json.obj("version", version, "line", CompatibilityLine.of(version).orElse(null), "plugins",
                named(plugins), "installed", installed, "installed_version", installedVersion);
    }

    /**
     * What {@link Builder#installedVersion} answers now, for {@code GET /v1/info}; null when it says none, and when it
     * throws, which never fails the route: a client asks it to decide whether to offer a restart, not to find a fault.
     * Null too for an answer that isn't a version, and stripped ({@link InstallRecord#shownVersion}, as fornax-api's
     * {@code SharedServer.installed} says it), as {@code installed} takes a word alone: the install record it comes from
     * may say anything, and a client shows it.
     */
    private String installedVersion() {
        String v;
        try {
            v = installedVersion.get();
        } catch (RuntimeException e) {
            return null;
        }
        return InstallRecord.shownVersion(v);
    }

    /** The plugins as {@code /health} lists them, each with its {@code name} and {@code version} alone: no URL. */
    static List<Map<String, Object>> named(List<Map<String, Object>> plugins) {
        return plugins.stream().map(p -> Json.obj("name", p.get("name"), "version", p.get("version"))).toList();
    }

    /**
     * {@code GET /health}: whether the server is up and how it is set, and what it is doing now. A caller the access
     * policy lets {@code observe} the server ({@link Access#observes}; every caller, with no policy) gets all of it, as
     * the fields' notes in {@link #route} say. Any other gets the same 200 without what tells of the server's other
     * callers: {@code gpu} (what runs and waits, and the last job, which names its model), the devices' free and total
     * memory ({@link #deviceList}) and when it was read ({@code memory_checked_at}), the {@code budget} and the
     * plugins' URLs ({@link #named}). The budget and the totals are fixed, but beside what an estimate's {@code fits}
     * says is free for a size, and the caller's own models as {@code GET /v1/models} lists them, they would tell what
     * the models hidden from it hold. It is a view, not an error, so a liveness check works for every caller the keys
     * let in, and keeps being answered where the policy fails: for one that hangs, after its time limit (5 s), longer
     * than a 1 s probe timeout such as Kubernetes'. The devices are never listed on its time: they are the last
     * listing's ({@link DeviceListing}), none before the first returns (or where none can be listed), and each request
     * starts the next in the background (or, while one runs, one more once it ends), for the next to say.
     */
    private void health(HttpExchange ex) throws IOException {
        boolean observes = access.observes();
        List<Map<String, Object>> listed = plugins.list();
        DeviceListing.Listed devices = listing.last();
        Map<String, Object> body = Json.obj("status", "ok", "load", loadWord(loading),
                "downloads", downloadRoute, "context_sizes", true, "cpu_light", true, "stop_when_idle", true,
                "clients", true, "idle_minutes", idleMinutes(idleTimeout),
                "devices", devices == null ? List.of() : deviceList(devices.devices(), observes));
        // when the devices' free memory was read: null until they are first listed
        if (observes) body.put("memory_checked_at", devices == null ? null : devices.at().toString());
        body.put("video", engines.makesVideo());
        body.put("detection", engines.detects());
        listing.refresh();
        if (observes) body.put("budget", budget.json());
        body.put("plugins", observes ? listed : named(listed));
        if (observes) body.put("gpu", gpuGates());
        // a stop asked for: how, its deadline, and to a caller that may observe the server, what it waits for, which
        // names other callers' models
        Underway.Stopping stopping = underway.stopping();
        if (stopping != null) {
            Map<String, Object> said = Json.obj("when", stopping.when(), "deadline", instant(stopping.deadline()));
            if (observes) said.put("waiting_for", stopping.idle() ? waitingJson() : List.of());
            body.put("stopping", said);
        }
        json(ex, 200, body);
    }

    // ---- /v1/models ----

    private void models(HttpExchange ex) throws IOException {
        List<Object> data = new ArrayList<>();
        for (var m : engines.models()) data.add(listed(m));
        json(ex, 200, Json.obj("object", "list", "data", data));
    }

    private void model(HttpExchange ex, String id) throws IOException {
        for (var m : engines.models()) if (m.id().equals(id)) { json(ex, 200, listed(m)); return; }
        throw ApiError.noSuchModel("no model " + id + " here (GET /v1/models lists them)");
    }

    /**
     * The model as {@code GET /v1/models} lists it: as the engines say, but pinned where it is saved as pinned
     * ({@link SavedPins}), as a pin kept from a start that couldn't honour it is: the user's pin, which its next load
     * honours ({@link #pinned(String)} says the same for a model route's answer).
     */
    private Map<String, Object> listed(Engines.Listed m) {
        Map<String, Object> out = modelJson(m);
        if (!m.pinned() && pins != null && pins.saved(m.id())) out.put("pinned", true);
        return out;
    }

    /** Whether the model is pinned, as {@link #listed} says it: pinned in the pool, or saved as pinned. */
    private boolean pinned(String name) {
        return engines.pinned(name) || pins != null && pins.saved(engines.canonical(name));
    }

    /**
     * What a model route asks of the model after {@code /v1/models/}: {@code POST {id}/load}, {@code {id}/unload} or
     * {@code {id}/pin}, or {@code DELETE {id}/pin}; null for anything else (a GET of a model, whose id may have slashes).
     */
    static LocalProvider.Action action(String method, String rest) {
        int slash = rest.lastIndexOf('/');
        if (slash <= 0) return null;   // no id before it
        return switch (method + " " + rest.substring(slash + 1)) {
            case "POST load" -> LocalProvider.Action.LOAD;
            case "POST unload" -> LocalProvider.Action.UNLOAD;
            case "POST pin" -> LocalProvider.Action.PIN;
            case "DELETE pin" -> LocalProvider.Action.UNPIN;
            default -> null;
        };
    }

    /**
     * Loads, unloads, pins or unpins a model on disk, and answers with the model as {@code GET /v1/models} lists it.
     * Every answer says the model's {@code id} and whether it is {@code pinned}: an error's beside the error
     * ({@link ApiError#about}), so that a client can tell whatever happened. Nothing is downloaded; a load or pin that
     * doesn't fit is a 409 that says why ({@link ApiError#insufficientMemory}), with the model's
     * {@code max_context_length} beside it where its file says it. A load or pin may have a body,
     * {@code {"context_length": N}}: the model is loaded with that context (each slot's), not the server's
     * {@code --ctx} ({@link #contextLength}). A size past its trained window, or one for a model that takes none, is a
     * 400 on {@code context_length} ({@link ApiError#contextLength}); one for a model loaded, or loading, with another
     * size a 409 ({@link ApiError#contextMismatch}), the model kept as it is: unload it first. A pin's size is saved
     * with it, and it is pinned again with it at start. A pin, an unpin, or an unload of a
     * pinned model is saved in the data directory, if there is one ({@link SavedPins}). An unpin or an unload of a model
     * saved as pinned that isn't on disk now, or isn't known here, lets its saved pin go, and is a 200 with the model as
     * listed, or, as it isn't listed, its id, unpinned and not loaded: not the 404 it is for any other such name. A load of
     * a model saved as pinned but not pinned now (a pin kept from a start that couldn't honour it) is a pin, and fails as
     * one does: pins are absolute. {@code pinned} is as {@code GET /v1/models} lists it, the saved pins included.
     */
    private void manage(HttpExchange ex, String id, LocalProvider.Action asked) throws IOException {
        int context;
        // a bad body says the model's id and pin too, as every answer here does
        try {
            context = asked == LocalProvider.Action.LOAD || asked == LocalProvider.Action.PIN ? contextLength(ex) : 0;
        } catch (ApiError e) { throw e.about(id, pinned(id)); }
        // a load of a model saved as pinned is a pin: pins are absolute, honoured as soon as the model can be
        LocalProvider.Action action = asked == LocalProvider.Action.LOAD && pins != null && pins.pinsOnLoad(engines, id)
                ? LocalProvider.Action.PIN : asked;
        Engines.Listed m;
        try { m = engines.manage(id, action, context); }
        catch (RuntimeException | Error e) {   // an Error (an engine's native close) too: the unpin it left is saved
            ApiError told = e instanceof ApiError a ? a : ApiError.server(e);
            // as handle() logs what isn't an ApiError (a failed model's detail, which its 503 doesn't say); a 500 it logs
            if (!(e instanceof ApiError) && told.status != 500)
                log.accept("error in " + ex.getRequestMethod() + " " + ex.getRequestURI().getPath() + ": " + e);
            // an unload unpins even when the close then fails; and a saved pin is let go even for a model not here
            if (pins != null && pins.failed(engines, id, action) && told.status == 404) {
                json(ex, 200, unpinned(id));
                return;
            }
            throw told.about(id, pinned(id));
        }
        // after it succeeded, with the size asked and the one it has: a pin refused saves nothing
        if (pins != null) pins.changed(engines, m.id(), action, context, m.contextLength());
        json(ex, 200, listed(m));
    }

    /**
     * A load's or pin's {@code context_length}, from its body: 0 for none (no body, as fornax-api's client sends a load
     * without a size, or no such field); else a whole number of 1 or more, checked as the server's other numbers are
     * ({@link ChatRequest#whole}). The body's other fields are left alone.
     */
    private int contextLength(HttpExchange ex) throws IOException {
        String body = body(ex);
        if (body.isBlank()) return 0;
        Object n = Json.object(body).get("context_length");
        if (n == null) return 0;
        return (int) ChatRequest.whole(n, "context_length", 1, Integer.MAX_VALUE);
    }

    /**
     * What loading a language model with each size asked about would take ({@link Engines#estimate}): an array, in the
     * order asked, of {@code {"context_length", "memory_bytes", "fits", "budget_bytes", "available_bytes", "pin_fits",
     * "pin_cap_bytes", "pinned_bytes", "sized", "download_bytes", "disk_free_bytes", "disk_fits"}}, with
     * {@code "reason"} ({@code context_too_large}, {@code insufficient_memory}) where a load doesn't fit, and
     * {@code "pin_reason"} (those, or {@code pin_cap_exceeded}) where a pin wouldn't. {@code "sized"} says how
     * {@code memory_bytes} was worked out: {@code files} for a model on disk, {@code measured} or {@code estimated}
     * for a catalogue model not downloaded, by the catalogue's figure ({@link org.fornax4j.api.ContextEstimate#sized});
     * the disk fields say what its download still takes, the bytes free where the model cache is, and whether it would
     * fit there.
     * Each size is a {@code context_length} parameter, given at least once and at most
     * {@link Requests#MAX_CONTEXT_ESTIMATES} times, each a whole number of 1 or more; other parameters are left alone. A
     * model not on disk that the catalogue has no figures for is a 404; one that takes no context size a 400 on
     * {@code context_length}, as a load with a size is.
     *
     * <p>The model's own estimate is decided on first, as the runtime's gate decides it. Then, for a caller the policy
     * doesn't let {@code observe} the server ({@link Access#observes}), each size is said without the server-wide totals
     * ({@code budget_bytes}, {@code available_bytes}, {@code pin_cap_bytes}, {@code pinned_bytes},
     * {@code disk_free_bytes}): beside
     * {@code /health}'s budget, they would tell how much other callers' models hold. What the size takes and whether it
     * fits, as a load and as a pin, with why not, stay: they are the caller's answer.
     */
    private void estimate(HttpExchange ex, String id) throws IOException {
        List<Integer> sizes = ProviderEngines.checkedField("context_length",
                () -> Requests.contextLengths(queryNumbers(ex.getRequestURI().getRawQuery(), "context_length")));
        List<Object> out = new ArrayList<>();
        var estimates = engines.estimate(id, sizes);
        boolean observes = access.observes();
        for (var e : estimates) {
            Map<String, Object> o = observes
                    ? Json.obj("context_length", e.contextLength(), "memory_bytes", e.memoryBytes(),
                            "fits", e.fits(), "budget_bytes", e.budgetBytes(), "available_bytes", e.availableBytes(),
                            "pin_fits", e.pinFits(), "pin_cap_bytes", e.pinCapBytes(), "pinned_bytes", e.pinnedBytes())
                    : Json.obj("context_length", e.contextLength(), "memory_bytes", e.memoryBytes(),
                            "fits", e.fits(), "pin_fits", e.pinFits());
            if (e.reason() != null) o.put("reason", e.reason().code());
            if (e.pinReason() != null) o.put("pin_reason", e.pinReason().code());
            if (e.sized() != null) o.put("sized", e.sized().code());
            o.put("download_bytes", e.downloadBytes());
            if (observes && e.diskFreeBytes() >= 0) o.put("disk_free_bytes", e.diskFreeBytes());
            o.put("disk_fits", e.diskFits());
            out.add(o);
        }
        json(ex, 200, out);
    }

    /**
     * Each value of the query's parameter {@code name}, in order, as a whole number; a value that isn't one is a 400 on
     * it. A query with none gives none.
     */
    static List<Long> queryNumbers(String rawQuery, String name) {
        List<Long> out = new ArrayList<>();
        for (String value : query(rawQuery, name)) {
            if (!value.matches("[0-9]{1,18}"))
                throw ApiError.badRequest(name + " must be a whole number (1 or more)", name);
            out.add(Long.parseLong(value));
        }
        return out;
    }

    /** Each value of the query's parameter {@code name}, in order, decoded and stripped; none for a query without it. */
    static List<String> query(String rawQuery, String name) {
        List<String> out = new ArrayList<>();
        if (rawQuery == null) return out;
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            String key = java.net.URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
            if (key.equals(name))
                out.add(eq < 0 ? "" : java.net.URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8).strip());
        }
        return out;
    }

    /**
     * Downloads a model to the server's cache in the background ({@link Engines#download}): a 202 with the model as
     * {@code GET /v1/models} lists it, downloading, while it runs (asking again joins it); a 200 as listed, and nothing
     * downloaded, for one on disk. The listing says how far it has got, and why it failed if it does. Refused as
     * {@link ApiError#download} says, the free disk checked before it starts ({@code insufficient_disk}).
     */
    private void download(HttpExchange ex, String id) throws IOException {
        if (!downloadRoute) throw routeOff();
        Engines.Download d = engines.download(id);
        json(ex, d.underway() ? 202 : 200, listed(d.model()));
    }

    /**
     * Stops a model's download and deletes its partial files ({@link Engines#cancelDownload}), and answers with the
     * model as listed after: a 200 whether or not one was under way.
     */
    private void cancelDownload(HttpExchange ex, String id) throws IOException {
        if (!downloadRoute) throw routeOff();
        json(ex, 200, listed(engines.cancelDownload(id)));
    }

    /**
     * Imports a model file on this machine into the server's cache ({@link Engines#importModel}): the body
     * {@code {"path": "<absolute path>", "pin": false}}, and the reply, once the file is in place, found or refused, a 200
     * with the model as {@code GET /v1/models} lists it after and {@code "import": {"outcome", "message"}}, the outcome
     * {@code written}, {@code present}, {@code wrong} or {@code other}. With {@code "pin": true} the model is then pinned,
     * as {@code POST /v1/models/{id}/pin} pins it (saved where there is a data directory), whatever was found; a pin that
     * doesn't fit is refused as that route refuses it, the file imported all the same. Turned off with the download routes
     * ({@link Builder#downloadRoute}), and behind the same key. The path names a file on the server's machine, which it
     * reads: it must be absolute and a regular file (a link to one is followed), or it is a 400 on {@code path}
     * ({@code invalid_path}), and nothing is read; the file is looked at only once the access policy lets the import
     * through, as a download ({@code Gate.Kind.DOWNLOAD}), so a caller it refuses learns nothing of which paths exist. What it holds is only ever placed as the catalogue's bytes for the
     * model, never as anything else: bytes with another sha256 are a 400 ({@code checksum_mismatch}), with nothing left
     * of them. While bytes are placed, the listing has the model downloading, with how far; a failure then is its
     * {@code state.error}, as a download's is; and {@code DELETE /v1/models/{id}/download} stops it, as it stops a
     * download, the import answered with a 409 ({@code import_cancelled}).
     */
    private void importModel(HttpExchange ex, String id) throws IOException {
        if (!downloadRoute) throw routeOff();
        Map<String, Object> body = Json.object(body(ex));
        if (!(body.get("path") instanceof String path) || path.isBlank())
            throw ApiError.badRequest("path must be the absolute path of a model file on the server's machine", "path");
        Object pin = body.getOrDefault("pin", false);
        if (!(pin instanceof Boolean pinned)) throw ApiError.badRequest("pin must be true or false", "pin");
        java.nio.file.Path file;   // only its spelling here: the file is looked at once the gate lets the import through
        try { file = java.nio.file.Path.of(path); }
        catch (java.nio.file.InvalidPathException e) {
            throw new ApiError(400, "invalid_request_error", "not a path: " + path, "path", INVALID_PATH);
        }
        if (!file.isAbsolute())
            throw new ApiError(400, "invalid_request_error", "the file to import is named by an absolute path, not " + path,
                    "path", INVALID_PATH);
        Engines.Imported r;
        // stopped by DELETE /v1/models/{id}/download, as a download is: its caller, still waiting, is told so
        try { r = engines.importModel(id, file); }
        catch (CancellationException e) {
            throw new ApiError(409, "invalid_request_error", id + "'s import was cancelled: nothing was placed", null,
                    IMPORT_CANCELLED);
        }
        Map<String, Object> out;
        if (pinned) {
            String model = r.model().id();
            Engines.Listed m;
            try { m = engines.manage(model, LocalProvider.Action.PIN, 0); }
            catch (ApiError e) { throw e.about(model, pinned(model)); }
            if (pins != null) pins.changed(engines, m.id(), LocalProvider.Action.PIN, 0, m.contextLength());
            out = listed(m);
        } else {
            out = listed(r.model());
        }
        out.put("import", Json.obj("outcome", r.outcome().name().toLowerCase(Locale.ROOT), "message", r.message()));
        json(ex, 200, out);
    }

    /** The code of an import's path that isn't an absolute path to a regular file it can read. */
    static final String INVALID_PATH = "invalid_path";

    /** The code of an import stopped while it placed bytes, by a cancel of the model's download. */
    static final String IMPORT_CANCELLED = "import_cancelled";

    private static ApiError routeOff() {
        return new ApiError(404, "invalid_request_error", "this server doesn't download models: it was started with "
                + "--no-download-route, as its host manages them", null, "download_route_off");
    }

    /** How {@code /health} and {@code fornax server --load} name a loading: {@code on-request} or {@code explicit}. */
    static String loadWord(LocalRuntime.Loading loading) {
        return loading.name().toLowerCase(Locale.ROOT).replace('_', '-');
    }

    /**
     * {"status": "loaded" | "loading" | "downloading" | "not_loaded"}, with "progress" while loading or downloading
     * where it is known how far, a download's "downloaded_bytes" and "total_bytes" where known, and, after a download
     * failed, "error": {"code", "message"} until the model's next download, or until it is on disk some other way.
     */
    static Map<String, Object> stateJson(Engines.State s) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", s.status().name().toLowerCase(java.util.Locale.ROOT));
        boolean moving = s.status() == Engines.Status.LOADING || s.status() == Engines.Status.DOWNLOADING;
        if (moving && !Double.isNaN(s.progress()))
            out.put("progress", Math.round(Math.clamp(s.progress(), 0.0, 1.0) * 1000) / 1000.0);
        if (s.status() == Engines.Status.DOWNLOADING) {
            if (s.downloadedBytes() >= 0) out.put("downloaded_bytes", s.downloadedBytes());
            if (s.totalBytes() >= 0) out.put("total_bytes", s.totalBytes());
        }
        if (s.error() != null) out.put("error", Json.obj("code", s.error().code(), "message", s.error().message()));
        return out;
    }

    /**
     * A model whose saved pin an unpin or unload let go, though it isn't on disk or known here: as listed if it is,
     * else its id, unpinned and not loaded.
     */
    private Map<String, Object> unpinned(String name) {
        String id = engines.canonical(name);
        for (var m : engines.models()) if (m.id().equals(id)) return modelJson(m);
        return Json.obj("id", id, "object", "model", "loaded", false, "state", stateJson(Engines.State.NOT_LOADED),
                "resident_bytes", 0, "pinned", false);
    }

    private static Map<String, Object> modelJson(Engines.Listed m) {
        // title: the model's own name, as its file gives it, else its id, so a client shows it without parsing ids
        Map<String, Object> out = new LinkedHashMap<>(Json.obj("id", m.id(), "object", "model", "created", 0,
                "owned_by", "fornax", "title", m.facts().name() != null ? m.facts().name() : m.id(), "kind", m.kind(),
                "loaded", m.loaded(), "state", stateJson(m.state()),
                "resident_bytes", m.residentBytes()));
        // Left out, not null, where not known: a model not wholly on disk, or one that can't be sized without a load
        if (m.sizeBytes() >= 0) out.put("size_bytes", m.sizeBytes());
        if (m.diskBytes() >= 0) out.put("disk_bytes", m.diskBytes());
        out.put("pinned", m.pinned());
        // where a loaded model runs, cpu or gpu (#1436): left out, not null, for one not loaded
        if (m.runsOn() != null) out.put("runs_on", m.runsOn());
        // Left out, not null, where the model's file doesn't say
        if (m.facts().dimensions() != null) out.put("dimensions", m.facts().dimensions());
        // the context it has (loaded with, or a load without a size would give it), and the longest it was trained for
        if (m.contextLength() > 0) out.put("context_length", m.contextLength());
        if (m.facts().contextLength() != null) out.put("max_context_length", m.facts().contextLength());
        // a speech model's voices, as its files say them: left out where none are known
        if (!m.voices().isEmpty()) out.put("voices", m.voices().stream().map(FornaxServer::voiceJson).toList());
        out.put("capabilities", m.capabilities());
        return out;
    }

    /** A voice as the listing says it: its id, and its language and gender left out, not null, where the model doesn't say. */
    private static Map<String, Object> voiceJson(Voice v) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", v.id());
        if (v.language() != null) out.put("language", v.language());
        if (v.gender() != null) out.put("gender", v.gender());
        return out;
    }

    // ---- /v1/embeddings ----

    /** The most inputs {@code /v1/embeddings} embeds in one request, as OpenAI's. */
    static final int MAX_EMBEDDING_INPUTS = 2048;

    private void embeddings(HttpExchange ex) throws IOException {
        Map<String, Object> body = Json.object(body(ex));
        String model = ChatRequest.model(body, engines.defaultModel(Capability.EMBEDDING));
        underway.model(ex, model);
        Object input = body.get("input");
        // as OpenAI: at most MAX_EMBEDDING_INPUTS, else a body of short strings is a vector each, gigabytes of them
        List<String> texts = Texts.of(input instanceof String s ? List.of(s) : input, "input", MAX_EMBEDDING_INPUTS,
                "input must be a string or a non-empty array of strings (token arrays aren't taken)", o -> o instanceof String s ? s : null);
        if (texts.contains("")) throw ApiError.badRequest("input can't be an empty string", "input");   // as OpenAI: it has no tokens to embed
        Object format = body.getOrDefault("encoding_format", "float");
        if (!"float".equals(format) && !"base64".equals(format)) throw ApiError.badRequest("encoding_format must be float or base64", "encoding_format");
        Object dims = body.get("dimensions");
        int dimensions = dims == null ? 0 : (int) Math.min(Integer.MAX_VALUE, ChatRequest.whole(dims, "dimensions", 1));

        var embedded = engines.embed(model, texts);
        float[][] vectors = embedded.vectors();
        List<Object> data = new ArrayList<>();
        for (int i = 0; i < vectors.length; i++) {
            float[] v = dimensions == 0 ? vectors[i] : truncate(vectors[i], dimensions);
            data.add(Json.obj("object", "embedding", "index", i, "embedding", "base64".equals(format) ? base64(v) : v));
        }
        json(ex, 200, Json.obj("object", "list", "data", data, "model", model, "usage", Texts.usage(embedded.tokens())));
    }

    /** The first n dimensions, normalised again (Qwen3-Embedding is trained for this: Matryoshka representation). */
    static float[] truncate(float[] v, int n) {
        if (n > v.length) throw ApiError.badRequest("dimensions can be at most " + v.length + " for this model", "dimensions");
        float[] t = java.util.Arrays.copyOf(v, n);
        double norm = 0;
        for (float x : t) norm += x * x;
        norm = Math.sqrt(norm);
        if (norm > 0) for (int i = 0; i < n; i++) t[i] = (float) (t[i] / norm);
        return t;
    }

    /** Little-endian float32s, base64, as OpenAI's {@code encoding_format: "base64"} gives them. */
    static String base64(float[] v) {
        ByteBuffer b = ByteBuffer.allocate(v.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float x : v) b.putFloat(x);
        return Base64.getEncoder().encodeToString(b.array());
    }

    // ---- /v1/rerank ----

    /** The most documents {@code /v1/rerank} scores in one request ({@link Requests#MAX_RERANK_DOCUMENTS}). */
    static final int MAX_RERANK_DOCUMENTS = Requests.MAX_RERANK_DOCUMENTS;

    /** The longest {@code query} {@code /v1/rerank} takes, in characters ({@link Requests#MAX_RERANK_QUERY}). */
    static final int MAX_RERANK_QUERY = Requests.MAX_RERANK_QUERY;

    /**
     * Scores each document against the query, in the shape llama-server, Jina and Cohere use, so their clients work
     * unchanged: {@code results} best first, each its document's {@code index} and {@code relevance_score}, at most
     * {@code top_n} of them (all by default, and all for a {@code top_n} past the documents). A document is a string, or
     * an object with a {@code text} string, as Cohere's and Jina's are. A request that names no model gets the first
     * reranker the server was started with, else {@link #RERANK_MODEL}, as {@code /v1/embeddings} gets its default. An empty document is
     * scored (its pair with the query has tokens to read); an empty query is refused, as is one longer than
     * {@link #MAX_RERANK_QUERY}, as fornax-api's clients and in-process rerankers refuse them ({@link Requests}).
     */
    private void rerank(HttpExchange ex) throws IOException {
        Map<String, Object> body = Json.object(body(ex));
        String model = ChatRequest.model(body, engines.defaultModel(Capability.RERANK));
        underway.model(ex, model);
        Object q = body.get("query");
        // as fornax-api's clients and in-process rerankers check it
        String query = ProviderEngines.checkedField("query", () -> Requests.rerankQuery(q instanceof String t ? t : null));
        List<String> documents = Texts.of(body.get("documents"), "documents", MAX_RERANK_DOCUMENTS,
                "documents must be a non-empty array of strings, or of objects with a text string", FornaxServer::documentText);
        Object n = body.get("top_n");
        long topN = n == null ? documents.size() : ChatRequest.whole(n, "top_n", 1);
        var ranking = engines.rerank(model, query, documents);
        List<Object> results = ranking.scores().stream().sorted(org.fornax4j.Scored.BEST_FIRST).limit(topN)
                .map(s -> (Object) Json.obj("index", s.index(), "relevance_score", s.score())).toList();
        json(ex, 200, Json.obj("model", model, "results", results, "usage", Texts.usage(ranking.tokens())));
    }

    /** A document's text: a string, or an object's {@code text} string (Cohere's and Jina's); else null. */
    private static String documentText(Object document) {
        if (document instanceof String s) return s;
        return Json.map(document) instanceof Map<String, Object> m && m.get("text") instanceof String s ? s : null;
    }

    // ---- /v1/detections ----

    /**
     * Finds the things in an image, in the shape fornax-api's client sends and reads: {@code model} (no default but the
     * first detection set the server was started with), {@code image}, a PNG or JPEG as base64 or a {@code data:} URL,
     * {@code labels}, what to look for (none, or left out, for a model that names what it finds itself), and the
     * optional {@code threshold}, {@code max_detections} and {@code nms_iou}, each checked as fornax-api's clients and
     * in-process detectors check them ({@link #detectRequest}), before any model is looked up; then what the model can't
     * use of them ({@link Engines#checkDetect}). The reply is {@code model}, the image's {@code width} and {@code height}
     * (upright, as its EXIF orientation turns it), {@code detections}, each its {@code label}, {@code score} (null from
     * a model that gives none) and {@code box} ({@code [x0, y0, x1, y1]} in the image's pixels), best first or in the
     * order an unscoring model wrote them, and {@code timings}, where the call's time went ({@link #timings}). One image
     * at a time is decoded and looked through; others wait with their bytes.
     */
    private void detections(HttpExchange ex) throws IOException {
        Map<String, Object> body = Json.object(body(ex));
        String model = ChatRequest.model(body, engines.defaultModel(Capability.DETECTION));
        underway.model(ex, model);
        DetectRequest request = detectRequest(body);
        body = null;   // its base64 isn't held while the image is decoded, only the image's bytes
        engines.checkDetect(model, request);   // refused before it waits for another detection, or its set downloads
        Engines.Detected found;
        enter(detecting);
        try { found = engines.detect(model, request); }
        finally { detecting.release(); }
        List<Object> detections = found.detections().detections().stream().map(d -> (Object) Json.obj("label", d.label(),
                "score", d.score() == null ? null : (double) d.score(), "box", List.of((double) d.x0(), (double) d.y0(), (double) d.x1(), (double) d.y1())))
                .toList();
        json(ex, 200, Json.obj("model", model, "width", found.detections().width(), "height", found.detections().height(),
                "detections", detections, "timings", timings(found.timing())));
    }

    /**
     * A detection's request, checked as fornax-api checks it ({@link Requests#detect}), each refusal a 400 on its field:
     * the labels first, an array of strings, as they cost nothing to check; then the image, decoded from its base64 and
     * checked by its type, bytes and the size its header gives; then the rest. A value of the wrong JSON type is refused
     * in the same words as one out of range.
     */
    static DetectRequest detectRequest(Map<String, Object> body) {
        Object l = body.get("labels");
        List<Object> items = l == null ? List.of() : Json.list(l);
        if (items == null || items.stream().anyMatch(i -> !(i instanceof String)))
            throw ApiError.badRequest("labels must be an array of strings", "labels");
        List<String> labels = ProviderEngines.checkedField("labels",
                () -> Requests.detectLabels(items.stream().map(String.class::cast).toList()));
        byte[] image = detectImage(body.get("image"));
        ProviderEngines.checkField("image", () -> Requests.detectImage(image));
        Object max = body.get("max_detections");
        var r = new DetectRequest(image, labels, share(body.get("threshold")),
                max == null ? null : (int) Math.min(ChatRequest.whole(max, "max_detections", 1), Integer.MAX_VALUE),
                share(body.get("nms_iou")));
        ProviderEngines.checkNamedFields(() -> Requests.detect(r));   // threshold or nms_iou
        return r;
    }

    /** A share's value: null for none, NaN for one that isn't a number, which {@link Requests#detect} refuses. */
    private static Float share(Object v) {
        if (v == null) return null;
        return v instanceof Number n ? n.floatValue() : Float.NaN;
    }

    /**
     * The image's bytes, from base64 (standard or URL-safe, whitespace ignored) or a {@code data:} URL's, as a chat's
     * {@code image_url} carries one; the type is the bytes' to say, not the URL's.
     */
    private static byte[] detectImage(Object v) {
        if (!(v instanceof String s) || s.isBlank())
            throw ApiError.badRequest("image is required: a PNG or JPEG file, as base64 or a data: URL", "image");
        if (s.regionMatches(true, 0, "data:", 0, 5)) {   // a URL's scheme, and data:'s ;base64, are any case
            int at = s.toLowerCase(Locale.ROOT).indexOf(";base64,");
            if (at < 0) throw ApiError.badRequest("image must be a base64 data: URL (data:image/png;base64,...)", "image");
            s = s.substring(at + ";base64,".length());
        }
        return ChatRequest.base64(s, "image isn't valid base64", "image");
    }

    /**
     * Where a call's time went, as fornax-api's {@code CallTiming} has it, in milliseconds: {@code waited_ms} for the
     * model (its slots in use, or another call loading it), {@code loaded_ms} loading it for this call, and
     * {@code elapsed_ms} the whole call; null where the engine measured none. A detection never waits for the GPU
     * ({@code CallTiming.gpuWaited}): only batch work does.
     */
    static Map<String, Object> timings(CallTiming t) {
        if (t == null) return null;
        return Json.obj("waited_ms", millis(t.waited()), "loaded_ms", millis(t.loaded()), "elapsed_ms", millis(t.elapsed()));
    }

    /**
     * {@code /health}'s {@code gpu}: each device's GPU gate ({@link GpuGate}) by its key, with what runs on it now
     * ({@code state}: idle, live, interactive, batch, batch parked, background or background parked), the calls running
     * and waiting (and the interactive ones before their first output), the turns of each class, batch and
     * background work's parks: how many, how many of them at a yield point, their time in all and the longest, and
     * the steps a long park or a starved call's let run, and the last batch or background call's summary
     * ({@link #job}).
     */
    static Map<String, Object> gpuGates() {
        Map<String, Object> out = new java.util.TreeMap<>();
        GpuGate.allStats().forEach((device, g) -> out.put(device, Json.obj("state", g.state(),
                "live_running", g.liveRunning(), "interactive_running", g.interactiveRunning(),
                "interactive_reading", g.interactiveReading(),
                "batch_running", g.batchRunning(), "batch_parked", g.batchParked(), "batch_waiting", g.batchWaiting(),
                "background_running", g.backgroundRunning(), "background_parked", g.backgroundParked(),
                "background_waiting", g.backgroundWaiting(),
                "live_turns", g.liveTurns(), "interactive_turns", g.interactiveTurns(), "batch_turns", g.batchTurns(),
                "background_turns", g.backgroundTurns(), "parks", g.parks(), "yields", g.yields(),
                "parked_ms", millis(g.parked()), "longest_park_ms", millis(g.longestPark()), "max_park_steps", g.maxParkSteps(),
                "starved_steps", g.starvedSteps(), "last_job", job(g.lastJob()))));
        return out;
    }

    /**
     * {@code /health}'s {@code gpu.last_job}: a batch or background call's yields, as its summary line in the log has
     * them, as an object so a client reads the figures rather than parse the line; null for none yet.
     */
    static Map<String, Object> job(GpuGate.Job j) {
        if (j == null) return null;
        return Json.obj("what", j.what(), "yield_points", j.yieldPoints(), "yields", j.yields(),
                "waited_ms", millis(j.waited()), "longest_park_ms", millis(j.longestPark()),
                "max_park_steps", j.maxParkSteps(), "starved_steps", j.starvedSteps(), "parks", j.parks(),
                "parked_ms", millis(j.parked()));
    }

    private static double millis(Duration d) { return d.toNanos() / 1e6; }

    // ---- /v1/decide ----

    /** The most inputs {@code /v1/decide} decides in one request ({@link Requests#MAX_DECIDE_REQUESTS}). */
    static final int MAX_DECIDE_INPUTS = Requests.MAX_DECIDE_REQUESTS;

    /**
     * Each input's decision among the labels, as fornax-api's {@code Decider} makes it in-process: {@code instruction},
     * {@code labels} and an optional {@code system} prompt, with {@code input} (a string, its {@code images} beside it)
     * or {@code inputs} (an array of strings, or of objects with a {@code text} string and its {@code images}), each
     * image a base64 data: URI as a chat's {@code image_url} is. The model reads the instruction and labels as its system
     * message and an input as the user's ({@link Decisions}), all the inputs one engine call that reads the system
     * message once. The answer is {@code {"object": "list", "data": [{"index", "label", "labels": [{"label", "logprob",
     * "probability"}], "coverage", "prompt_tokens"}], "usage": {"prompt_tokens", "total_tokens"}}}: each input's best
     * {@code label} and every label's scores in the labels' order. A request that names no model gets the first chat
     * model the server was started with. The request is checked as fornax-api checks it ({@link Requests}), before
     * anything is loaded.
     */
    private void decide(HttpExchange ex) throws IOException {
        Map<String, Object> body = Json.object(body(ex));
        String model = ChatRequest.model(body, engines.defaultModel(Capability.CHAT));
        underway.model(ex, model);
        Object i = body.get("instruction");
        String instruction = ProviderEngines.checkedField("instruction",
                () -> Requests.decideInstruction(i instanceof String t ? t : null));
        List<Decisions.Input> inputs = decideInputs(body);
        List<Object> given = Json.list(body.get("labels"));
        List<String> labels = ProviderEngines.checkedField("labels", () -> Requests.decideLabels(
                given == null ? null : given.stream().map(l -> l instanceof String t ? t : null).toList()));
        Object sys = body.get("system");
        if (sys != null && !(sys instanceof String)) throw ApiError.badRequest("system must be a string", "system");
        String system = ProviderEngines.checkedField("system", () -> Requests.decideSystem((String) sys));
        boolean images = inputs.stream().anyMatch(in -> !in.imageUrls().isEmpty());
        String request = Json.write(Decisions.engineRequest(system, instruction, labels, inputs));
        Object reply = org.fornax4j.Json.parse(engines.decide(model, request, images));
        List<Decision> decisions = Decisions.decisions(reply, labels, inputs.size());
        List<Object> data = new ArrayList<>();
        for (int n = 0; n < decisions.size(); n++) {
            Decision d = decisions.get(n);
            List<Object> scores = new ArrayList<>();
            for (LabelScore l : d.labels())
                scores.add(Json.obj("label", l.label(), "logprob", l.logprob(), "probability", l.probability()));
            data.add(Json.obj("index", n, "label", d.best().label(), "labels", scores, "coverage", d.coverage(),
                    "prompt_tokens", d.promptTokens()));
        }
        int[] usage = Decisions.usage(reply);
        json(ex, 200, Json.obj("object", "list", "data", data,
                "usage", Json.obj("prompt_tokens", usage[0], "total_tokens", usage[0] + usage[1])));
    }

    /**
     * A decide request's inputs: {@code input} and its {@code images}, or {@code inputs}, one of the two; each text
     * checked as fornax-api checks it ({@link Requests#decideInput}), and at most {@link #MAX_DECIDE_INPUTS}.
     */
    private static List<Decisions.Input> decideInputs(Map<String, Object> body) {
        Object one = body.get("input"), many = body.get("inputs");
        if ((one == null) == (many == null))
            throw ApiError.badRequest("give input (a string) or inputs (an array), one of the two", one == null ? "input" : "inputs");
        if (one != null) {
            String text = ProviderEngines.checkedField("input", () -> Requests.decideInput(one instanceof String t ? t : null));
            return List.of(new Decisions.Input(text, imageUrls(body.get("images"), "images")));
        }
        if (body.get("images") != null)
            throw ApiError.badRequest("images goes with input; each of inputs has its own images", "images");
        String refused = "inputs must be a non-empty array of strings, or of objects with a text string and images";
        List<Object> list = Json.list(many);
        if (list == null) throw ApiError.badRequest(refused, "inputs");
        ProviderEngines.checkField("inputs", () -> Requests.decideCount(list.size()));
        List<Decisions.Input> out = new ArrayList<>(list.size());
        for (Object o : list) {
            Map<String, Object> m = Json.map(o);
            Object text = o instanceof String ? o : m != null ? m.get("text") : null;
            if (!(o instanceof String) && m == null) throw ApiError.badRequest(refused, "inputs");
            String t = ProviderEngines.checkedField("inputs", () -> Requests.decideInput(text instanceof String s ? s : null));
            out.add(new Decisions.Input(t, m == null ? List.of() : imageUrls(m.get("images"), "inputs")));
        }
        return out;
    }

    /**
     * An input's images: an array of base64 data: URIs, each a PNG, JPEG, GIF or BMP, at most
     * {@link ChatRequest#MAX_PIXELS} in all, as a chat's {@code image_url}s are checked; none for null.
     */
    private static List<String> imageUrls(Object images, String param) {
        if (images == null) return List.of();
        List<Object> list = Json.list(images);
        if (list == null) throw ApiError.badRequest("images must be an array of base64 data: URIs", param);
        List<String> urls = new ArrayList<>(list.size());
        long pixels = 0;
        for (Object o : list) {
            if (!(o instanceof String u) || !u.startsWith("data:") || !u.contains(";base64,"))
                throw ApiError.badRequest("an image must be a base64 data: URI (data:image/png;base64,...); the server "
                        + "doesn't fetch URLs", param);
            try { pixels += ChatRequest.pixels(u.substring(u.indexOf(";base64,") + 8)); }
            catch (ApiError e) { throw ApiError.badRequest(e.getMessage(), param); }
            if (pixels > ChatRequest.MAX_PIXELS)
                throw ApiError.badRequest("an input's images can have at most " + ChatRequest.MAX_PIXELS / 1_000_000
                        + " megapixels in all; scale them down", param);
            urls.add(u);
        }
        return urls;
    }

    // ---- /v1/images/generations ----

    private void images(HttpExchange ex) throws IOException {
        Map<String, Object> body = Json.object(body(ex));
        ImageJob job = imageJob(body);
        boolean stream = streamed(body.get("stream"));
        String model = ChatRequest.model(body, engines.defaultModel(Capability.IMAGE));
        underway.model(ex, model);
        if (stream) streamImages(ex, job, "image_generation", (progress, stop) -> engines.images(model, job, progress, stop));
        else sendImages(ex, engines.images(model, job), job);
    }

    /**
     * A route's {@code stream} (an image route's, a transcription's): true or false, or left out (false); anything else
     * a 400 on it.
     */
    static boolean streamed(Object stream) {
        if (stream != null && !(stream instanceof Boolean))
            throw ApiError.badRequest("stream must be true or false", "stream");
        return Boolean.TRUE.equals(stream);
    }

    /** A form's {@code stream} field (null for none), checked as {@link #streamed} checks a JSON body's. */
    static boolean formStreamed(Multipart.Part stream) {
        return streamed(stream == null ? null : field("stream", stream.text()));
    }

    /** What a streamed route runs: told how far it has got, and stopped when its client has gone. */
    private interface Streamed<T> {
        T run(Consumer<org.fornax4j.api.Progress> progress, Stopper stop);
    }

    /**
     * {@code stream: true} on either image route: server-sent events, as OpenAI streams images
     * ({@link #progressStream}), each image, in order of its seed, an event of its own of type {@code <type>.completed}
     * ({@code image_generation.completed}, {@code image_edit.completed}) with its PNG as {@code b64_json}, the prompt it
     * was drawn from as {@code revised_prompt} where that isn't the request's, and {@code created}, {@code size} and
     * {@code output_format}, as OpenAI's has them.
     */
    private void streamImages(HttpExchange ex, ImageJob job, String type, Streamed<List<Image>> drawing) {
        progressStream(ex, drawing, (images, send) -> {
            long created = System.currentTimeMillis() / 1000;
            for (Image img : images) {   // each encoded as it goes out: n of them aren't held in base64 at once
                Map<String, Object> event = Json.obj("type", type + ".completed",
                        "b64_json", java.util.Base64.getEncoder().encodeToString(img.png()), "created", created,
                        "size", job.width() + "x" + job.height(), "output_format", "png");
                if (img.revisedPrompt() != null) event.put("revised_prompt", img.revisedPrompt());
                send.accept(event);
            }
        });
    }

    /**
     * A streamed reply of work that tells its progress, the image routes' and a transcription's: server-sent events. How
     * far it has got as it goes, in comments, which OpenAI's clients skip ({@link ProgressComments}:
     * {@code : fornax progress {...}}, the shape of an MCP progress notification); then the events {@code events} makes
     * of what it gave, each sent as it is made; then {@code [DONE]}. A request refused before anything is streamed is
     * refused with its status; a failure after, with an error event, as a streamed chat's. A client that hangs up stops
     * the work ({@code stop}): a reply that isn't streamed writes nothing until it is done, so the server can't tell.
     */
    private <T> void progressStream(HttpExchange ex, Streamed<T> work,
                                    java.util.function.BiConsumer<T, Consumer<Object>> events) {
        Stopper stopper = new Stopper();
        generating.add(stopper);
        Sse sse = new Sse(ex, stopper::stop);
        try {
            T done = work.run(p -> sse.comment(ProgressComments.comment(p)), stopper);
            if (stopper.requested()) throw new CancellationException("the client has gone");
            release(ex);   // an edit's files, held while they were drawn from: free before the events go out
            events.accept(done, sse::data);
            sse.done();
        } catch (RuntimeException e) {
            if (!sse.abandon()) streamError(sse, e);
            else throw e;
        } finally {
            generating.remove(stopper);
            release(ex);
            sse.close();
        }
    }

    /**
     * The images as both image routes answer, OpenAI's shape: each PNG as {@code b64_json} (streamed), and the prompt it
     * was drawn from as {@code revised_prompt} where that isn't the request's (an upsampled request's caption).
     */
    private void sendImages(HttpExchange ex, List<Image> images, ImageJob job) throws IOException {
        List<Object> data = new ArrayList<>();
        for (Image img : images) {   // the provider's PNGs, as the server encoded them (ImageGeneration.png)
            Map<String, Object> item = Json.obj("b64_json", Base64Json.Binary.of(img.png()));
            if (img.revisedPrompt() != null) item.put("revised_prompt", img.revisedPrompt());
            data.add(item);
        }
        base64Json(ex, Json.obj("created", System.currentTimeMillis() / 1000, "data", data, "output_format", "png",
                "size", job.width() + "x" + job.height()));
    }

    /** The most steps an image request may take, as fornax-api's clients check ({@link Requests#MAX_STEPS}). */
    static final int MAX_STEPS = Requests.MAX_STEPS;
    /** The most pixels an image may have ({@link Requests#MAX_IMAGE_PIXELS}). */
    static final int MAX_IMAGE_PIXELS = Requests.MAX_IMAGE_PIXELS;
    /** The longest image prompt, in characters ({@link Requests#MAX_IMAGE_PROMPT}). */
    static final int MAX_IMAGE_PROMPT = Requests.MAX_IMAGE_PROMPT;
    /** An image size: digits only (no sign, no trailing x), at most 5 a side so it parses as an int. */
    private static final java.util.regex.Pattern SIZE = java.util.regex.Pattern.compile("([0-9]{1,5})x([0-9]{1,5})");

    /**
     * The image request, checked: a prompt of at most {@link #MAX_IMAGE_PROMPT} characters, n from 1 to 8, a size in
     * multiples of 16 of at most {@link #MAX_IMAGE_PIXELS}, and Fornax's own steps (at most {@link #MAX_STEPS}),
     * cfg_scale and text_encoder: another text encoder in place of the model's own, an
     * {@code org/name[@commit][:TAG]} reference or a chat model's alias (not a path), a string or a 400. The values are checked as
     * fornax-api's clients and in-process providers check them ({@link Requests}), so the three refuse a request alike.
     * Whether the text encoder is on disk (a 404 on {@code text_encoder} if not: it is never downloaded for a request)
     * and of the model's own encoder's shape (a 400 there if not, naming both) is the engines' to check, before
     * anything loads; the model loaded with it is another in the pool from the model with its own. {@code upsample},
     * true or false (a 400 on it otherwise), has the model's prompt upsampler rewrite the prompt first: whether the
     * model has one (a 400 on {@code upsample} if not) and it is on disk (a 404 there if not: it is never downloaded
     * for a request) is the engines' to check too, before anything loads.
     */
    static ImageJob imageJob(Map<String, Object> body) { return imageJob(body, 1024, 1024); }

    /** {@link #imageJob(Map)}, of this size where the request names none (or {@code auto}). */
    static ImageJob imageJob(Map<String, Object> body, int autoWidth, int autoHeight) {
        String prompt = imagePrompt(body);
        Object format = body.get("response_format");
        if (format != null && !"b64_json".equals(format))
            throw ApiError.badRequest("response_format must be b64_json: the server keeps no files to link to", "response_format");
        Object output = body.get("output_format");
        if (output != null && !"png".equals(output)) throw ApiError.badRequest("output_format must be png", "output_format");
        long n = body.get("n") == null ? 1 : ChatRequest.whole(body.get("n"), "n", 1);   // checked before it is an int: 2^32 + 1 isn't 1
        ProviderEngines.checkField("n", () -> Requests.imageCount(n));
        Object size = body.get("size");
        int w = autoWidth, h = autoHeight;
        if (size != null && !"auto".equals(size)) {
            var wh = size instanceof String s ? SIZE.matcher(s) : null;
            if (wh == null || !wh.matches()) throw ApiError.badRequest("size must be WIDTHxHEIGHT, such as 1024x1024", "size");
            int width = Integer.parseInt(wh.group(1)), height = Integer.parseInt(wh.group(2));
            ProviderEngines.checkField("size", () -> Requests.imageSize(width, height));
            w = width;
            h = height;
        }
        Long steps = body.get("steps") == null ? null : ChatRequest.whole(body.get("steps"), "steps", 1);
        if (steps != null) ProviderEngines.checkField("steps", () -> Requests.steps(steps));
        Object cfg = body.get("cfg_scale");
        if (cfg != null && !(cfg instanceof Number)) throw ApiError.badRequest("cfg_scale must be 0 or more", "cfg_scale");
        if (cfg != null) ProviderEngines.checkField("cfg_scale", () -> Requests.cfgScale(((Number) cfg).doubleValue()));
        long seed = body.get("seed") == null ? ImageGeneration.randomSeed() : ChatRequest.whole(body.get("seed"), "seed", 0);
        Object encoder = body.get("text_encoder");
        if (encoder != null && !(encoder instanceof String))
            throw ApiError.badRequest("text_encoder must be a string: an org/name:TAG reference or a chat model's alias", "text_encoder");
        String textEncoder = encoder == null ? null
                : ProviderEngines.checkedField("text_encoder", () -> Requests.textEncoder((String) encoder));
        Object upsample = body.get("upsample");
        if (upsample != null && !(upsample instanceof Boolean))
            throw ApiError.badRequest("upsample must be true or false", "upsample");
        return new ImageJob(prompt, w, h, steps == null ? null : steps.intValue(), cfg == null ? null : ((Number) cfg).doubleValue(), seed, (int) n,
                textEncoder, Boolean.TRUE.equals(upsample));
    }

    /**
     * The request's prompt, checked as fornax-api's clients and in-process providers check it
     * ({@link Requests#imagePrompt}: at most {@link #MAX_IMAGE_PROMPT} characters): a 400 on {@code prompt}. Both image
     * routes check it first, an edit before it reads any image, and neither looks up a model before it.
     */
    static String imagePrompt(Map<String, Object> body) {
        if (!(body.get("prompt") instanceof String prompt)) throw ApiError.badRequest("prompt is required", "prompt");
        ProviderEngines.checkField("prompt", () -> Requests.imagePrompt(prompt));
        return prompt;
    }

    // ---- /v1/images/edits ----

    /**
     * The largest image file {@code /v1/images/edits} takes, in bytes ({@link Requests#MAX_EDIT_IMAGE_BYTES}). The body
     * limit ({@link Builder#maxBodyBytes}, 64 MB by default) bounds a request's files together.
     */
    static final int MAX_EDIT_IMAGE_BYTES = Requests.MAX_EDIT_IMAGE_BYTES;
    /**
     * The most pixels an image to edit may have ({@link Requests#MAX_EDIT_IMAGE_PIXELS}), read from its header before it
     * is decoded. Decoded, an image is up to 8 bytes a pixel (a 16-bit PNG with alpha), 128 MB at this size, held until
     * its edit is done.
     */
    static final long MAX_EDIT_IMAGE_PIXELS = Requests.MAX_EDIT_IMAGE_PIXELS;
    /** The form fields that are numbers, sent as text, read as JSON numbers: as {@link #imageJob} takes them. */
    private static final Set<String> NUMBER_FIELDS = Set.of("n", "steps", "seed", "cfg_scale");
    /** The form fields that are booleans, sent as the text {@code true} or {@code false}, read as JSON's. */
    private static final Set<String> BOOLEAN_FIELDS = Set.of("upsample", "stream");
    /** The form's file fields, read as images ({@link ImageFile}): every other part without a file name is a field. */
    private static final Set<String> EDIT_FILES = Set.of("image", "image[]", "mask");

    /**
     * Edits images, in OpenAI's multipart shape: {@code image} (one, or several where the model takes several, each
     * sent as {@code image} again or as {@code image[]}), each a PNG or JPEG of at most {@link #MAX_EDIT_IMAGE_BYTES}
     * and {@link #MAX_EDIT_IMAGE_PIXELS}; {@code prompt}, what to change, of at most {@link #MAX_IMAGE_PROMPT}
     * characters, checked before any image is read or any model looked up; {@code mask} (a 400 on {@code mask} for
     * every model yet: none takes one); {@code model} (no default but the first edit model the server was started
     * with); and {@code n}, {@code size} ({@code auto}, the default, is the first image's, within the size limits), and
     * Fornax4j's {@code seed}, {@code steps}, {@code cfg_scale}, {@code text_encoder} and {@code upsample} ({@code true}
     * or {@code false}: the prompt rewritten around the images by the model's prompt upsampler first), checked as
     * {@code /v1/images/generations} checks them ({@link #imageJob}). The reply is as that route's: PNGs as {@code b64_json}. One edit at a time decodes its
     * images and runs; others wait with their bytes. The fields, the prompt, the model and what it takes, the number of
     * images and the mask, and the upsampler asked for ({@link Engines#checkEdit}), and each file's type, bytes and pixels (from its header) are
     * refused before the request waits its turn; a file whose header reads but whose image doesn't decode is refused
     * only in its turn, as it is decoded there.
     */
    private void edits(HttpExchange ex) throws IOException {
        var parts = Multipart.all(ex.getRequestHeaders().getFirst("Content-Type"), bytes(ex));
        EditJob job = editJob(parts);
        String model = Multipart.model(Multipart.byName(parts), engines.defaultModel(Capability.IMAGE_EDIT));
        underway.model(ex, model);
        boolean stream = formStreamed(Multipart.byName(parts).get("stream"));
        engines.checkEdit(model, job);   // refused before it waits for another edit, or its set downloads
        if (stream) {
            streamImages(ex, job.image(), "image_edit", (progress, stop) -> {
                enter(editing);
                try {
                    // gone while it waited its turn: nothing decoded, downloaded or loaded for no one
                    if (stop.requested()) throw new CancellationException("the client has gone");
                    return engines.edit(model, job, progress, stop);
                } finally { editing.release(); }
            });
            return;
        }
        List<Image> images;
        enter(editing);
        try { images = engines.edit(model, job); }
        finally { editing.release(); }
        sendImages(ex, images, job.image());
    }

    /**
     * The edit request in a form's parts, checked: the prompt first ({@link #imagePrompt}), before any file is read;
     * then each image file and the mask ({@link ImageFile#of}), at least one image, and the rest as {@link #imageJob}
     * checks a generation's, its size by default the first image's ({@link ImageGeneration#sizeFor}). The model, and
     * what it takes, are the engines' to check.
     */
    static EditJob editJob(List<Multipart.Part> parts) {
        Map<String, Object> fields = new LinkedHashMap<>();
        for (var p : parts)
            if (!EDIT_FILES.contains(p.name()) && p.fileName() == null) fields.put(p.name(), field(p.name(), p.text()));
        imagePrompt(fields);
        List<ImageFile> images = new ArrayList<>();
        ImageFile mask = null;
        for (var p : parts) {
            if (p.name().equals("mask")) mask = ImageFile.of("mask", p);
            else if (EDIT_FILES.contains(p.name())) images.add(ImageFile.of("image", p));
        }
        if (images.isEmpty())
            throw ApiError.badRequest("image is required: the image to edit, a PNG or JPEG file", "image");
        var auto = ImageGeneration.sizeFor(images.getFirst().width(), images.getFirst().height());
        return new EditJob(imageJob(fields, auto.width, auto.height), images, mask);
    }

    /**
     * A form field as a JSON body has it: a number field that reads as a JSON number as that number, a boolean field
     * that reads {@code true} or {@code false} as that boolean, else its text.
     */
    private static Object field(String name, String text) {
        if (BOOLEAN_FIELDS.contains(name))
            return switch (text.strip()) {
                case "true" -> Boolean.TRUE;
                case "false" -> Boolean.FALSE;
                default -> text;
            };
        if (!NUMBER_FIELDS.contains(name)) return text;
        try { return org.fornax4j.Json.parse(text.strip()) instanceof Number n ? n : text; }
        catch (RuntimeException e) { return text; }
    }

    // ---- /v1/audio ----

    /** The most characters {@code /v1/audio/speech} speaks in one request, as OpenAI's ({@link Requests#MAX_SPEECH_INPUT}). */
    static final int MAX_SPEECH_INPUT = Requests.MAX_SPEECH_INPUT;

    /**
     * Its input, voice, speed and rate checked as fornax-api's clients and in-process speakers check them ({@link Requests}).
     * Without {@code stream_format}, the whole input's speech as one WAV, as before streams; with it, streamed
     * ({@link #speechStream}): {@code sse} as OpenAI's events, of 16-bit PCM ({@code response_format} {@code pcm} or
     * left out), {@code audio} as the raw bytes of a {@code wav} (the default) or {@code pcm}.
     */
    private void speech(HttpExchange ex) throws IOException {
        Map<String, Object> body = Json.object(body(ex));
        Object text = body.get("input");
        String input = ProviderEngines.checkedField("input", () -> Requests.speechText(text instanceof String s ? s : null, "input"));
        String model = ChatRequest.model(body, engines.defaultModel(Capability.SPEECH));
        underway.model(ex, model);
        Object stream = body.get("stream_format");
        if (stream != null && !"sse".equals(stream) && !"audio".equals(stream))
            throw ApiError.badRequest("stream_format must be sse or audio", "stream_format");
        Object format = body.get("response_format");
        if (stream == null && format != null && !"wav".equals(format))
            throw ApiError.badRequest("response_format must be wav", "response_format");
        if ("sse".equals(stream) && format != null && !"pcm".equals(format))
            throw ApiError.badRequest("response_format must be pcm with stream_format sse, or left out: its events carry "
                    + "16-bit PCM", "response_format");
        if ("audio".equals(stream) && format != null && !"wav".equals(format) && !"pcm".equals(format))
            throw ApiError.badRequest("response_format must be wav or pcm with stream_format audio", "response_format");
        Object voice = body.get("voice");
        if (voice != null && !(voice instanceof String)) throw ApiError.badRequest("voice must be a string", "voice");
        Object speed = body.get("speed");
        // 0 is the Java API's "the model's own pace", which a request asks for by leaving speed out
        if (speed != null && !(speed instanceof Number s && s.floatValue() != 0))   // 1e-50 is 0 as a float
            throw ApiError.badRequest("speed must be from 0.25 to 4", "speed");
        float pace = speed == null ? 0 : ProviderEngines.checkedField("speed", () -> Requests.speed(((Number) speed).floatValue()));
        Object sampleRate = body.get("sample_rate");
        // Fornax4j's own, past OpenAI's: speech at this rate rather than the model's, as Speaker.speak gives it in-process.
        // 0, the Java API's "the model's own rate", is asked for by leaving it out.
        long wholeRate = sampleRate == null ? 0 : ChatRequest.whole(sampleRate, "sample_rate", 1, Integer.MAX_VALUE);
        int rate = ProviderEngines.checkedField("sample_rate", () -> Requests.speechRate((int) wholeRate));
        ProviderEngines.checkField("voice", () -> Requests.voice((String) voice));
        if (stream != null) {
            boolean wav = !"pcm".equals(format);
            speechStream(ex, model, input, (String) voice, pace, rate, "sse".equals(stream)
                    ? onGone -> new SpeechSink.Events(onGone, this::streamError)
                    : onGone -> new SpeechSink.Raw(onGone, wav));
            return;
        }
        Speech speech = Resampling.speech(engines.speak(model, input, (String) voice, pace), rate);
        if (speech.speedMethod() != null) {
            ex.getResponseHeaders().set(SpeedMethod.HEADER, speech.speedMethod().wire());
            ex.getResponseHeaders().set("Access-Control-Expose-Headers", SpeedMethod.HEADER);
        }
        send(ex, 200, "audio/wav", Wav.stereo16(speech));
    }

    /**
     * {@code stream_format}: the input cut into pieces as fornax-api's {@code Speaker.speakAsync} cuts it
     * ({@link SpeechPieces}: sentences, and a long first sentence at a clause), each spoken as a whole request's speech
     * is ({@code engines.speak}, so a stream holds its model as a speech request does and comes in no other way) and
     * sent as soon as it is made, so that the first words play while the rest is being made: as server-sent events
     * ({@link SpeechSink.Events}) or raw audio ({@link SpeechSink.Raw}), which {@code sink} makes, given what to run when
     * the client has gone.
     *
     * <p>Each says its rate in {@link SpeechStream#SAMPLE_RATE_HEADER}. The status and headers go out with the first
     * piece's speech, when its rate is known: so a request that fails before then (a model not there, a voice it hasn't)
     * gets an error status, as an unstreamed one does. After that, the sink says what a failure does
     * ({@link SpeechSink#fail}). A client that has gone is noticed when the next piece is written, and no piece is started
     * after that, nor once the server closes.
     */
    private void speechStream(HttpExchange ex, String model, String input, String voice, float pace, int rate,
            Function<Runnable, SpeechSink> sink) throws IOException {
        Stopper stopper = new Stopper();
        generating.add(stopper);
        SpeechSink started = null;
        try {
            List<String> pieces = SpeechPieces.of(input);
            for (int i = 0; i < pieces.size(); i++) {
                if (stopper.requested()) throw new CancellationException("the client has gone, or the server is closing");
                String piece = pieces.get(i);
                Speech speech = Resampling.speech(engines.speak(model, piece, voice, pace), rate);
                if (started == null) {
                    release(ex);
                    SpeechSink s = sink.apply(stopper::stop);
                    s.start(ex, speech.sampleRate(), speech.speedMethod());
                    started = s;
                }
                started.piece(speech, piece, i + 1, pieces.size());
            }
            if (started != null) started.end();
        } catch (Throwable t) {
            // a Cut is a raw reply's end already; nothing started: an error status
            if (t instanceof Base64Json.Cut || started == null || !started.fail(t)) throw t;
        } finally {
            generating.remove(stopper);
            if (started != null) started.close();
        }
    }

    /**
     * The audio in a multipart form ({@link AudioForm}) transcribed, as OpenAI's route does: {@code response_format}
     * {@code json} (the default), {@code text}, {@code verbose_json}, {@code srt} or {@code vtt}. With {@code stream}
     * {@code true} ({@link #progressStream}) the progress goes out as it is heard, then one {@code transcript.text.done}
     * event ({@link #transcriptJson}); that event is JSON, so {@code text}, {@code srt} and {@code vtt} are a 400 on
     * {@code response_format} with it, as speech's {@code stream_format} refuses a format it can't stream.
     */
    private void transcriptions(HttpExchange ex) throws IOException {
        var form = AudioForm.parse(ex.getRequestHeaders().getFirst("Content-Type"), bytes(ex),
                engines.defaultModel(Capability.TRANSCRIPTION));
        String model = form.model();
        underway.model(ex, model);
        String format = form.field("response_format", "json");
        if (!Set.of("json", "text", "verbose_json", "srt", "vtt").contains(format))
            throw ApiError.badRequest("response_format must be json, text, verbose_json, srt or vtt", "response_format");
        boolean stream = formStreamed(form.parts().get("stream"));
        if (stream && !format.equals("json") && !format.equals("verbose_json"))
            throw ApiError.badRequest("response_format must be json or verbose_json with stream true: the stream's last "
                    + "event carries the transcript as JSON", "response_format");
        String language = form.given("language") == null ? null : form.given("language").strip();
        String prompt = form.given("prompt");
        boolean textOnly = engines.textOnly(model);
        if (textOnly) refuseTimes(model, format, form);
        if (stream) {
            progressStream(ex, (progress, stop) -> transcribed(form, model, language, prompt, progress, stop),
                    (heard, send) -> send.accept(transcriptJson(heard, format, textOnly, "transcript.text.done")));
            return;
        }
        Heard heard = transcribed(form, model, language, prompt, p -> {}, new Stopper());
        Transcript t = heard.transcript();
        switch (format) {
            case "text" -> send(ex, 200, "text/plain; charset=utf-8", (t.text().strip() + "\n").getBytes(StandardCharsets.UTF_8));
            case "srt" -> send(ex, 200, "text/plain; charset=utf-8", t.srt().getBytes(StandardCharsets.UTF_8));
            case "vtt" -> send(ex, 200, "text/vtt; charset=utf-8", t.vtt().getBytes(StandardCharsets.UTF_8));
            default -> json(ex, 200, transcriptJson(heard, format, textOnly, null));
        }
    }

    /** A transcript, and the length in seconds of the audio it was heard from: verbose_json's {@code duration}. */
    private record Heard(Transcript transcript, double seconds) {}

    /**
     * The form's audio decoded and transcribed, in its turn. Decoded, a WAV is floats for two channels: an 8-bit mono
     * file is 8 times its size, more again resampled and mixed down, which {@link #buffering} doesn't count. So one is
     * decoded at a time, and held only while it is transcribed (as each whisper model takes one request at a time
     * anyway); others wait with just their bytes. A streamed request whose client has gone while it waited its turn
     * isn't decoded or run.
     */
    private Heard transcribed(AudioForm form, String model, String language, String prompt,
                              Consumer<org.fornax4j.api.Progress> progress, Stopper stop) {
        enter(transcribing);
        try {
            if (stop.requested()) throw new CancellationException("the client has gone");
            Audio audio = form.audio();
            Texts.noNul(language, "language");
            Texts.noNul(prompt, "prompt");
            try {
                return new Heard(engines.transcribe(model, audio, language, prompt, progress, stop), audio.seconds());
            } catch (IllegalArgumentException e) { throw transcriptionError(e); }
        } finally { transcribing.release(); }
    }

    /**
     * A transcript as {@code json} ({@code text} alone) or {@code verbose_json} has it, OpenAI's shape: the task, the
     * language by its English name, the audio's duration, the text, and, from a model that times what it hears (not
     * one that gives text alone), the segments and words. {@code type}, where not null, goes first: a streamed
     * transcription's last event ({@code transcript.text.done}, OpenAI's name for it) carries the same fields.
     */
    private static Map<String, Object> transcriptJson(Heard heard, String format, boolean textOnly, String type) {
        Transcript t = heard.transcript();
        String text = t.text().strip();
        Map<String, Object> reply = new LinkedHashMap<>();
        if (type != null) reply.put("type", type);
        if (!format.equals("verbose_json")) {
            reply.put("text", text);
            return reply;
        }
        reply.putAll(Json.obj("task", "transcribe", "language", languageName(t.language()), "duration", heard.seconds(),
                "text", text));
        if (!textOnly) {   // a model that gives text alone has no times: no segments or words, rather than none heard
            List<Object> segments = new ArrayList<>(), words = new ArrayList<>();
            for (int i = 0; i < t.segments().size(); i++) {
                var s = t.segments().get(i);
                segments.add(Json.obj("id", i, "start", s.start(), "end", s.end(), "text", s.text()));
            }
            // the words as fornax-api's Transcription has them in-process, which its client reads back
            for (var w : Transcripts.words(t)) {
                var word = Json.obj("word", w.text(), "start", w.start(), "end", w.end());
                if (w.probability() != null) word.put("probability", w.probability());
                words.add(word);
            }
            reply.put("segments", segments);
            reply.put("words", words);
        }
        return reply;
    }

    /**
     * What a model that gives text alone ({@link Engines#textOnly}: Qwen3-ASR) can't answer, as a 400 naming why, before
     * the audio is decoded: subtitles ({@code srt}, {@code vtt}) and {@code timestamp_granularities}, which need times;
     * a {@code language}, where it detects it itself and takes none (Qwen3-ASR, as {@code fornax transcribe --language}
     * is refused for it), or one its prompt doesn't know (LFM3-Audio's takes a code or a name it knows: "de",
     * "German"), refused before anything loads; and a {@code prompt}, which it takes none of. Its {@code json},
     * {@code text} and {@code verbose_json} (the text, with no segments or words) are answered.
     */
    private static void refuseTimes(String model, String format, AudioForm form) {
        String whisper = "a Whisper model (" + LocalModels.transcriptionIds(false) + ")";
        if (format.equals("srt") || format.equals("vtt"))
            throw ApiError.badRequest(model + " gives text alone, with no times: response_format " + format + " needs "
                    + whisper + "; json, text and verbose_json (the text, with no segments or words) work", "response_format");
        for (String name : List.of("timestamp_granularities[]", "timestamp_granularities"))
            if (form.given(name) != null)
                throw ApiError.badRequest(model + " gives text alone, with no times: timestamp_granularities needs " + whisper,
                        "timestamp_granularities");
        if (form.given("language") != null) {   // LFM3-Audio's prompt takes one, as in-process and fornax transcribe
            var recogniser = SpeechRecognition.Recogniser.of(ModelCatalog.byName(model).orElse(null));
            if (!recogniser.takesLanguage())
                throw ApiError.badRequest(model + " detects the language itself and takes none: language is for "
                        + SpeechRecognition.languageIds(), "language");   // Whisper's sets and LFM3-Audio's, as in-process
            try {
                recogniser.spoken(form.given("language"));
            } catch (IllegalArgumentException e) {   // "this model doesn't know the language xx: it knows ...", as model's
                throw ApiError.badRequest(String.valueOf(e.getMessage()).replaceFirst("^this model", model), "language");
            }
        }
        if (form.given("prompt") != null)
            throw ApiError.badRequest(model + " takes no prompt: prompt is for " + whisper, "prompt");
    }

    /** The longest song {@code /v1/audio/stems} separates, in seconds ({@link Requests#MAX_STEMS_SECONDS}). */
    static final int MAX_STEMS_SECONDS = Requests.MAX_STEMS_SECONDS;

    /**
     * The most frames (samples a side) {@code /v1/audio/stems} separates ({@link Requests#MAX_STEMS_FRAMES}): a file above
     * 48 kHz is bounded as one at 48 kHz is, by its frames, as its stems come back at its rate.
     */
    static final long MAX_STEMS_FRAMES = Requests.MAX_STEMS_FRAMES;

    /**
     * Splits a song into its stems: the multipart form {@code /v1/audio/transcriptions} takes ({@link AudioForm}), a
     * WAV {@code file} and the {@code model}, a stems.cpp GGUF (no default but the first the server was started with);
     * {@code response_format} {@code wav}, the only one yet (no FLAC or MP3 encoder here), taken so that a client can
     * name it. The reply is {@code model}, {@code sample_rate} (the file's: the stems are at its rate and length),
     * {@code channels} (2: the stems are stereo, a mono file's each side the same) and {@code stems}, each stem by the
     * model's name for it, in the model's order, as base64 16-bit WAV, streamed ({@link Base64Json}). A song longer
     * than {@link #MAX_STEMS_SECONDS}, or with more frames than {@link #MAX_STEMS_FRAMES} (a rate above 48 kHz), is a
     * 400 on {@code file}, before any model is loaded; one larger than the body limit, a 413 before its body is read. One song at a time is decoded, separated and sent, as its stems are large;
     * others wait with their bytes, which the buffering limit counts.
     */
    private void stems(HttpExchange ex) throws IOException {
        var form = AudioForm.parse(ex.getRequestHeaders().getFirst("Content-Type"), bytes(ex), engines.defaultModel(Capability.STEMS));
        String model = form.model();
        underway.model(ex, model);
        if (!"wav".equals(form.field("response_format", "wav")))
            throw ApiError.badRequest("response_format must be wav (no other format is encoded yet)", "response_format");
        enter(separating);
        try {
            Stems stems = separated(model, form);
            form = null;   // the song's bytes and samples aren't held while its stems are sent, only the stems
            Map<String, Object> named = new LinkedHashMap<>();   // in the model's order
            stems.asMap().forEach((name, stem) -> named.put(name, new Base64Json.Binary(stem::wav)));
            base64Json(ex, Json.obj("model", model, "sample_rate", stems.sampleRate(), "channels", 2, "stems", named));
        } finally { separating.release(); }
    }

    /** The form's song, decoded and checked, split into stems: its samples are let go once this returns. */
    private Stems separated(String model, AudioForm form) {
        Audio audio = form.audio();
        checkSong(audio.left().length, audio.sampleRate());
        return engines.separate(model, audio);
    }

    // ---- /v1/audio/songs ----

    /** The longest song {@code /v1/audio/songs} makes, in seconds: {@link Songs#MAX_SECONDS}, which a set is sized for. */
    static final int MAX_SONG_SECONDS = Songs.MAX_SECONDS;
    /** The song a request that names no {@code duration} gets, in seconds: as {@code fornax song}'s. */
    static final int SONG_SECONDS = 30;
    /** The most characters of lyrics a song takes: {@link Songs#MAX_LYRICS}, which an ACE-Step set is sized for. */
    static final int MAX_LYRICS = Songs.MAX_LYRICS;
    /** The most characters of a song's {@code prompt}: {@link Songs#MAX_PROMPT}, which an ACE-Step set is sized for. */
    static final int MAX_SONG_PROMPT = Songs.MAX_PROMPT;
    /** The largest seed: yue2.cpp seeds its noise with 32 bits of it ({@link Requests#MAX_SONG_SEED}). */
    static final long MAX_SONG_SEED = Requests.MAX_SONG_SEED;

    /**
     * Makes a song: {@code model}, a catalogue song set ({@code ace-step-turbo}, {@code ace-step}, {@code yue2}, ...; no
     * default but the first the server was started with); {@code prompt}, its style (at most {@link #MAX_SONG_PROMPT}
     * characters); and, each optional, {@code lyrics} (at most {@link #MAX_LYRICS} characters; null for the set's own:
     * its lyric LM writes them where it has one, else an instrumental), {@code duration} in whole seconds (1 to {@link #MAX_SONG_SECONDS}, {@link #SONG_SECONDS} by default),
     * {@code seed} (0 to {@link #MAX_SONG_SEED}, random by default), {@code steps} (1 to {@link #MAX_STEPS}, the set's
     * own by default) and {@code response_format}, {@code wav} only yet (no FLAC or MP3 encoder here). The reply is
     * {@code model}, {@code response_format}, {@code sample_rate}, {@code channels}, {@code duration} (the song's, in
     * seconds) and {@code seed} (the one used, to make it again), and {@code audio}, the song as a base64 16-bit WAV,
     * streamed ({@link Base64Json}). A song takes minutes; nothing times the request out. One song at a time is made
     * and sent; others wait.
     */
    private void songs(HttpExchange ex) throws IOException {
        Map<String, Object> body = Json.object(body(ex));
        Songs.Request request = songRequest(body);
        String model = ChatRequest.model(body, engines.defaultModel(Capability.SONG));
        underway.model(ex, model);
        engines.checkSong(model, request);   // refused before it waits for another song, or its set downloads
        enter(singing);
        try {
            Audio song = engines.song(model, request);
            base64Json(ex, Json.obj("model", model, "response_format", "wav", "sample_rate", song.sampleRate(), "channels", 2,
                    "duration", song.seconds(), "seed", request.seed(), "audio", new Base64Json.Binary(song::wav)));
        } finally { singing.release(); }
    }

    /**
     * The song request, checked: each value past its bound is a 400 on its own parameter, before any model loads. The
     * prompt and lyrics bounds are {@link Songs}'s own checks, which the song providers make too.
     */
    static Songs.Request songRequest(Map<String, Object> body) {
        if (!(body.get("prompt") instanceof String prompt)) throw ApiError.badRequest("prompt is required", "prompt");
        ProviderEngines.checkField("prompt", () -> Songs.checkPrompt(prompt));
        Object words = body.get("lyrics");
        if (words != null && !(words instanceof String)) throw ApiError.badRequest("lyrics must be a string", "lyrics");
        String lyrics = (String) words;
        ProviderEngines.checkField("lyrics", () -> Songs.checkLyrics(lyrics));
        Object format = body.get("response_format");
        if (format != null && !"wav".equals(format))
            throw ApiError.badRequest("response_format must be wav (no other format is encoded yet)", "response_format");
        int seconds = body.get("duration") == null ? SONG_SECONDS
                : (int) ChatRequest.whole(body.get("duration"), "duration", 1, MAX_SONG_SECONDS);
        Integer steps = body.get("steps") == null ? null : (int) ChatRequest.whole(body.get("steps"), "steps", 1, MAX_STEPS);
        long seed = body.get("seed") == null ? Requests.randomSongSeed()
                : ChatRequest.whole(body.get("seed"), "seed", 0, MAX_SONG_SEED);
        return new Songs.Request(prompt, lyrics, seconds, seed, steps);
    }

    // ---- /v1/videos ----

    /**
     * Makes a clip, as a job ({@link VideoJobs}): {@code model}, a catalogue video set ({@code ltx-2.5-distilled},
     * {@code ltx-2.5-dev}; no default but the first the server was started with); {@code prompt} (as an image's, at most
     * {@link #MAX_IMAGE_PROMPT} characters); and, each optional, {@code size}, the draft's ({@code WIDTHxHEIGHT}, sides
     * multiples of 16 from 128 to 1536, 672x448 by default; the distilled set's two-stage recipe makes a clip twice it),
     * {@code frames} (8n + 1 from 9 to 313, 49 by default; width x height x frames at most 1536 x 1536 x 49),
     * {@code fps} (1 to 60, 24 by default), {@code steps} and
     * {@code cfg_scale} (the set's own by default), {@code seed} (random by default), {@code input_reference} (the first
     * frame: a PNG, base64 or a {@code data:image/png;base64,} URL, checked as an image to edit is, and by its shape),
     * {@code end_image} (the end frame, the clip's last, taken and checked as the first; OpenAI's API has none, so the
     * name is Fornax4j's own, as the Java API's {@code endImage}) and {@code audio} (true by default; false leaves the
     * sound out of the mp4). Every value, the model (a 404, a 400, and, where models load only when told to, a 409
     * {@code model_not_loaded}) and ffmpeg (a 400) are checked before the job is queued; a full line, full storage or as
     * many jobs kept as may be is a 429 with {@code Retry-After}. The reply is the job ({@link VideoJobs.Job#json}),
     * queued or already in progress.
     */
    private void createVideo(HttpExchange ex) throws IOException {
        Map<String, Object> body = Json.object(body(ex));
        VideoRequest request = videoRequest(body);
        String model = ChatRequest.model(body, engines.defaultModel(Capability.VIDEO));
        underway.model(ex, model);
        json(ex, 200, videos.submit(engines.checkVideo(model, request)).json());
    }

    /**
     * The video request, checked: each value past its bound a 400 on its own parameter, as fornax-api's client and
     * in-process provider check it ({@link Requests#video}), before any model is looked up.
     */
    static VideoRequest videoRequest(Map<String, Object> body) {
        String prompt = imagePrompt(body);
        int w = VideoRequest.WIDTH, h = VideoRequest.HEIGHT;
        Object size = body.get("size");
        if (size != null) {
            var wh = size instanceof String s ? SIZE.matcher(s) : null;
            if (wh == null || !wh.matches()) throw ApiError.badRequest("size must be WIDTHxHEIGHT, such as 672x448", "size");
            w = Integer.parseInt(wh.group(1));
            h = Integer.parseInt(wh.group(2));
            int width = w, height = h;
            ProviderEngines.checkField("size", () -> Requests.videoSize(width, height));
        }
        int frames = body.get("frames") == null ? VideoRequest.FRAMES
                : (int) ChatRequest.whole(body.get("frames"), "frames", 1, Integer.MAX_VALUE);
        ProviderEngines.checkField("frames", () -> Requests.videoFrames(frames));
        int width = w, height = h;   // a large size is a short clip: its frames are held whole before the mp4 is made
        ProviderEngines.checkField("frames", () -> Requests.videoVolume(width, height, frames));
        int fps = body.get("fps") == null ? VideoRequest.FPS
                : (int) ChatRequest.whole(body.get("fps"), "fps", 1, Requests.MAX_VIDEO_FPS);
        Integer steps = body.get("steps") == null ? null : (int) ChatRequest.whole(body.get("steps"), "steps", 1, MAX_STEPS);
        Object cfg = body.get("cfg_scale");
        if (cfg != null && !(cfg instanceof Number)) throw ApiError.badRequest("cfg_scale must be 0 or more", "cfg_scale");
        if (cfg != null) ProviderEngines.checkField("cfg_scale", () -> Requests.cfgScale(((Number) cfg).doubleValue()));
        Long seed = body.get("seed") == null ? null : ChatRequest.whole(body.get("seed"), "seed", 0);
        Object audio = body.getOrDefault("audio", true);
        if (!(audio instanceof Boolean sound)) throw ApiError.badRequest("audio must be true or false", "audio");
        Image first = keyframe(body.get("input_reference"), "input_reference", Requests.FIRST_FRAME);
        Image end = keyframe(body.get("end_image"), "end_image", Requests.END_FRAME);
        VideoRequest r = new VideoRequest(prompt, w, h, frames, fps, steps, cfg == null ? null : ((Number) cfg).doubleValue(),
                seed, first, sound, end);
        // every value has been checked on its own parameter; this is the same check fornax-api's client makes
        ProviderEngines.checkField(null, () -> Requests.video(r));
        return r;
    }

    /** The data: URL prefix a first or end frame may have. */
    private static final String PNG_DATA_URL = "data:image/png;base64,";

    /**
     * A first or end frame, {@code param} ({@code input_reference}, {@code end_image}): a PNG as base64, or as a
     * {@code data:image/png;base64,} URL; null for none. Anything else, or one whose bytes, pixels or shape a clip
     * doesn't take ({@link Requests#keyframe}), is a 400 on it; {@code frame} names it in a refusal of its shape.
     */
    static Image keyframe(Object given, String param, String frame) {
        if (given == null) return null;
        String refused = param + " must be a PNG, as base64 or a data:image/png;base64, URL";
        if (!(given instanceof String s)) throw ApiError.badRequest(refused, param);
        if (s.regionMatches(true, 0, "data:", 0, 5)) {
            if (!s.regionMatches(true, 0, PNG_DATA_URL, 0, PNG_DATA_URL.length()))
                throw ApiError.badRequest(refused, param);
            s = s.substring(PNG_DATA_URL.length());
        }
        byte[] png;
        try { png = Base64.getMimeDecoder().decode(s); }
        catch (IllegalArgumentException e) { throw ApiError.badRequest(refused + ": it isn't base64", param); }
        Image image;
        try { image = Image.of(png); }
        catch (IllegalArgumentException e) { throw ApiError.badRequest(refused, param); }
        ProviderEngines.checkField(param, () -> Requests.keyframe(param, frame, image));
        return image;
    }

    /** {@code GET /v1/videos}: every job, newest first, as OpenAI's list has them. */
    private void listVideos(HttpExchange ex) throws IOException {
        List<Object> data = new ArrayList<>();
        for (var j : videos.list()) data.add(j.json());
        json(ex, 200, Json.obj("object", "list", "data", data, "has_more", false));
    }

    /** {@code DELETE /v1/videos/{id}}: the job stopped, if it is being made, and deleted with its file. */
    private void deleteVideo(HttpExchange ex, String id) throws IOException {
        videos.delete(id);
        json(ex, 200, Json.obj("id", id, "object", "video.deleted", "deleted", true));
    }

    /**
     * {@code GET /v1/videos/{id}/content}: the completed job's mp4, as {@code video/mp4}; a 409 before it is completed,
     * a 404 once deleted or expired. OpenAI's {@code variant} may be {@code video}, the only one made.
     */
    private void videoContent(HttpExchange ex, String id) throws IOException {
        for (String v : query(ex.getRequestURI().getRawQuery(), "variant"))
            if (!v.equals("video")) throw ApiError.badRequest("variant must be video: no thumbnail or spritesheet is made", "variant");
        var content = videos.content(id);
        try (InputStream in = content.in()) {
            release(ex);
            ex.getResponseHeaders().set("Content-Type", "video/mp4");
            boolean head = ex.getRequestMethod().equals("HEAD");
            ex.sendResponseHeaders(200, head ? -1 : content.bytes());
            if (!head) try (OutputStream out = ex.getResponseBody()) { in.transferTo(out); }
        }
    }

    /**
     * Refuses a song of this many frames at this rate that {@code /v1/audio/stems} doesn't separate: none, longer than
     * {@link #MAX_STEMS_SECONDS}, or more frames than {@link #MAX_STEMS_FRAMES}, as fornax-api's clients and in-process
     * separators refuse it ({@link Requests#stemsLength}).
     *
     * @throws ApiError a 400 on {@code file} that names the limit
     */
    static void checkSong(long frames, int rate) {
        ProviderEngines.checkField("file", () -> Requests.stemsLength(frames, rate));
    }

    /**
     * Waits for {@code gate}, which an audio route holds while it decodes and runs one request's audio; a server stopping
     * meanwhile is a 503.
     */
    private static void enter(java.util.concurrent.Semaphore gate) {
        try { gate.acquire(); }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiError(503, "server_error", "the server is stopping", null, "server_busy");
        }
    }

    /**
     * What whisper refused, as the request's fault where it is, as it is in-process (fornax-api): a language it doesn't
     * know ({@code unknown language: xx}, its rc -101) is the language's, and audio too long to resample to 16 kHz
     * ({@code Audio.resample}) or with samples no sound has the file's. Anything else it refuses the server asked for
     * (a temperature, a pool's slots), so it stays a 500.
     */
    static RuntimeException transcriptionError(IllegalArgumentException e) {
        String m = String.valueOf(e.getMessage());
        if (m.startsWith("unknown language")) return ApiError.badRequest(m, "language");
        if (m.contains("sample")) return ApiError.badRequest(m, "file");
        return e;
    }

    /**
     * A language's English name in lower case, as OpenAI's verbose_json has it ("english" for "en"): fornax-api's
     * table ({@link Languages#name}), which its client reads back as a code.
     */
    static String languageName(String code) { return Languages.name(code); }

    // ---- requests and replies ----

    private String body(HttpExchange ex) throws IOException { return new String(bytes(ex), StandardCharsets.UTF_8); }

    private byte[] bytes(HttpExchange ex) throws IOException {
        String length = ex.getRequestHeaders().getFirst("Content-Length");
        long declared = -1;
        if (length != null) {
            try { declared = Long.parseLong(length.strip()); }
            catch (NumberFormatException e) { throw ApiError.badRequest("a bad Content-Length", null); }
            if (declared > maxBody) throw tooLarge();
        }
        InputStream in = ex.getRequestBody();   // left open when refused, for error() to read what is left of it
        // The room for each piece as it comes, however much is declared: one that declares a body and sends none of it
        // would otherwise keep everyone else's out.
        var out = new ByteArrayOutputStream();
        byte[] buf = new byte[64 << 10];
        for (int n; (n = in.read(buf)) != -1; ) {
            if (out.size() + (long) n > maxBody) throw tooLarge();
            hold(ex, out.size() + (long) n);
            out.write(buf, 0, n);
        }
        in.close();
        return out.toByteArray();
    }

    /** Takes room for {@code total} bytes of this request's body in all, or refuses it (503) when the server holds its fill. */
    private void hold(HttpExchange ex, long total) {
        int more = (int) (kb(total) - held.getOrDefault(ex, 0));
        if (more <= 0) return;
        if (!buffering.tryAcquire(more))
            throw new ApiError(503, "server_error", "the server is busy with other requests; retry shortly", null, "server_busy");
        held.merge(ex, more, Integer::sum);
    }

    private static long kb(long bytes) { return (bytes + 1023) >> 10; }

    /** The request body held now, in KB, across every request in hand: for tests, to wait on rather than on time. */
    int bufferedKb() { return bufferingKb - buffering.availablePermits(); }

    private ApiError tooLarge() {
        return new ApiError(413, "invalid_request_error", "the request is larger than " + maxBody / (1 << 20) + " MB", null, "request_too_large");
    }

    private void json(HttpExchange ex, int status, Object body) throws IOException {
        send(ex, status, "application/json", Json.write(body).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * A 200 whose JSON has base64 values in it, written as it is encoded and chunked ({@link Base64Json#send}); one cut
     * off once it has begun is a {@link Base64Json.Cut}, which {@link #handle} answers by closing the connection.
     */
    private void base64Json(HttpExchange ex, Object body) throws IOException {
        release(ex);
        Base64Json.send(ex, body);
    }

    private void send(HttpExchange ex, int status, String type, byte[] body) throws IOException {
        release(ex);
        ex.getResponseHeaders().set("Content-Type", type);
        boolean head = ex.getRequestMethod().equals("HEAD");
        ex.sendResponseHeaders(status, head ? -1 : body.length);
        if (!head) try (OutputStream out = ex.getResponseBody()) { out.write(body); }
    }

    /**
     * Gives back the room this request's body held, before its reply goes out: a client that has its reply may send its
     * next request at once, and must find the room free (it was given back only after the reply, and so not yet).
     */
    private void release(HttpExchange ex) {
        Integer kb = held.remove(ex);
        if (kb != null) buffering.release(kb);
    }

    /** The most of an unread request body read (and dropped) before an error reply; the JDK's own drain is the same. */
    static final int DRAIN_BYTES = 64 << 10;

    /**
     * Sends the error, unless a reply has already started; returns the status. A body the request still has unread is
     * read first, up to {@link #DRAIN_BYTES}: a reply sent over unread bytes can be lost to the reset the connection's
     * close then sends, so the client would see a reset instead of the 403 or 413. Past that, the connection closes
     * after the reply ({@code Connection: close}), and a client still sending may see the reset.
     */
    private int error(HttpExchange ex, ApiError e) {
        // a request's 409 for a model not loaded that is saved as pinned: pinned, as the listing says it (#pinned)
        if (e.model != null && Boolean.FALSE.equals(e.pinned) && pins != null && pins.saved(e.model))
            e = e.about(e.model, true);
        try {
            if (ex.getResponseCode() == -1) {
                if (!drained(ex)) ex.getResponseHeaders().set("Connection", "close");
                if ("model_failed".equals(e.code)) ex.getResponseHeaders().set("x-should-retry", "false");   // it may fail the next one too
                // a server on its way out takes no more: a client joins the next one, as it does a server gone
                else if (SERVER_STOPPING.equals(e.code)) ex.getResponseHeaders().set("x-should-retry", "false");
                // OpenAI's SDKs send a 409 again by themselves; these wait for someone to free memory or load the
                // model, not a second
                else if ("insufficient_memory".equals(e.code) || "model_not_loaded".equals(e.code))
                    ex.getResponseHeaders().set("x-should-retry", "false");
                else if (e.status == 503) ex.getResponseHeaders().set("Retry-After", "1");
                if (e.retryAfter != null) ex.getResponseHeaders().set("Retry-After", String.valueOf(e.retryAfter));
                if (e.challenge != null) ex.getResponseHeaders().set("WWW-Authenticate", e.challenge);
                json(ex, e.status, e.body());
            }
        } catch (IOException ignored) { /* the client has gone */ }
        return e.status;
    }

    /** Reads what is left of the request body, up to {@link #DRAIN_BYTES}; whether it all was. */
    static boolean drained(HttpExchange ex) {
        try {
            InputStream in = ex.getRequestBody();
            byte[] buf = new byte[8192];
            long read = 0;
            for (int n; (n = in.read(buf)) != -1; ) {
                read += n;
                if (read > DRAIN_BYTES) return false;
            }
            return true;
        } catch (IOException e) {
            return true;   // read whole already (and closed), or the client has gone: nothing to wait for
        }
    }

    private static byte[] randomBytes(int n) {
        byte[] b = new byte[n];
        ThreadLocalRandom.current().nextBytes(b);
        return b;
    }

    /** What runs the language and embedding models. Images, speech and transcription always run on their own engines. */
    public enum LanguageEngine {
        /** llama.cpp (fornax-llama): every feature, vision models included. The default. */
        LLAMA_CPP,
        /**
         * jitllm (fornax-jitllm), a Java engine on the GPU through TornadoVM: chat, streaming and embeddings. A request
         * with tools, a JSON schema, images, penalties, a logit_bias or logprobs is refused (400); vision models are llama.cpp's; one request at a time
         * per model; {@code min_p} and {@code top_k} are ignored (it samples with temperature and top-p). Needs a
         * TornadoVM SDK ({@code TORNADOVM_HOME}).
         */
        JITLLM
    }

    /**
     * A point a plugin supplies the server at, as the plugins file's line of the same name in lower case names its
     * plugin: {@code caller}, {@code decision} or {@code record} ({@link Builder#requirePlugin}).
     */
    public enum Point {
        /** Who each request is for ({@code ServerPlugin.identifier()}, {@link Builder#callerFrom}). */
        CALLER,
        /** Who may do what with which model ({@code ServerPlugin.accessPolicy()}, {@link Builder#decisionFrom}). */
        DECISION,
        /** What each request did ({@code ServerPlugin.usageRecorder()}, {@link Builder#recordFrom}). */
        RECORD;

        /** The plugin {@code s} names for this point; null for none. */
        String of(Access.Settings s) {
            return switch (this) {
                case CALLER -> s.caller();
                case DECISION -> s.decision();
                case RECORD -> s.record();
            };
        }
    }

    /** {@link org.fornax4j.NativeLibrary#require}'s shape: a test's stand-in records what a start asks of the natives. */
    @FunctionalInterface
    interface NativesRequirement {
        void require(String backend, Boolean allowCpu, String source, String libraryAdvice, String allowCpuAdvice);
    }

    /**
     * The shared server's locations ({@link org.fornax4j.api.SharedLocations}) and the hub made of them
     * ({@link Builder#effectiveHub}), for a server built for the shared server's data directory (#1273).
     */
    record Shared(org.fornax4j.api.SharedLocations locations, FornaxHub hub) {
        /**
         * Says to {@code log} what the shared server says of its locations at start, before its data directory is
         * made: an older one left behind ({@link org.fornax4j.api.SharedLocations#formerDataDir}), and
         * {@link org.fornax4j.api.SharedLocations#startNotes}; with a cache its builder was given, only what is said
         * of the machine's config and a user's config passed over, as the rest is said of the config's cache. Then, either way,
         * the GPU drivers' loading variables of this process's that aren't its {@code driver-environment}'s, and those
         * of that it lacks ({@link org.fornax4j.api.SharedLocations#ignoredDriverVariables}, #1276): its model workers
         * aren't given them, but what it loads in this process is, as no JVM can change its own environment, and so is
         * what the helper worker that lists the GPUs loads, which every runtime in the JVM shares.
         */
        void notes(Consumer<String> log) { notes(log, System::getenv); }

        /** {@link #notes(Consumer)}, with the process's environment {@code env}. */
        void notes(Consumer<String> log, java.util.function.UnaryOperator<String> env) {
            String os = System.getProperty("os.name");
            String former = locations.formerDataDir(env, os, org.fornax4j.api.internal.AccountHome.home());
            if (former != null) log.accept(former);
            if (cacheIsTheConfigs()) locations.startNotes(env, org.fornax4j.hub.FornaxHome.sharedSets()).forEach(log);
            else {
                if (locations.machineConfigNote() != null) log.accept(locations.machineConfigNote());
                if (locations.userConfigSkipped() != null) log.accept(locations.userConfigSkipped());
            }
            String drivers = locations.ignoredDriverVariables(env, true);
            if (drivers != null) log.accept("warning: " + drivers);
        }

        /**
         * Makes this JVM's natives load with the backend and CPU opt-in the shared server's config sets, through
         * {@code natives} ({@link org.fornax4j.NativeLibrary#require}), over the environment's, as the system properties
         * Fornax reads first, which its workers are given too: natives load once a JVM, so set once and never undone,
         * and refused, naming the config, where the JVM's natives already load with another backend, or a GPU build
         * already ran on the CPU and the config says {@code allow-cpu=false}. Nothing for a key the
         * config doesn't set. With them, the advice its natives' failures give, from these locations, and the JVM
         * marked the shared server's ({@link org.fornax4j.api.SharedLocations#SERVER_PROPERTY}) for its workers'.
         */
        void requireNatives(NativesRequirement natives) {
            natives.require(locations.backend(), locations.allowCpu(),
                    String.valueOf(locations.configFile() != null ? locations.configFile()
                            : org.fornax4j.api.SharedLocations.FILE),
                    locations.libraryPathAdvice(), locations.allowCpuAdvice());
        }

        private boolean cacheIsTheConfigs() {
            return org.fornax4j.api.SharedLocations.same(hub.cacheRoot(), locations.hubCache());
        }

        /**
         * Makes {@code env}, the environment of a worker the shared server's runtime starts, the shared server's, as the
         * launcher makes a detached one's ({@link org.fornax4j.api.SharedLocations#cacheEnvironment}): its model cache
         * as {@code HF_HOME}, its model folders as {@code FORNAX_MODEL_DIRS}, and none of the cache, token, Hub or
         * folder variables of the environment it was started with; a cache or folders its builder was given in their
         * place ({@code HF_HUB_CACHE}, which wins over {@code HF_HOME}). And its {@code driver-environment}, in place of
         * any GPU driver's loading variable of that environment's
         * ({@link org.fornax4j.api.SharedLocations#driverEnvironmentTo}, #1276). The hub's Hub and offline setting, the
         * builder's or the file's ({@link Builder#effectiveHub}), as {@code HF_ENDPOINT} unless it is
         * {@value FornaxHub#DEFAULT_ENDPOINT}, and {@code HF_HUB_OFFLINE=1} when offline (#1274): so a worker asks the
         * Hub its server does, or none. One the hub can't use is given as offline, as the worker couldn't use it
         * either, and the default Hub would be another.
         */
        void workerEnvironment(Map<String, String> env) {
            locations.cacheEnvironment(env);
            locations.driverEnvironmentTo(env);
            String endpointVariable = org.fornax4j.api.SharedLocations.HUB_VARIABLES.getFirst(),
                    offlineVariable = org.fornax4j.api.SharedLocations.HUB_VARIABLES.get(1);
            env.remove(endpointVariable);
            env.remove(offlineVariable);
            java.net.URI endpoint;
            try { endpoint = hub.endpoint(); }
            catch (IllegalArgumentException unusable) { endpoint = null; }
            if (endpoint != null && !endpoint.toString().equals(FornaxHub.DEFAULT_ENDPOINT))
                env.put(endpointVariable, endpoint.toString());
            if (endpoint == null || hub.offline()) env.put(offlineVariable, "1");
            if (!cacheIsTheConfigs()) env.put(org.fornax4j.api.SharedLocations.HF_CACHE_VARIABLES.getFirst(),
                    hub.cacheRoot().toString());
            List<java.nio.file.Path> dirs = hub.modelFolders().dirs();
            if (!dirs.equals(locations.modelDirs())) {
                String name = org.fornax4j.api.SharedLocations.MODEL_DIRS_VARIABLES.getFirst();
                env.remove(name);
                if (!dirs.isEmpty()) env.put(name, String.join(java.io.File.pathSeparator,
                        dirs.stream().map(java.nio.file.Path::toString).toList()));
            }
        }
    }

    /** How the server is set up. Every setting has a default: {@code FornaxServer.builder().build().start()} serves on 127.0.0.1:54154. */
    public static final class Builder {
        private String host = "127.0.0.1";
        private int port = DEFAULT_PORT;
        /** {@link #apiKey}'s, stripped; null for none. */
        private Secret apiKey;
        private java.nio.file.Path keysFile;
        private java.nio.file.Path dataDir;
        /** {@link #clientsFile}'s; null to keep the registry in memory alone. */
        private java.nio.file.Path clientsFile;
        private final Set<String> cors = new LinkedHashSet<>();
        /** Null until set, or until {@link #build} works it out from the machine ({@link Budget#ofThisMachine}). */
        private Budget budget;
        /** Negative for the default: half the budget. */
        private long pinCapBytes = -1;
        private Duration idleTimeout = ModelPool.DEFAULT_IDLE_TIMEOUT;
        private int contextSize = LocalRuntime.Settings.DEFAULT_CONTEXT;
        private int parallel = 1;
        private boolean fullWindowCache = true;
        private FornaxHub hub;
        private PullListener pulls = PullListener.logging();
        private Consumer<String> log = logger();
        private final List<String> models = new ArrayList<>();
        private long maxBodyBytes = 64L << 20;
        private long maxBufferedBytes = 256L << 20;
        private boolean allowDownloads;
        private boolean downloadRoute = true;
        private LocalRuntime.Loading loading = LocalRuntime.Loading.ON_REQUEST;
        private LanguageEngine languageEngine = LanguageEngine.LLAMA_CPP;
        private Preloading preloading;
        private boolean warmUp;
        private Engines engines;
        /** The models given to {@link #standIn}, in order. */
        private final List<Model> standIns = new ArrayList<>();
        /** Made from {@link #standIns} by {@link #build}, which checks them; null for none. */
        private StandInProvider standInProvider;
        private java.util.function.LongSupplier nanos = System::nanoTime;
        private java.time.InstantSource clock = java.time.InstantSource.system();
        private long videoStorageBytes = VideoJobs.MAX_STORED_BYTES;
        private java.nio.file.Path pluginsFile;
        /** The plugins named for the extension points, and the allowed-models file ({@link #callerFrom} and the rest). */
        private Access.Settings access = Access.Settings.NONE;
        /** The plugins given to {@link #plugin}, in order. */
        private final List<Plugins.Spec> given = new ArrayList<>();
        /** The plugins given to {@link #requirePlugin}, each with the points it is required for. */
        private final Map<String, Set<Point>> required = new LinkedHashMap<>();
        private Duration pluginStopTimeout = Plugins.STOP_TIMEOUT;
        private Duration shutdownTimeout;
        /** The routes given to {@link #route}, by path. */
        private final Map<String, AppRoute> appRoutes = new LinkedHashMap<>();
        private String voicePlugin;
        private boolean discovery;
        private boolean requireDiscovery;
        private Duration discoveryWait = Discovery.WAIT;
        private Duration announceWait = ANNOUNCE_WAIT;
        /** The machine's name for the discovery folder; null for {@link org.fornax4j.api.ServerDiscovery#hostName()}. */
        private String discoveryHost;
        private String installed = UNKNOWN_INSTALL;
        private java.util.function.Supplier<String> installedVersion = () -> null;
        /** What {@link #shared()} found, null for a server of its own, and the settings it was found for. */
        private Shared shared;
        private List<Object> sharedFor;
        /** How the shared server's start asks its natives of this JVM: {@link org.fornax4j.NativeLibrary#require}; a test's. */
        NativesRequirement natives = org.fornax4j.NativeLibrary::require;

        private Builder() {}

        /** The address to listen on (default 127.0.0.1). Another than loopback lets other machines call it: set an API key. */
        public Builder host(String host) { this.host = Objects.requireNonNull(host, "host"); return this; }

        /** The port (default {@value #DEFAULT_PORT}; 0 picks a free one, which {@link #port()} gives). */
        public Builder port(int port) {
            if (port < 0 || port > 65535) throw new IllegalArgumentException("port must be from 0 to 65535, not " + port);
            this.port = port;
            return this;
        }

        /**
         * The key every request must carry as {@code Authorization: Bearer <key>}; null or blank for none (the default).
         * Only its SHA-256 is kept, as the key named {@value ApiKeys#DEFAULT_NAME}; with a {@link #keysFile}, a request
         * may carry this key or one of the file's.
         */
        public Builder apiKey(String key) { this.apiKey = key == null || key.isBlank() ? null : Secret.of(key.strip()); return this; }

        /**
         * A file of named keys ({@link ApiKeys}, written by {@code fornax server keys add}), any of which a request may
         * carry as {@code Authorization: Bearer <key>}; null for none (the default). Its request lines are logged
         * with {@code key=NAME}. {@link #build} fails if it can't be read or is malformed (over 1 MiB included), or, on
         * POSIX, if its group or others may write it or its directory; an empty one lets no request in. While the
         * server runs, a request looks at the file again at most once a second, so a key revoked is refused from then
         * on (a request under way, such as a long streaming chat, runs to its end); a file that turns unreadable,
         * malformed or writable by others makes every request a 503 until it is good again, as does a look at it that
         * hasn't finished after 5 seconds (a stalled file system). On POSIX, a file that its group or others may read
         * is warned of in the log.
         */
        public Builder keysFile(java.nio.file.Path file) { this.keysFile = file; return this; }

        /**
         * Where the server keeps what outlasts it: the models pinned ({@code POST /v1/models/{id}/pin}), saved in
         * {@code pins.json} there after every pin and unpin, and every unload of a pinned model, and pinned again at
         * {@link #start}, before the {@link #model} models load (pins win the budget), in either {@link #loading}. A
         * saved pin that can't be honoured then (the model not on disk, or over the pin cap or the budget) is logged and
         * kept, and the server starts without it: pinned by the next load of its model (a load of it is a pin, and fails
         * as one does), or at the next start that can, or let go by an unpin or unload,
         * which answers 200 for it even when the model isn't on disk. An unreadable file is logged, and the server starts
         * with nothing pinned. A save that fails is logged, and the route still answers 200: its pin holds until the
         * server stops. And the models named by reference ({@code org/name:TAG}) that a download route fetched or a model
         * route loaded or pinned, in {@code requested.json}, served again at start, before the pins, while their files
         * are in the cache (one whose files are gone is dropped), so that a reranker or a stems model added by a client
         * stays listed and loadable without {@link #allowDownloads} ({@link SavedRequested}). Made when first saved to.
         * Null (the default) saves nothing: pins and those models last until the server stops. {@code fornax server}
         * gives it one ({@code --data-dir}). Its {@code videos} folder keeps the video jobs' mp4s, in a folder of this
         * server's own, deleted on close ({@link VideoJobs}); without a data directory they are kept in a temporary
         * directory, which on some systems is in memory (tmpfs), so give one where clips are made for real.
         */
        public Builder dataDir(java.nio.file.Path dir) { this.dataDir = dir; return this; }

        /**
         * The client registry's file (F4J-001 Rule 5.1, #1450): where the apps that register with
         * {@code POST /v1/clients} are kept, {@code clients.json}, format 1, written whole and at once, readable by the
         * account alone ({@link ClientRegistry}). {@code fornax server} gives the account's Fornax4j folder, beside the
         * install record ({@code ~/.local/share/fornax/clients.json}), or its data folder where there is none (Windows,
         * for now). An unreadable file, or one of another format, is logged, and the server starts with no apps
         * registered. Null (the default) keeps the registry in memory alone, until the server stops.
         */
        public Builder clientsFile(java.nio.file.Path file) { this.clientsFile = file; return this; }

        /**
         * Whether clients on this machine may find the server through the discovery file in this machine's folder of
         * its {@link #dataDir}, {@code <dataDir>/hosts/<host>} ({@link org.fornax4j.api.ServerDiscovery#hostDir}),
         * apart from the folders the server keeps there; off by default; {@code fornax server} turns it on unless
         * {@code --no-discovery}. With it, {@link #build} takes an exclusive lock on
         * {@code server.lock} there, held until the server has closed, so one data directory has one server on each
         * machine: when another server holds it, the build waits up to 10 seconds for that one's {@code server.json}
         * and fails with an {@link AlreadyRunningException} naming it (or saying it is starting). Once the server
         * answers, {@link FornaxServer#start} writes {@code server.json}, owner-only, with its loopback URL, port,
         * process, version, the time it started and a token made for this start, which it takes as
         * {@code Authorization: Bearer <token>} beside the {@link #apiKey} and the {@link #keysFile}'s keys (a server
         * with neither takes every request, the token's included), and answers a challenge with
         * ({@code X-Desk-Challenge}, keys or not), so a client can prove the server before sending it. The token is never
         * logged. Closing deletes the file if it still names this process. A server listening on an address other than
         * 127.0.0.1, ::1 or every interface (0.0.0.0, ::), another 127.x.y.z included, doesn't answer where clients look,
         * so it writes no file and takes no lock, and says so in the log. On POSIX the build first makes this machine's
         * folder, each missing level 0700 ({@code hosts} included), never changing a folder that is there already,
         * and fails with an {@code IOException} saying why, with the {@code chmod} that fixes it when one of this
         * user's can, when the folder or one on the way could be changed by another user, as clients take the file
         * only from a path no one else could change.
         *
         * <p>With it, a server whose {@link #dataDir} is the shared server's
         * ({@link org.fornax4j.api.SharedLocations}: {@code data-dir} in {@code shared-server.properties}, else the
         * account's default) is the shared server, and {@link #build} applies its locations (#1273), whoever builds it:
         * see {@link #effectiveHub}. Its config's {@code backend} and {@code allow-cpu} are applied to the JVM by
         * {@link FornaxServer#start}, for good, as natives load once a JVM: a JVM whose natives already load with
         * another backend refuses the start, rather than mix backends, and so does one where a GPU build already ran
         * on the CPU, for {@code allow-cpu=false}.
         *
         * @throws IllegalArgumentException at {@link #build}, when there is no {@link #dataDir}
         */
        public Builder discovery(boolean on) { this.discovery = on; return this; }

        /**
         * Whether a server that clients couldn't find by its discovery file fails rather than serves; off by default,
         * when such a server serves, its clients being those told its URL. For a server started to be found and
         * nothing else, which no one is told the URL of: {@code fornax server --detach}'s, whose starter waits for its
         * {@code server.json}. With it, {@link #build} throws an {@link IllegalArgumentException} for a {@link #host}
         * it would write no file for (one but 127.0.0.1, ::1 or every interface), and {@link FornaxServer#start}, for
         * a file it can't write, closes the server and throws an {@link IllegalStateException} saying why, where both
         * would otherwise log it and serve on.
         *
         * @throws IllegalArgumentException at {@link #build}, when {@link #discovery} isn't on
         */
        public Builder requireDiscovery(boolean on) { this.requireDiscovery = on; return this; }

        /**
         * How this server was installed, as {@code GET /v1/info}'s {@code installed} says it: the installer's name, as
         * the install record ({@code install.json}) gives it, such as {@code install.sh}, for a server whose launcher
         * is the one the record names; null or unset for {@code unknown}. {@code fornax server} sets it; an app that
         * runs a server of its own leaves it unset. A name a client could trust as more than a word is refused.
         *
         * @throws IllegalArgumentException for a name that isn't 1 to 32 lower-case letters, digits, {@code .},
         *                                  {@code +} or {@code -}
         */
        public Builder installed(String how) {
            if (how != null && !InstallRecord.installer(how))
                throw new IllegalArgumentException("installed must be an installer's name, such as install.sh, not "
                        + how);
            this.installed = how == null ? UNKNOWN_INSTALL : how;
            return this;
        }

        /**
         * The version a fresh start of the shared server would run now, as {@code GET /v1/info}'s
         * {@code installed_version} says it (#1451): asked at each request, so that it changes when the install is
         * updated while this server runs on. {@code fornax server} gives the version the install record says for
         * the launcher {@code SharedServer.installed} finds, reading files only. Null from it, anything it throws,
         * and an answer that isn't a version ({@code 0.4.16}, {@code 0.4.16-SNAPSHOT}) are said as null; the route
         * never fails for it. It should be quick, as it is asked on the request's thread. Unset, it answers null.
         */
        public Builder installedVersion(java.util.function.Supplier<String> version) {
            this.installedVersion = Objects.requireNonNull(version, "version");
            return this;
        }

        /** How long {@link #build} waits for the server holding the lock to write its file ({@link #discovery}): tests. */
        Builder discoveryWait(Duration wait) { this.discoveryWait = Objects.requireNonNull(wait, "wait"); return this; }

        /** How long {@link #start} waits for the first listing of the devices ({@link #ANNOUNCE_WAIT}): tests. */
        Builder announceWait(Duration wait) { this.announceWait = Objects.requireNonNull(wait, "wait"); return this; }

        /** The machine's name its discovery folder is named by, in place of this one's ({@link #discovery}): tests. */
        Builder discoveryHost(String host) { this.discoveryHost = Objects.requireNonNull(host, "host"); return this; }

        /**
         * The plugins file: which plugins to load ({@link org.fornax4j.api.plugin.ServerPlugin}), each
         * by name with its jar and the jar's pinned SHA-256, where its own listener binds, and its own settings
         * ({@link PluginsFile}); null (the default) loads none: the builder looks for no file of its own accord, and an
         * app that runs the server decides where its plugins come from ({@code fornax server} looks in its data
         * directory). {@link #build} reads it and loads each jar, failing, naming the plugin and its jar, for one that
         * isn't the jar pinned, packs fornax-api, or is set to listen on an address other than loopback while the
         * server has no API key; and, on POSIX, for a file, or a {@code dir} in it, that someone other than root or the
         * server's user could write, or that is on a path they could change, as for the {@link #keysFile}.
         * {@link FornaxServer#start} starts them once its models have loaded, and closing stops them before the models
         * unload. {@code /health} lists them.
         */
        public Builder plugins(java.nio.file.Path file) { this.pluginsFile = file; return this; }

        /**
         * Has the plugin {@code name} ({@link #plugins}, {@link #plugin}) say who each request is for
         * ({@code ServerPlugin.identifier()}), in place of the API keys, as the plugins file's {@code caller = NAME}
         * does; null (the default) for the keys. A plugin named that the server hasn't, or that supplies none, stops
         * {@link #build}. Asked once per request, after its {@code Host} and {@code Origin} are checked and before its
         * body is read: a 401 where it knows no one, a 503 where it fails or doesn't answer in 5 seconds. With it, a
         * video job is seen only by the caller it names for the request that made it.
         */
        public Builder callerFrom(String name) {
            access = new Access.Settings(name, access.decision(), access.record(), access.allowedModels());
            return this;
        }

        /**
         * Has the plugin {@code name} decide who may do what with which model ({@code ServerPlugin.accessPolicy()}),
         * as the plugins file's {@code decision = NAME} does; null (the default) for none. Decided once the model's name
         * is resolved and before anything is downloaded, loaded or read: a refusal is a 403 with its reason, a policy
         * that fails or doesn't answer in 5 seconds a 503.
         */
        public Builder decisionFrom(String name) {
            access = new Access.Settings(access.caller(), name, access.record(), access.allowedModels());
            return this;
        }

        /**
         * Has the plugin {@code name} record each request that decided on a model ({@code ServerPlugin.usageRecorder()}),
         * off the request's thread, as the plugins file's {@code record = NAME} does; null (the default) for none.
         */
        public Builder recordFrom(String name) {
            access = new Access.Settings(access.caller(), access.decision(), name, access.allowedModels());
            return this;
        }

        /**
         * Runs only the models the file lists ({@code fornax server --allowed-models FILE}): one to a line, each a
         * model's id as {@code GET /v1/models} lists it, or the SHA-256 of its main file ({@code #} for a comment);
         * any other is refused (403) before anything is downloaded, loaded or read, whatever a policy says, and left out
         * of the listing. Read once, by {@link #build}, which fails for a file that can't be read, is malformed, or that
         * someone other than root or the server's user could write, as for the {@link #keysFile}. Null (the default)
         * for none.
         */
        public Builder allowedModels(java.nio.file.Path file) {
            access = new Access.Settings(access.caller(), access.decision(), access.record(), file);
            return this;
        }

        /**
         * A plugin the server must have ({@code fornax server --require-plugin NAME[:POINT,...]}): given apart from the
         * {@link #plugins} file, so that a file gone missing, or one that has lost a plugin's lines, stops the server
         * rather than leaving it to run without that plugin. {@link #build} fails, naming the plugin and what is
         * missing, unless a plugin of that name is loaded (from the plugins file, or given to {@link #plugin}) and
         * named for each of {@code points} (the plugins file's {@code caller}, {@code decision} and {@code record}
         * lines, or {@link #callerFrom} and the rest); this is checked before any plugin starts or is asked for a point. A plugin's start
         * that throws fails {@link FornaxServer#start}, as every plugin's does, so a server that starts has started
         * each one. A name given again adds its points to those given before.
         *
         * @param name   the plugin's name
         * @param points the points it must be named for; empty for none, the plugin then only loaded and started
         * @throws NullPointerException     for a null name, points or point
         * @throws IllegalArgumentException for a name that isn't 1 to 64 lower-case letters, digits and hyphens,
         *                                  starting with a letter or a digit
         */
        public Builder requirePlugin(String name, Set<Point> points) {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(points, "points");
            if (!PluginsFile.NAME.matcher(name).matches())
                throw new IllegalArgumentException("a required plugin is named " + HostedPlugin.Log.oneLine(name)
                        + ": a plugin's name is from 1 to 64 lower-case letters, digits and hyphens, starting with a "
                        + "letter or a digit");
            for (Point p : points) Objects.requireNonNull(p, "point");
            required.computeIfAbsent(name, n -> java.util.EnumSet.noneOf(Point.class)).addAll(points);
            return this;
        }

        /**
         * A plugin from the embedding app's own code, run as a plugin from the {@link #plugins} file is, without a
         * jar, a pin or a plugins file. The pin is there so that a server runs only the third-party code its operator
         * chose; this code is the app's own, already in its JVM and trusted as the rest of it is, so there is nothing
         * to pin. Third-party jars still go through the plugins file.
         *
         * <p>Its name is its {@link org.fornax4j.api.plugin.ServerPlugin#name}, asked here, as a jar's is
         * asked as it loads; it must be distinct from every other plugin's, given here or in the plugins file, which
         * {@link #build} checks. From then on it is a plugin like the jars' ones, by the same code: {@link #build}
         * refuses it, as it does a jar's, when it is set to listen on an address other than loopback and the server has
         * no API key ({@link #apiKey} or {@link #keysFile}), which its {@code ctx.guard()} then requires; it starts,
         * among the others in the order of their names, once the models have loaded, with the same context
         * ({@code ctx.fornax()} over the server's models, its settings as {@code ctx.config()}); a start that throws
         * fails {@link FornaxServer#start}, naming it; and it stops before the models unload. Unlike a jar's, it has no
         * class loader of its own: it runs in its class's, as the app's other code does. Call this once for each. An
         * instance runs in one server at a time: {@link #build} refuses one that another server, not yet closed, holds
         * (the same builder's earlier one included), or whose {@code start} or {@code stop} was still running as its
         * server stopped waiting for it (10 seconds): that one is held for good.
         *
         * @param listen   where its own listener is to bind ({@code ctx.listenAddress()}), resolved; null for
         *                 {@code 127.0.0.1:0}, as a plugins file without a {@code listen} line gives
         * @param settings its own settings ({@code ctx.config()}), copied here; empty for none
         * @throws NullPointerException     for a null plugin or settings, or settings holding a null key or value
         * @throws IllegalArgumentException for a plugin whose name isn't 1 to 64 lower-case letters, digits and
         *                                  hyphens, or a listen address that isn't resolved
         */
        public Builder plugin(org.fornax4j.api.plugin.ServerPlugin plugin, InetSocketAddress listen,
                              Map<String, String> settings) {
            given.add(Plugins.Spec.given(plugin, listen, settings));
            return this;
        }

        /**
         * A route of the embedding app's own on the server's listener, beside {@code /v1}: every request to
         * {@code path}, or under it ({@code /api/voice/keys/k1} for {@code /api/voice/keys}), whatever its method, goes
         * to {@code route}, once the server's own checks have let it in: its {@code Host} check, its {@link #corsOrigin}
         * origins (a CORS preflight is answered for it) and its keys ({@link #apiKey}, {@link #keysFile}), as every
         * route of the server's is held to them. Its request line is logged as theirs are. So an app that embeds the
         * server adds an endpoint of its own on the server's port and under its keys, rather than a listener and
         * keys of its own. A plugin's endpoints stay on its own listener.
         *
         * @param path  from {@code /}, with no {@code /} at its end, {@code .} or {@code ..} segment, {@code ?} or
         *              {@code #}; not {@code /health} or {@code /v1}, nor under either, which are the server's own; and
         *              neither under another app route's path nor over one
         * @throws IllegalArgumentException for a path as above, or one given already
         */
        public Builder route(String path, AppRoute route) {
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(route, "route");
            if (!appRoutePath(path))
                throw new IllegalArgumentException("a route's path starts with /, has no empty, . or .. segment, ? or #, "
                        + "and doesn't end with /: not " + path);
            for (String own : List.of("/health", "/v1"))
                if (path.equals(own) || path.startsWith(own + "/"))
                    throw new IllegalArgumentException(path + " is the server's own: an app's route is another path");
            free(path);
            appRoutes.put(path, route);
            return this;
        }

        /** Throws unless {@code path} is neither another route's, nor under or over one (the voice routes' too). */
        private void free(String path) {
            List<String> taken = new ArrayList<>(appRoutes.keySet());
            if (voicePlugin != null) taken.add(VoiceRoutes.PATH);
            for (String p : taken)
                if (p.equals(path) || path.startsWith(p + "/") || p.startsWith(path + "/"))
                    throw new IllegalArgumentException("the route " + path + " overlaps the route " + p);
        }

        /**
         * Voice on this computer, for an app beside the server, through the plugin named {@code name}, one of its plugins
         * ({@link #plugins}, {@link #plugin}) that listens and speaks on its own loopback listener and keeps keys of its
         * own: on the server's listener, beside {@code /v1}, under the server's checks and keys as {@link #route}'s
         * are, {@code GET /api/voice} says whether that plugin can listen and speak here now ({@code {available, reason,
         * baseUrl}}: started, on loopback, a GPU here, and a speech recognition model and a voice it has), {@code POST
         * /api/voice/keys {"user"}} makes a key for that user's listen and speak sockets only ({@code 201 {keyId, key,
         * baseUrl}}; a 409 with the reason while voice isn't available) and {@code DELETE /api/voice/keys/{keyId}}
         * revokes one (204, or 404). The plugin keeps the keys, asked with the caller's own key; they open nothing on
         * {@code /v1}. A plugin that doesn't answer within the request's 4 seconds is a 502 to a POST or
         * DELETE ({@code GET /api/voice} says so in its reason). {@code fornax server
         * --voice-plugin NAME}.
         *
         * @param name the plugin's name; null or blank for none (the default)
         * @throws IllegalArgumentException when a {@link #route} is on {@code /api/voice} or under or over it; and
         *                                  {@link #build} throws one for a server without keys listening past loopback,
         *                                  where the plugin, admitting everyone, would make keys for any machine's caller
         */
        public Builder voicePlugin(String name) {
            String n = name == null || name.isBlank() ? null : name.strip();
            if (n != null && voicePlugin == null) free(VoiceRoutes.PATH);
            voicePlugin = n;
            return this;
        }

        /** Whether {@code path} may be an app route's ({@link #route}). */
        static boolean appRoutePath(String path) {
            if (path.length() < 2 || !path.startsWith("/") || path.endsWith("/")) return false;
            if (path.indexOf('?') >= 0 || path.indexOf('#') >= 0) return false;
            for (String seg : path.substring(1).split("/", -1))
                if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) return false;
            return true;
        }

        /**
         * For tests: a model of the test's own, served to the server's plugins under its {@code id()} in place of
         * Fornax's engines, so that a plugin's integration test runs a real server, and the plugin's own code
         * unchanged, without native libraries or model files. Any fornax-api model will do ({@code Chat},
         * {@code Speaker}, {@code Transcriber}, ...); give one for each model the plugin uses.
         *
         * <p>A plugin's {@code ctx.fornax()} gives each stand-in as itself: {@code transcriber(id)}, {@code speaker(id)},
         * {@code chat(id)} and the rest, as the traits it lists ({@code capabilities()}) allow (a trait it hasn't is an
         * {@code UnsupportedCapabilityException}, and an id no stand-in has an {@code UnknownModelException}, as on a
         * server with models), and {@code models()} lists them loaded, with those traits; {@code load}, {@code pin},
         * {@code unload} and {@code unpin}, with a context size or not, change nothing. With any stand-in given, the server makes no engines and loads no native library, and its own
         * {@code /v1} routes answer as a server with no models does: nothing listed, a 404 for any model named (they
         * run on the engines' own types, not fornax-api's). The server neither closes the stand-ins nor uses them
         * after it closes: they are the caller's, made and closed by it. A test whose {@code /v1} requests are to
         * run, held to a plugin's rules and records, uses {@code TestEngines} from fornax-server's test fixtures instead.
         *
         * <p>{@link #build} refuses, with an {@link IllegalArgumentException}, a model whose {@code id()} or
         * {@code capabilities()} is null, two with the same id, and stand-ins with {@link #model} models or on
         * {@code TestEngines}' builder, which would never be served.
         *
         * @throws NullPointerException for a null model
         */
        public Builder standIn(Model model) { standIns.add(Objects.requireNonNull(model, "model")); return this; }

        /** How long stopping waits for the plugins (default 10 seconds): for tests, which wait less. */
        Builder pluginStopTimeout(Duration timeout) { this.pluginStopTimeout = Objects.requireNonNull(timeout); return this; }

        /**
         * How long the close that {@code POST /v1/shutdown} starts waits for the models' loads and calls under way, as
         * {@link FornaxServer#close(Duration)} does: {@code fornax server} gives its {@code --shutdown-seconds}, as its
         * shutdown hook does. Null, the default, waits for them all, as {@link FornaxServer#close()} does.
         * {@code POST /v1/shutdown} is taken only with the discovery token, so only with {@link #discovery} on.
         */
        public Builder shutdownTimeout(Duration timeout) {
            if (timeout != null && timeout.isNegative()) throw new IllegalArgumentException("shutdownTimeout is 0 or more");
            this.shutdownTimeout = timeout;
            return this;
        }

        /** The clock the keys file's looks are timed by ({@link KeysFile}): for tests, which move it rather than sleep. */
        Builder nanos(java.util.function.LongSupplier nanos) { this.nanos = Objects.requireNonNull(nanos, "nanos"); return this; }

        /** The clock video jobs expire by ({@link VideoJobs}): for tests, which move it rather than wait an hour. */
        Builder clock(java.time.InstantSource clock) { this.clock = Objects.requireNonNull(clock, "clock"); return this; }

        /** The most the kept clips may take ({@link VideoJobs}; 2 GB by default): for tests, which make small ones. */
        Builder videoStorageBytes(long bytes) { this.videoStorageBytes = bytes; return this; }

        /**
         * An origin a web page may call from ({@code https://app.example}, or {@code http://localhost:5173}), which then
         * gets CORS headers; {@code *} allows any. Without one, a request from a web page is refused.
         */
        public Builder corsOrigin(String origin) {
            String o = Objects.requireNonNull(origin, "origin").strip();
            if (o.endsWith("/")) o = o.substring(0, o.length() - 1);
            cors.add(o);
            return this;
        }

        /**
         * The model pool's budget: loaded models' sizes, in bytes (more than 0). By default it is worked out from the
         * machine ({@link Budget#of}: its memory less the pool's floor, within what its GPU may hold; 24 GB where its
         * memory can't be read), and said at start and in {@code /health}.
         */
        public Builder budgetBytes(long bytes) {
            if (bytes <= 0) throw new IllegalArgumentException("budgetBytes must be more than 0, not " + bytes);
            this.budget = Budget.set(bytes);
            return this;
        }

        /**
         * The model pool's budget, with where it came from, as {@code /health} says it: a {@link Budget#ofThisMachine}
         * worked out already (as {@code fornax server} does, to default its pin cap from it), or one {@link Budget#set}.
         */
        public Builder budget(Budget budget) {
            this.budget = Objects.requireNonNull(budget, "budget");
            return this;
        }

        /** The budget set, else this machine's, worked out once. */
        Budget budget() {
            if (budget == null) budget = Budget.ofThisMachine();
            return budget;
        }

        /**
         * The most the pinned models may take of the budget together (default half the {@link #budgetBytes}; 0 or more,
         * and at most the budget, which {@link #build} checks): a pin past it is a 409.
         */
        public Builder pinCapBytes(long bytes) {
            if (bytes < 0) throw new IllegalArgumentException("pinCapBytes must be 0 or more, not " + bytes);
            this.pinCapBytes = bytes;
            return this;
        }

        /** How long an unused model stays loaded (default 15 minutes; null keeps it until the budget needs the room). */
        public Builder idleTimeout(Duration timeout) {
            if (timeout != null && !timeout.isPositive())
                throw new IllegalArgumentException("idleTimeout must be more than 0 (null never unloads an idle model), not " + timeout);
            this.idleTimeout = timeout;
            return this;
        }

        /**
         * Context size in tokens for language and embedding models (default 8192; 0 for the model's own). With
         * {@link LanguageEngine#JITLLM}, an embedding model's context is at most 2048 tokens, as jitllm reserves it
         * all when the model loads.
         */
        public Builder contextSize(int tokens) {
            if (tokens < 0) throw new IllegalArgumentException("contextSize must be 0 or more, not " + tokens);
            this.contextSize = tokens;
            return this;
        }

        /**
         * How many chat requests each language model runs at once (default 1). More than 1 loads it with that many
         * slots, which decode together in one batch (continuous batching), so concurrent clients share the GPU instead
         * of queueing; each slot has {@link #contextSize} tokens of its own, so the context takes that many times the
         * memory, and the pool's budget counts it (so {@code contextSize} must not be 0; {@link #build} refuses it).
         * A streaming client that falls a whole buffer behind is stopped rather than waited for, which would stall
         * every slot. Vision models, which a model with slots can't take images in yet, still run one request at a time.
         */
        public Builder parallel(int requests) {
            if (requests < 1 || requests > 256) throw new IllegalArgumentException("parallel must be from 1 to 256, not " + requests);
            this.parallel = requests;
            return this;
        }

        /**
         * Whether a sliding-window language model (gpt-oss, Gemma 2 to 4) is loaded with its window cache as large as its
         * context (default true), so that a chat keeps the start of its prompt the last request shared and reads only
         * the rest. False gives it the window's size, llama-server's default: less memory, about 1.6 GB less for gpt-oss-20b at 64K tokens and more for Gemma 3 at a long context,
         * and every prompt read whole. The budget counts what each takes. Other models are the same either way.
         */
        public Builder fullWindowCache(boolean full) { this.fullWindowCache = full; return this; }

        /**
         * Where models are found and downloaded (default {@link FornaxHub#standard()}). For the shared server
         * ({@link #discovery}), what this hub's builder was given wins, and the shared server's locations take the
         * place of the rest ({@link #effectiveHub}).
         */
        public Builder hub(FornaxHub hub) { this.hub = hub; return this; }

        /** Download progress, for a model downloaded at start or on a request's first use (default: logged). */
        public Builder pullListener(PullListener listener) { this.pulls = Objects.requireNonNull(listener); return this; }

        /**
         * Told, as {@link FornaxServer#start} loads the models given to {@link #model}, which loads next and how far its
         * load has got: for a startup progress bar.
         */
        public Builder preloading(Preloading listener) { this.preloading = Objects.requireNonNull(listener); return this; }

        /**
         * Whether {@link FornaxServer#start}, once it has loaded the models given to {@link #model} and pinned the saved
         * pins again, runs one small request on each of them (a one-token chat, a second of silence transcribed, a short
         * sentence spoken, one image in one step, and so on), logging each one's time, before it answers requests: so
         * that the first client's request doesn't pay the engine's first-run costs, which loading alone doesn't (on
         * Vulkan, Whisper's first partial took about 0.78 s cold against 0.62 s warm). Songs, video, image edits, stems
         * and detectors get none, as their smallest request is no small one, nor does a model the start unloaded again to
         * make room for a later one, which a warm-up would load again. A warm-up that fails fails the start.
         * Default false: the start takes no longer than the loads.
         */
        public Builder warmUp(boolean warmUp) { this.warmUp = warmUp; return this; }

        /**
         * A line per request, and models loading (default: {@code System.Logger} {@code org.fornax4j.server}, INFO):
         * called from many threads at once, the plugins' own among them, and after {@link FornaxServer#close()} by a
         * plugin's thread still running.
         */
        public Builder log(Consumer<String> log) { this.log = Objects.requireNonNull(log); return this; }

        /**
         * A model to download and load at start: a catalogue alias ({@code qwen3-4b}), an {@code org/name[:TAG]}
         * reference or a path. The first chat model answers requests that name none (the first reranker, reranking
         * requests that name none; the first stems model, stem separation's). A reference or path is loaded for stem
         * separation when its GGUF header is stems.cpp's, for reranking when its header's pooling type is rank, for
         * embeddings when it says it is an embedding model, and for chat when the type says otherwise; with no pooling
         * type, for embeddings when its name says "embed", else for chat, but for an embedding or reranking model's
         * encoder (BERT and the like), which pools nothing then and is refused (#748); and before it is downloaded, with
         * no header to read, for stem separation when its name says "demucs", for reranking when it says "rerank".
         */
        public Builder model(String model) { models.add(Objects.requireNonNull(model, "model").strip()); return this; }

        /**
         * Whether a request may name any model Fornax can load (a catalogue alias, an {@code org/name[:TAG]} reference
         * or a path), downloading it the first time (default false: only the {@link #model} models and catalogue models
         * already downloaded, as anyone who can call the server could otherwise fill its disk).
         */
        public Builder allowDownloads(boolean allow) { this.allowDownloads = allow; return this; }

        /**
         * Whether a client may download a model to the server's cache with {@code POST /v1/models/{id}/download}
         * (default true): off for a host that manages its models another way, where the route answers 404
         * ({@code download_route_off}) and {@code /health} says {@code "downloads": false}. Unlike
         * {@link #allowDownloads}, which lets any request fetch the model it names unasked, the route is an explicit
         * action, keyed as the other model routes are.
         */
        public Builder downloadRoute(boolean on) { this.downloadRoute = on; return this; }

        /**
         * Whether a request loads the model it names (default {@link LocalRuntime.Loading#ON_REQUEST}), or only
         * {@code POST /v1/models/{id}/load} and {@code /pin} load one ({@link LocalRuntime.Loading#EXPLICIT}): then a
         * request for a model on disk but not loaded is a 409 ({@code model_not_loaded}) that says its size, and nothing
         * is loaded or downloaded for it, {@link #allowDownloads} or not. A request for a model being loaded waits for
         * that load. The {@link #model} models are still loaded at start. For a host sharing the machine with other work,
         * so that no client quietly loads a large model. {@code /health} says which ({@code "load"}).
         */
        public Builder loading(LocalRuntime.Loading loading) {
            this.loading = Objects.requireNonNull(loading, "loading");
            return this;
        }

        /** What runs the language and embedding models (default {@link LanguageEngine#LLAMA_CPP}). */
        public Builder languageEngine(LanguageEngine engine) { this.languageEngine = Objects.requireNonNull(engine, "engine"); return this; }

        /** The largest request body taken (default 64 MB: an image or a WAV file in it). */
        public Builder maxBodyBytes(long bytes) {
            if (bytes <= 0) throw new IllegalArgumentException("maxBodyBytes must be more than 0, not " + bytes);
            this.maxBodyBytes = bytes;
            return this;
        }

        /**
         * The most request body held in memory at once, across every request in hand (default 256 MB; at least
         * {@link #maxBodyBytes}). A request's body is read whole before it waits for its model, and kept until it is
         * answered, so many large ones at once could fill the heap: past this, a request is answered
         * {@code 503 server_busy} with {@code Retry-After} rather than queued (with a {@code Content-Length},
         * before any of its body is read).
         */
        public Builder maxBufferedBytes(long bytes) {
            if (bytes <= 0) throw new IllegalArgumentException("maxBufferedBytes must be more than 0, not " + bytes);
            this.maxBufferedBytes = bytes;
            return this;
        }

        /**
         * The runtime's settings, its every choice from this builder: the in-process providers and the language models
         * then find and keep models as the server's options say ({@link ProviderEngines}).
         */
        LocalRuntime.Settings settings() {
            long budgetBytes = budget().bytes();
            return new LocalRuntime.Settings(effectiveHub(), budgetBytes,
                    pinCapBytes < 0 ? budgetBytes / 2 : pinCapBytes, idleTimeout, contextSize, parallel, fullWindowCache, models,
                    allowDownloads, loading, LocalRuntime.EMBEDDINGS, LocalRuntime.EMBEDDING_SHA256,
                    ProviderEngines.wording(loading), pulls, log);
        }

        /**
         * A test's engines instead of Fornax's. A {@link ProviderEngines} loads the models its settings start with at
         * {@link FornaxServer#start}, as the server's own do.
         */
        Builder engines(Engines engines) { this.engines = engines; return this; }

        /**
         * Reads the {@link #keysFile} and binds the port (failing here if it is in use); {@link FornaxServer#start}
         * downloads, loads and serves. With {@link #discovery}, takes the data directory's lock first.
         *
         * @throws IllegalArgumentException as well for a keys file that can't be read or is malformed, with the reason
         * @throws AlreadyRunningException  with {@link #discovery}, when another server holds the data directory
         * @throws IllegalArgumentException  with {@link #requireDiscovery}, for a {@link #host} it would write no
         *                                   discovery file for
         */
        public FornaxServer build() throws IOException {
            // here, before the server makes its model pool, whose reaper thread a refused build would leave running
            if (pinCapBytes > budget().bytes())
                throw new IllegalArgumentException("pinCapBytes (" + pinCapBytes + ") can't be more than budgetBytes ("
                        + budget().bytes() + (budget().source() == Budget.Source.SET ? "" : ", " + budget().reason())
                        + "): pinned models are kept within the budget");
            // before the plugins load: a stand-in refused leaves no copy of their jars behind
            standInProvider = null;
            if (!standIns.isEmpty()) {
                if (engines != null)
                    throw new IllegalArgumentException("a server on a test's engines serves its plugins those engines' models, "
                            + "so its stand-ins would never be served: name the models the engines have instead");
                if (!models.isEmpty())
                    throw new IllegalArgumentException("a server with stand-ins serves no model of its own, so it can't start with "
                            + models + ": give the plugin a stand-in for each model it uses instead");
                standInProvider = new StandInProvider(standIns);
            }
            if (engines == null && parallel > 1 && contextSize == 0)
                throw new IllegalArgumentException("parallel needs each slot's context size: set contextSize (not 0)");
            if (engines == null && parallel > 1 && languageEngine == LanguageEngine.JITLLM)
                throw new IllegalArgumentException("parallel is for llama.cpp; jitllm answers one request at a time per model");
            // jitllm's TornadoVM SDK is checked before any model is downloaded
            if (engines == null && standInProvider == null && languageEngine == LanguageEngine.JITLLM)
                org.fornax4j.jitllm.JitLlmModel.checkRuntime();
            Shared shared = shared();
            // said before the lock makes the data directory, so an older one is told apart from it; as fornax server did
            if (shared != null) shared.notes(log);
            Discovery found = discovery();
            try { return new FornaxServer(this, found, shared); }
            catch (IOException | RuntimeException | Error e) {
                if (found != null) found.release();
                throw e;
            }
        }

        /**
         * The hub the server finds and downloads models with: {@link #hub}'s, else {@link FornaxHub#standard()}; and for
         * the shared server ({@link #discovery} on, and the {@link #dataDir} the shared server's, #1273), that hub
         * with each of the cache, token, fine-tune sets and model folders its builder wasn't given taken from the shared
         * server's locations ({@link FornaxHub#forSharedUnlessGiven}): {@code model-cache} (its {@code hub} folder) and
         * its {@code token} file, the account's sets ({@link org.fornax4j.hub.FornaxHome#sharedSets}, whatever its
         * {@code data-dir}), and {@code model-dirs}, from {@code shared-server.properties}, else
         * the account's defaults, never the environment's ({@code HF_HOME}, {@code HF_TOKEN},
         * {@code FORNAX_MODEL_DIRS}, ...); and unless the hub's builder was given them, the Hub and offline setting
         * of the file's {@code hub-endpoint} and {@code offline}, else {@value FornaxHub#DEFAULT_ENDPOINT}, online, never
         * {@code HF_ENDPOINT} or {@code HF_HUB_OFFLINE} (#1274). So what is set here wins, then the file, then the
         * default; and the data directory
         * named here, which is what makes the server the shared one or not. For an app that downloads a server's models
         * before it builds it ({@code fornax server -m}). Reads the shared server's config, once for these settings; a
         * config that isn't taken, or an account whose home the OS can't give, is said in the {@link #log} as a warning,
         * and the server is one of its own.
         */
        public FornaxHub effectiveHub() {
            Shared shared = shared();
            return shared != null ? shared.hub() : hub != null ? hub : FornaxHub.standard();
        }

        /**
         * The shared server's locations and hub when this is the shared server, else null; worked out once for the
         * settings it depends on ({@link #discovery}, {@link #dataDir}, {@link #hub}), so that a config that isn't taken
         * is said once.
         */
        private Shared shared() {
            List<Object> key = java.util.Arrays.asList(discovery, dataDir, hub);
            if (key.equals(sharedFor)) return shared;
            org.fornax4j.api.SharedLocations l = discovery && dataDir != null
                    ? org.fornax4j.api.SharedLocations.forServer(dataDir, org.fornax4j.api.SharedLocations::resolve, log) : null;
            shared = l == null ? null : new Shared(l, (hub != null ? hub : FornaxHub.standard()).forSharedUnlessGiven(
                    l, org.fornax4j.hub.FornaxHome.sharedSets()));
            sharedFor = key;
            return shared;
        }

        /**
         * The data directory's lock, last of the checks, so that a refused build never holds it ({@link #discovery});
         * null without discovery, or for a server that won't answer at a URL a client takes: {@code 127.0.0.1} or
         * {@code [::1]}, the only hosts a reader accepts ({@link org.fornax4j.api.ServerDiscovery#read}). Listening on
         * every interface counts, as it answers on 127.0.0.1 too; another 127.x.y.z doesn't.
         */
        private Discovery discovery() throws IOException {
            if (requireDiscovery && !discovery)
                throw new IllegalArgumentException("requireDiscovery needs discovery on, which writes the file: "
                        + "set discovery(true)");
            if (!discovery) return null;
            if (dataDir == null)
                throw new IllegalArgumentException("discovery needs a data directory, where its server.json is written: set dataDir");
            InetAddress address = InetAddress.getByName(host);
            boolean literal = address.isAnyLocalAddress() || address.isLoopbackAddress()
                    && (address instanceof java.net.Inet6Address || "127.0.0.1".equals(address.getHostAddress()));
            if (literal)
                return Discovery.take(dataDir, discoveryHost != null ? discoveryHost
                        : org.fornax4j.api.ServerDiscovery.hostName(), discoveryWait);
            if (requireDiscovery)
                throw new IllegalArgumentException("a server that clients must find by its "
                        + org.fornax4j.api.ServerDiscovery.FILE_NAME + " can't listen on " + host + ", where it writes "
                        + "none: clients look for it at 127.0.0.1 or ::1, so listen there or on every interface "
                        + "(0.0.0.0)");
            log.accept("not writing " + org.fornax4j.api.ServerDiscovery.FILE_NAME + ": listening on " + host
                    + ", not 127.0.0.1 or ::1, the server doesn't answer where clients look; clients find it by its URL");
            return null;
        }

        private static Consumer<String> logger() {
            System.Logger l = System.getLogger("org.fornax4j.server");
            return s -> l.log(System.Logger.Level.INFO, s);
        }
    }
}
