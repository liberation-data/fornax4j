package org.fornax4j.hub;

import org.fornax4j.api.ModelImport.Outcome;
import org.fornax4j.hub.HubException.Reason;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.hub.ModelSet.Part;
import org.fornax4j.hub.ModelSet.Source;
import org.fornax4j.hub.ModelStatus.State;
import org.fornax4j.hub.PullProgress.Phase;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@link FornaxHub#importFile} (#1415): a file a caller has, placed in the cache only as the catalogue's bytes, with
 * each outcome, under a pull's lock, and never through a linked folder below the cache's root. Small made-up files,
 * a catalogue of the test's own pinning them; no network but the loopback stand-in Hub a race with a pull needs.
 */
class ImportTest {
    static final String REPO = "test-org/Embed-GGUF", FILE = "embed.Q8_0.gguf";
    static final String COMMIT = "0123456789abcdef0123456789abcdef01234567";

    @TempDir Path dir;
    Path cache;
    byte[] bytes;
    ModelSet set;
    FakeHub fake;

    @BeforeEach void start() {
        cache = dir.resolve("hub");
        bytes = random(300_000, 1);
        set = set(REPO, FILE, COMMIT, sha256(bytes));
    }

    @AfterEach void stop() { if (fake != null) fake.close(); }

    static ModelSet set(String repo, String file, String commit, String sha256) {
        return ModelSet.of("test-embed", Kind.EMBEDDING, "Test embedding", "llama.cpp",
                new Part("gguf", List.of(new Source(repo, file, commit, sha256))));
    }

    static byte[] random(int n, long seed) {
        byte[] b = new byte[n];
        new Random(seed).nextBytes(b);
        return b;
    }

    static String sha256(byte[] b) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b)); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    FornaxHub hub() { return hub(cache, List.of(set)); }

    FornaxHub hub(Path root, List<ModelSet> catalogue) {
        return FornaxHub.builder().cacheRoot(root).modelFolders(ModelFolders.none()).offline(true).reserveBytes(0)
                .catalogue(catalogue).build();
    }

    /** The app's file: somewhere outside the cache. */
    Path appFile(byte[] content) throws IOException {
        Path f = dir.resolve("app/Resources/" + FILE);
        Files.createDirectories(f.getParent());
        Files.write(f, content);
        return f;
    }

    Path blob() { return cache.resolve("models--test-org--Embed-GGUF/blobs/" + sha256(bytes)); }

    Path entry() { return cache.resolve("models--test-org--Embed-GGUF/snapshots/" + COMMIT + "/" + FILE); }

    /** The regular files under the repo's folder and its locks' folder, but the lock files a pull leaves too. */
    List<Path> leftOf(String repo) throws IOException {
        List<Path> out = new java.util.ArrayList<>();
        for (Path d : List.of(cache.resolve(CacheLayout.folderName(repo)), cache.resolve(".locks").resolve(CacheLayout.folderName(repo)))) {
            if (!Files.exists(d)) continue;
            try (Stream<Path> w = Files.walk(d)) {
                w.filter(p -> !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) && !p.toString().endsWith(".lock")).forEach(out::add);
            }
        }
        return out;
    }

    // ---- the outcomes ----

    /**
     * WRITTEN: the blob named by its sha256 holds the bytes, the snapshot entry is a relative link to it, and nothing
     * of the placement is left (no .incomplete, no .pending): a pull of the set finds it, offline, as it finds its own.
     */
    @Test void aFileOfTheCataloguesBytesIsWrittenInThePullsLayout() throws Exception {
        FornaxHub hub = hub();
        AtomicLong placed = new AtomicLong();
        ImportResult r = hub.importFile(set, appFile(bytes), placed::set);
        assertEquals(Outcome.WRITTEN, r.outcome(), r.message());
        assertEquals(entry(), r.entry());
        assertArrayEquals(bytes, Files.readAllBytes(blob()));
        assertTrue(Files.isSymbolicLink(entry()));
        assertFalse(Files.readSymbolicLink(entry()).isAbsolute(), "relative, as huggingface_hub links");
        assertArrayEquals(bytes, Files.readAllBytes(entry()));
        assertEquals(bytes.length, placed.get(), "told as the bytes went in");
        assertEquals(java.util.Set.of(blob(), entry()), java.util.Set.copyOf(leftOf(REPO)), "the blob and its entry, nothing else");
        assertEquals(State.PRESENT, hub.status(set).state());
        assertEquals(entry(), hub.pull(set, PullListener.NONE).get("gguf"), "a pull, offline, finds it");
        assertTrue(Files.exists(appFile(bytes)), "the app's file is left as it is");
    }

    /**
     * PRESENT, at the next start: nothing read, of the app's file or the blob (neither can be read now), nothing cloned or
     * written, and no lock taken: a stat of each folder, the blob and the entry, and the entry's link read.
     */
    @Test void aFileInPlaceIsPresentWithNothingRead() throws Exception {
        assumeTrue(posix(), "permissions");
        FornaxHub hub = hub();
        Path app = appFile(bytes);
        hub.importFile(set, app, n -> {});
        AtomicInteger clones = new AtomicInteger();
        hub.cacheLayout().cloner = (from, to) -> { clones.incrementAndGet(); return false; };
        Path lock = cache.resolve(".locks/models--test-org--Embed-GGUF/" + sha256(bytes) + ".lock");
        Files.delete(lock);
        var none = PosixFilePermissions.fromString("---------");
        Files.setPosixFilePermissions(app, none);
        Files.setPosixFilePermissions(blob(), none);
        try {
            assertFalse(Files.isReadable(app) || Files.isReadable(blob()), "the test runs as a user permissions bind");
            AtomicLong placed = new AtomicLong(-1);
            ImportResult r = hub.importFile(set, app, placed::set);
            assertEquals(Outcome.PRESENT, r.outcome(), r.message());
            assertEquals(entry(), r.entry());
            assertEquals(0, r.bytesWritten());
            assertEquals(-1, placed.get(), "nothing copied or hashed");
            assertEquals(0, clones.get());
            assertFalse(Files.exists(lock), "no lock taken: nothing to wait for");
        } finally {
            var rw = PosixFilePermissions.fromString("rw-r--r--");
            Files.setPosixFilePermissions(app, rw);
            Files.setPosixFilePermissions(blob(), rw);
        }
    }

    /** A file whose bytes aren't the catalogue's: refused, and nothing of it is left, not even the folders it made. */
    @Test void aMismatchLeavesNothingBehind() throws Exception {
        FornaxHub hub = hub();
        var e = assertThrows(HubException.class, () -> hub.importFile(set, appFile(random(300_000, 2)), n -> {}));
        assertEquals(Reason.CHECKSUM_MISMATCH, e.reason());
        assertTrue(e.getMessage().contains(sha256(bytes)) && e.getMessage().contains("Nothing was placed"), e.getMessage());
        assertFalse(e.getMessage().contains(dir.toString()), "the file by its name, not its folders: " + e.getMessage());
        assertEquals(List.of(), leftOf(REPO));
        assertFalse(Files.exists(cache.resolve("models--test-org--Embed-GGUF")), "its folder is gone again");
        assertEquals(State.MISSING, hub.status(set).state());
    }

    /** The same mismatch where the cache's file system clones: the clone is what is checked, and it goes. */
    @Test void aMismatchedCloneLeavesNothingBehind() throws Exception {
        FornaxHub hub = hub();
        hub.cacheLayout().cloner = (from, to) -> {
            try { Files.copy(from, to); return true; } catch (IOException x) { return false; }
        };
        var e = assertThrows(HubException.class, () -> hub.importFile(set, appFile(random(300_000, 3)), n -> {}));
        assertEquals(Reason.CHECKSUM_MISMATCH, e.reason());
        assertEquals(List.of(), leftOf(REPO));
    }

    /**
     * A file swapped after it was checked, for {@code /dev/zero} (which never ends) or a bigger file: the read stops one
     * byte past the size it had, and it is refused, nothing left. Nor does a mismatch tell the file's own sha256, which
     * would tell a caller the hash of any file the server can read.
     */
    @Test void aFileSwappedAfterTheCheckIsReadNoFurtherThanItsSize() throws Exception {
        Path app = appFile(bytes);
        Path endless = Files.exists(Path.of("/dev/zero")) ? Path.of("/dev/zero") : appFile(random(3 * FornaxHub.COPY_CHUNK, 4));
        for (boolean clones : List.of(false, true)) {
            FornaxHub hub = hub();
            hub.cacheLayout().cloner = (from, to) -> {
                try {
                    Files.delete(from);
                    if (clones) { Files.write(to, random(3 * FornaxHub.COPY_CHUNK, 7)); Files.write(from, bytes); return true; }
                    Files.createSymbolicLink(from, endless);
                    return false;
                } catch (IOException x) { throw new java.io.UncheckedIOException(x); }
            };
            AtomicLong most = new AtomicLong();
            var e = assertThrows(HubException.class, () -> hub.importFile(set, app, n -> {
                most.accumulateAndGet(n, Math::max);
                if (n > bytes.length + 1) throw new IllegalStateException("read on past its size: " + n);
            }), "clones " + clones);
            assertEquals(Reason.CHECKSUM_MISMATCH, e.reason());
            assertTrue(most.get() <= bytes.length + 1, "read " + most.get());
            assertEquals(List.of(), leftOf(REPO));
            Files.deleteIfExists(app);
            appFile(bytes);
        }
        var e = assertThrows(HubException.class, () -> hub().importFile(set, appFile(random(300_000, 2)), n -> {}));
        assertFalse(e.getMessage().contains(sha256(random(300_000, 2))), e.getMessage());
    }

    /** WRONG: the commit's entry links to another blob. It is left as it is, and nothing is written. */
    @Test void anEntryLinkedToAnotherBlobIsWrongAndLeftAlone() throws Exception {
        byte[] other = random(1000, 9);
        Path otherBlob = cache.resolve("models--test-org--Embed-GGUF/blobs/" + sha256(other));
        Files.createDirectories(otherBlob.getParent());
        Files.write(otherBlob, other);
        Files.createDirectories(entry().getParent());
        Files.createSymbolicLink(entry(), entry().getParent().relativize(otherBlob));

        ImportResult r = hub().importFile(set, appFile(bytes), n -> {});
        assertEquals(Outcome.WRONG, r.outcome());
        assertTrue(r.message().contains(sha256(other)) && r.message().contains("left as it is"), r.message());
        assertArrayEquals(other, Files.readAllBytes(entry()), "still the other blob's");
        assertFalse(Files.exists(blob()), "nothing written");
    }

    /**
     * Where links fail, an entry is a copy: one of its blob's size is PRESENT; one of another size WRONG; one with no blob
     * beside it is hashed (it isn't the PRESENT a file in place is, and is checked only here): the catalogue's bytes
     * PRESENT, others WRONG.
     */
    @Test void aCopyIsPresentOrWrongBySizeOrHash() throws Exception {
        FornaxHub hub = hub();
        hub.cacheLayout().copyInsteadOfLinking();
        Path app = appFile(bytes);
        assertEquals(Outcome.WRITTEN, hub.importFile(set, app, n -> {}).outcome());
        assertTrue(Files.isRegularFile(entry(), LinkOption.NOFOLLOW_LINKS), "a copy");
        assertEquals(Outcome.PRESENT, hub.importFile(set, app, n -> {}).outcome());

        Files.write(entry(), random(10, 4));
        assertEquals(Outcome.WRONG, hub.importFile(set, app, n -> {}).outcome(), "another size than its blob's");

        Files.delete(blob());
        Files.write(entry(), bytes);
        assertEquals(Outcome.PRESENT, hub.importFile(set, app, n -> {}).outcome(), "no blob: hashed, and it is the file");
        byte[] same = bytes.clone();
        same[7] ^= 1;
        Files.write(entry(), same);
        ImportResult wrong = hub.importFile(set, app, n -> {});
        assertEquals(Outcome.WRONG, wrong.outcome(), "no blob: hashed, and it isn't");
        assertArrayEquals(same, Files.readAllBytes(entry()), "left as it is");
        assertFalse(Files.exists(blob()));
    }

    /** OTHER: a folder in the entry's place, a link out of the blobs, a blob that isn't a file. Each left, nothing written. */
    @Test void whatIsntOfTheLayoutIsOtherAndLeftAlone() throws Exception {
        FornaxHub hub = hub();
        Path app = appFile(bytes);
        Files.createDirectories(entry());
        ImportResult folder = hub.importFile(set, app, n -> {});
        assertEquals(Outcome.OTHER, folder.outcome());
        assertTrue(Files.isDirectory(entry()));
        Files.delete(entry());

        Path outside = Files.writeString(dir.resolve("elsewhere"), "x");
        Files.createSymbolicLink(entry(), outside);
        assertEquals(Outcome.OTHER, hub.importFile(set, app, n -> {}).outcome());
        assertEquals("x", Files.readString(outside));
        Files.delete(entry());

        Files.createDirectories(blob());
        assertEquals(Outcome.OTHER, hub.importFile(set, app, n -> {}).outcome());
        assertTrue(Files.isDirectory(blob()));
        assertFalse(Files.exists(entry(), LinkOption.NOFOLLOW_LINKS), "nothing written");
    }

    /** A blob of its sha256 there already (another commit's) and no entry: linked, as a pull links it, with no bytes written. */
    @Test void aBlobThereAlreadyIsLinkedWithNothingWritten() throws Exception {
        Files.createDirectories(blob().getParent());
        Files.write(blob(), bytes);
        AtomicInteger clones = new AtomicInteger();
        FornaxHub hub = hub();
        hub.cacheLayout().cloner = (from, to) -> { clones.incrementAndGet(); return false; };
        ImportResult r = hub.importFile(set, appFile(bytes), n -> {});
        assertEquals(Outcome.WRITTEN, r.outcome());
        assertEquals(0, r.bytesWritten());
        assertEquals(0, clones.get());
        assertEquals(blob().toAbsolutePath().normalize(), hub.cacheLayout().blobOf(REPO, entry()));
    }

    // ---- reflink or copy ----

    /** Where the file system can't clone, the file is copied (and hashed as it is), its bytes counted as written. */
    @Test void withoutAReflinkItCopies() throws Exception {
        FornaxHub hub = hub();
        hub.cacheLayout().cloner = (from, to) -> false;
        ImportResult r = hub.importFile(set, appFile(bytes), n -> {});
        assertEquals(Outcome.WRITTEN, r.outcome());
        assertEquals(bytes.length, r.bytesWritten());
        assertArrayEquals(bytes, Files.readAllBytes(blob()));
        assertEquals(1, ((Number) Files.getAttribute(blob(), "unix:nlink")).intValue(), "a file of its own");
    }

    /** Where it can, the clone is what is placed: hashed, no bytes of its own, never a hard link to the app's file. */
    @Test void withAReflinkItClonesAndChecksTheClone() throws Exception {
        FornaxHub hub = hub();
        AtomicInteger clones = new AtomicInteger();
        hub.cacheLayout().cloner = (from, to) -> {
            clones.incrementAndGet();
            try { Files.copy(from, to); return true; } catch (IOException x) { return false; }
        };
        AtomicLong hashed = new AtomicLong();
        Path app = appFile(bytes);
        ImportResult r = hub.importFile(set, app, hashed::set);
        assertEquals(Outcome.WRITTEN, r.outcome());
        assertEquals(1, clones.get());
        assertEquals(0, r.bytesWritten(), "a clone takes no room of its own");
        assertEquals(bytes.length, hashed.get(), "the clone is hashed");
        assertNotEquals(Files.getAttribute(app, "unix:ino"), Files.getAttribute(blob(), "unix:ino"), "not a hard link");
    }

    /**
     * The real clone: a reflink where this file system has one (Btrfs, XFS), else nothing made, for the copy; a copy of
     * its own either way, the app's file untouched when the cache's changes.
     */
    @Test void theRealReflinkIsAFileOfItsOwnOrNothing() throws Exception {
        Path from = appFile(bytes), to = dir.resolve("clone");
        boolean cloned = Reflink.cloneFile(from, to);
        if (cloned) {
            assertArrayEquals(bytes, Files.readAllBytes(to));
            Files.write(to, new byte[] {1}, java.nio.file.StandardOpenOption.APPEND);
            assertArrayEquals(bytes, Files.readAllBytes(from), "the source unchanged");
            assertNotEquals(Files.getAttribute(from, "unix:ino"), Files.getAttribute(to, "unix:ino"));
        } else {
            assertFalse(Files.exists(to), "nothing left where it can't");
        }
        assertFalse(Reflink.cloneFile(dir.resolve("missing"), dir.resolve("clone2")));
        assertFalse(Files.exists(dir.resolve("clone2")));
        assertFalse(Reflink.cloneFile(from, to.resolveSibling("no-such-folder/clone")), "a folder that isn't there");
        // and through an import on this disk, whichever it is
        ImportResult r = hub().importFile(set, from, n -> {});
        assertEquals(Outcome.WRITTEN, r.outcome());
        assertArrayEquals(bytes, Files.readAllBytes(entry()));
    }

    // ---- linked folders ----

    /** A link for the repo's folder, its blobs, its snapshots or the commit's snapshot: refused, nothing written through it. */
    @Test void aLinkedFolderBelowTheRootIsRefused() throws Exception {
        Path repoDir = cache.resolve("models--test-org--Embed-GGUF");
        for (Path linked : List.of(repoDir, repoDir.resolve("blobs"), repoDir.resolve("snapshots"),
                repoDir.resolve("snapshots").resolve(COMMIT))) {
            Path outside = Files.createDirectories(dir.resolve("outside-" + linked.getFileName()));
            Files.createDirectories(linked.getParent());
            Files.createSymbolicLink(linked, outside);
            var e = assertThrows(HubException.class, () -> hub().importFile(set, appFile(bytes), n -> {}), linked.toString());
            assertEquals(Reason.CACHE_NOT_WRITABLE, e.reason());
            assertTrue(e.getMessage().contains("is a link"), e.getMessage());
            try (Stream<Path> l = Files.list(outside)) { assertEquals(List.of(), l.toList(), "nothing through " + linked); }
            Files.delete(linked);
        }
    }

    /** The cache's root may be a link, as a cache moved to another disk is. */
    @Test void aLinkedRootIsTaken() throws Exception {
        Path real = Files.createDirectories(dir.resolve("other-disk/hub"));
        Files.createSymbolicLink(cache, real);
        ImportResult r = hub().importFile(set, appFile(bytes), n -> {});
        assertEquals(Outcome.WRITTEN, r.outcome());
        assertArrayEquals(bytes, Files.readAllBytes(real.resolve("models--test-org--Embed-GGUF/blobs/" + sha256(bytes))));
    }

    // ---- with a pull ----

    /**
     * An import while a pull of the same file downloads it waits on the pull's lock, then finds its file in place:
     * PRESENT, nothing of its own copied, the file downloaded once.
     */
    @Test void anImportRacingAPullOfTheSameBlobWaitsForIt() throws Exception {
        fake = new FakeHub();
        var f = fake.add(REPO, FILE, bytes, true);
        String commit = FakeHub.commit(REPO);
        ModelSet onHub = set(REPO, FILE, commit, sha256(bytes));
        fake.pauseMillis = 10;
        FornaxHub online = FornaxHub.builder().cacheRoot(cache).endpoint(fake.endpoint()).token(fake.token)
                .modelFolders(ModelFolders.none()).offline(false).reserveBytes(0).retryDelay(Duration.ofMillis(10))
                .catalogue(List.of(onHub)).build();
        CountDownLatch downloading = new CountDownLatch(1);
        PullTask pull = online.pullAsync(onHub, p -> { if (p.phase() == Phase.DOWNLOADING) downloading.countDown(); });
        assertTrue(downloading.await(30, TimeUnit.SECONDS));

        AtomicLong placed = new AtomicLong(-1);
        Path app = appFile(bytes);
        var imported = CompletableFuture.supplyAsync(() -> {
            try { return hub(cache, List.of(onHub)).importFile(onHub, app, placed::set); }   // another hub: the lock file joins them
            catch (IOException e) { throw new java.io.UncheckedIOException(e); }
        });
        Path pulled = pull.result().get(60, TimeUnit.SECONDS).get("gguf");
        ImportResult r = imported.get(60, TimeUnit.SECONDS);
        assertEquals(Outcome.PRESENT, r.outcome(), r.message());
        assertEquals(pulled, r.entry());
        assertEquals(-1, placed.get(), "nothing of its own: it waited");
        assertEquals(1, fake.gets(f));
        assertArrayEquals(bytes, Files.readAllBytes(pulled));
    }

    /** A pull after an import downloads nothing: the import's blob and entry are the pull's. */
    @Test void aPullAfterAnImportDownloadsNothing() throws Exception {
        fake = new FakeHub();
        var f = fake.add(REPO, FILE, bytes, true);
        ModelSet onHub = set(REPO, FILE, FakeHub.commit(REPO), sha256(bytes));
        assertEquals(Outcome.WRITTEN, hub(cache, List.of(onHub)).importFile(onHub, appFile(bytes), n -> {}).outcome());
        FornaxHub online = FornaxHub.builder().cacheRoot(cache).endpoint(fake.endpoint()).token(fake.token)
                .modelFolders(ModelFolders.none()).offline(false).reserveBytes(0).catalogue(List.of(onHub)).build();
        assertArrayEquals(bytes, Files.readAllBytes(online.pull(onHub, PullListener.NONE).get("gguf")));
        assertEquals(0, fake.gets(f));
    }

    /** An import interrupted part way leaves nothing: no .incomplete, no note. */
    @Test void anInterruptedImportLeavesNothing() throws Exception {
        FornaxHub hub = hub();
        hub.cacheLayout().cloner = (from, to) -> false;
        Path app = appFile(random(4 * FornaxHub.COPY_CHUNK, 5));
        ModelSet big = set(REPO, FILE, COMMIT, sha256(Files.readAllBytes(app)));
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> hub(cache, List.of(big)).importFile(big, app, n -> {}));
        } finally {
            Thread.interrupted();
        }
        assertEquals(List.of(), leftOf(REPO));
    }

    /**
     * An import interrupted while it copies (a cancel of the model's download, which interrupts its thread) is
     * cancelled, as one interrupted before it starts is: the file's read stopped by the interrupt isn't the cache
     * failing ({@code cache_not_writable}). Nothing is left.
     */
    @Test void anImportInterruptedWhileItCopiesIsCancelled() throws Exception {
        Path app = appFile(random(4 * FornaxHub.COPY_CHUNK, 6));
        ModelSet big = set(REPO, FILE, COMMIT, sha256(Files.readAllBytes(app)));
        FornaxHub h = hub(cache, List.of(big));
        h.cacheLayout().cloner = (from, to) -> false;
        try {
            assertThrows(CancellationException.class, () -> h.importFile(big, app, n -> Thread.currentThread().interrupt()));
        } finally {
            Thread.interrupted();
        }
        assertEquals(List.of(), leftOf(REPO));
    }

    /**
     * An import asks no Hub, so no failure of it is told as the Hub not reached ({@code hub_unreachable}, a pull's
     * reading of a bare I/O failure): the cache failing is {@code cache_not_writable}, the file gone part way an
     * {@link FornaxHub.ImportPathException}. Nothing is left of either.
     */
    @Test void anImportsFailuresAreTheCachesOrTheFilesNeverTheHubs() throws Exception {
        FornaxHub hub = hub();
        Path app = appFile(bytes);
        Path stuck = cache.resolve("models--test-org--Embed-GGUF/blobs/" + sha256(bytes) + ".incomplete/x");
        Files.createDirectories(stuck);   // where its .incomplete goes: a folder with something in it
        var cacheFails = assertThrows(HubException.class, () -> hub.importFile(set, app, n -> {}));
        assertEquals("cache_not_writable", org.fornax4j.Downloads.code(cacheFails), cacheFails.toString());
        Files.delete(stuck);
        Files.delete(stuck.getParent());

        hub.cacheLayout().cloner = (from, to) -> {   // the file deleted once it was checked, before it is read
            try { Files.delete(from); } catch (IOException e) { throw new java.io.UncheckedIOException(e); }
            return false;
        };
        var gone = assertThrows(FornaxHub.ImportPathException.class, () -> hub.importFile(set, app, n -> {}));
        assertTrue(gone.getMessage().contains("can't be read"), gone.getMessage());
        assertEquals(List.of(), leftOf(REPO));
    }

    // ---- listed as a download ----

    /**
     * Through {@link org.fornax4j.Downloads#importing}: listed as the set's download while it places bytes, its progress
     * told; a failure kept as a download's is, until the next; a file in place never listed at all.
     */
    @Test void anImportIsListedAsADownloadWhileItPlacesBytes() throws Exception {
        FornaxHub hub = hub();
        Path app = appFile(bytes);
        try (var downloads = new org.fornax4j.Downloads(1)) {
            List<org.fornax4j.Downloads.Status> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
            ImportResult r = downloads.importing(set, hub, bytes.length, placed -> hub.importFile(set, app, n -> {
                placed.accept(n);
                seen.add(downloads.status(set.id()).orElseThrow());
            }));
            assertEquals(Outcome.WRITTEN, r.outcome());
            assertFalse(seen.isEmpty());
            assertEquals(bytes.length, seen.getLast().downloadedBytes());
            assertEquals(bytes.length, seen.getLast().totalBytes());
            assertTrue(downloads.status(set.id()).isEmpty(), "done: no longer listed");

            ImportResult again = downloads.importing(set, hub, bytes.length, placed -> hub.importFile(set, app, placed));
            assertEquals(Outcome.PRESENT, again.outcome());
            assertTrue(downloads.statuses().isEmpty(), "a file in place is never listed");

            ModelSet other = set(REPO, "other.gguf", COMMIT, sha256(random(10, 7)));
            Path wrong = appFile(random(300_000, 8));
            FornaxHub both = hub(cache, List.of(set, other));
            assertThrows(HubException.class, () -> downloads.importing(other, both, 300_000,
                    placed -> both.importFile(other, wrong, placed)));
            var failed = downloads.status(other.id()).orElseThrow();
            assertTrue(failed.failed());
            assertEquals("checksum_mismatch", org.fornax4j.Downloads.code(failed.cause()));
        }
    }

    /**
     * A cancel of the set's download while an import places bytes ({@link org.fornax4j.Downloads#cancel}, as
     * {@code DELETE /v1/models/{id}/download} asks) stops it with a {@link CancellationException}, the server's 409
     * {@code import_cancelled}: not kept as a failure, its thread not left interrupted, nothing left in the cache.
     */
    @Test void aCancelStopsAnImportUnderWay() throws Exception {
        Path app = appFile(random(4 * FornaxHub.COPY_CHUNK, 9));
        ModelSet big = set(REPO, FILE, COMMIT, sha256(Files.readAllBytes(app)));
        FornaxHub h = hub(cache, List.of(big));
        h.cacheLayout().cloner = (from, to) -> false;
        try (var downloads = new org.fornax4j.Downloads(1)) {
            assertThrows(CancellationException.class, () -> downloads.importing(big, h, Files.size(app),
                    placed -> h.importFile(big, app, n -> {
                        placed.accept(n);
                        downloads.cancel(big.id(), true);
                    })));
            assertFalse(Thread.currentThread().isInterrupted(), "its cancel's interrupt spent");
            assertTrue(downloads.status(big.id()).isEmpty(), "a cancel isn't kept as a failure");
        } finally {
            Thread.interrupted();
        }
        assertEquals(List.of(), leftOf(REPO));
    }

    // ---- what it takes ----

    /** A catalogue id or alias, or a pinned reference to one of its files; the pin always the catalogue's. */
    @Test void itTakesACatalogueIdOrAPinnedReferenceToOneOfItsFiles() {
        FornaxHub hub = hub();
        assertSame(set, hub.importable("test-embed"));
        ModelSet byRef = hub.importable(REPO + "@" + COMMIT + ":" + FILE);
        assertEquals(REPO + "@" + COMMIT + ":" + FILE, byRef.id());
        assertEquals(set.parts().get(0).primary(), byRef.parts().get(0).primary(), "the catalogue's pin, sha256 and all");
        assertEquals(Kind.EMBEDDING, byRef.kind());
        for (String no : List.of(REPO + ":" + FILE, REPO + "@main:" + FILE, REPO + "@" + "f".repeat(40) + ":" + FILE,
                "other/repo@" + COMMIT + ":" + FILE, "nothing", "/a/path.gguf"))
            assertThrows(IllegalArgumentException.class, () -> hub.importable(no), no);
    }

    /** Only an absolute path to a regular file: not a relative one, a folder, or nothing. Nothing written for any. */
    @Test void itTakesAnAbsolutePathToARegularFile() throws Exception {
        FornaxHub hub = hub();
        Path app = appFile(bytes);
        for (Path bad : List.of(Path.of("relative/" + FILE), app.getParent(), app.resolveSibling("missing.gguf"))) {
            var e = assertThrows(IllegalArgumentException.class, () -> hub.importFile(set, bad, n -> {}), bad.toString());
            assertFalse(e.getMessage().isBlank());
        }
        assertFalse(Files.exists(cache), "nothing made");
        Path link = Files.createSymbolicLink(dir.resolve("link.gguf"), app);
        assertEquals(Outcome.WRITTEN, hub.importFile(set, link, n -> {}).outcome(), "a link to a file is that file");
    }

    /** A set of several files takes the one with the file's name; else it says to name it by its pinned reference. */
    @Test void aSetOfSeveralFilesTakesTheOneOfItsName() throws Exception {
        byte[] mmproj = random(2000, 6);
        ModelSet two = ModelSet.of("test-vl", Kind.VISION, "Test vision", "llama.cpp",
                new Part("gguf", List.of(new Source(REPO, FILE, COMMIT, sha256(bytes)))),
                new Part("mmproj", List.of(new Source(REPO, "mmproj.gguf", COMMIT, sha256(mmproj)))));
        FornaxHub hub = hub(cache, List.of(two));
        Path m = dir.resolve("mmproj.gguf");
        Files.write(m, mmproj);
        assertEquals("mmproj.gguf", hub.importFile(two, m, n -> {}).source().file());
        Path odd = Files.write(dir.resolve("renamed.gguf"), bytes);
        var e = assertThrows(IllegalArgumentException.class, () -> hub.importFile(two, odd, n -> {}));
        assertTrue(e.getMessage().contains(REPO + "@" + COMMIT + ":" + FILE), e.getMessage());
        assertEquals(Outcome.WRITTEN, hub.importFile(hub.importable(REPO + "@" + COMMIT + ":" + FILE), odd, n -> {}).outcome());
    }

    /** A part the catalogue doesn't pin to a sha256 can't be checked, so it isn't imported. */
    @Test void anUnpinnedPartIsRefused() throws Exception {
        ModelSet loose = ModelSet.of("loose", Kind.EMBEDDING, "Loose", "llama.cpp", Part.of("gguf", REPO, FILE));
        var e = assertThrows(IllegalArgumentException.class, () -> hub(cache, List.of(loose)).importFile(loose, appFile(bytes), n -> {}));
        assertTrue(e.getMessage().contains("sha256"), e.getMessage());
    }

    private static boolean posix() {
        return java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix")
                && !"root".equals(System.getProperty("user.name"));
    }
}
