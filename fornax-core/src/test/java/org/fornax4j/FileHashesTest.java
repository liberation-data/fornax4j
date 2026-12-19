package org.fornax4j;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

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
}
