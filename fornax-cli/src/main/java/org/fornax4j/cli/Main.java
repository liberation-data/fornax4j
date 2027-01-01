package org.fornax4j.cli;

import org.fornax4j.CoreDumps;
import org.fornax4j.hub.RepoIndex;
import org.fornax4j.cli.Args.UsageException;
import org.fornax4j.hub.HubException;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The {@code fornax} command. */
public final class Main {
    private Main() {}

    /**
     * A failure with a message meant for people: printed without a stack trace, exit code 1, or another that a program
     * running fornax tells apart ({@code fornax server}'s 3, {@link Server#ALREADY_RUNNING}). 2 is a usage mistake's.
     */
    static final class Failure extends RuntimeException {
        private static final long serialVersionUID = 1L;
        /** The exit code. */
        final int code;
        Failure(String message) { this(message, 1); }
        Failure(String message, int code) { super(message); this.code = code; }
    }

    static final String USAGE = """
            usage: fornax <command> [args]

              pull <model> [file...]   download from Hugging Face into the HF cache
              list                     the catalogue's models, what's downloaded, other GGUFs in the cache
              rm <alias|org/name>      delete a model's files from the cache
              models import <model> <file>   put a model file you have into the cache, checked against the catalogue
              chat <model> ["prompt"]  chat with a GGUF language model (interactive without a prompt)
              image <model> "prompt"   draw an image (flux2-klein, ...)
              video <model> "prompt"   make a video clip with sound (ltx-2.5-distilled, ...)
              song <model> "about"     make a song (ace-step-turbo, ...)
              speak ["text"]           text to speech (kokoro)
              transcribe <audio.wav>   speech to text (whisper-base.en)
              see <model> <image>      ask a vision model about an image (qwen3-vl-4b, ...)
              server [-m model]...     serve models over an OpenAI-compatible HTTP API
              server keys add|revoke|list   the API keys a server takes with --keys
              server stop              stop the running server (the shared one, by default)
              test <model>             load, generate a little, report speed
              info                     native libraries, Java and cache locations

            <model> is an alias, org/name[:TAG|:file.gguf], or a .gguf path. Aliases (Fornax's model catalogue):
            %s
            fornax <command> --help for more. Set FORNAX_VERBOSE=1 to see the engines' logs. --no-color, or NO_COLOR=1,
            keeps a terminal's output plain.""";

    private static final Map<String, String> COMMAND_USAGE = Map.ofEntries(
            Map.entry("pull", Pull.USAGE), Map.entry("list", Listing.USAGE), Map.entry("rm", Remove.USAGE),
            Map.entry("models", ModelsImport.USAGE),
            Map.entry("chat", Chat.USAGE), Map.entry("image", Image.USAGE), Map.entry("video", Video.USAGE), Map.entry("song", Song.USAGE),
            Map.entry("speak", Speak.USAGE), Map.entry("transcribe", Transcribe.USAGE), Map.entry("see", See.USAGE),
            Map.entry("server", Server.USAGE), Map.entry("test", SmokeTest.USAGE), Map.entry("info", Info.USAGE));

    public static void main(String[] argv) {
        // fornax server --detach's launcher path and child: a child in a session of its own before anything else
        // runs (Detach)
        Detach.init();
        Server.httpLimits();   // before any HTTP server class loads
        // fornax server loads models in this process, so an engine's abort() would leave a core holding the prompts, the
        // models and the API key: off before any engine loads. The other commands run in the user's own terminal, at
        // the user's limit.
        String[] line = withoutNoColor(argv);   // every step after this reads the line without it
        if (line.length > 0 && line[0].equals("server")) CoreDumps.offForThisServer("fornax server");
        var c = System.console();
        // colour goes to stderr as well as stdout: `fornax x 2>log` at a terminal keeps the log plain
        style = Style.of(terminal() && isatty(2), System.getenv(), line.length != argv.length,
                c != null ? c.charset() : Charset.defaultCharset());
        System.exit(run(line, System.out, System.err));
    }

    /** Turns {@link #style} off: taken by every command, anywhere on its line before a {@code --}. */
    static final String NO_COLOR = "--no-color";

    /**
     * The command line without its {@link #NO_COLOR}s, taken out here and nowhere else, so that no later step reads it:
     * each where it is an option, anywhere before a {@code --}, but not as the value of an option that takes one
     * ({@code fornax chat m --system --no-color}), which stays that value, nor after the {@code --}. Whether the line
     * had one is whether this is shorter.
     */
    static String[] withoutNoColor(String[] argv) {
        List<String> out = new java.util.ArrayList<>();
        String cmd = null;
        Set<String> values = Set.of();
        Map<String, String> shorts = Map.of();
        boolean ended = false, value = false;
        for (String a : argv) {
            if (ended || value) { out.add(a); value = false; continue; }
            if (a.equals("--")) { ended = true; out.add(a); continue; }
            if (a.equals(NO_COLOR)) continue;
            out.add(a);
            if (cmd == null) { cmd = a; values = valueOptions(cmd); shorts = shortNames(cmd); continue; }
            if (cmd.equals("server") && out.size() == 2 && a.equals("keys")) { values = Keys.OPTIONS; shorts = Map.of(); continue; }
            if (cmd.equals("server") && out.size() == 2 && a.equals("stop")) { values = ServerStop.OPTIONS; shorts = Map.of(); continue; }
            String name = a.startsWith("--") ? a.substring(2)
                    : a.length() == 2 && a.charAt(0) == '-' ? shorts.get(a.substring(1)) : null;
            value = name != null && values.contains(name);   // --name=value carries its own
        }
        return out.toArray(String[]::new);
    }

    /** A command's one-letter option names ({@code -m} for {@code --model}). */
    static Map<String, String> shortNames(String cmd) {
        return cmd.equals("server") ? Server.SHORT : cmd.equals("video") ? Video.SHORT : Map.of();
    }

    /**
     * How fornax's lines are dressed: {@link Style#PLAIN} but at a terminal, set once by {@link #main}, so that a test
     * running {@link #run} gets plain lines unless it sets one.
     */
    static Style style = Style.PLAIN;

    static int run(String[] argv, PrintStream out, PrintStream err) { return run(argv, null, out, err); }

    /**
     * {@link #run(String[], PrintStream, PrintStream)} with the Hub's cache and endpoint from {@code hubs}, which is
     * asked only once the arguments are parsed: for a test that runs a command line against an empty cache, offline, so
     * a command it takes goes as far as the download and no further. Null for the command's own: {@link CliCache}'s
     * cache, or for {@code fornax server} its environment's.
     */
    static int run(String[] argv, java.util.function.Supplier<FornaxHub> hubs, PrintStream out, PrintStream err) {
        argv = withoutNoColor(argv);   // as main has: a test's line may have it
        if (argv.length == 0) { err.println(usage()); return 2; }
        String cmd = argv[0];
        List<String> rest = Arrays.asList(argv).subList(1, argv.length);
        if (cmd.equals("-h") || cmd.equals("--help") || cmd.equals("help")) {
            String sub = rest.isEmpty() ? null : rest.equals(List.of("server", "keys")) ? Keys.USAGE
                    : rest.equals(List.of("server", "stop")) ? ServerStop.USAGE : COMMAND_USAGE.get(rest.get(0));
            out.println(sub != null ? sub : usage());
            return 0;
        }
        if (cmd.equals("--version") || cmd.equals("version")) {
            String v = Main.class.getPackage().getImplementationVersion();
            out.println("fornax " + (v == null ? "dev" : v));
            return 0;
        }
        // fornax server keys ... and fornax server stop: commands of their own under server's name, with their own
        // options and help
        boolean keys = cmd.equals("server") && !rest.isEmpty() && rest.get(0).equals("keys");
        boolean stop = cmd.equals("server") && !rest.isEmpty() && rest.get(0).equals("stop");
        if (keys || stop) { cmd = "server " + rest.get(0); rest = rest.subList(1, rest.size()); }
        String help = keys ? Keys.USAGE : stop ? ServerStop.USAGE : COMMAND_USAGE.get(cmd);
        if (help == null) { err.println("fornax: unknown command " + cmd + "\n\n" + usage()); return 2; }
        try {
            Args a = keys ? Args.parse(rest, Keys.OPTIONS, Set.of())
                    : stop ? Args.parse(rest, ServerStop.OPTIONS, ServerStop.FLAGS)
                    : Args.parse(rest, valueOptions(cmd), flags(cmd), shortNames(cmd));
            if (a.has("help")) { out.println(help); return 0; }
            if (keys) return Keys.run(a, System.getenv(Keys.ENV), out, err);
            if (stop) return ServerStop.run(a, out);
            // the cache: a test's hub as it is; fornax server's, its environment's (the shared one takes the
            // account's itself); every other command's, the shared server's, as it resolves it (#1261)
            CliCache cache = hubs != null || cmd.equals("server") ? null
                    : CliCache.choose(org.fornax4j.api.SharedLocations::resolve, System::getenv, err);
            FornaxHub hub = hubs != null ? hubs.get()
                    : cache != null ? cache.hub() : FornaxHub.standard();
            String cacheWhy = cache != null ? cache.why() : null;
            BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            return switch (cmd) {
                // the hub's own index for the command's cache, so a repo's files are read with the token its download
                // sends (the shared model cache's token file); a test's hub keeps the standard one
                case "pull" -> new Pull(hub, cacheWhy, cache != null ? hub.index() : RepoIndex.standard(), out, err, in,
                        terminal()).run(a);
                case "list" -> { noArgs(a); yield Listing.run(hub, cacheWhy, cache != null ? cache.foldersWhy() : null, out); }
                case "rm" -> Remove.run(a, hub, out, in, terminal());
                // through the shared server when it runs; a test's hub is never a running server's
                case "models" -> ModelsImport.run(a, hub, hubs != null ? java.util.Optional::empty
                        : org.fornax4j.api.ServerDiscovery::find, out, err);
                case "chat" -> Chat.run(a, hub, in, out, err);
                case "image" -> Image.run(a, hub, out, err);
                case "video" -> Video.run(a, hub, out, err);
                case "song" -> Song.run(a, hub, in, out, err);
                case "speak" -> Speak.run(a, hub, in, out, err);
                case "transcribe" -> Transcribe.run(a, hub, out, err);
                case "see" -> See.run(a, hub, out, err);
                case "server" -> Server.run(a, hub, out, err);
                case "test" -> SmokeTest.run(a, hub, out, err);
                case "info" -> {
                    noArgs(a);
                    yield Info.run(hub, cacheWhy != null ? cacheWhy : "as given",
                            cache != null ? cache.tokenFile() : null,
                            cache != null ? cache.foldersWhy() : org.fornax4j.hub.ModelFolders.ENV,
                            cache != null ? cache.note() : null, cache != null ? cache.hubWhy() : null, out);
                }
                default -> throw new IllegalStateException(cmd);
            };
        } catch (UsageException e) {
            err.println(style.refusal("fornax " + cmd + ": " + Fmt.message(e.getMessage())) + "\n\n" + help);
            return 2;
        } catch (Failure | HubException | IllegalArgumentException e) {   // IAE: a bad --revision, say
            err.println(style.refusal("fornax " + cmd + ": " + Fmt.message(e.getMessage())));
            return e instanceof Failure f ? f.code : 1;
        } catch (LinkageError e) {   // the engine's native library is missing or wouldn't load
            Throwable root = e;
            while (root.getCause() != null) root = root.getCause();
            err.println(style.refusal("fornax " + cmd + ": couldn't load the native engine: " + Fmt.message(root.getMessage())
                    + "\n  run fornax info to see where Fornax looks for " + Info.names()));
            return 1;
        } catch (IOException e) {
            err.println(style.refusal("fornax " + cmd + ": " + Fmt.name(describe(e))));   // its message may be a path in the cache
            return 1;
        } catch (UncheckedIOException e) {   // reading the cache, say: uncaught, the JVM would print it as it is
            err.println(style.refusal("fornax " + cmd + ": " + Fmt.name(e.getMessage())));
            return 1;
        } catch (IllegalStateException e) {   // an engine reporting a failure (load or generate)
            err.println(style.refusal("fornax " + cmd + ": " + Fmt.message(e.getMessage())));
            return 1;
        } catch (RuntimeException e) {   // a mistake here or in a library: its trace, whose messages the JVM would print as they are
            var seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Throwable, Boolean>());
            for (Throwable t = e; t != null && seen.add(t); t = t.getCause()) {   // causes may go round, which the JVM stops too
                err.println((t == e ? "fornax " + cmd + ": " : "Caused by: ") + Fmt.message(t.toString()));
                for (var frame : t.getStackTrace()) err.println("\tat " + Fmt.name(frame.toString()));
            }
            return 1;
        }
    }

    /**
     * An I/O failure in words: the Hub's own ({@link HubException}: one it couldn't reach names it, and how its hub is
     * made offline, #1274) as it says it; any other as its class and message, a file's, say.
     */
    static String describe(IOException e) { return e instanceof HubException ? e.getMessage() : e.toString(); }

    private static Set<String> valueOptions(String cmd) {
        return switch (cmd) {
            case "pull" -> Pull.OPTIONS;
            case "chat" -> Chat.OPTIONS;
            case "image" -> Image.OPTIONS;
            case "video" -> Video.OPTIONS;
            case "song" -> Song.OPTIONS;
            case "speak" -> Speak.OPTIONS;
            case "transcribe" -> Transcribe.OPTIONS;
            case "see" -> See.OPTIONS;
            case "server" -> Server.OPTIONS;
            case "test" -> SmokeTest.OPTIONS;
            default -> Set.of();
        };
    }

    private static Set<String> flags(String cmd) {
        return switch (cmd) {
            case "chat" -> Chat.FLAGS;
            case "image" -> Image.FLAGS;
            case "video" -> Video.FLAGS;
            case "song" -> Song.FLAGS;
            case "test" -> SmokeTest.FLAGS;
            case "speak" -> Speak.FLAGS;
            case "transcribe" -> Transcribe.FLAGS;
            case "see" -> See.FLAGS;
            case "server" -> Server.FLAGS;
            case "rm" -> Remove.FLAGS;
            case "models" -> ModelsImport.FLAGS;
            case "pull" -> Pull.FLAGS;
            default -> Set.of();
        };
    }

    private static void noArgs(Args a) {
        if (!a.positional().isEmpty() || !a.options().isEmpty()) throw new UsageException("takes no arguments");
    }

    static String usage() {
        StringBuilder b = new StringBuilder();
        for (var m : ModelCatalog.all())
            b.append(String.format("  %-22s %-13s %s%n", m.id(), m.kind().name().toLowerCase(java.util.Locale.ROOT), m.title()));
        return USAGE.formatted(b.toString().stripTrailing());
    }

    /** True when the user is at a terminal (for prompts, progress redrawing and interactive chat). */
    static boolean terminal() {
        var c = System.console();
        return c != null && c.isTerminal();
    }

    /**
     * Whether a file descriptor ({@code 1} stdout, {@code 2} stderr) is a terminal, which {@link #terminal} can't say of
     * stderr: {@code false} when the C library can't be asked.
     */
    static boolean isatty(int fd) {
        try {
            var linker = java.lang.foreign.Linker.nativeLinker();
            var symbol = linker.defaultLookup().find("isatty").or(() -> linker.defaultLookup().find("_isatty")).orElseThrow();
            var handle = linker.downcallHandle(symbol, java.lang.foreign.FunctionDescriptor.of(
                    java.lang.foreign.ValueLayout.JAVA_INT, java.lang.foreign.ValueLayout.JAVA_INT));
            return (int) handle.invokeExact(fd) != 0;
        } catch (Throwable t) {
            return false;
        }
    }
}
