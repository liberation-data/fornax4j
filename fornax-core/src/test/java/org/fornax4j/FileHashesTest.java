package org.fornax4j;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousCloseException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
import java.nio.channels.ReadableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** The SHA-256s of files on disk, worked out when asked: once per file at a time, kept for a bounded number, re-read on change. */
class FileHashesTest {
    @TempDir Path dir;

    static String sha256(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    /** Several askers of one file at once: one reads it, the others wait for its hash. */
    @Test void askersAtOnceShareOneHash() throws Exception {
        byte[] content = new byte[1 << 16];
        content[7] = 1;
        Path file = Files.write(dir.resolve("model.gguf"), content);
        var hashes = new FileHashes(8, p -> {
            try { Thread.sleep(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        CountDownLatch go = new CountDownLatch(1);
        List<Future<String>> asked = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 8; i++) asked.add(pool.submit(() -> { go.await(); return hashes.sha256(file); }));
            go.countDown();
            for (Future<String> f : asked) assertEquals(sha256(content), f.get());
        }
        assertEquals(1, hashes.hashed(), "one read for every asker");
        hashes.sha256(dir.resolve(".").resolve("model.gguf"));
        assertEquals(1, hashes.hashed(), "kept, by its real path");
    }

    /** Only the files asked of most recently are kept: one dropped is read again when asked. */
    @Test void onlyTheMostRecentAreKept() throws Exception {
        var hashes = new FileHashes(2, p -> {});
        Path a = Files.writeString(dir.resolve("a"), "a"), b = Files.writeString(dir.resolve("b"), "b"),
                c = Files.writeString(dir.resolve("c"), "c");
        hashes.sha256(a);
        hashes.sha256(b);
        hashes.sha256(c);
        assertEquals(3, hashes.hashed());
        hashes.sha256(c);
        hashes.sha256(b);
        assertEquals(3, hashes.hashed(), "b and c kept");
        assertEquals(sha256("a".getBytes()), hashes.sha256(a));
        assertEquals(4, hashes.hashed(), "a dropped, so read again");
    }

    /** A file rewritten in place, with its size and modification time as before, is read again. */
    @Test void aFileRewrittenInPlaceIsReadAgain() throws Exception {
        var hashes = new FileHashes(8, p -> {});
        Path f = Files.writeString(dir.resolve("f"), "first");
        FileTime modified = Files.getLastModifiedTime(f);
        assertEquals(sha256("first".getBytes()), hashes.sha256(f));
        Thread.sleep(20);
        Files.writeString(f, "other");
        Files.setLastModifiedTime(f, modified);
        assertEquals(sha256("other".getBytes()), hashes.sha256(f));
        assertEquals(2, hashes.hashed());
    }

    /** A hash that fails with an error, not an exception, still lets the askers waiting on it go: the next one reads it. */
    @Test void anAskerWaitingOnAFailedHashIsLetGo() throws Exception {
        Path file = Files.writeString(dir.resolve("f"), "contents");
        AtomicBoolean first = new AtomicBoolean(true);
        CountDownLatch started = new CountDownLatch(1);
        var hashes = new FileHashes(8, p -> {
            if (!first.getAndSet(false)) return;
            started.countDown();
            try { Thread.sleep(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            throw new AssertionError("failed while reading");
        });
        ExecutorService pool = Executors.newFixedThreadPool(2, Thread.ofPlatform().daemon().factory());   // a hung one isn't waited for
        Future<String> failing = pool.submit(() -> hashes.sha256(file));
        started.await();
        Future<String> waiting = pool.submit(() -> hashes.sha256(file));
        assertThrows(java.util.concurrent.ExecutionException.class, failing::get);
        assertEquals(sha256("contents".getBytes()), waiting.get(5, TimeUnit.SECONDS), "not left waiting");
        pool.shutdown();
        assertEquals(2, hashes.hashed());
    }

    /** Git's hash of a file is git's own: {@code git hash-object} gives these for an empty file and for "hello\n". */
    @Test void gitsHashIsGits() throws Exception {
        assertEquals("e69de29bb2d1d6434b8b29ae775ad8c2e48c5391", FileHashes.gitSha1(Files.write(dir.resolve("empty"), new byte[0])));
        assertEquals("ce013625030ba8dba906f756967f9e9ca394464a", FileHashes.gitSha1(Files.writeString(dir.resolve("hello"), "hello\n")));
    }

    /** A file's SHA-256 and git's hash of it are worked out in one read, and kept for both kinds of asker while unchanged. */
    @Test void gitsHashAndTheSha256InOneRead() throws Exception {
        Path file = Files.writeString(dir.resolve("hello"), "hello\n");
        var hashes = new FileHashes();
        FileHashes.Hashes h = hashes.withGitSha1(file);
        assertEquals("ce013625030ba8dba906f756967f9e9ca394464a", h.gitSha1());
        assertEquals(sha256("hello\n".getBytes()), h.sha256());
        assertEquals(1, hashes.hashed(), "one read for both");
        assertEquals(h.sha256(), hashes.sha256(file));
        assertEquals(h, hashes.withGitSha1(file));
        assertEquals(1, hashes.hashed(), "kept");

        Path other = Files.writeString(dir.resolve("other"), "other");
        hashes.sha256(other);
        assertEquals(2, hashes.hashed());
        assertEquals(FileHashes.gitSha1(other), hashes.withGitSha1(other).gitSha1());
        assertEquals(3, hashes.hashed(), "a SHA-256 kept alone is read again for git's hash");
    }
    /** A read that waits until its channel is closed: a file whose bytes never come. */
    static final class Stalled implements ReadableByteChannel {
        final CountDownLatch reading = new CountDownLatch(1), closed = new CountDownLatch(1);

        @Override public int read(ByteBuffer b) throws IOException {
            reading.countDown();
            try { closed.await(); } catch (InterruptedException e) { throw new InterruptedIOException(); }
            throw new AsynchronousCloseException();
        }

        @Override public boolean isOpen() { return closed.getCount() > 0; }

        @Override public void close() { closed.countDown(); }
    }

    /** Only a regular file is hashed: a link to a device or a pipe, or a folder, is refused at once, never read. */
    @Test void onlyARegularFileIsHashed() throws Exception {
        var hashes = new FileHashes();
        List<Path> notFiles = new ArrayList<>(List.of(Files.createDirectory(dir.resolve("folder.gguf"))));
        Path zero = Path.of("/dev/zero");
        if (Files.exists(zero)) notFiles.add(Files.createSymbolicLink(dir.resolve("zero.gguf"), zero));
        Path fifo = dir.resolve("pipe.gguf");
        try {
            if (new ProcessBuilder("mkfifo", fifo.toString()).start().waitFor() == 0)
                notFiles.add(Files.createSymbolicLink(dir.resolve("to-pipe.gguf"), fifo));
        } catch (IOException e) { /* no mkfifo here: the others still show it */ }
        for (Path p : notFiles) {
            var refused = assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> assertThrows(UncheckedIOException.class, () -> hashes.sha256(p)), p.toString());
            assertTrue(refused.getMessage().contains("isn't a regular file"), refused.getMessage());
            assertThrows(UncheckedIOException.class, () -> hashes.withGitSha1(p), p.toString());
        }
        assertEquals(0, hashes.hashed(), "none read");
    }

    /** A read that doesn't end by its deadline fails, rather than holding its file, and its waiters, for ever. */
    @Test void aReadPastItsDeadlineFails() {
        var hashes = new FileHashes(8, p -> {}, Duration.ofMillis(300), p -> new Stalled());
        Path file = assertDoesNotThrow(() -> Files.writeString(dir.resolve("f"), "contents"));
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<String> first = pool.submit(() -> hashes.sha256(file));
            Future<String> second = pool.submit(() -> hashes.sha256(file));
            for (Future<String> f : List.of(first, second)) {
                var failed = assertThrows(ExecutionException.class, () -> f.get(10, TimeUnit.SECONDS));
                assertInstanceOf(UncheckedIOException.class, failed.getCause());
                assertTrue(failed.getCause().getMessage().contains("deadline"), failed.getCause().getMessage());
            }
        }
    }

    /** A hash done well before its deadline leaves nothing waiting on the deadline's clock. */
    @Test void aHashDoneLeavesNoDeadlineBehind() throws Exception {
        Path file = Files.writeString(dir.resolve("f"), "contents");
        var hashes = new FileHashes();
        int before = FileHashes.deadlinesPending();
        for (int i = 0; i < 5; i++) {
            Files.writeString(file, "contents".repeat(i + 1));   // another size each time: read again on coarse clocks too
            hashes.sha256(file);
        }
        assertEquals(5, hashes.hashed());
        assertEquals(before, FileHashes.deadlinesPending(), "each deadline taken off once its hash is done");
    }

    /** An asker waiting on another's hash stops waiting when interrupted, and says so. */
    @Test void aWaitingAskerStopsWhenInterrupted() throws Exception {
        Stalled stalled = new Stalled();
        var hashes = new FileHashes(8, p -> {}, Duration.ofMinutes(5), p -> stalled);
        Path file = Files.writeString(dir.resolve("f"), "contents");
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<String> hashing = pool.submit(() -> hashes.sha256(file));
            assertTrue(stalled.reading.await(5, TimeUnit.SECONDS));
            var waiting = new java.util.concurrent.atomic.AtomicReference<Thread>();
            Future<String> waiter = pool.submit(() -> { waiting.set(Thread.currentThread()); return hashes.sha256(file); });
            while (waiting.get() == null) Thread.onSpinWait();
            Thread.sleep(200);   // in its wait
            waiting.get().interrupt();
            var stopped = assertThrows(ExecutionException.class, () -> waiter.get(5, TimeUnit.SECONDS));
            assertInstanceOf(InterruptedIOException.class, stopped.getCause().getCause());
            stalled.close();
            assertThrows(ExecutionException.class, () -> hashing.get(5, TimeUnit.SECONDS));
        }
        assertEquals(1, hashes.hashed(), "the waiter read nothing");
    }

    /**
     * A reader of the file that rewrites it after each read, {@code times} times: with {@code rewrite}, then with it
     * and one more byte each time, so each rewrite changes the file's size, seen on a coarse file clock too.
     */
    static FileHashes.Reader changing(int times, byte[] rewrite) {
        AtomicInteger left = new AtomicInteger(times), done = new AtomicInteger();
        return p -> {
            FileChannel in = FileChannel.open(p);
            return new ReadableByteChannel() {
                @Override public int read(ByteBuffer b) throws IOException {
                    int n = in.read(b);
                    if (left.getAndDecrement() > 0) Files.write(p, Arrays.copyOf(rewrite, rewrite.length + done.getAndIncrement()));   // changed under the read
                    return n;
                }
                @Override public boolean isOpen() { return in.isOpen(); }
                @Override public void close() throws IOException { in.close(); }
            };
        };
    }

    /** A file that changes while it is read is read again, and its hash is of the bytes that held still. */
    @Test void aFileChangedWhileReadIsReadAgain() throws Exception {
        Path file = Files.writeString(dir.resolve("f"), "first");
        var hashes = new FileHashes(8, p -> {}, FileHashes.DEFAULT_BASE, changing(1, "second, longer".getBytes()));
        assertEquals(sha256("second, longer".getBytes()), hashes.sha256(file));
        assertEquals(2, hashes.hashed());
        assertEquals(sha256("second, longer".getBytes()), hashes.sha256(file));
        assertEquals(2, hashes.hashed(), "kept once it held still");
    }

    /** A file that changes every time it is read has no hash: a few reads, then it fails, keeping nothing. */
    @Test void aFileThatNeverHoldsStillHasNoHash() throws Exception {
        Path file = Files.writeString(dir.resolve("f"), "first");
        var hashes = new FileHashes(8, p -> {}, FileHashes.DEFAULT_BASE,
                changing(Integer.MAX_VALUE, "x".getBytes()));
        var refused = assertThrows(UncheckedIOException.class, () -> hashes.sha256(file));
        assertTrue(refused.getMessage().contains("changed"), refused.getMessage());
        assertEquals(FileHashes.TRIES, hashes.hashed());
        assertThrows(UncheckedIOException.class, () -> hashes.withGitSha1(file));
    }

    /**
     * An open that doesn't return by its deadline (a file that became a pipe, a stalled mount) fails its hash then, even
     * while the open stays stuck, and frees the file: a later asker starts a hash of its own.
     */
    @Test void anOpenPastItsDeadlineFreesTheFile() throws Exception {
        Path file = Files.writeString(dir.resolve("f"), "contents");
        CountDownLatch opening = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger opens = new AtomicInteger();
        var hashes = new FileHashes(8, p -> {}, Duration.ofMillis(200), p -> {
            if (opens.getAndIncrement() == 0) {   // the first open stalls until released
                opening.countDown();
                try { release.await(); } catch (InterruptedException e) { throw new InterruptedIOException(); }
            }
            return FileChannel.open(p);
        });
        ExecutorService pool = Executors.newFixedThreadPool(2, Thread.ofPlatform().daemon().factory());   // the stuck one isn't waited for
        try {
            Future<String> stuck = pool.submit(() -> hashes.sha256(file));
            assertTrue(opening.await(5, TimeUnit.SECONDS));
            Future<String> waiter = pool.submit(() -> hashes.sha256(file));
            var failed = assertThrows(ExecutionException.class, () -> waiter.get(4, TimeUnit.SECONDS));
            assertTrue(failed.getCause().getMessage().contains("deadline"), failed.getCause().getMessage());
            String later = assertTimeoutPreemptively(Duration.ofSeconds(4), () -> hashes.sha256(file),
                    "a later asker isn't held by the stuck open");
            assertEquals(sha256("contents".getBytes()), later);
            assertFalse(stuck.isDone(), "the first open is still stuck");
            release.countDown();
            var stuckFailed = assertThrows(ExecutionException.class, () -> stuck.get(5, TimeUnit.SECONDS));
            assertTrue(stuckFailed.getCause().getMessage().contains("deadline"), stuckFailed.getCause().getMessage());
        } finally {
            release.countDown();
            pool.shutdown();
        }
    }

    /** Askers waiting on a hash that runs past its deadline fail with it, together, rather than each taking a deadline in turn. */
    @Test void askersOfAStalledFileFailTogether() throws Exception {
        Path file = Files.writeString(dir.resolve("f"), "contents");
        var hashes = new FileHashes(8, p -> {}, Duration.ofMillis(300), p -> new Stalled());
        int askers = 4;
        CountDownLatch go = new CountDownLatch(1);
        List<Future<String>> asked = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(askers)) {
            for (int i = 0; i < askers; i++) asked.add(pool.submit(() -> { go.await(); return hashes.sha256(file); }));
            long start = System.nanoTime();
            go.countDown();
            for (Future<String> f : asked) {
                var failed = assertThrows(ExecutionException.class, () -> f.get(20, TimeUnit.SECONDS));
                assertTrue(failed.getCause().getMessage().contains("deadline"), failed.getCause().getMessage());
            }
            long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            // one deadline is the base and a second for the file's size, about 1.3 s: one each in turn would be over 5 s
            assertTrue(took < 3_500, "took " + took + " ms");
        }
        assertEquals(1, hashes.hashed(), "one read, its failure shared");
    }

    /** A read stuck in the OS (a stalled mount): it ends only when released, and a close waits for it, as a file channel's does. */
    static final class StuckInTheOs implements ReadableByteChannel {
        final CountDownLatch reading = new CountDownLatch(1), release = new CountDownLatch(1), left = new CountDownLatch(1);
        volatile boolean open = true;

        @Override public int read(ByteBuffer b) throws IOException {
            reading.countDown();
            try { release.await(); } catch (InterruptedException e) { throw new InterruptedIOException(); }
            finally { left.countDown(); }
            throw new AsynchronousCloseException();
        }

        @Override public boolean isOpen() { return open; }

        @Override public void close() throws IOException {
            open = false;
            try { left.await(); } catch (InterruptedException e) { throw new InterruptedIOException(); }
        }
    }

    /**
     * A read whose close waits for it fails its waiters at its deadline all the same, and doesn't hold up the deadlines
     * of other files' hashes.
     */
    @Test void aCloseThatWaitsHoldsUpNoDeadline() throws Exception {
        Path file = Files.writeString(dir.resolve("f"), "contents"), other = Files.writeString(dir.resolve("g"), "other");
        StuckInTheOs stuck = new StuckInTheOs();
        var hashes = new FileHashes(8, p -> {}, Duration.ofMillis(200), p -> p.equals(file.toRealPath()) ? stuck : new Stalled());
        ExecutorService pool = Executors.newFixedThreadPool(3, Thread.ofPlatform().daemon().factory());
        try {
            Future<String> hasher = pool.submit(() -> hashes.sha256(file));
            assertTrue(stuck.reading.await(5, TimeUnit.SECONDS));
            Future<String> waiter = pool.submit(() -> hashes.sha256(file));
            Future<String> elsewhere = pool.submit(() -> hashes.sha256(other));
            for (Future<String> f : List.of(waiter, elsewhere)) {   // each deadline is about 1.2 s; a waiter's own wait, 5 s past it
                var failed = assertThrows(ExecutionException.class, () -> f.get(4, TimeUnit.SECONDS));
                assertTrue(failed.getCause().getMessage().contains("deadline"), failed.getCause().getMessage());
            }
            assertFalse(hasher.isDone(), "the first read is still stuck");
        } finally {
            stuck.release.countDown();
            pool.shutdown();
        }
    }

    /** A read that stops when the reading thread is interrupted. */
    static final class StopsOnInterrupt implements ReadableByteChannel {
        final CountDownLatch reading = new CountDownLatch(1);
        volatile boolean open = true;

        @Override public int read(ByteBuffer b) throws IOException {
            reading.countDown();
            try { new CountDownLatch(1).await(); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                open = false;
                throw new ClosedByInterruptException();
            }
            return -1;
        }

        @Override public boolean isOpen() { return open; }

        @Override public void close() { open = false; }
    }

    /** A hasher interrupted while it reads says so; an asker waiting on it isn't failed by that, and hashes the file itself. */
    @Test void anInterruptedHashersWaiterTakesOver() throws Exception {
        Path file = Files.writeString(dir.resolve("f"), "contents");
        StopsOnInterrupt first = new StopsOnInterrupt();
        AtomicInteger opens = new AtomicInteger();
        var hashes = new FileHashes(8, p -> {}, FileHashes.DEFAULT_BASE,
                p -> opens.getAndIncrement() == 0 ? first : FileChannel.open(p));
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            var hashing = new java.util.concurrent.atomic.AtomicReference<Thread>();
            Future<String> hasher = pool.submit(() -> { hashing.set(Thread.currentThread()); return hashes.sha256(file); });
            assertTrue(first.reading.await(5, TimeUnit.SECONDS));
            Future<String> waiter = pool.submit(() -> hashes.sha256(file));
            Thread.sleep(200);   // in its wait
            hashing.get().interrupt();
            var stopped = assertThrows(ExecutionException.class, () -> hasher.get(5, TimeUnit.SECONDS));
            var cause = assertInstanceOf(InterruptedIOException.class, stopped.getCause().getCause());
            assertTrue(cause.getMessage().contains("interrupted"), cause.getMessage());
            assertFalse(stopped.getCause().getMessage().contains("null"), stopped.getCause().getMessage());
            assertEquals(sha256("contents".getBytes()), waiter.get(5, TimeUnit.SECONDS));
        }
        assertEquals(2, hashes.hashed());
    }

    /** Gives a file's bytes in one read, then waits {@code atEnd} before the read that finds its end. */
    static final class SlowToEnd implements ReadableByteChannel {
        final CountDownLatch atTheEnd = new CountDownLatch(1);
        final byte[] bytes;
        final long atEnd;
        boolean given;
        volatile boolean open = true;

        SlowToEnd(byte[] bytes, Duration atEnd) { this.bytes = bytes; this.atEnd = atEnd.toMillis(); }

        @Override public int read(ByteBuffer b) throws IOException {
            if (!given) {
                given = true;
                b.put(bytes);
                return bytes.length;
            }
            atTheEnd.countDown();
            try { Thread.sleep(atEnd); } catch (InterruptedException e) { throw new InterruptedIOException(); }
            return -1;
        }

        @Override public boolean isOpen() { return open; }

        @Override public void close() { open = false; }
    }

    /**
     * A read whose last data came in time but whose end came after its deadline: its hasher and its waiter agree, both
     * failing at the deadline, and nothing is kept for the file.
     */
    @Test void aReadEndingAfterItsDeadlineFailsForAll() throws Exception {
        byte[] content = "contents".getBytes();
        Path file = Files.write(dir.resolve("f"), content);
        SlowToEnd first = new SlowToEnd(content, Duration.ofMillis(1_500));
        AtomicInteger opens = new AtomicInteger();
        // no base: the deadline is the one second the file's size gives it
        var hashes = new FileHashes(8, p -> {}, Duration.ZERO, p -> opens.getAndIncrement() == 0 ? first : FileChannel.open(p));
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<String> hasher = pool.submit(() -> hashes.sha256(file));
            assertTrue(first.atTheEnd.await(5, TimeUnit.SECONDS));
            Future<String> waiter = pool.submit(() -> hashes.sha256(file));
            for (Future<String> f : List.of(hasher, waiter)) {
                var failed = assertThrows(ExecutionException.class, () -> f.get(10, TimeUnit.SECONDS));
                assertTrue(failed.getCause().getMessage().contains("deadline"), failed.getCause().getMessage());
            }
        }
        assertEquals(1, hashes.hashed());
        assertEquals(sha256(content), hashes.sha256(file));
        assertEquals(2, hashes.hashed(), "nothing was kept from the late read: it is read again");
    }

    /**
     * A read that ends past its deadline fails, for its hasher and its waiter, even when the deadline's clock is held
     * up (a busy machine): the end is checked against the deadline's time, as each read before it is.
     */
    @Test void aReadEndingPastItsDeadlineFailsWhileTheClockIsLate() throws Exception {
        byte[] content = "contents".getBytes();
        Path file = Files.write(dir.resolve("f"), content);
        SlowToEnd first = new SlowToEnd(content, Duration.ofMillis(1_500));
        var hashes = new FileHashes(8, p -> {}, Duration.ZERO, p -> first);
        var clock = FileHashes.class.getDeclaredField("DEADLINES");
        clock.setAccessible(true);
        CountDownLatch held = new CountDownLatch(1), holding = new CountDownLatch(1);
        ((java.util.concurrent.ScheduledExecutorService) clock.get(null)).execute(() -> {
            holding.countDown();
            try { held.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            assertTrue(holding.await(5, TimeUnit.SECONDS));
            Future<String> hasher = pool.submit(() -> hashes.sha256(file));
            assertTrue(first.atTheEnd.await(5, TimeUnit.SECONDS));
            Future<String> waiter = pool.submit(() -> hashes.sha256(file));
            for (Future<String> f : List.of(hasher, waiter)) {
                var failed = assertThrows(ExecutionException.class, () -> f.get(10, TimeUnit.SECONDS));
                assertTrue(failed.getCause().getMessage().contains("deadline"), failed.getCause().getMessage());
            }
        } finally {
            held.countDown();
        }
        assertEquals(1, hashes.hashed());
    }

    /** A read that ends just before its deadline gives its hash to its hasher and its waiter alike. */
    @Test void aReadEndingJustBeforeItsDeadlineGivesItsHashToAll() throws Exception {
        byte[] content = "contents".getBytes();
        Path file = Files.write(dir.resolve("f"), content);
        SlowToEnd first = new SlowToEnd(content, Duration.ofMillis(700));
        // a deadline of three seconds (two, and the one its size gives it): room for a slow clock on a busy machine
        var hashes = new FileHashes(8, p -> {}, Duration.ofSeconds(2), p -> first);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<String> hasher = pool.submit(() -> hashes.sha256(file));
            assertTrue(first.atTheEnd.await(5, TimeUnit.SECONDS));
            Future<String> waiter = pool.submit(() -> hashes.sha256(file));
            assertEquals(sha256(content), hasher.get(10, TimeUnit.SECONDS));
            assertEquals(sha256(content), waiter.get(10, TimeUnit.SECONDS));
        }
        assertEquals(1, hashes.hashed());
        assertEquals(sha256(content), hashes.sha256(file));
        assertEquals(1, hashes.hashed(), "kept");
    }
}
