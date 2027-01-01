package org.fornax4j.cli;

import org.fornax4j.Budget;
import org.fornax4j.LocalRuntime;
import org.fornax4j.api.ServerDiscovery;
import org.fornax4j.api.SharedLocations;
import org.fornax4j.api.SharedServer;
import org.fornax4j.api.internal.AccountHome;
import org.fornax4j.api.internal.InstallRecord;
import org.fornax4j.cli.Args.UsageException;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.internal.StdinEnd;
import org.fornax4j.server.AlreadyRunningException;
import org.fornax4j.server.FornaxServer;

import java.io.IOException;
import java.io.PrintStream;
import java.net.BindException;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * {@code fornax server}: Fornax's engines behind an OpenAI-compatible HTTP API ({@link FornaxServer}). On Linux and macOS
 * its core dumps are off ({@link Main#main}), unless {@code FORNAX_CORE_DUMPS=on}
 * ({@link org.fornax4j.CoreDumps#offForThisServer}).
 */
final class Server {
    static final Set<String> OPTIONS = Set.of("model", "port", "host", "api-key", "keys", "cors", "budget-gb", "pin-cap-gb", "load", "data-dir", "ctx", "idle-minutes", "parallel", "engine", "progress-file", "shutdown-seconds", "plugins", "voice-plugin", "allowed-models", "require-plugin",
            Detach.WAIT_OPTION);
    static final Set<String> FLAGS = Set.of("allow-downloads", "no-download-route", "exit-on-stdin-eof", "warm-up", "no-discovery",
            Detach.FLAG,
            Fit.NO_FULL_WINDOW_CACHE);
    static final Map<String, String> SHORT = Map.of("m", "model");

    static final String USAGE = """
            usage: fornax server [-m MODEL]... [options]
                   fornax server keys add|revoke|list ...   (API keys: fornax server keys --help)
                   fornax server stop [--data-dir DIR] [--wait N]   (stops the running server: fornax server stop --help)

            Serves models over an OpenAI-compatible HTTP API, for any OpenAI client, agent framework or tool:
              POST /v1/chat/completions (streaming, tools, JSON schemas, images for a vision model)
              GET  /v1/models
              POST /v1/embeddings          (%s, or an embedding GGUF)
              POST /v1/rerank              (documents scored against a query, best first: %s, or a reranker GGUF)
              POST /v1/images/generations  (b64_json PNGs)
              POST /v1/images/edits        (PNG or JPEG images edited as a prompt says, multipart; b64_json PNGs)
              POST /v1/audio/speech        (WAV)
              POST /v1/audio/transcriptions (a WAV file)
              POST /v1/audio/stems         (a WAV file split into stems by a stems.cpp GGUF such as HTDemucs,
                                           each a base64 WAV; at most 15 minutes)
              POST /v1/audio/songs         (a song from a style and lyrics by a catalogue song set, ACE-Step or
                                           YuE2, as a base64 WAV)
              POST /v1/videos              (a clip with sound by a catalogue video set, LTX-2.5, as a job: poll
                                           GET /v1/videos/ID, then GET /v1/videos/ID/content for its mp4; needs
                                           ffmpeg, and about 45 GB of --budget-gb)
              POST /v1/detections          (boxes round the things in a PNG or JPEG, by a catalogue detection set:
                                           what labels name, by Grounding DINO, or with no labels what
                                           Florence-2 finds and names; needs ONNX Runtime's library: GET /health says)

            The -m models are downloaded if need be, and loaded, before it starts; the first chat one answers
            requests that name no model. A request may also name a catalogue model already downloaded, or any GGUF
            in the Hugging Face cache by org/name:TAG, which is loaded on first use and kept loaded within
            --budget-gb; any other is refused (404) unless
            --allow-downloads lets a request name any model (an alias, org/name:TAG or a path), downloaded on first use.
            With --load explicit, a request loads nothing: load models first with POST /v1/models/ID/load or /pin.
            POST /v1/models/ID/download downloads a model to the cache (an alias or org/name:TAG), with its progress
            in GET /v1/models; DELETE stops it.

              -m, --model M        a model to load at start (repeat for more): an alias, org/name:TAG or a path
              --warm-up            once the -m models (and the saved pins) are loaded, run one small request on
                                   each (a one-token chat, a second of silence transcribed, a short sentence
                                   spoken, one image in one step) before serving, so the first client's request
                                   doesn't pay the engine's first-run costs; logs each one's time. Songs, video,
                                   image edits, stems and detectors get none
              --port N             default %d
              --host ADDR          default 127.0.0.1 (this machine only); 0.0.0.0 for every interface, with an API key
              --api-key K          require Authorization: Bearer K (default FORNAX_API_KEY, if set)
              --keys FILE          take the named keys in FILE, made with fornax server keys add (default
                                   FORNAX_KEYS_FILE, if set); with --api-key, either works
              --cors ORIGIN        let web pages from ORIGIN call it (repeat for more; * for any)
              --plugins FILE       load the plugins FILE lists, each jar pinned by its SHA-256, into this process,
                                   sharing its models (default: plugins/plugins.properties in --data-dir, if it
                                   is there); the file and its folders must be root's or the server's user's,
                                   written by no one else; see the server guide's Plugins
              --require-plugin NAME[:POINT,...]
                                   refuse to start unless the plugin NAME is loaded, starts, and is the one the
                                   plugins file names for each POINT (caller, decision or record); repeat for more
              --allowed-models F   run only the models the file F lists: one to a line, each a model's id as
                                   GET /v1/models lists it, or the SHA-256 of its main file (# for a comment);
                                   others are refused (403) before anything loads; read once, at start; the file
                                   and its folders must be root's or the server's user's, written by no one else
              --voice-plugin NAME  serve voice on this computer through the plugin NAME (one that listens and
                                   speaks): GET /api/voice, and voice-only keys per user at /api/voice/keys,
                                   beside /v1 and under its keys; see the server guide's Plugins
              --budget-gb N        memory for loaded models: their files and the KV caches of llama.cpp chat
                                   models, Qwen3-ASR and LFM3-Audio (default: this machine's memory less the
                                   free-memory floor, within what its GPU may hold; 24 where it can't be read)
              --pin-cap-gb N       the most of --budget-gb pinned models may take together (default half of it;
                                   at most all of it)
              --load WHEN          on-request (default): a request naming a model not loaded loads it; explicit:
                                   it is refused (409) and only POST /v1/models/ID/load or /pin load a model, so no
                                   client quietly loads a large one (the -m models still load at start)
              --data-dir DIR       where the pinned models, and those downloaded or loaded by reference, are saved,
                                   to come back at the next start (default FORNAX_DATA_DIR, if set, else the
                                   shared server's: data-dir in the machine's or the user's
                                   shared-server.properties, else %s);
                                   its videos folder keeps the video jobs' mp4s, a folder per server, deleted
                                   when it stops (or at a later start, if it didn't stop cleanly). The shared
                                   server's models are in its config's model-cache (default
                                   ~/.cache/huggingface), never this command's HF_HOME or HF_HUB_CACHE
              --idle-minutes N     unload a model unused this long (default 15; 0 = never)
              --ctx N              context size for language and embedding models (default 8192; 0 = the model's own;
                                   jitllm's embedding models: at most 2048)
              --parallel N         chat requests each language model answers at once, decoded together in one batch
                                   (default 1); each gets its own --ctx, which --budget-gb counts. Vision models: 1
              --no-full-window-cache
                                   give a sliding-window model (gpt-oss, Gemma 2 to 4) a window cache of the window's
                                   size, not its context's: less memory (about 1.6 GB less for gpt-oss-20b at 64K
                                   tokens), but each request reads its whole prompt again, where with the full cache
                                   (the default) one that starts as the last did reads only the rest
              --engine E           what runs language and embedding models: llama.cpp (default) or jitllm, a Java
                                   engine on the GPU through TornadoVM (needs TORNADOVM_HOME; no tools, JSON
                                   schemas, images, --parallel or BERT embedding models such as bge-m3)
              --allow-downloads    let a request name any model, downloading it on first use (default: only the -m
                                   models and models already downloaded: catalogue models, and GGUFs in the cache
                                   by org/name:TAG); with --load explicit, any model on disk, as nothing is
                                   downloaded then but the -m models
              --no-download-route  refuse POST /v1/models/ID/download (404): for a host that manages its models
                                   another way
              --exit-on-stdin-eof  stop when stdin ends: for a program that starts the server with a pipe to its
                                   stdin, which closes when that program ends, however it ends. A terminal,
                                   /dev/null or a file as stdin is refused (Linux and macOS)
              --detach             start the server apart from this command, which waits until it serves, prints
                                   its URL, then pid N, and exits: 0 serving, 3 one running already (naming it),
                                   4 still starting after --wait, 1 it failed (the end of its log shown). The
                                   server goes on after whatever started it ends: through the user unit or launchd
                                   agent installed for this version line when no other option is given, else
                                   systemd-run --user (Linux), else in a session of its own, SIGHUP ignored. Its
                                   output is appended to server.log beside server.json (an installed unit's goes
                                   where the unit says), set aside as server.log.1 past 10 MiB. Linux and macOS;
                                   not with --exit-on-stdin-eof or --no-discovery. fornax server stop stops it
              --wait N             how long --detach waits for the server to serve, in seconds (default 120)
              --shutdown-seconds N how long stopping (Ctrl-C, a signal, --exit-on-stdin-eof, fornax server stop)
                                   waits for a model's load or call under way before it exits anyway, naming the
                                   model in the log (default 10)
              --progress-file F    write how far startup has got to F, replaced whole at each step, for a program
                                   that shows a bar: {"schema":1,"done":D,"next":N}, 0 <= D <= N <= 1; D = N = 1
                                   just before the URL is printed
              --no-discovery       don't write server.json in --data-dir, the file apps on this machine find the
                                   server by (its URL and a token it takes as a key), and don't take the data
                                   directory's lock: for a server run privately, such as a second one on purpose.
                                   Without it, a second server for the same --data-dir exits with code 3, naming
                                   the one running

            curl -s localhost:%d/v1/chat/completions -d '{"messages":[{"role":"user","content":"Hi"}]}'"""
            .formatted(String.join(", ", LocalRuntime.EMBEDDINGS.keySet()),
                    String.join(", ", LocalRuntime.RERANKERS.keySet()), FornaxServer.DEFAULT_PORT, defaultDataDirWords(),
                    FornaxServer.DEFAULT_PORT);

    /**
     * The JDK HTTP server's limits on slow clients, which it reads once per JVM, when its classes load, so they are set
     * as the {@code fornax} command starts ({@link Main#main}), not by the library: a client gets 120 seconds to send its
     * request (headers and body), and the server takes 512 connections at once, a dribbling client otherwise holding a
     * thread and a connection forever. No limit on answering ({@code sun.net.httpserver.maxRspTime}): that clock runs
     * from the request read to the reply's end, so it would cut off a long stream, or a request waiting for a model to
     * load. A {@code -D} in {@code FORNAX_OPTS} or {@code JAVA_OPTS} wins.
     */
    static final Map<String, String> HTTP_LIMITS = Map.of("sun.net.httpserver.maxReqTime", "120", "jdk.httpserver.maxConnections", "512");

    static void httpLimits() {
        HTTP_LIMITS.forEach((k, v) -> { if (System.getProperty(k) == null) System.setProperty(k, v); });
    }

    /**
     * The exit code for a server that didn't start because another holds its data directory ({@link AlreadyRunningException}):
     * not 1, so that an app that starts a server to share can tell "join the one there" from a failure (#939).
     */
    static final int ALREADY_RUNNING = 3;

    /** The environment variable that sets {@code --data-dir}'s default. */
    static final String DATA_DIR_ENV = ServerDiscovery.DATA_DIR_ENV;

    /**
     * {@code --data-dir}, else what a client looks in ({@link ServerDiscovery#dataDir}: {@value #DATA_DIR_ENV} if set
     * and not blank, else the platform's place for an application's own data), read from {@code env}, the
     * environment this command was given: the server and its clients find the discovery file by the same rule.
     */
    static Path dataDir(Args a, java.util.function.UnaryOperator<String> env) {
        String dir = a.option("data-dir", null);
        if (dir != null && dir.isBlank()) throw new UsageException("--data-dir needs a directory");
        return dir != null ? Path.of(dir)
                : ServerDiscovery.dataDir(env, System.getProperty("os.name"), AccountHome::home);
    }

    /**
     * The shared server's locations ({@link SharedLocations}) when this server is the shared one: discovery on
     * ({@code noDiscovery} false: a server run privately is never it) and its data directory the shared server's,
     * named or not (a link to it counts); else null, for a server of its own, whose cache is this command's
     * environment's. For {@code --detach}, which starts the server with the shared server's environment; a server run
     * here applies them itself ({@link FornaxServer.Builder#build}). A config that isn't taken fails the start only
     * where the data directory could be the shared one, so here only for a {@code named} one ({@code --data-dir},
     * {@value #DATA_DIR_ENV}): that server isn't the shared one, as far as can be told, so it is said once on
     * {@code err} and the server starts as one of its own ({@link SharedLocations#forServer}). An unnamed one has
     * failed already, in {@link #dataDir}.
     */
    static SharedLocations shared(boolean noDiscovery, boolean named, Path dataDir,
            java.util.function.Supplier<SharedLocations> resolve, PrintStream err) {
        if (noDiscovery) return null;
        if (named) return SharedLocations.forServer(dataDir, resolve, line -> err.println("[fornax] " + line));
        SharedLocations l = resolve.get();
        return l.isShared(dataDir) ? l : null;
    }

    /** {@link SharedLocations#formerDataDir}: an older data directory left behind, here said before it is detached. */
    static String formerDataDir(SharedLocations shared, java.util.function.UnaryOperator<String> env, String os,
            String home) {
        return shared.formerDataDir(env, os, home);
    }

    /**
     * What the shared server says at start, here said before it is detached: what is said of the machine's config, skipped
     * or taken from this account's copy ({@link SharedLocations#machineConfigNote}, #1269), a user's config passed over, and what of
     * this command's environment the launcher isn't given ({@link SharedLocations#launcherNotes}: the GPU drivers'
     * loading variables and {@code HOME} among them, #1276, which the detached server can't say, as it never sees
     * them).
     */
    static List<String> sharedNotes(SharedLocations shared, java.util.function.UnaryOperator<String> env, Path sets) {
        List<String> notes = new java.util.ArrayList<>();
        if (shared.machineConfigNote() != null) notes.add(shared.machineConfigNote());
        if (shared.userConfigSkipped() != null) notes.add(shared.userConfigSkipped());
        notes.addAll(shared.launcherNotes(env, sets, System.getProperty("os.name"), AccountHome::home));
        return notes;
    }

    /** The default data directory, as the usage says it for this platform. */
    private static String defaultDataDirWords() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return os.startsWith("mac") ? "~/Library/Application Support/fornax/server"
                : os.startsWith("windows") ? "~\\AppData\\Local\\fornax\\server" : "~/.local/share/fornax/server";
    }

    /** Where the plugins file is unless {@code --plugins} says: in the data directory ({@link #pluginsFile}). */
    static final Path DEFAULT_PLUGINS = Path.of("plugins", "plugins.properties");

    /**
     * The plugins file to load: {@code --plugins}'s, else {@link #DEFAULT_PLUGINS} in {@code dataDir} if it is there,
     * else none. A fixed place, as a server's plugins folder usually is, so an operator who installs plugins doesn't
     * also have to change how the server is started; the server checks it as it checks any plugins file, so the file
     * and its folders must be root's or the server's user's. "There" counts a link that leads nowhere, and a file
     * that can't be looked for (a folder on the way the server's user can't search), each then refused with the reason
     * rather than skipped: whoever made it meant a plugins file to load.
     */
    static Path pluginsFile(String option, Path dataDir) {
        if (option != null) return Path.of(option);
        Path file = dataDir.resolve(DEFAULT_PLUGINS);
        return Files.notExists(file, LinkOption.NOFOLLOW_LINKS) ? null : file;
    }

    /**
     * {@code --require-plugin NAME[:POINT,...]}, each given, required of {@code b}
     * ({@link FornaxServer.Builder#requirePlugin}): returns the plugins the server must have, each with the points it
     * must be named for, a name given again with the points of both.
     *
     * @throws UsageException for an empty name, a name that isn't a plugin's, or a point that isn't one
     */
    static Map<String, Set<FornaxServer.Point>> requirePlugins(Args a, FornaxServer.Builder b) {
        Map<String, Set<FornaxServer.Point>> required = new LinkedHashMap<>();
        for (String given : a.all("require-plugin")) {
            int colon = given.indexOf(':');
            String name = (colon < 0 ? given : given.substring(0, colon)).strip();
            if (name.isEmpty()) throw new UsageException("--require-plugin needs a plugin's name: NAME[:POINT,...]");
            Set<FornaxServer.Point> points = EnumSet.noneOf(FornaxServer.Point.class);
            if (colon >= 0)
                for (String word : given.substring(colon + 1).split(",", -1)) {
                    String w = word.strip().toLowerCase(Locale.ROOT);
                    try { points.add(FornaxServer.Point.valueOf(w.toUpperCase(Locale.ROOT))); }
                    catch (IllegalArgumentException e) {
                        throw new UsageException("--require-plugin " + given + ": a point is caller, decision or record, "
                                + "not '" + w + "'");
                    }
                }
            try { b.requirePlugin(name, points); }
            catch (IllegalArgumentException e) { throw new UsageException("--require-plugin " + given + ": " + e.getMessage()); }
            required.computeIfAbsent(name, n -> EnumSet.noneOf(FornaxServer.Point.class)).addAll(points);
        }
        return required;
    }

    /** {@code --load}: {@code on-request} (the default) or {@code explicit}. */
    static LocalRuntime.Loading loading(Args a) {
        String l = a.option("load", "on-request").strip().toLowerCase(Locale.ROOT);
        return switch (l) {
            case "on-request" -> LocalRuntime.Loading.ON_REQUEST;
            case "explicit" -> LocalRuntime.Loading.EXPLICIT;
            default -> throw new UsageException("--load must be on-request or explicit, not " + l);
        };
    }

    static int run(Args a, FornaxHub hub, PrintStream out, PrintStream err) throws IOException {
        if (!a.positional().isEmpty()) throw new UsageException("give models with -m (fornax server -m qwen3-4b), not " + a.positional());
        boolean detach = a.has(Detach.FLAG);
        if (detach) Detach.check(a, System.getProperty("os.name"));
        Duration wait = Detach.waitOption(a);
        int port = a.intOption("port", FornaxServer.DEFAULT_PORT);
        if (port < 0 || port > 65535) throw new UsageException("--port must be from 0 to 65535");
        String host = a.option("host", "127.0.0.1");
        String key = a.option("api-key", System.getenv("FORNAX_API_KEY"));
        String keys = a.option("keys", blankAsNone(System.getenv(Keys.ENV)));
        if (keys != null && keys.isBlank()) throw new UsageException("--keys needs a file");
        String plugins = a.option("plugins", null);
        if (plugins != null && plugins.isBlank()) throw new UsageException("--plugins needs a file");
        String allowedModels = a.option("allowed-models", null);
        if (allowedModels != null && allowedModels.isBlank()) throw new UsageException("--allowed-models needs a file");
        String voicePlugin = a.option("voice-plugin", null);
        if (voicePlugin != null && voicePlugin.isBlank()) throw new UsageException("--voice-plugin needs a plugin's name");
        // not given: worked out from this machine, as the server's own default is, and said at start
        Budget chosen = a.option("budget-gb", null) == null ? Budget.ofThisMachine() : null;
        if (chosen == null) {
            float gb = a.floatOption("budget-gb", 24);
            if (!(gb > 0) || (long) (gb * (1L << 30)) <= 0) throw new UsageException("--budget-gb must be more than 0");
            chosen = Budget.set((long) (gb * (1L << 30)));
        }
        // in bytes, as the server holds them: a pin cap at the budget is never refused for a float's rounding
        float pinCapGb = a.floatOption("pin-cap-gb", 0);
        if (!(pinCapGb >= 0)) throw new UsageException("--pin-cap-gb must be 0 or more");
        long pinCap = a.option("pin-cap-gb", null) == null ? chosen.bytes() / 2 : (long) (pinCapGb * (1L << 30));
        if (pinCap > chosen.bytes())
            throw new UsageException("--pin-cap-gb can't be more than --budget-gb (" + (chosen.source() == Budget.Source.SET
                    ? a.option("budget-gb", null) : chosen.describe()) + "): pinned models are kept within the budget");
        var loading = loading(a);
        Path dataDir = dataDir(a, System::getenv);
        int idle = a.intOption("idle-minutes", 15);
        if (idle < 0) throw new UsageException("--idle-minutes must be 0 or more");
        int shutdown = a.intOption("shutdown-seconds", 10);
        if (shutdown < 0) throw new UsageException("--shutdown-seconds must be 0 or more");
        int ctx = a.intOption("ctx", 8192);
        if (ctx < 0) throw new UsageException("--ctx must be 0 or more");
        int parallel = a.intOption("parallel", 1);
        if (parallel < 1 || parallel > 256) throw new UsageException("--parallel must be from 1 to 256");
        if (parallel > 1 && ctx == 0) throw new UsageException("--parallel needs a context size for each request: --ctx N, not 0");
        var engine = Chat.engine(a) == Chat.Engine.JITLLM ? FornaxServer.LanguageEngine.JITLLM : FornaxServer.LanguageEngine.LLAMA_CPP;
        if (parallel > 1 && engine == FornaxServer.LanguageEngine.JITLLM)
            throw new UsageException("--parallel is for llama.cpp; jitllm answers one request at a time per model");
        boolean terminal = Main.terminal();

        var b = FornaxServer.builder().host(host).port(port).apiKey(key).hub(hub)
                .budget(chosen).pinCapBytes(pinCap).loading(loading).dataDir(dataDir)
                .keysFile(keys == null ? null : Path.of(keys))
                .plugins(pluginsFile(plugins, dataDir)).voicePlugin(voicePlugin)
                .allowedModels(allowedModels == null ? null : Path.of(allowedModels))
                .idleTimeout(idle == 0 ? null : Duration.ofMinutes(idle)).contextSize(ctx).parallel(parallel)
                .fullWindowCache(!a.has(Fit.NO_FULL_WINDOW_CACHE))
                .languageEngine(engine)
                .allowDownloads(a.has("allow-downloads")).warmUp(a.has("warm-up"))
                .downloadRoute(!a.has("no-download-route")).discovery(!a.has("no-discovery"))
                // POST /v1/shutdown closes it as the shutdown hook below does; await() then returns, and this exits 0
                .shutdownTimeout(Duration.ofSeconds(shutdown))
                .requireDiscovery(Detach.child())   // its starter waits for server.json; nobody else is told its URL
                .installed(Detach.installedBy(System::getenv, System.getProperty("os.name"), AccountHome::home))
                .installedVersion(Server::installedVersion)
                .clientsFile(clientsFile(dataDir))
                .pullListener(new PullLine(err, terminal)).log(s -> err.println("[fornax] " + Fmt.name(s)));
        for (String origin : a.all("cors")) b.corsOrigin(origin);
        requirePlugins(a, b);
        for (String spec : a.all("model")) {
            var set = Models.known(spec);   // a fine-tune not yet pulled: its base, of its kind
            if (set.isPresent() && !ModelCatalog.hasServerEndpoint(set.get().kind()))
                throw new Main.Failure(set.get().id() + " is " + set.get().kind().aNoun() + "; fornax server serves chat, "
                        + "vision-language, embedding, reranker, image, speech, speech-to-text, stem-separation, song and video models, "
                        + "and object detectors");
            // else it would be downloaded first, and only then refused as the server warms it
            if (set.isPresent() && set.get().kind() == Kind.VISION && engine == FornaxServer.LanguageEngine.JITLLM)
                throw new Main.Failure(set.get().id() + " is " + Kind.VISION.aNoun() + ", which --engine jitllm doesn't run; vision-language "
                        + "models run on llama.cpp");
            b.model(spec);
        }
        boolean loopback;
        try { loopback = InetAddress.getByName(host).isLoopbackAddress(); }
        catch (java.net.UnknownHostException e) { throw new Main.Failure("--host " + host + ": no such address"); }
        String open = openWarning(host, loopback, key, keys);
        if (open != null) err.println(open);
        String progressPath = a.option("progress-file", null);
        if (progressPath != null && progressPath.isBlank()) throw new UsageException("--progress-file needs a file");
        boolean exitOnEof = a.has("exit-on-stdin-eof");
        String stdinRefused = exitOnEof ? StdinCheck.refusal() : null;
        if (stdinRefused != null) throw new Main.Failure(stdinRefused);
        // every check above made here, so a mistake is said by this command rather than in the detached server's log
        if (detach) return detach(a, dataDir, wait, out, err);

        // the shared server's locations, for the shared server's data directory, as the server applies them: the -m
        // models are downloaded, and their progress measured, where it will look for them
        hub = b.effectiveHub();
        // every mistake above, a bad keys file and a port in use, are said before any model is downloaded
        StartupProgress progress = progressPath == null ? null
                : StartupProgress.of(Path.of(progressPath), a.all("model"), hub, s -> err.println("[fornax] " + s));
        if (progress != null) b.preloading(progress::loading);
        FornaxServer server;
        try { server = b.build(); }
        catch (BindException e) { throw new Main.Failure("can't listen on " + host + ":" + port + " (" + e.getMessage() + "); try another --port"); }
        catch (AlreadyRunningException e) { throw new Main.Failure(e.getMessage(), ALREADY_RUNNING); }
        if (progress != null) progress.built();   // keys read, port bound
        // Watched from here, so a parent that goes while the models download and load is noticed too. Exiting stops
        // the server as Ctrl-C or SIGTERM does: by the shutdown hook below once it is serving, and before that by
        // the process ending. The JVM's exit status is the 0 given here.
        if (exitOnEof) StdinEnd.watch(System.in, "fornax-stdin-eof", () -> {
            err.println("[fornax] stdin closed: shutting down");
            System.exit(0);
        });
        try {
            for (String spec : a.all("model")) {
                var set = Models.known(spec);   // downloaded first, with its notes; anything else as the server loads it
                if (set.isPresent())
                    Models.fetch(spec, set.get().kind(), "server", set.get().kind() != Kind.IMAGE, hub, err, terminal,
                            progress == null ? org.fornax4j.hub.PullListener.NONE : progress.download(set.get()));
            }
        } catch (IOException | RuntimeException e) { server.close(); throw e; }
        try { server.start(); }
        finally { if (progress != null) progress.stop(); }
        // "Shutdown in progress" when stdin ended just as it started: the exit under way ends the server, and this
        // isn't an error to print. Bounded: a load stuck in native code would otherwise keep the process from exiting
        Duration bound = Duration.ofSeconds(shutdown);
        try { Runtime.getRuntime().addShutdownHook(new Thread(() -> server.close(bound), "fornax-server-shutdown")); }
        catch (IllegalStateException ignored) { }
        if (progress != null) progress.finish();
        err.println("[fornax] serving an OpenAI-compatible API at " + server.url() + (key != null && !key.isBlank() || keys != null ? " (API key required)" : "")
                + "; Ctrl-C stops");
        out.println(server.url());
        out.flush();
        try { server.await(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return 0;
    }

    /**
     * {@code --detach}: the server started apart ({@link Detach#start}), with the shared server's environment when
     * {@code dataDir} is its data directory ({@link #shared}), and what it would say of its locations at start said
     * here first, as the detached one says it only in its log.
     */
    private static int detach(Args a, Path dataDir, Duration wait, PrintStream out, PrintStream err) throws IOException {
        boolean named = a.option("data-dir", null) != null || blankAsNone(System.getenv(DATA_DIR_ENV)) != null;
        SharedLocations shared = shared(a.has("no-discovery"), named, dataDir, SharedLocations::resolve, err);
        String formerDataDir = null;
        if (shared != null) {
            formerDataDir = formerDataDir(shared, System::getenv, System.getProperty("os.name"), AccountHome.home());
            if (formerDataDir != null) err.println("[fornax] " + formerDataDir);
            for (String line : sharedNotes(shared, System::getenv, org.fornax4j.hub.FornaxHome.sharedSets()))
                err.println("[fornax] " + line);
        }
        return Detach.start(a, dataDir, shared, formerDataDir, wait, out, err);
    }

    /**
     * {@code GET /v1/info}'s {@code installed_version} (#1451): the version the install record gives for the launcher
     * a fresh start of the shared server would run now ({@link SharedServer#installed}, with the default options), or
     * null when nothing records one, none is installed, or it can't be read. Asked at each request, so it follows an
     * update made while this server runs; only files are read.
     */
    static String installedVersion() {
        return SharedServer.installed(SharedServer.Options.defaults()).map(SharedServer.Installed::version)
                .orElse(null);
    }

    /**
     * Where the client registry is kept (F4J-001 Rule 5.1, #1450): {@code clients.json} in the account's Fornax4j
     * folder, beside the install record ({@link InstallRecord#recordHome}: {@code ~/.local/share/fornax} under the
     * account's home {@code home}, from the OS's record of it, never {@code HOME}); in the server's data folder
     * {@code dataDir} where there is no such folder, on Windows, for now, or where the OS can't give the home.
     */
    static Path clientsFile(String osName, java.util.function.Supplier<String> home, Path dataDir) {
        if (osName != null && osName.toLowerCase(java.util.Locale.ROOT).startsWith("windows"))
            return dataDir.resolve(CLIENTS_FILE);
        String h;
        try { h = home.get(); }
        catch (AccountHome.Unknown e) { return dataDir.resolve(CLIENTS_FILE); }
        return InstallRecord.recordHome(osName, h).map(f -> f.resolve(CLIENTS_FILE))
                .orElseGet(() -> dataDir.resolve(CLIENTS_FILE));
    }

    /** {@link #clientsFile(String, java.util.function.Supplier, Path)} for this machine and account. */
    static Path clientsFile(Path dataDir) {
        return clientsFile(System.getProperty("os.name"), AccountHome::home, dataDir);
    }

    /** The client registry's file name. */
    static final String CLIENTS_FILE = "clients.json";

    /** The warning for a server other machines can reach that takes no key (neither --api-key nor --keys); else null. */
    static String openWarning(String host, boolean loopback, String key, String keys) {
        if (loopback || key != null && !key.isBlank() || keys != null) return null;
        return "[fornax] warning: listening on " + host + " without an API key: anyone who can reach it can use it (--keys or --api-key)";
    }

    /** An environment variable set to nothing, as unset. */
    static String blankAsNone(String s) { return s == null || s.isBlank() ? null : s; }
}
