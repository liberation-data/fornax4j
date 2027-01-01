package org.fornax4j;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.channels.ReadableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashMap;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * The SHA-256 of files on disk, worked out only when asked ({@link Resolved.File#sha256()}): a model's file is gigabytes,
 * so nothing is hashed until something wants the hash. One hash per file at a time: a second asker of a file being
 * hashed waits for that hash rather than reading the file again. What is worked out is kept for the
 * {@link #DEFAULT_MAX} files asked of most recently, each with what changes when the file does (its file key, which is
 * its inode where there is one, its size, its modification and change times), so a file rewritten in place, even with
 * its old size and modification time put back, is hashed again. For a file the Hub keeps in git, git's hash of it is
 * worked out in the same read ({@link #withGitSha1}), so its git hash can be checked as its SHA-256 is worked out.
 */
final class FileHashes {
    /** How many files' hashes are kept: far more than the models one process serves. */
    static final int DEFAULT_MAX = 1024;
    /** How long a hash may take beyond the time its file's size gives it ({@link #MIN_RATE}). */
    static final Duration DEFAULT_BASE = Duration.ofMinutes(10);
    /** The slowest read, in bytes a second, a file's hash is given time for: past it, the hash fails. */
    static final long MIN_RATE = 8L << 20;
    /** How many times a file that changes while it is read is read again before its hash fails. */
    static final int TRIES = 3;

    /** Opens a file to read it whole: the file system, but for tests. */
    interface Reader {
        ReadableByteChannel open(Path real) throws IOException;
    }

    /** What changes when a file does. */
    private record Stamp(Object fileKey, long size, long modified, long changed) {}

    /** A file's hashes, as lower-case hex: its SHA-256, and git's hash of it where that was asked for, else null. */
    record Hashes(String sha256, String gitSha1) {}

    private record Done(Stamp stamp, Hashes hashes) {}

    /** A hash being worked out, and the time ({@link System#nanoTime}) by which it has ended. */
    private record Running(CompletableFuture<Hashes> hashes, long until) {}

    /**
     * Runs every hash's deadline: one daemon thread, made when a hash first needs it and gone once none has for a while.
     * A deadline cancelled is taken off at once, so a hash done isn't held until its deadline's time.
     */
    private static final ScheduledThreadPoolExecutor DEADLINES = deadlines();

    private static ScheduledThreadPoolExecutor deadlines() {
        var d = new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name("fornax-hash-deadline").factory());
        d.setRemoveOnCancelPolicy(true);
        d.setKeepAliveTime(10, TimeUnit.SECONDS);
        d.allowCoreThreadTimeOut(true);
        return d;
    }

    private final int max;
    private final Map<Path, Done> done;
    private final ConcurrentHashMap<Path, Running> running = new ConcurrentHashMap<>();
    private final AtomicInteger hashed = new AtomicInteger();
    /** Told of each file as it starts to be hashed: for tests, which slow it down to make askers overlap. */
    private final Consumer<Path> starting;
    private final Duration base;
    private final Reader reader;

    FileHashes() { this(DEFAULT_MAX, p -> {}); }

    FileHashes(int max, Consumer<Path> starting) { this(max, starting, DEFAULT_BASE, FileChannel::open); }

    FileHashes(int max, Consumer<Path> starting, Duration base, Reader reader) {
        if (max < 1) throw new IllegalArgumentException("max " + max);
        this.max = max;
        this.starting = starting;
        this.base = Objects.requireNonNull(base, "base");
        this.reader = Objects.requireNonNull(reader, "reader");
        this.done = new LinkedHashMap<>(16, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<Path, Done> eldest) { return size() > FileHashes.this.max; }
        };
    }

    /** How many deadlines are waiting on the clock: for tests that a hash done leaves none behind. */
    static int deadlinesPending() { return DEADLINES.getQueue().size(); }

    /** How many times a file has been read to hash it: for tests that nothing is hashed twice, or at all. */
    int hashed() { return hashed.get(); }

    /**
     * The SHA-256 of the file, as lower-case hex: the one kept for it if the file hasn't changed since, else read now.
     * Only a regular file is hashed. A hash has a deadline, {@link #DEFAULT_BASE} and the time its size takes at
     * {@link #MIN_RATE}: one not done by then fails. At the deadline its waiters and later askers are let go at once,
     * while the thread doing the read returns only when its OS call does. Either every asker of that read gets its hash
     * or every one gets its deadline's failure. A file that changes while it is read is read again, up to
     * {@link #TRIES} times, and then its hash fails: a hash is given only for bytes that held still while read. An
     * asker of a file another is hashing waits for that hash, until its deadline, and stops waiting when interrupted.
     * When that hash fails, its waiters fail with it, all at once; only when it failed because its own thread was
     * interrupted does a waiter hash the file itself.
     *
     * @throws UncheckedIOException when the file can't be read, isn't a regular file, changes each time it is read,
     *                              or isn't read by its deadline, or the asker is interrupted while it waits
     */
    String sha256(Path file) { return hash(file, false).sha256(); }

    /**
     * The SHA-256 of the file and git's hash of it, {@code sha1("blob " + size + "\0" + bytes)}, both worked out in one
     * read: those kept for it if the file hasn't changed since and git's was worked out then too, else read now, as
     * {@link #sha256} reads it.
     *
     * @throws UncheckedIOException as {@link #sha256} throws it
     */
    Hashes withGitSha1(Path file) { return hash(file, true); }

    /**
     * The file's real path, when that is a regular file: what can be hashed, and what a model is loaded from.
     *
     * @throws UncheckedIOException when it can't be found, or isn't a regular file (a device, a pipe, a folder)
     */
    static Path regularFile(Path file) {
        Path real;
        try { real = file.toRealPath(); }
        catch (IOException e) { throw new UncheckedIOException(file + ": " + e.getMessage(), e); }
        if (!Files.isRegularFile(real))
            throw new UncheckedIOException(new IOException(file + (file.equals(real) ? "" : " (" + real + ")")
                    + " isn't a regular file: only a regular file is a model's file"));
        return real;
    }

    private Hashes hash(Path file, boolean git) {
        Path real = regularFile(file);
        while (true) {
            Optional<Hashes> kept = kept(real, stamp(real), git);
            if (kept.isPresent()) return kept.get();
            Running mine = new Running(new CompletableFuture<>(), System.nanoTime() + deadline(stamp(real).size()));
            Running other = running.putIfAbsent(real, mine);
            if (other != null) {   // another asker is hashing it: wait, then take what it kept (or hash, if it changed)
                await(real, other);
                continue;
            }
            try {
                Hashes h = read(real, git, mine);
                running.remove(real, mine);   // let go before its waiters wake, so one asking again finds the file free
                mine.hashes().complete(h);
                return h;
            } catch (RuntimeException | Error e) {   // its waiters fail with it, or ask again (await)
                running.remove(real, mine);
                mine.hashes().completeExceptionally(e);
                throw e;
            } finally {
                running.remove(real, mine);
            }
        }
    }

    /**
     * Waits for another asker's hash of a file, until a little past its deadline, and as long as this one isn't
     * interrupted. When that hash failed on the file (it isn't a regular file, changed each time it was read, wasn't
     * read by its deadline, or couldn't be read), this fails the same way at once; when it failed otherwise, its own
     * thread interrupted or an error of its own, this returns, and the file is asked of again.
     */
    private static void await(Path real, Running other) {
        long left = other.until() - System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        try {
            other.hashes().get(Math.max(left, 0), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UncheckedIOException(new InterruptedIOException(real + ": interrupted while waiting for its hash"));
        } catch (TimeoutException e) {
            throw new UncheckedIOException(new IOException(real + ": its hash wasn't done by its deadline"));
        } catch (ExecutionException e) {
            if (e.getCause() instanceof UncheckedIOException u && !(u.getCause() instanceof InterruptedIOException))
                throw new UncheckedIOException(u.getCause().getMessage(), u.getCause());   // the file's failure is shared
        } catch (CancellationException e) { /* asked again */ }
    }

    /** Reads a file until its bytes hold still while read, up to {@link #TRIES} times; keeps and gives their hashes. */
    private Hashes read(Path real, boolean git, Running mine) {
        for (int i = 0; i < TRIES; i++) {
            Stamp before = stamp(real);
            Optional<Hashes> kept = kept(real, before, git);   // finished between the look above and this one's turn
            if (kept.isPresent()) return kept.get();
            hashed.incrementAndGet();
            starting.accept(real);
            Hashes h = digest(real, before.size(), git, mine);
            if (h != null && before.equals(stamp(real))) {
                synchronized (done) { done.put(real, new Done(before, h)); }
                return h;
            }   // changed while read: read again
        }
        throw new UncheckedIOException(new IOException(real + " changed each of the " + TRIES
                + " times it was read: no hash is given for bytes that didn't hold still"));
    }

    /** The time a hash of a file of {@code size} bytes is given, in nanoseconds. */
    private long deadline(long size) {
        long forSize = size / MIN_RATE >= TimeUnit.DAYS.toSeconds(365) ? TimeUnit.DAYS.toNanos(365)
                : TimeUnit.SECONDS.toNanos(size / MIN_RATE + 1);
        return base.toNanos() + forSize;
    }

    private Optional<Hashes> kept(Path real, Stamp now, boolean git) {
        synchronized (done) {
            Done d = done.get(real);
            return d != null && d.stamp().equals(now) && (!git || d.hashes().gitSha1() != null)
                    ? Optional.of(d.hashes()) : Optional.empty();
        }
    }

    private static Stamp stamp(Path real) {
        try {
            BasicFileAttributes a = Files.readAttributes(real, BasicFileAttributes.class);
            long changed = -1;
            try {   // the change time moves on any write, and on putting a modification time back
                if (Files.getAttribute(real, "unix:ctime") instanceof FileTime t) changed = t.to(TimeUnit.NANOSECONDS);
            } catch (UnsupportedOperationException | IllegalArgumentException e) { /* no unix view: the rest decides */ }
            return new Stamp(a.fileKey(), a.size(), a.lastModifiedTime().to(TimeUnit.NANOSECONDS), changed);
        } catch (IOException e) { throw new UncheckedIOException(real + ": " + e.getMessage(), e); }
    }

    /**
     * Its SHA-256, and git's hash of it too where asked, as of {@code size} bytes, in one read; null when it doesn't
     * have that many bytes (it changed). Fails when not done by the hash's deadline, which is set before the file is
     * opened: then the hash fails and lets its file go at once, for its waiters and later askers, even while an open
     * or a read that waits (a pipe, a stalled mount) holds this thread, and the file is closed on a thread of its own,
     * which ends a read that waits; the thread doing the read returns only when its OS call does. The read ending and
     * the deadline exclude each other: whichever comes first decides, so a read that ends after its deadline fired
     * fails as its waiters did, rather than giving a hash they were told it doesn't have.
     */
    private Hashes digest(Path real, long size, boolean git, Running mine) {
        if (!Files.isRegularFile(real))
            throw new UncheckedIOException(new IOException(real + " isn't a regular file: only a regular file is hashed"));
        AtomicBoolean late = new AtomicBoolean();
        AtomicReference<ReadableByteChannel> opened = new AtomicReference<>();
        ScheduledFuture<?> deadline = DEADLINES.schedule(() -> {
            if (!late.compareAndSet(false, true)) return;   // the read ended first: what it gives stands
            mine.hashes().completeExceptionally(late(real));
            running.remove(real, mine);
            ReadableByteChannel in = opened.get();   // a close waits for a read stuck in the OS: not on this clock's thread
            if (in != null) Thread.ofPlatform().daemon().name("fornax-hash-close").start(() -> close(in));
        }, mine.until() - System.nanoTime(), TimeUnit.NANOSECONDS);
        try (ReadableByteChannel in = reader.open(real)) {
            opened.set(in);
            if (late.get()) throw late(real);   // opened after its deadline
            var sha256 = java.security.MessageDigest.getInstance("SHA-256");
            var sha1 = git ? java.security.MessageDigest.getInstance("SHA-1") : null;
            if (sha1 != null) sha1.update(("blob " + size + "\0").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            ByteBuffer buf = ByteBuffer.allocate(1 << 16);
            long read = 0;
            for (int n; (n = in.read(buf.clear())) >= 0; ) {
                if (late.get() || System.nanoTime() - mine.until() > 0) throw late(real);
                read += n;
                if (read > size) return ended(late, mine, real, null);   // longer than it was: changed
                sha256.update(buf.array(), 0, n);
                if (sha1 != null) sha1.update(buf.array(), 0, n);
            }
            if (read != size) return ended(late, mine, real, null);
            var hex = java.util.HexFormat.of();
            return ended(late, mine, real,
                    new Hashes(hex.formatHex(sha256.digest()), sha1 == null ? null : hex.formatHex(sha1.digest())));
        } catch (IOException e) {
            if (!late.compareAndSet(false, true)) throw late(real);
            if (e instanceof ClosedByInterruptException || e instanceof InterruptedIOException) {
                var stopped = new InterruptedIOException(real + ": interrupted while it was read, so it has no hash");
                stopped.initCause(e);
                throw new UncheckedIOException(stopped);
            }
            throw new UncheckedIOException(real + ": " + e.getMessage(), e);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);   // every JDK has both
        } finally {
            deadline.cancel(false);
        }
    }

    /**
     * What a read gives, once it has ended before its deadline: the end and the deadline are settled by one
     * compare-and-set, so when the deadline came first (and failed its waiters) the read fails the same way. An end
     * past the deadline's time fails too, though its clock is late, as each read before it does.
     */
    private Hashes ended(AtomicBoolean late, Running mine, Path real, Hashes h) {
        if (!late.compareAndSet(false, true) || System.nanoTime() - mine.until() > 0) throw late(real);
        return h;
    }

    private static void close(ReadableByteChannel in) {
        if (in == null) return;
        try { in.close(); } catch (IOException e) { /* closed either way */ }
    }

    private UncheckedIOException late(Path real) {
        return new UncheckedIOException(new IOException(real + " wasn't read by its deadline, so it has no hash"));
    }

    /** Git's hash of a file, {@code sha1("blob " + size + "\0" + bytes)}, as lower-case hex: read whole, for a small file. */
    static String gitSha1(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        try {
            java.security.MessageDigest d = java.security.MessageDigest.getInstance("SHA-1");
            d.update(("blob " + bytes.length + "\0").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            return java.util.HexFormat.of().formatHex(d.digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /**
     * The name of the blob a file is, when its real path is a blob in the Hugging Face cache at {@code cacheRoot}
     * ({@code <root>/models--<owner>--<name>/blobs/<name>}): a blob there is named for its contents, so its name is
     * taken as its hash, unread. That name was checked against the bytes by Fornax4j's own downloads; a blob written
     * into the cache by another tool, or a git-kept file downloaded without its size known, is taken by its name all
     * the same, so whoever can write the cache as the server's OS user is trusted for what it holds. Empty for a file
     * anywhere else, however its folders are named: its name says nothing, and it is hashed.
     */
    static Optional<String> blobName(Path file, Path cacheRoot) {
        try {
            Path real = file.toRealPath(), root = cacheRoot.toRealPath();
            Path blobs = real.getParent(), repo = blobs == null ? null : blobs.getParent();
            if (repo == null || !root.equals(repo.getParent()) || !"blobs".equals(String.valueOf(blobs.getFileName()))
                    || !String.valueOf(repo.getFileName()).startsWith("models--"))
                return Optional.empty();
            return Optional.of(real.getFileName().toString());
        } catch (IOException e) {
            return Optional.empty();
        }
    }
}
