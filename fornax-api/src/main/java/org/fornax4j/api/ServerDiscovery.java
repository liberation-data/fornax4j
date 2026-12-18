package org.fornax4j.api;

import org.fornax4j.api.internal.Json;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongPredicate;
import java.util.function.UnaryOperator;

/**
 * Finds the Fornax4j Server already running for this user, so that an app joins it rather than starting a second one
 * that loads the same models again (#939). A server started by {@code fornax server} writes {@value #FILE_NAME} in its
 * data directory once it is listening, and deletes it when it stops:
 *
 * <pre>{@code
 * {"format": 1, "url": "http://127.0.0.1:54154", "port": 54154, "pid": 41237, "version": "0.4.5",
 *  "token": "...", "started": "2026-12-18T05:12:09Z"}
 * }</pre>
 *
 * The file is a contract that other apps, in other languages, code against: within {@code "format": 1} a field's
 * meaning never changes and fields are only ever added, so {@link #read} ignores the ones it doesn't know. The
 * {@code url} is always a loopback one; the {@code token} is fresh for each start, and the server takes it as
 * {@code Authorization: Bearer <token>} beside any key it was given. The file is the user's alone (0600, or an
 * owner-only ACL on Windows), which is what keeps the token from other users of the machine.
 *
 * <p>A file left by a server that crashed names a process that is gone, or one that no longer answers: {@link #find}
 * checks both, and passes such a file over without deleting it, as the next server to start replaces it under its
 * lock. The data directory is the one place a server keeps what outlasts it ({@link #dataDir}), so one data directory
 * means one shared server.
 */
public final class ServerDiscovery {
    private ServerDiscovery() {}

    /** The environment variable that moves the data directory, and with it the discovery file ({@link #dataDir}). */
    public static final String DATA_DIR_ENV = "FORNAX_DATA_DIR";

    /** The discovery file's name, in the data directory. */
    public static final String FILE_NAME = "server.json";

    /** The one format there is so far: a file with another is no server, as a later format may mean other things. */
    public static final int FORMAT = 1;

    /** How long the stale check waits for {@code GET /health}: a server that takes longer isn't one to join. */
    static final Duration HEALTH_TIMEOUT = Duration.ofSeconds(2);

    /** The most of the file read: far more than a discovery file takes, so a huge file is refused, not read whole. */
    static final int MAX_BYTES = 64 << 10;

    /**
     * A running server, as its discovery file names it.
     *
     * @param url     what a client calls: {@code http://127.0.0.1:PORT} (no {@code /v1}), always loopback
     * @param port    the port it listens on, the one bound even when it was started with {@code --port 0}
     * @param pid     its process
     * @param version its Fornax4j version
     * @param token   what it takes as {@code Authorization: Bearer <token>}; prints as {@code [hidden]}
     * @param started when it started
     */
    public record RunningServer(URI url, int port, long pid, String version, Secret token, Instant started) {
        public RunningServer {
            Objects.requireNonNull(url, "url");
            Objects.requireNonNull(version, "version");
            Objects.requireNonNull(token, "token");
            Objects.requireNonNull(started, "started");
        }

        /** The OpenAI-compatible API's base URL, for an OpenAI client: {@code url} with {@code /v1}. */
        public URI openAiBase() { return URI.create(url + "/v1"); }
    }

    /**
     * The running server for this user's data directory ({@link #dataDir()}), checked: its process is alive and its
     * {@code GET /health} answers 200 to its token within 2 seconds. Empty when there is no file, it isn't format 1, or
     * it is stale.
     */
    public static Optional<RunningServer> find() { return find(dataDir()); }

    /** {@link #find()} for the server of the data directory {@code dataDir} (a {@code --data-dir}). */
    public static Optional<RunningServer> find(Path dataDir) {
        return read(file(dataDir)).filter(s -> answers(s, ServerDiscovery::alive, HEALTH_TIMEOUT));
    }

    /**
     * The server a discovery file names, unchecked: empty when there is no file, or it can't be read, isn't JSON, isn't
     * {@code "format": 1}, lacks a field or has a {@code url} that isn't a loopback {@code http} one on its
     * {@code port}. Fields it doesn't know are ignored.
     */
    public static Optional<RunningServer> read(Path file) {
        try {
            if (!Files.readAttributes(file, BasicFileAttributes.class).isRegularFile()) return Optional.empty();
            byte[] content;
            try (InputStream in = Files.newInputStream(file)) { content = in.readNBytes(MAX_BYTES + 1); }
            if (content.length > MAX_BYTES) return Optional.empty();
            return parse(new String(content, StandardCharsets.UTF_8));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /** A discovery file's content as a server, by {@link #read}'s rules. */
    static Optional<RunningServer> parse(String json) {
        Map<String, Object> doc;
        try { doc = Json.map(Json.parse(json)); }
        catch (IllegalArgumentException e) { return Optional.empty(); }
        if (doc == null || !(doc.get("format") instanceof Long format) || format != FORMAT) return Optional.empty();
        if (!(doc.get("url") instanceof String url) || !(doc.get("port") instanceof Long port)
                || !(doc.get("pid") instanceof Long pid) || !(doc.get("version") instanceof String version)
                || !(doc.get("token") instanceof String token) || !(doc.get("started") instanceof String started))
            return Optional.empty();
        if (port < 1 || port > 65535 || pid < 1 || token.isEmpty()) return Optional.empty();
        URI uri;
        Instant at;
        try {
            uri = new URI(url);
            at = Instant.parse(started);
        } catch (java.net.URISyntaxException | DateTimeParseException e) {
            return Optional.empty();
        }
        // a url elsewhere would send the token there: not one a server writes
        if (!"http".equals(uri.getScheme()) || uri.getPort() != port || !loopback(uri.getHost())
                || uri.getRawPath() != null && !uri.getRawPath().isEmpty() || uri.getRawQuery() != null)
            return Optional.empty();
        return Optional.of(new RunningServer(uri, port.intValue(), pid, version, Secret.of(token), at));
    }

    /** Whether {@code host} is {@code localhost} or a loopback address literal; a name is never looked up. */
    static boolean loopback(String host) {
        if (host == null) return false;
        if (host.equalsIgnoreCase("localhost")) return true;
        String h = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        if (!h.contains(":") && !h.matches("[0-9.]+")) return false;   // a name, which would be looked up
        try { return InetAddress.getByName(h).isLoopbackAddress(); }
        catch (UnknownHostException e) { return false; }
    }

    /**
     * The stale check: whether the server's process is {@code alive}, and then whether its {@code GET /health} answers
     * 200 to its token within {@code timeout}, all told. A process alive under a reused pid fails the second.
     */
    static boolean answers(RunningServer s, LongPredicate alive, Duration timeout) {
        if (!alive.test(s.pid())) return false;
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(timeout).build()) {
            var request = HttpRequest.newBuilder(URI.create(s.url() + "/health")).timeout(timeout)
                    .header("Authorization", "Bearer " + s.token().reveal()).GET().build();
            var reply = http.sendAsync(request, HttpResponse.BodyHandlers.discarding());
            try { return reply.get(timeout.toNanos(), TimeUnit.NANOSECONDS).statusCode() == 200; }
            catch (TimeoutException | ExecutionException e) { reply.cancel(true); return false; }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }
    }

    /** Whether the process {@code pid} is alive. */
    static boolean alive(long pid) { return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false); }

    /** The discovery file of the data directory {@code dataDir}. */
    public static Path file(Path dataDir) { return dataDir.resolve(FILE_NAME); }

    /**
     * The data directory a server uses unless told otherwise, and so where its discovery file is: {@value #DATA_DIR_ENV}
     * if it is set and not blank, else the platform's place ({@link #defaultDataDir}).
     */
    public static Path dataDir() {
        return dataDir(System::getenv, System.getProperty("os.name"), System.getProperty("user.home"));
    }

    /** {@link #dataDir()} with the environment, the OS's name and the home directory given, for a test. */
    static Path dataDir(UnaryOperator<String> env, String osName, String home) {
        String dir = env.apply(DATA_DIR_ENV);
        return dir != null && !dir.isBlank() ? Path.of(dir) : defaultDataDir(osName, env, home);
    }

    /**
     * Where a server keeps what outlasts it (its pins, its discovery file) unless told: the platform's place for an
     * application's data, a {@code fornax/server} folder in {@code ~/Library/Application Support} on macOS, in
     * {@code %LOCALAPPDATA%} on Windows (beside the natives' {@code fornax\cache}; pins name models on this machine's
     * disk, so they don't roam), and in {@code $XDG_DATA_HOME} ({@code ~/.local/share} when it is unset or not a full
     * path) elsewhere, inside the {@code fornax} folder install.sh installs into, so deleting that folder to uninstall
     * takes it too. Here, in the API, because a client finds the server by it as well as the server uses it.
     *
     * @param osName the {@code os.name} system property
     * @param env    the environment ({@code System::getenv})
     * @param home   the {@code user.home} system property
     */
    public static Path defaultDataDir(String osName, UnaryOperator<String> env, String home) {
        String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        if (os.startsWith("mac")) return Path.of(home, "Library", "Application Support", "fornax", "server");
        if (os.startsWith("windows")) {
            String local = env.apply("LOCALAPPDATA");
            return local != null && !local.isBlank() ? Path.of(local, "fornax", "server")
                    : Path.of(home, "AppData", "Local", "fornax", "server");
        }
        String xdg = env.apply("XDG_DATA_HOME");
        return xdg != null && !xdg.isBlank() && Path.of(xdg).isAbsolute() ? Path.of(xdg, "fornax", "server")
                : Path.of(home, ".local", "share", "fornax", "server");
    }
}
