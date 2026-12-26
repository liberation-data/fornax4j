package org.fornax4j.api.internal;

import org.fornax4j.api.ServerDiscovery;
import org.fornax4j.api.ServerDiscovery.RunningServer;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The server's lock of its data directory, as a client and {@code fornax server --detach} see it: {@value #NAME} in
 * this machine's folder of the data directory ({@link ServerDiscovery#hostDir}), beside {@code server.json}, which a
 * server holds from its start until it has closed (fornax-server's {@code Discovery}), and which the operating system
 * lets go when its process dies. So a held lock means a server is running or starting for the data directory, and a
 * second one started then only waits for it and exits 3.
 *
 * <p>Looking is taking it for a moment, shared, and letting it go ({@link #held}), on a channel kept open for the life
 * of this JVM, one for each lock file: on POSIX, closing any channel to a file lets go of every lock this process holds
 * on it, so a channel opened and closed to look would free the lock of a server running in this JVM, which apps may
 * build ({@code FornaxServer.Builder#discovery}). Letting go of the lock taken goes first, then the JVM's own record
 * of it, so a server of this JVM that takes the lock just after is never undone. Shared, so that two clients looking at
 * once don't see each other as the server; a server that starts while one looks finds the lock taken, and tries again a
 * moment later, as it does for any holder.
 */
public final class ServerLock {
    private ServerLock() {}

    /** The lock file's name, in this machine's folder of the data directory. */
    public static final String NAME = "server.lock";

    /** A channel kept open to look at a lock file, and that file's key, to tell a lock file made again. */
    private record Probe(FileChannel channel, Object fileKey) {}

    /** The channels to each lock file looked at, by path; guarded by itself. Never closed: see the class's comment. */
    private static final Map<Path, Probe> PROBES = new HashMap<>();

    /** The lock file of the data directory {@code dataDir}, for this machine. */
    public static Path file(Path dataDir) { return ServerDiscovery.hostDir(dataDir).resolve(NAME); }

    /**
     * Whether a process holds the lock file {@code lock}: this JVM (a server of its own) or another. False when there
     * is no such file, or something else in its place (a link, a folder): no server has locked that.
     *
     * @throws IOException when it can't be opened or the file system can't lock files
     */
    public static boolean held(Path lock) throws IOException {
        synchronized (PROBES) {
            BasicFileAttributes a;
            try { a = Files.readAttributes(lock, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS); }
            catch (NoSuchFileException e) { return false; }
            if (!a.isRegularFile()) return false;
            Probe p = PROBES.get(lock);
            if (p == null || !p.channel().isOpen() || !Objects.equals(p.fileKey(), a.fileKey())) {
                // a lock file made again: the old channel is left open too, as closing it could free a lock of this
                // JVM's on the old file
                p = new Probe(FileChannel.open(lock, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS), a.fileKey());
                PROBES.put(lock, p);
            }
            try {
                FileLock l = p.channel().tryLock(0, Long.MAX_VALUE, true);
                if (l == null) return true;   // another process's
                l.release();
                return false;
            } catch (OverlappingFileLockException e) {   // held in this JVM
                return true;
            }
        }
    }

    /**
     * Whether the data directory {@code dataDir}'s lock is held ({@link #held}): a server is running or starting there,
     * so a second one started now would only wait for it, and exit 3. False when it can't be looked at, as for no lock:
     * the launcher's server, which takes it, then says why.
     */
    public static boolean locked(Path dataDir) {
        try {
            return held(file(dataDir));
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            return false;
        }
    }

    /**
     * The server the discovery file of {@code dataDir} names, when it is running but hasn't proved itself
     * ({@link ServerDiscovery#find(Path)} gave none): its process alive and the data directory's lock held
     * ({@link #locked}). A server loading a model, say, may be too busy to answer discovery's check in time; a second
     * one started then would only wait for it, and exit 3. Empty when the file isn't there or isn't taken
     * ({@link ServerDiscovery#read}), its process is gone (the lock's holder is then one still starting), or the lock is
     * free (a file a crash left, its pid since given to another process). Never asks the server anything: what it
     * returns hasn't proved it holds its token, so the token isn't to be sent to it.
     */
    public static Optional<RunningServer> busy(Path dataDir) {
        Optional<RunningServer> listed = ServerDiscovery.read(ServerDiscovery.file(dataDir));
        if (listed.isEmpty() || !ProcessHandle.of(listed.get().pid()).map(ProcessHandle::isAlive).orElse(false))
            return Optional.empty();
        return locked(dataDir) ? listed : Optional.empty();
    }
}
