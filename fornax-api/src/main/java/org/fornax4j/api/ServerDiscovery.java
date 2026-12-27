package org.fornax4j.api;

import org.fornax4j.api.internal.Json;
import org.fornax4j.api.internal.StrictModes;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.LinkOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.UserPrincipal;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_CHAR;
import static java.lang.foreign.ValueLayout.JAVA_INT;

/**
 * Finds the Fornax4j Server already running for this user, so that an app joins it rather than starting a second one
 * that loads the same models again (#939). A server started by {@code fornax server} writes {@value #FILE_NAME} in a
 * folder named for this machine ({@link #hostName()}) in the {@value #HOSTS_DIR} folder of its data directory,
 * {@code <data dir>/hosts/<host>/server.json}, once it is listening, and deletes it when it stops:
 *
 * <pre>{@code
 * {"format": 1, "url": "http://127.0.0.1:54154", "port": 54154, "pid": 41237, "version": "0.4.5",
 *  "token": "...", "started": "2026-12-18T05:12:09Z", "pidStarted": "2026-12-18T05:12:07.412Z"}
 * }</pre>
 *
 * The file is a contract that other apps, in other languages, code against: within {@code "format": 1} a field's
 * meaning never changes and fields are only ever added, so {@link #read} ignores the ones it doesn't know. The
 * {@code url} is always a loopback one; the {@code token} is fresh for each start, and the server takes it as
 * {@code Authorization: Bearer <token>} beside any key it was given. The file is the user's alone (0600, or an
 * owner-only ACL on Windows), which is what keeps the token from other users of the machine; and {@link #read} takes
 * no other, so that a file another user planted in a shared data directory can't send this user's requests to theirs.
 *
 * <p>A file left by a server that crashed names a process that is gone, or one that isn't that server: {@link #find}
 * checks both, the second by asking the process to prove it holds the token ({@link #answers}) before the token is
 * ever sent, and passes such a file over without deleting it, as the next server to start replaces it under its lock.
 * The data directory is the one place a server keeps what outlasts it ({@link #dataDir}), so one data directory means
 * one shared server on each machine: the file and the lock are in the machine's own folder there, so a data directory
 * that machines share (a home folder on NFS) gives each its own. The machines' folders are all in {@value #HOSTS_DIR},
 * the only folder in the data directory that isn't the server's own, so no folder the server keeps there (such as
 * {@code videos} or {@code plugins}, or one a later version adds) can be a machine's.
 */
public final class ServerDiscovery {
    private ServerDiscovery() {}

    /** The environment variable that moves the data directory, and with it the discovery file ({@link #dataDir}). */
    public static final String DATA_DIR_ENV = "FORNAX_DATA_DIR";

    /** The discovery file's name, in this machine's folder of the data directory ({@link #hostDir}). */
    public static final String FILE_NAME = "server.json";

    /**
     * The folder of the data directory that holds each machine's folder ({@link #hostDir}): the only folder there
     * that isn't the server's own, so a folder the server keeps, now or in a later version, can't collide with a
     * machine's name.
     */
    public static final String HOSTS_DIR = "hosts";

    /** The one format there is so far: a file with another is no server, as a later format may mean other things. */
    public static final int FORMAT = 1;

    /**
     * The file's fields, by name: what the server writes and {@link #read} takes, named once here so the two can't
     * drift apart. The format is a contract other languages read too, so a name here never changes.
     */
    public static final String FIELD_FORMAT = "format", FIELD_URL = "url", FIELD_PORT = "port", FIELD_PID = "pid",
            FIELD_VERSION = "version", FIELD_TOKEN = "token", FIELD_STARTED = "started", FIELD_PID_STARTED = "pidStarted";

    /**
     * The request header a client challenges the server with, and the response header the server answers in: Desk's
     * names, as fornax-server's attestation has them for its API keys. {@link #answers} checks the server with them.
     */
    static final String CHALLENGE_HEADER = "X-Desk-Challenge", ANSWER_HEADER = "X-Desk-Attestation";

    /** What is MACed with the nonce, by the client and the server: kept apart so an answer is never a challenge. */
    static final String CHALLENGE_LABEL = "fornax-challenge.v1.", ANSWER_LABEL = "fornax-attest.v1.";

    private static final SecureRandom RANDOM = new SecureRandom();

    /** How long the stale check waits for {@code GET /health}: a server that takes longer isn't one to join. */
    static final Duration HEALTH_TIMEOUT = Duration.ofSeconds(2);

    /** The most of the file read: far more than a discovery file takes, so a huge file is refused, not read whole. */
    static final int MAX_BYTES = 64 << 10;

    /**
     * How long finding and reading the file may take, its folder walk included: a FIFO in its place, or a folder on a
     * hung network mount, would block it for good, so one that takes longer is given up.
     */
    static final Duration READ_TIMEOUT = Duration.ofSeconds(2);

    /** What a refusal of the discovery file's folder ({@link StrictModes#ownFolder}) calls a file in it. */
    static final String FOLDER_FILE = "a discovery file";

    /**
     * A running server, as its discovery file names it.
     *
     * @param url     what a client calls: {@code http://127.0.0.1:PORT} (no {@code /v1}), always loopback
     * @param port    the port it listens on, the one bound even when it was started with {@code --port 0}
     * @param pid     its process
     * @param version its Fornax4j version
     * @param token   what it takes as {@code Authorization: Bearer <token>}; prints as {@code [hidden]}
     * @param started when it started
     * @param pidStarted when its process started, as the operating system says it; null in a file without it (the
     *                   system wouldn't say). Written for clients, but not what {@link #find} checks a live pid by: a
     *                   start time computed again later moves with the wall clock (Linux derives it from the boot
     *                   time, which a clock step shifts) and differs inside a pid namespace, so {@link #answers} asks
     *                   the server to prove itself instead
     */
    public record RunningServer(URI url, int port, long pid, String version, Secret token, Instant started,
                                Instant pidStarted) {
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
     * The running server for this user's data directory ({@link #dataDir()}) on this machine, checked: its process is
     * alive, and it proves it holds the file's token ({@link #answers}) within 2 seconds. Empty when there is no file,
     * it isn't format 1, or it is stale.
     */
    public static Optional<RunningServer> find() { return find(dataDir()); }

    /** {@link #find()} for the server of the data directory {@code dataDir} (a {@code --data-dir}). */
    public static Optional<RunningServer> find(Path dataDir) { return find(dataDir, hostName()); }

    /**
     * {@link #find(Path)} for the machine {@code host} names, as {@link #hostName()} gives it: the server's own side
     * (which takes the host name once, as it starts), and tests.
     */
    public static Optional<RunningServer> find(Path dataDir, String host) {
        return read(file(dataDir, host)).filter(s -> answers(s, ServerDiscovery::alive, HEALTH_TIMEOUT));
    }

    /**
     * The server a discovery file names, without the stale check: empty when there is no file, it is a link, is another
     * user's or (on POSIX) one its group or others may read or write, is in a folder that isn't this user's or that its group or others may write, or on
     * a path someone else could change (on POSIX, {@link StrictModes#walk}), takes over 2 seconds to read, or it can't be
     * read, isn't JSON, isn't {@code "format": 1}, lacks a field, has a {@code token} that isn't a bearer token's
     * characters, or has a {@code url} that isn't {@code http} on {@code 127.0.0.1} or {@code [::1]} (literally: never a
     * name such as {@code localhost}) on its {@code port}, with nothing after the port. Fields it doesn't know are
     * ignored.
     */
    public static Optional<RunningServer> read(Path file) {
        UserPrincipal me = Me.PRINCIPAL;
        return me == null ? Optional.empty() : read(file, me, StrictModes.processUid(), READ_TIMEOUT);
    }

    /**
     * {@link #read(Path)}, for a file that has to be {@code me}'s own ({@code uid}, on POSIX). A file in a data directory
     * others can write to (a {@code FORNAX_DATA_DIR} on a shared folder) could be one another user planted, naming their
     * own server on loopback, which would then be sent this user's requests. So on POSIX, as sshd's StrictModes has it,
     * every directory and link on the way to the file's folder is root's or {@code uid}'s and written by no one else
     * ({@link StrictModes#walk}, which lets a sticky {@code /tmp} be passed through), and the folder itself is
     * {@code uid}'s and neither its group nor others may write it, sticky or not ({@link StrictModes#ownFolder}): whoever else could change one could
     * swap in a file of theirs between the checks and the read, then put the real one back. The file is then read
     * through the folder's real path: a link, a file of another owner, or on POSIX one that its group or others may read
     * or write, is no server. It is opened without following links, and its attributes looked at again after reading,
     * so one swapped in meanwhile by the user's own processes is refused too. The whole of it, walk included, runs on
     * one reader thread ({@link #within}) and is given up after {@code limit}: a FIFO put in the file's place, whose
     * open waits for a writer, or a folder on a hung network mount, leaves that one daemon thread blocked, and every
     * later read in this JVM, for any data directory, waits behind it and gives up at its own limit ({@link #READER}).
     * Off POSIX (Windows, where {@code %LOCALAPPDATA%} is the user's alone) the path isn't walked.
     */
    static Optional<RunningServer> read(Path file, UserPrincipal me, int uid, Duration limit) {
        try {
            return within(limit, () -> readNow(file, me, uid));
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    /** {@link #read(Path, UserPrincipal, int, Duration)}'s checks and read, on the calling thread, without a limit. */
    private static Optional<RunningServer> readNow(Path file, UserPrincipal me, int uid) {
        try {
            Path at = file, abs = file.toAbsolutePath();
            if (abs.getParent() == null) return Optional.empty();   // a root: no folder, no file
            if (file.getFileSystem().supportedFileAttributeViews().contains("unix")) {
                at = StrictModes.ownFolder(abs.getParent(), uid, FOLDER_FILE).resolve(abs.getFileName());
            }
            var before = Files.readAttributes(at, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!before.isRegularFile() || !ownerOnly(at, me)) return Optional.empty();
            byte[] content;
            try (InputStream in = Files.newInputStream(at, LinkOption.NOFOLLOW_LINKS)) { content = in.readNBytes(MAX_BYTES + 1); }
            var after = Files.readAttributes(at, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (content.length > MAX_BYTES || !after.isRegularFile() || !Objects.equals(before.fileKey(), after.fileKey())
                    || !before.lastModifiedTime().equals(after.lastModifiedTime()) || !ownerOnly(at, me))
                return Optional.empty();
            return parse(new String(content, StandardCharsets.UTF_8));
        } catch (IOException | IllegalArgumentException | UnsupportedOperationException | SecurityException e) {
            return Optional.empty();
        }
    }

    /**
     * The one thread that runs discovery reads, a daemon: the whole read, the folder walk included, as a folder on a
     * hung network mount blocks a walk as surely as a FIFO in the file's place blocks its open, and neither can be
     * interrupted. One thread, so a read stuck for good holds one thread, never one per caller or per poll: reads
     * behind it wait their turn and give up at their own limit ({@link #within}).
     *
     * <p>What that costs: once a read is stuck for good, every later discovery read in this JVM, for any data
     * directory, gives up after its limit and finds no server, until the stuck one returns. That includes a server's
     * own {@code withdraw}, which then leaves its file behind as it stops; clients still pass such a file over, as
     * {@link #find}'s stale check finds no live server that holds its token.
     */
    static final ThreadPoolExecutor READER = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<>(), ServerDiscovery::readerThread);

    /**
     * {@link #READER}'s thread, which outlives whoever first read: so it takes neither that caller's context class
     * loader nor its inheritable thread-locals, which would keep an app's class loader alive in a container long after
     * the app is gone.
     */
    static Thread readerThread(Runnable r) {
        Thread t = Thread.ofPlatform().daemon().name("fornax-discovery-read").inheritInheritableThreadLocals(false)
                .unstarted(r);
        t.setContextClassLoader(null);
        return t;
    }

    /**
     * {@code task}'s result, run on {@link #READER} and waited for up to {@code limit}. A task that hasn't finished by
     * then is cancelled (interrupted, if it started, which a blocked open or stat ignores) and taken off the queue if
     * it hadn't, so callers that keep polling while a read is stuck leave nothing behind.
     *
     * @throws IOException when it took longer than {@code limit}, or failed: with an {@code IOException} as itself, with
     *                     any other exception wrapped in one
     * @throws InterruptedIOException when the calling thread is interrupted while it waits
     * @throws Error when the task threw one (an {@code OutOfMemoryError}), as itself, never mistaken for no server
     */
    static <T> T within(Duration limit, Callable<T> task) throws IOException {
        Future<T> f = READER.submit(task);
        try {
            return f.get(limit.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            f.cancel(true);
            READER.purge();
            throw new IOException("discovery read took over " + limit.toMillis() + " ms");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Error err) throw err;
            throw e.getCause() instanceof IOException io ? io : new IOException(e.getCause());
        } catch (InterruptedException e) {
            f.cancel(true);
            READER.purge();
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted waiting for a discovery read");
        }
    }

    /** Whether {@code file} is {@code me}'s, and on POSIX neither its group nor others may read or write it. */
    private static boolean ownerOnly(Path file, UserPrincipal me) throws IOException {
        if (!me.equals(Files.getOwner(file, LinkOption.NOFOLLOW_LINKS))) return false;
        if (!Files.getFileStore(file).supportsFileAttributeView(PosixFileAttributeView.class)) return true;
        var mode = Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS);
        return !mode.contains(PosixFilePermission.GROUP_READ) && !mode.contains(PosixFilePermission.GROUP_WRITE)
                && !mode.contains(PosixFilePermission.OTHERS_READ) && !mode.contains(PosixFilePermission.OTHERS_WRITE);
    }

    /**
     * The user this process runs as, as the file system records owners: the owner of a file it makes (in the temporary
     * folder, then deleted), which is what a server running as this user makes its discovery file with, on Windows too
     * (where an elevated process's files may be its administrators' group's); else its {@code user.name} looked up;
     * null when neither works, when no file is taken as this user's. Once per JVM.
     */
    private static final class Me {
        static final UserPrincipal PRINCIPAL = find();

        private static UserPrincipal find() {
            try {
                Path probe = Files.createTempFile("fornax-owner-", ".tmp");
                try { return Files.getOwner(probe, LinkOption.NOFOLLOW_LINKS); }
                finally { Files.deleteIfExists(probe); }
            } catch (IOException | UnsupportedOperationException | SecurityException e) {
                try {
                    return java.nio.file.FileSystems.getDefault().getUserPrincipalLookupService()
                            .lookupPrincipalByName(System.getProperty("user.name"));
                } catch (IOException | UnsupportedOperationException | SecurityException e2) {
                    return null;
                }
            }
        }
    }

    /** A discovery file's content as a server, by {@link #read}'s rules. */
    static Optional<RunningServer> parse(String json) {
        Map<String, Object> doc;
        try { doc = Json.map(Json.parse(json)); }
        catch (IllegalArgumentException e) { return Optional.empty(); }
        if (doc == null || !(doc.get(FIELD_FORMAT) instanceof Long format) || format != FORMAT) return Optional.empty();
        if (!(doc.get(FIELD_URL) instanceof String url) || !(doc.get(FIELD_PORT) instanceof Long port)
                || !(doc.get(FIELD_PID) instanceof Long pid) || !(doc.get(FIELD_VERSION) instanceof String version)
                || !(doc.get(FIELD_TOKEN) instanceof String token) || !(doc.get(FIELD_STARTED) instanceof String started))
            return Optional.empty();
        Object since = doc.get(FIELD_PID_STARTED);   // optional, but no server when it is there and isn't a time
        if (doc.containsKey(FIELD_PID_STARTED) && !(since instanceof String)) return Optional.empty();
        // the token goes into a header as it is: one that isn't RFC 6750's b64token (a server never writes one) could
        // break the request, or add a header to it
        if (port < 1 || port > 65535 || pid < 1 || !token.matches("[A-Za-z0-9._~+/-]+=*")) return Optional.empty();
        URI uri;
        Instant at, pidAt;
        try {
            uri = new URI(url);
            at = Instant.parse(started);
            pidAt = since == null ? null : Instant.parse((String) since);
        } catch (java.net.URISyntaxException | DateTimeParseException e) {
            return Optional.empty();
        }
        // a url elsewhere would send the token there: not one a server writes; nor is one with more than a scheme, host
        // and port, as a client appends paths to it (a fragment would swallow "/health" and "/v1")
        if (!"http".equals(uri.getScheme()) || uri.getPort() != port || !loopback(uri.getHost())
                || uri.getRawPath() != null && !uri.getRawPath().isEmpty() || uri.getRawQuery() != null
                || uri.getRawFragment() != null || uri.getRawUserInfo() != null)
            return Optional.empty();
        return Optional.of(new RunningServer(uri, port.intValue(), pid, version, Secret.of(token), at, pidAt));
    }

    /**
     * Whether {@code host} is one of the two loopback literals a server writes, {@code 127.0.0.1} or {@code [::1]},
     * spelled exactly so. Never a name, {@code localhost} included: a name is resolved again on each connection (by a
     * hosts file or resolver another program may change), so the address the token goes to wouldn't be the one checked.
     * Nor another spelling or another {@code 127.x.y.z}, which no server writes.
     */
    static boolean loopback(String host) { return "127.0.0.1".equals(host) || "[::1]".equals(host); }

    /**
     * The stale check: whether the server's process is {@code alive} (a pid no process has is stale at once, with no
     * call), and only then whether the process listening at its {@code url} proves it holds the file's token, within
     * {@code timeout} all told. It is challenged, not sent the token: a crashed server's pid given to another process,
     * or its port taken by another program (another user's, even), must never be handed it. So
     * {@code GET <url>/health} goes without {@code Authorization}, with
     * {@code X-Desk-Challenge: <nonce>.<mac>}: 16 fresh random bytes and {@code HMAC-SHA256(K, "fornax-challenge.v1." +
     * nonce)}, both unpadded base64url, K being {@code SHA-256(token)}. The server is the file's only if the reply, of
     * any status (one with API keys refuses the request, 401, and answers it anyway), carries one
     * {@code X-Desk-Attestation} equal to {@code base64url(HMAC-SHA256(K, "fornax-attest.v1." + nonce))}, compared in
     * constant time. This replaces checking the process's start time against {@code pidStarted}: computed again later,
     * that moves with the wall clock (Linux derives it from the boot time, which a clock step such as chrony's makestep
     * or WSL's resync shifts) and differs inside a pid namespace (a Flatpak or Snap client), which would call a live
     * server stale for the rest of its life. Never through a proxy, which the JVM's default proxy selector may name for
     * loopback too (an {@code http.nonProxyHosts} set without it).
     */
    static boolean answers(RunningServer s, Predicate<RunningServer> alive, Duration timeout) {
        if (!alive.test(s)) return false;
        Challenge challenge = Challenge.of(s.token());
        try (HttpClient http = HttpClient.newBuilder().connectTimeout(timeout).proxy(HttpClient.Builder.NO_PROXY).build()) {
            var request = HttpRequest.newBuilder(URI.create(s.url() + "/health")).timeout(timeout)
                    .header(CHALLENGE_HEADER, challenge.header()).GET().build();
            var reply = http.sendAsync(request, HttpResponse.BodyHandlers.discarding());
            HttpResponse<Void> answered;
            try { answered = reply.get(timeout.toNanos(), TimeUnit.NANOSECONDS); }
            catch (TimeoutException | ExecutionException e) { reply.cancel(true); return false; }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
            return challenge.answeredBy(answered);
        }
    }

    /**
     * A challenge to a server to prove it holds {@code token} ({@link #answers}), made afresh for each request: the
     * token's SHA-256 ({@code key}), the nonce, and {@link #CHALLENGE_HEADER}'s value. fornax-api's shared
     * {@link Fornax} sends one with each follow-up of work on a server too, as a server without keys takes any token,
     * the old one included, so only the answer tells the server it was made on from one restarted on its port.
     */
    record Challenge(byte[] key, String nonce, String header) {
        static Challenge of(Secret token) {
            byte[] key = sha256(token.reveal());
            byte[] raw = new byte[16];
            RANDOM.nextBytes(raw);
            String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
            return new Challenge(key, nonce, nonce + "." + new String(mac(key, CHALLENGE_LABEL, nonce),
                    StandardCharsets.US_ASCII));
        }

        /**
         * Whether {@code reply}, of any status, carries one {@link #ANSWER_HEADER} equal to this nonce's MAC, compared
         * in constant time: one answer, as the server sends, as more could each name a different nonce.
         */
        boolean answeredBy(HttpResponse<?> reply) {
            List<String> answer = reply.headers().allValues(ANSWER_HEADER);
            return answer.size() == 1 && MessageDigest.isEqual(mac(key, ANSWER_LABEL, nonce),
                    answer.get(0).strip().getBytes(StandardCharsets.US_ASCII));
        }
    }

    /** {@code base64url(HMAC-SHA256(key, label + nonce))}, unpadded, as ASCII: the form the server sends and compares. */
    private static byte[] mac(byte[] key, String label, String nonce) {
        try {
            Mac hmac = Mac.getInstance("HmacSHA256");
            hmac.init(new SecretKeySpec(key, "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding()
                    .encode(hmac.doFinal((label + nonce).getBytes(StandardCharsets.US_ASCII)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("every JDK has HmacSHA256", e);
        }
    }

    /** The token's SHA-256, of its UTF-8: the key both sides MAC with, as the server keeps only keys' digests. */
    private static byte[] sha256(String token) {
        try { return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)); }
        catch (GeneralSecurityException e) { throw new IllegalStateException("every JDK has SHA-256", e); }
    }

    /**
     * Whether the server's process is alive: a file whose pid no process has is stale, and nothing is asked. A live
     * pid may still be another process's, which {@link #answers} finds out.
     */
    static boolean alive(RunningServer s) { return alive(s.pid()); }

    /**
     * Whether a process {@code pid} is alive, as this process can see it: one in another pid namespace (a Flatpak or
     * Snap client looking out) may be alive and unseen, which {@link #find} then takes for stale as it does a dead one.
     */
    static boolean alive(long pid) { return ProcessHandle.of(pid).filter(ProcessHandle::isAlive).isPresent(); }

    /**
     * The discovery file of the data directory {@code dataDir}, for this machine:
     * {@code <dataDir>/hosts/<host>/server.json} ({@link #hostDir(Path)}).
     */
    public static Path file(Path dataDir) { return file(dataDir, hostName()); }

    /** The discovery file of the data directory {@code dataDir} for the machine {@code host} names ({@link #hostName()}). */
    public static Path file(Path dataDir, String host) { return hostDir(dataDir, host).resolve(FILE_NAME); }

    /**
     * This machine's folder in the data directory {@code dataDir}, {@code <dataDir>/hosts/<host>}, where its server's
     * discovery file and lock are: a data directory machines share (a home folder on NFS) gives each machine its own
     * server, as a server's loopback URL only answers on its own machine. Pins and the rest stay in {@code dataDir}.
     * The machines' folders are in {@value #HOSTS_DIR}, the only folder in the data directory that isn't the server's
     * own, so a machine named {@code videos} or {@code plugins} never shares a folder the server keeps.
     */
    public static Path hostDir(Path dataDir) { return hostDir(dataDir, hostName()); }

    /** {@link #hostDir(Path)} for the machine {@code host} names; {@code host} is normalised ({@link #normalizeHost}). */
    public static Path hostDir(Path dataDir, String host) {
        return dataDir.resolve(HOSTS_DIR).resolve(normalizeHost(host));
    }

    /**
     * This machine's name, as the folder its discovery file is in has it: the operating system's host name, as C's
     * {@code gethostname()} gives it (Node's {@code os.hostname()}, Python's {@code socket.gethostname()}), normalised
     * ({@link #normalizeHost}). Never looked up in DNS ({@code InetAddress.getLocalHost()} may, and throws when the
     * name doesn't resolve):
     * <ul>
     *   <li>on Linux, {@code /proc/sys/kernel/hostname};
     *   <li>on macOS, {@code /bin/hostname}, which prints {@code gethostname()}, with a 2-second bound;
     *   <li>on Windows, the Win32 function {@code GetComputerNameExW(ComputerNamePhysicalDnsHostname)}, read in UTF-16
     *       through the JDK's foreign function API: what Node (libuv's {@code GetHostNameW}) and Python get, non-ASCII
     *       names included. {@code hostname.exe} prints in the console's code page, so a non-ASCII name would differ.
     *       If the call fails, or native access is denied ({@code --illegal-native-access=deny} without
     *       {@code --enable-native-access}), {@code COMPUTERNAME}, the NetBIOS name, which is the same for an ASCII
     *       name of up to 15 characters; then {@code localhost};
     *   <li>elsewhere (the BSDs), {@code /bin/hostname}, then {@code HOSTNAME}.
     * </ul>
     * Then {@code localhost}. Read each time, not kept: it is a few milliseconds, and a server reads it once as it
     * starts.
     */
    public static String hostName() {
        return hostName(System.getProperty("os.name", ""), System::getenv, WindowsHostName::read);
    }

    /**
     * {@link #hostName()} with the OS's name, the environment and the Win32 call given, for tests: Windows' call runs
     * only when {@code osName} is Windows, so elsewhere kernel32 is never looked up.
     */
    static String hostName(String osName, UnaryOperator<String> env, Supplier<String> windowsName) {
        String os = osName.toLowerCase(Locale.ROOT);
        String name = null;
        if (os.startsWith("windows")) {
            name = windowsName.get();
            if (blank(name)) name = env.apply("COMPUTERNAME");
            return normalizeHost(name);
        }
        if (os.startsWith("linux")) name = firstLine(Path.of("/proc/sys/kernel/hostname"));
        else if (os.startsWith("mac")) name = command("/bin/hostname");
        if (blank(name)) name = command("/bin/hostname");   // the BSDs and others: where it is, it prints gethostname()
        if (blank(name)) name = env.apply("HOSTNAME");
        return normalizeHost(name);
    }

    /**
     * Windows' host name from kernel32's {@code GetComputerNameExW(ComputerNamePhysicalDnsHostname, ...)}
     * (<a href="https://learn.microsoft.com/windows/win32/api/sysinfoapi/nf-sysinfoapi-getcomputernameexw">Win32</a>),
     * the DNS host name of this machine, not of a cluster it serves, in UTF-16. A class of its own so that only a call
     * on Windows loads it and looks kernel32 up.
     */
    private static final class WindowsHostName {
        /** {@code COMPUTER_NAME_FORMAT}'s {@code ComputerNamePhysicalDnsHostname}. */
        private static final int PHYSICAL_DNS_HOSTNAME = 5;
        /** {@code GetComputerNameExW}, or null where it can't be had (no kernel32, or native access denied). */
        private static final MethodHandle GET_COMPUTER_NAME_EX_W = lookup();

        private static MethodHandle lookup() {
            try {
                Linker linker = Linker.nativeLinker();
                return SymbolLookup.libraryLookup("kernel32", Arena.global()).find("GetComputerNameExW")
                        .map(f -> linker.downcallHandle(f, FunctionDescriptor.of(JAVA_INT, JAVA_INT, ADDRESS, ADDRESS)))
                        .orElse(null);
            } catch (Throwable e) {
                return null;
            }
        }

        /** The name, or null if the call fails. */
        static String read() {
            if (GET_COMPUTER_NAME_EX_W == null) return null;
            try (Arena a = Arena.ofConfined()) {
                int chars = 256;   // a DNS name's label is at most 63; a bigger need is said, and tried once more
                for (int attempt = 0; attempt < 2; attempt++) {
                    MemorySegment buffer = a.allocate(JAVA_CHAR, chars), size = a.allocate(JAVA_INT);
                    size.set(JAVA_INT, 0, chars);   // in: the buffer's size in chars; out: the name's, without the NUL
                    int ok = (int) GET_COMPUTER_NAME_EX_W.invokeExact(PHYSICAL_DNS_HOSTNAME, buffer, size);
                    int n = size.get(JAVA_INT, 0);
                    if (ok != 0) return n > 0 && n < chars ? new String(buffer.asSlice(0, 2L * n).toArray(JAVA_CHAR)) : null;
                    if (n <= chars) return null;   // failed for a reason other than ERROR_MORE_DATA
                    chars = n;
                }
                return null;
            } catch (Throwable e) {
                return null;
            }
        }
    }

    /**
     * A host name as a folder's name, the same in every language that reads the file:
     * <ol>
     *   <li>leading and trailing ASCII whitespace stripped, exactly U+0009 to U+000D and U+0020 and nothing else, as
     *       Java's {@code strip()}, JavaScript's {@code trim()} and Python's {@code str.strip()} each strip a different
     *       set (U+001C to U+001F, U+0085, U+00A0, U+3000 among them);
     *   <li>the first label kept, before the first {@code .}, as macOS changes the rest with the network
     *       ({@code .local} or {@code .lan});
     *   <li>ASCII letters lowercased;
     *   <li>every code point outside {@code [a-z0-9-]} replaced by one {@code -};
     *   <li>{@code localhost} when nothing is left.
     * </ol>
     * Only ASCII is lowercased, as languages lowercase the rest differently (the Kelvin sign is {@code k} to some), and
     * it becomes {@code -} anyway. Never a path's {@code .} or {@code ..}, nor a separator.
     */
    public static String normalizeHost(String name) {
        if (name == null) return "localhost";
        String s = stripAscii(name);
        int dot = s.indexOf('.');
        if (dot >= 0) s = s.substring(0, dot);
        var b = new StringBuilder();
        s.codePoints().forEach(c -> {
            if (c >= 'A' && c <= 'Z') c += 'a' - 'A';
            b.append(c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' ? (char) c : '-');
        });
        return b.isEmpty() ? "localhost" : b.toString();
    }

    /** U+0009 to U+000D (tab, line feed, vertical tab, form feed, carriage return) and U+0020 (space). */
    private static boolean asciiSpace(char c) { return c == ' ' || c >= '\t' && c <= '\r'; }

    /**
     * {@code s} without ASCII whitespace (U+0009 to U+000D, U+0020) at either end: the contract's strip, never Java's
     * {@code strip()}, which takes other code points too (U+3000, U+001C to U+001F) that the contract turns into
     * {@code -}.
     */
    static String stripAscii(String s) {
        int start = 0, end = s.length();
        while (start < end && asciiSpace(s.charAt(start))) start++;
        while (end > start && asciiSpace(s.charAt(end - 1))) end--;
        return s.substring(start, end);
    }

    /**
     * Whether a host name read is missing: null, or nothing but ASCII whitespace. Not {@code isBlank()}, whose Unicode
     * spaces (U+3000, U+2028) the contract keeps, as {@code -}: such a name is the machine's, not a failed read.
     */
    private static boolean blank(String s) { return s == null || stripAscii(s).isEmpty(); }

    /** The file's first line, without ASCII whitespace at its ends ({@link #stripAscii}); null when it can't be read. */
    static String firstLine(Path file) {
        try (var lines = Files.lines(file)) { return lines.findFirst().map(ServerDiscovery::stripAscii).orElse(null); }
        catch (IOException | RuntimeException e) { return null; }
    }

    /**
     * What a command prints, its first line stripped, if it exits 0 within 2 seconds; else null. Its output is a line,
     * which fits the pipe, so it is read after it exits.
     */
    private static String command(String program) {
        if (!Files.isExecutable(Path.of(program))) return null;
        Process p = null;
        try {
            p = new ProcessBuilder(program).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            p.getOutputStream().close();
            if (!p.waitFor(2, TimeUnit.SECONDS) || p.exitValue() != 0) return null;
            String out = stripAscii(new String(p.getInputStream().readNBytes(1024), StandardCharsets.UTF_8));
            int nl = out.indexOf('\n');
            return nl < 0 ? out : stripAscii(out.substring(0, nl));
        } catch (IOException | RuntimeException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            if (p != null) p.destroyForcibly();
        }
    }

    /**
     * The data directory a server uses unless told otherwise, and so where its discovery file is: {@value #DATA_DIR_ENV}
     * if it is set and not blank, for a server of an app's own; else the shared server's ({@link SharedLocations}: the
     * machine's config, the user's, or the platform's place under the account's home), which no other variable of the
     * caller's moves. The account's home is asked of the OS ({@link org.fornax4j.api.internal.AccountHome}) only in
     * that last case.
     *
     * @throws IllegalStateException for a shared server's config that isn't taken ({@link SharedLocations#resolve()})
     * @throws org.fornax4j.api.internal.AccountHome.Unknown when the OS can't give the account's home
     */
    public static Path dataDir() {
        return dataDir(System::getenv, System.getProperty("os.name"), org.fornax4j.api.internal.AccountHome::home);
    }

    /**
     * {@link #dataDir()} with the environment, the OS's name and the account's home given: for {@code fornax server}'s
     * default {@code --data-dir}, which has its own environment, and tests. {@code env} is read for
     * {@value #DATA_DIR_ENV} alone; {@code home} is asked for only without it.
     */
    public static Path dataDir(UnaryOperator<String> env, String osName, Supplier<String> home) {
        String dir = env.apply(DATA_DIR_ENV);
        return dir != null && !dir.isBlank() ? Path.of(dir) : SharedLocations.resolve(osName, home.get()).dataDir();
    }

    /**
     * {@link #dataDir(UnaryOperator, String, Supplier)} with the home {@code home} given as it is. As that, without
     * {@value #DATA_DIR_ENV} this is the shared server's data directory (#1261), under {@code home} only where no
     * {@code shared-server.properties} names one: it no longer reads {@code XDG_DATA_HOME} or {@code LOCALAPPDATA}.
     *
     * @deprecated use {@link #dataDir(UnaryOperator, String, Supplier)}, which asks for the account's home only when
     *             it is needed
     */
    @Deprecated(since = "0.4.9", forRemoval = true)
    public static Path dataDir(UnaryOperator<String> env, String osName, String home) {
        return dataDir(env, osName, () -> home);
    }

    /**
     * Where a server keeps what outlasts it (its pins, its discovery file) unless told: the platform's place for an
     * application's data, a {@code fornax/server} folder in {@code ~/Library/Application Support} on macOS, in
     * {@code %LOCALAPPDATA%} on Windows (beside the natives' {@code fornax\cache}; pins name models on this machine's
     * disk, so they don't roam), and in {@code $XDG_DATA_HOME} ({@code ~/.local/share} when it is unset or not a full
     * path) elsewhere, inside the {@code fornax} folder install.sh installs into, so deleting that folder to uninstall
     * takes it too. Here, in the API, because a client finds the server by it as well as the server uses it. The
     * shared server's default ({@link SharedLocations}) is this with no environment, {@code env} always null, so that
     * neither {@code XDG_DATA_HOME} nor {@code LOCALAPPDATA} of whichever app starts it moves it.
     *
     * @param osName the {@code os.name} system property
     * @param env    the environment ({@code System::getenv})
     * @param home   the account's home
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
