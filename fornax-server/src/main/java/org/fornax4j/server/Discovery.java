package org.fornax4j.server;

import org.fornax4j.api.Secret;
import org.fornax4j.api.ServerDiscovery;
import org.fornax4j.api.internal.ServerLock;
import org.fornax4j.api.internal.StrictModes;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The server's side of the discovery file ({@link ServerDiscovery}, #939), with {@link FornaxServer.Builder#discovery}:
 * the lock on {@value #LOCK_NAME} in this machine's folder of the data directory, {@code <data dir>/hosts/<host>}
 * ({@link ServerDiscovery#hostDir}), apart from the folders the server keeps there,
 * held from {@link FornaxServer.Builder#build} until the server has closed, so that two servers starting at once for
 * one data directory on one machine can't both run; the token clients use ({@link #admitting}), and prove the server
 * by ({@link #attesting}); and {@value ServerDiscovery#FILE_NAME} beside the lock, written once the server answers
 * ({@link #write}) and deleted as it stops ({@link #withdraw}). The lock is the operating system's, so a process that dies loses it, and a
 * crash never leaves a data directory locked; the lock file stays, to be locked again.
 */
final class Discovery {
    /**
     * The lock file's name, beside the discovery file in this machine's folder of the data directory:
     * {@code <data dir>/hosts/<host>/server.lock}.
     */
    static final String LOCK_NAME = ServerLock.NAME;

    /** How long a second server waits for the first one's discovery file before it gives up on it as still starting. */
    static final Duration WAIT = Duration.ofSeconds(10);

    /**
     * The name the token goes by among the server's keys, as a request's log line says it ({@code key=(discovery)}):
     * one a keys file's key can't have, so the two are never confused.
     */
    static final String KEY_NAME = "(discovery)";

    /** How often a second server looks for the first one's discovery file, and tries the lock again. */
    private static final Duration POLL = Duration.ofMillis(100);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final DateTimeFormatter MILLIS = new DateTimeFormatterBuilder().appendInstant(3).toFormatter();

    /**
     * The lock files a server of this JVM holds, by their real path. Another server of this JVM for one of them never
     * opens it: closing any channel to a file may let go of every lock the process holds on it (see {@link FileLock}),
     * which would free the running server's for other processes. As {@code FornaxHub}'s blob locks do.
     * Per class loader: a server loaded by another class loader in this JVM has a set of its own.
     */
    private static final Set<Path> HELD = ConcurrentHashMap.newKeySet();

    /** This machine's folder in the data directory, where the lock and the file are. */
    private final Path dir;
    /** Its lock file's real path, in {@link #HELD}. */
    private final Path key;
    private final FileChannel channel;
    private final FileLock lock;
    private final Secret token = newToken();
    private final long pid = ProcessHandle.current().pid();

    private Discovery(Path dir, Path key, FileChannel channel, FileLock lock) {
        this.dir = dir;
        this.key = key;
        this.channel = channel;
        this.lock = lock;
    }

    /**
     * Takes the lock of the data directory {@code dataDir} for the machine {@code host} names
     * ({@link ServerDiscovery#hostName()}), in {@code <dataDir>/hosts/<host>} ({@link ServerDiscovery#hostDir}), made
     * with that folder, and {@code hosts} too, if need be (each 0700, {@link #ownFolder}). When another process (or
     * another server in this JVM) holds it, waits up to {@code wait} for that server's discovery file, trying the lock
     * again meanwhile, as the holder may be a server on its way out. A file counts once it passes a client's stale
     * check ({@link ServerDiscovery#find(Path, String)}), so one a crash left isn't taken for the holder's.
     *
     * @throws AlreadyRunningException naming the server that holds it once its file names a server that answers, or
     *                                 as one starting when no such file appears in time
     * @throws IOException             saying so, when the file system can't lock files at all, or when the folder or
     *                                 its path is one others could change ({@link #ownFolder})
     */
    static Discovery take(Path dataDir, String host, Duration wait) throws IOException {
        Path dir = ServerDiscovery.hostDir(dataDir, host);
        ownFolder(dir);
        Path key = dir.toRealPath().resolve(LOCK_NAME);
        long deadline = System.nanoTime() + wait.toNanos();
        while (true) {
            Discovery taken = tryTake(dir, key);
            if (taken != null) return taken;
            // checked as a client checks it: a file a crash left names a process gone, or one under a pid used
            // again that can't prove it holds the token; the holder is still starting then
            var running = ServerDiscovery.find(dataDir, host);
            if (running.isPresent()) throw new AlreadyRunningException(running.get().url(), running.get().pid());
            if (System.nanoTime() - deadline >= 0) throw new AlreadyRunningException(dir.resolve(LOCK_NAME), wait);
            try { Thread.sleep(POLL); }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("interrupted waiting for the server holding " + dir.resolve(LOCK_NAME));
            }
        }
    }

    /**
     * Makes this machine's folder {@code dir} if need be, each missing level 0700, on POSIX, and checks the path as a
     * client will: the discovery file is only taken from a folder no one else could change, on a path no one else could
     * change ({@link StrictModes#ownFolder}). It never changes the mode of a folder that is there already: one others
     * could change may be shared on purpose, or carry ACLs a chmod would cut, so anything unsafe refuses the start
     * before the lock is taken, rather than write a file every client refuses, with the {@code chmod} for each folder
     * of this user's that others may write ({@link #fixes}). Off POSIX the folder is only made.
     *
     * @throws IOException saying why the folder isn't safe and how to fix it, or to start with {@code --no-discovery}
     */
    static void ownFolder(Path dir) throws IOException {
        if (!dir.getFileSystem().supportedFileAttributeViews().contains("unix")) {
            Files.createDirectories(dir);
            return;
        }
        Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(OWNER_ONLY));
        int uid = StrictModes.processUid();
        try {
            StrictModes.ownFolder(dir, uid, "a discovery file");
        } catch (IllegalArgumentException e) {
            List<String> fixes = fixes(dir, uid);
            throw new IOException("the discovery folder " + dir + " " + e.getMessage()
                    + (fixes.isEmpty() ? "" : "; to fix every folder on the path: " + String.join(" && ", fixes))
                    + "; or start the server with --no-discovery", e);
        }
    }

    /**
     * The {@code chmod} for each folder a client's walk of {@code dir} looks a name up in ({@link StrictModes#walk},
     * a link's own folder included) that its group or others may write, non-sticky, from the root down, and for
     * {@code dir}'s real folder itself, sticky or not (as {@link StrictModes#ownFolder} has them). Empty when the path
     * can't be resolved, or a folder or link on it is another owner's (root's included), which no chmod of this
     * user's fixes. A refusal lists them all, so one command fixes the lot.
     */
    static List<String> fixes(Path dir, int uid) {
        List<String> fixes = new ArrayList<>();
        try {
            List<Path> writable = new ArrayList<>();
            writable.add(StrictModes.walk(dir, uid, "a discovery file", writable));
            for (Path p : writable) {
                int mode = (Integer) Files.getAttribute(p, "unix:mode", LinkOption.NOFOLLOW_LINKS);
                if ((Integer) Files.getAttribute(p, "unix:uid", LinkOption.NOFOLLOW_LINKS) != uid) return List.of();
                String who = StrictModes.who((mode & 020) != 0, (mode & 02) != 0);
                if (who != null) fixes.add("chmod " + StrictModes.chmodWho(who) + "-w " + p);
            }
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
        return fixes;
    }

    /** {@code rwx------}: a folder only its owner may list, enter or change. */
    private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rwx------");

    /**
     * The lock, or null when someone holds it: a server of this JVM ({@link #HELD}, when the file isn't opened at
     * all), another process, or another channel in this JVM. A channel opened only to find the lock taken is closed
     * at once, when no server of this JVM holds it, so closing it frees nothing.
     */
    private static Discovery tryTake(Path dir, Path key) throws IOException {
        if (!HELD.add(key)) return null;
        FileChannel ch = null;
        try {
            ch = FileChannel.open(key, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            FileLock lock;
            try { lock = ch.tryLock(); }
            catch (OverlappingFileLockException e) { lock = null; }
            catch (IOException e) { throw noLocks(key, e); }
            if (lock != null) return new Discovery(dir, key, ch, lock);
            ch.close();
            HELD.remove(key);
            return null;
        } catch (IOException | RuntimeException | Error e) {
            try { if (ch != null) ch.close(); } finally { HELD.remove(key); }
            throw e;
        }
    }

    /**
     * The failure for a lock the file system refused, rather than found taken (ENOLCK: an NFS mount without its lock
     * service, some FUSE and network file systems): without a lock, two servers could run for one data directory, so
     * the server doesn't start, and says what to do instead.
     */
    static IOException noLocks(Path lockFile, IOException e) {
        return new IOException("can't lock " + lockFile + " (" + DataFiles.reason(e) + "): its file system may not "
                + "support file locks; start the server with --no-discovery, or keep its data in another folder "
                + "(FORNAX_DATA_DIR or --data-dir) on a local disk", e);
    }

    /** 32 random bytes, as base64url without padding: 43 characters. */
    private static Secret newToken() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        return Secret.of(Base64.getUrlEncoder().withoutPadding().encodeToString(b));
    }

    /**
     * {@code keys} with the token among them, as {@value #KEY_NAME}: null when {@code keys} is (a server without keys
     * lets every request in, the token's too, and adding one would lock out every client that has none). The set is
     * made again only when {@code keys} gives a new one, as a keys file's reload does.
     */
    Supplier<KeySet> admitting(Supplier<KeySet> keys) {
        if (keys == null) return null;
        byte[] digest = ApiKeys.digest(token);
        AtomicReference<KeySet[]> last = new AtomicReference<>(new KeySet[2]);   // {from, made}
        return () -> {
            KeySet set = keys.get();
            if (set == null) return null;
            KeySet[] l = last.get();
            if (l[0] == set) return l[1];
            KeySet made = set.plus(KEY_NAME, digest);
            last.set(new KeySet[]{set, made});
            return made;
        };
    }

    /**
     * The token alone, as a key that answers a challenge ({@link Attestation}) but lets nothing in: for a server
     * without keys, which takes every request and so has no keys to answer with. A client still has to tell it from
     * another process on its pid or port before it is sent anything ({@link ServerDiscovery#find}), and this is what it
     * proves itself with. Admitting is left as it was: a keyless server stays open, and the token isn't required.
     */
    KeySet attesting() { return KeySet.of(null, java.util.List.of()).plus(KEY_NAME, ApiKeys.digest(token)); }

    /**
     * Writes the discovery file, owner-only and at once ({@link DataFiles#writeOwnerOnly}): called once the server
     * answers at {@code url}, so that a file that exists names a server that answers.
     *
     * @param url the loopback URL, without {@code /v1}
     */
    void write(String url, int port, String version, Instant started) throws IOException {
        var doc = Json.obj(ServerDiscovery.FIELD_FORMAT, ServerDiscovery.FORMAT, ServerDiscovery.FIELD_URL, url,
                ServerDiscovery.FIELD_PORT, port, ServerDiscovery.FIELD_PID, pid, ServerDiscovery.FIELD_VERSION, version,
                ServerDiscovery.FIELD_TOKEN, token.reveal(),
                ServerDiscovery.FIELD_STARTED, started.truncatedTo(ChronoUnit.SECONDS).toString());
        // when this process started, for clients that want it; left out when the system won't say. Format 1 has it,
        // so it stays, though ServerDiscovery proves the server by its token rather than by this
        ProcessHandle.current().info().startInstant()
                .ifPresent(at -> doc.put(ServerDiscovery.FIELD_PID_STARTED, millis(at)));
        DataFiles.writeOwnerOnly(file(), doc);
    }

    /**
     * {@code at} as ISO-8601 UTC with its milliseconds always there ({@code .000} too, which {@link Instant#toString}
     * leaves out): the contract's form for {@code pidStarted}, which a reader elsewhere may parse strictly.
     */
    static String millis(Instant at) { return MILLIS.format(at); }

    /**
     * Deletes the discovery file if it still names this process, as the server stops; another's (one written by a
     * server that took the directory over) is left. A failure is logged: the stop goes on.
     */
    void withdraw(Consumer<String> log) {
        Path file = file();
        try {
            if (ServerDiscovery.read(file).filter(s -> s.pid() == pid).isPresent()) Files.deleteIfExists(file);
        } catch (IOException e) {
            log.accept("warning: couldn't delete " + file + " (" + DataFiles.reason(e) + ")");
        }
    }

    /** Lets the lock go, once the server has stopped: the next server for the data directory may start. */
    void release() {
        try {
            lock.release();
        } catch (IOException e) {
            // closing the channel releases it too
        }
        try { channel.close(); }
        catch (IOException e) { /* the process's end releases it */ }
        finally { HELD.remove(key); }
    }

    /** The discovery file. */
    Path file() { return dir.resolve(ServerDiscovery.FILE_NAME); }

    /** The token, for tests: never logged. */
    Secret token() { return token; }
}
