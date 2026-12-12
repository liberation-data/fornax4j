package org.fornax4j.hub;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.hub.ModelSet.Part;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** {@link FornaxHub#partials}, {@link FornaxHub#discardPartial(String, String)} and {@link FornaxHub#deleteFile} (#742). */
class HubFilesTest {
    static final String REPO = "test-org/Model-GGUF", FOLDER = "models--test-org--Model-GGUF";

    @TempDir Path dir;
    FakeHub fake;
    Path cache;

    @BeforeEach void start() throws Exception { fake = new FakeHub(); cache = dir.resolve("hub"); }

    @AfterEach void stop() { fake.close(); }

    FornaxHub hub() {
        return FornaxHub.builder().cacheRoot(cache).endpoint(fake.endpoint()).token(fake.token).modelFolders(ModelFolders.none())
                .offline(false).reserveBytes(0).retryDelay(Duration.ofMillis(10)).catalogue(List.of()).build();
    }

    static ModelSet set(String file) { return ModelSet.of("one", Kind.CHAT, "one", "test", Part.of("model", REPO, file)); }

    /** A partial download as a stopped pull leaves it: the .incomplete file and its .pending note. */
    Path partial(String etag, String file, int bytes, long size) throws Exception {
        Path incomplete = cache.resolve(FOLDER + "/blobs").resolve(etag + ".incomplete");
        Files.createDirectories(incomplete.getParent());
        Files.write(incomplete, new byte[bytes]);
        Path note = pending(etag);
        Files.createDirectories(note.getParent());
        Files.writeString(note, file + "\n" + size + "\n");
        return incomplete;
    }

    Path pending(String etag) { return cache.resolve(".locks/" + FOLDER).resolve(etag + ".pending"); }

    Path lockOf(String etag) { return cache.resolve(".locks/" + FOLDER).resolve(etag + ".lock"); }

    /** Holds {@code lock} in another JVM, as a pull in another process does, until the returned process is closed. */
    static Process holding(Path lock) throws Exception {
        List<String> cmd = List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), LockHolder.class.getName(), lock.toString());
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        var out = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
        assertEquals("held", out.readLine());
        return p;
    }

    static void release(Process p) throws Exception {
        p.getOutputStream().close();
        assertTrue(p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS));
    }

    // ---- partials ----

    @Test void listsAPartialDownloadWithWhatHasArrived() throws Exception {
        String etag = "a".repeat(64);
        partial(etag, "dir/big.gguf", 300, 2_000);

        assertEquals(List.of(new PartialDownload(REPO, "dir/big.gguf", etag, 300, 2_000, false)), hub().partials());
    }

    @Test void aNoteWhosePartialFileIsGoneIsNotListed() throws Exception {
        String etag = "b".repeat(64);
        Files.delete(partial(etag, "big.gguf", 300, 2_000));

        assertEquals(List.of(), hub().partials());
    }

    @Test void anEmptyCacheHasNoPartials() throws Exception { assertEquals(List.of(), hub().partials()); }

    // ---- discardPartial ----

    @Test void discardingDeletesThePartialAndItsNote() throws Exception {
        String etag = "c".repeat(64);
        Path incomplete = partial(etag, "big.gguf", 300, 2_000);

        Removal r = hub().discardPartial(REPO, etag);
        assertEquals(new Removal(300, List.of(incomplete), false), r);
        assertFalse(Files.exists(incomplete));
        assertFalse(Files.exists(pending(etag)));
        assertEquals(List.of(), hub().partials());
    }

    @Test void discardingAStaleNoteDeletesTheNoteAndFreesNothing() throws Exception {
        String etag = "9".repeat(64);
        Files.delete(partial(etag, "big.gguf", 300, 2_000));

        assertEquals(new Removal(0, List.of(), false), hub().discardPartial(REPO, etag));
        assertFalse(Files.exists(pending(etag)));
    }

    @Test void aPartialBeingDownloadedIsListedAsSuchAndNotDiscarded() throws Exception {
        String etag = "d".repeat(64);
        Path incomplete = partial(etag, "big.gguf", 300, 2_000);
        FornaxHub hub = hub();
        Process other = holding(lockOf(etag));
        try {
            assertEquals(List.of(new PartialDownload(REPO, "big.gguf", etag, 300, 2_000, true)), hub.partials());
            assertEquals(new Removal(0, List.of(), true), hub.discardPartial(REPO, etag));
            assertTrue(Files.exists(incomplete));
            assertTrue(Files.exists(pending(etag)));
        } finally {
            release(other);
        }
        assertEquals(300, hub.discardPartial(REPO, etag).bytesFreed(), "once the pull lets go");
    }

    @Test void aPullUnderWayWhoseFileHasNotStartedIsListed() throws Exception {
        String etag = "e".repeat(64);
        Files.delete(partial(etag, "big.gguf", 0, 2_000));
        Process other = holding(lockOf(etag));
        try {
            assertEquals(List.of(new PartialDownload(REPO, "big.gguf", etag, 0, 2_000, true)), hub().partials());
        } finally {
            release(other);
        }
    }

    @Test void anEtagTheNotesDontGiveDeletesNothing() throws Exception {
        String etag = "f".repeat(64);
        Path incomplete = partial(etag, "big.gguf", 300, 2_000);
        FornaxHub hub = hub();

        assertEquals(new Removal(0, List.of(), false), hub.discardPartial(REPO, "0".repeat(64)));
        assertEquals(new Removal(0, List.of(), false), hub.discardPartial(REPO, "../../" + FOLDER + "/blobs/" + etag));
        assertTrue(Files.exists(incomplete));
    }

    @Test void aRepoThatIsntOneIsRefused() {
        FornaxHub hub = hub();
        for (String repo : List.of("../x", "a/..", "./b", "x", "a/b/c", "a\\b/c", "")) {
            assertThrows(IllegalArgumentException.class, () -> hub.discardPartial(repo, "a".repeat(64)), repo);
            assertThrows(IllegalArgumentException.class, () -> hub.deleteFile(repo, "bad.gguf"), repo);
        }
    }

    // ---- deleteFile ----

    @Test void deletingAFileRemovesItsEntryAndBlobAndTheEmptiedRepo() throws Exception {
        var f = fake.add(REPO, "bad.gguf", 4_000, true);
        FornaxHub hub = hub();
        Path entry = hub.pull(set("bad.gguf"), PullListener.NONE).get("model");
        Path blob = cache.resolve(FOLDER + "/blobs").resolve(f.etag());

        Removal r = hub.deleteFile(REPO, "bad.gguf");
        assertEquals(4_000, r.bytesFreed());
        assertFalse(r.downloading());
        assertTrue(r.removed().containsAll(List.of(entry, blob)), r.removed().toString());
        assertFalse(Files.exists(cache.resolve(FOLDER)), "the repo it emptied goes too");
    }

    /** A model card pulled beside a model (#758) goes with the model's last file, as it says nothing alone. */
    @Test void deletingAModelsLastFileTakesItsCardAndTheRepo() throws Exception {
        fake.add(REPO, "one-Q4_0.gguf", 4_000, true);
        fake.add(REPO, "two-Q4_0.gguf", 3_000, true);
        fake.add(REPO, ModelCard.FILE, 100, false);
        FornaxHub hub = hub();
        Path one = hub.fetch(REPO + ":one-Q4_0.gguf", PullListener.NONE).get("gguf");
        hub.fetch(REPO + ":two-Q4_0.gguf", PullListener.NONE);
        Path card = one.resolveSibling(ModelCard.FILE);
        assertTrue(Files.isRegularFile(card));

        assertEquals(4_000, hub.deleteFile(REPO, "one-Q4_0.gguf").bytesFreed());
        assertTrue(Files.isRegularFile(card), "another model of the snapshot keeps it");
        Removal r = hub.deleteFile(REPO, "two-Q4_0.gguf");
        assertEquals(3_100, r.bytesFreed());
        assertTrue(r.removed().contains(card), r.removed().toString());
        assertFalse(Files.exists(cache.resolve(FOLDER)), "the repo it emptied goes too");
    }

    /** {@code fornax rm org/name:file} evicts a set by reference: the card pulled beside it goes with its last file. */
    @Test void evictingAModelsLastFileTakesItsCardAndPlansIt() throws Exception {
        fake.add(REPO, "one-Q4_0.gguf", 4_000, true);
        fake.add(REPO, "two-Q4_0.gguf", 3_000, true);
        fake.add(REPO, ModelCard.FILE, 100, false);
        FornaxHub hub = hub();
        Path one = hub.fetch(REPO + ":one-Q4_0.gguf", PullListener.NONE).get("gguf");
        hub.fetch(REPO + ":two-Q4_0.gguf", PullListener.NONE);
        Path card = one.resolveSibling(ModelCard.FILE);

        hub.evict(set("one-Q4_0.gguf"), List.of());
        assertTrue(Files.isRegularFile(card), "another model of the snapshot keeps it");
        var plan = hub.planEviction(set("two-Q4_0.gguf"), List.of());
        assertTrue(plan.files().contains(card), plan.files().toString());
        Eviction e = hub.evict(set("two-Q4_0.gguf"), List.of());
        assertEquals(3_100, e.bytesFreed());
        assertTrue(e.removed().contains(card), e.removed().toString());
        assertFalse(Files.exists(cache.resolve(FOLDER)), "the repo it emptied goes too");
    }

    @Test void aBlobAnotherEntryLinksStays() throws Exception {
        var f = fake.add(REPO, "bad.gguf", 4_000, true);
        FornaxHub hub = hub();
        Path entry = hub.pull(set("bad.gguf"), PullListener.NONE).get("model");
        // the same blob under another name, in an older snapshot
        Path other = cache.resolve(FOLDER + "/snapshots/" + "0".repeat(40) + "/renamed.gguf");
        Files.createDirectories(other.getParent());
        Files.createSymbolicLink(other, Path.of("../../blobs/" + f.etag()));

        Removal r = hub.deleteFile(REPO, "bad.gguf");
        assertEquals(new Removal(0, List.of(entry), false), r);
        assertTrue(Files.exists(cache.resolve(FOLDER + "/blobs").resolve(f.etag())));
        assertTrue(Files.exists(other));
    }

    @Test void theFileGoesFromEverySnapshot() throws Exception {
        var f = fake.add(REPO, "bad.gguf", 4_000, true);
        FornaxHub hub = hub();
        hub.pull(set("bad.gguf"), PullListener.NONE);
        Path older = cache.resolve(FOLDER + "/snapshots/" + "0".repeat(40) + "/bad.gguf");
        Files.createDirectories(older.getParent());
        Files.createSymbolicLink(older, Path.of("../../blobs/" + f.etag()));

        assertEquals(4_000, hub.deleteFile(REPO, "bad.gguf").bytesFreed());
        assertFalse(Files.exists(older, java.nio.file.LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(cache.resolve(FOLDER)));
    }

    @Test void aFileBeingDownloadedIsNotDeleted() throws Exception {
        var f = fake.add(REPO, "bad.gguf", 4_000, true);
        FornaxHub hub = hub();
        Path entry = hub.pull(set("bad.gguf"), PullListener.NONE).get("model");
        Process other = holding(lockOf(f.etag()));
        try {
            assertEquals(new Removal(0, List.of(), true), hub.deleteFile(REPO, "bad.gguf"));
            assertTrue(Files.exists(entry));
        } finally {
            release(other);
        }
        assertEquals(4_000, hub.deleteFile(REPO, "bad.gguf").bytesFreed());
    }

    @Test void oneBlobBeingDownloadedLeavesEveryEntryAndLetsGoOfTheOtherLocks() throws Exception {
        var f = fake.add(REPO, "bad.gguf", 4_000, true);
        FornaxHub hub = hub();
        Path entry = hub.pull(set("bad.gguf"), PullListener.NONE).get("model");
        String oldEtag = "a".repeat(64);
        Files.write(cache.resolve(FOLDER + "/blobs/" + oldEtag), new byte[1_000]);
        Path older = cache.resolve(FOLDER + "/snapshots/" + "0".repeat(40) + "/bad.gguf");   // sorts first: its blob is locked first
        Files.createDirectories(older.getParent());
        Files.createSymbolicLink(older, Path.of("../../blobs/" + oldEtag));
        Process other = holding(lockOf(f.etag()));
        try {
            assertEquals(new Removal(0, List.of(), true), hub.deleteFile(REPO, "bad.gguf"));
            assertTrue(Files.exists(older, java.nio.file.LinkOption.NOFOLLOW_LINKS));
            assertTrue(Files.exists(entry));
        } finally {
            release(other);
        }
        assertEquals(5_000, hub.deleteFile(REPO, "bad.gguf").bytesFreed(), "the old blob's lock was let go");
    }

    @Test void aFileNotInTheCacheDeletesNothing() throws Exception {
        assertEquals(new Removal(0, List.of(), false), hub().deleteFile(REPO, "nothing.gguf"));
    }

    @Test void aPathOutOfTheRepoIsRefused() throws Exception {
        fake.add(REPO, "bad.gguf", 4_000, true);
        FornaxHub hub = hub();
        hub.pull(set("bad.gguf"), PullListener.NONE);
        Path outside = Files.writeString(dir.resolve("keep.txt"), "mine");
        for (String path : List.of("../../../../keep.txt", "/etc/hostname", "a/../bad.gguf", "./bad.gguf", "", "a//b",
                "C:keep.txt", "a\\..\\bad.gguf", "dir/", "bad.gguf\0", "a\0/../../keep.txt"))
            assertThrows(IllegalArgumentException.class, () -> hub.deleteFile(REPO, path), path);
        assertTrue(Files.exists(outside));
    }

    @Test void aPathThatIsADirectoryDeletesNothing() throws Exception {
        fake.add(REPO, "dir/bad.gguf", 4_000, true);
        Path entry = hub().pull(set("dir/bad.gguf"), PullListener.NONE).get("model");

        assertEquals(new Removal(0, List.of(), false), hub().deleteFile(REPO, "dir"));
        assertTrue(Files.exists(entry));
    }

    @Test void aCopyIntoTheSnapshotNotYetWholeIsLeft() throws Exception {
        fake.add(REPO, "bad.gguf", 4_000, true);
        Path entry = hub().pull(set("bad.gguf"), PullListener.NONE).get("model");
        Path copying = Files.writeString(entry.resolveSibling("bad.gguf.copying"), "a pull is making this");

        assertEquals(new Removal(0, List.of(), false), hub().deleteFile(REPO, "bad.gguf.copying"));
        assertTrue(Files.exists(copying));
    }

    /** A hub that copies into snapshots, as where links fail (Windows without Developer Mode). */
    FornaxHub copying() {
        FornaxHub hub = hub();
        hub.cacheLayout().copyInsteadOfLinking();
        return hub;
    }

    Path blob(FakeHub.File f) { return cache.resolve(FOLDER + "/blobs").resolve(f.etag()); }

    @Test void whereLinksFailTheCopyAndItsBlobGo() throws Exception {
        var f = fake.add(REPO, "bad.gguf", 4_000, true);
        FornaxHub hub = copying();
        Path entry = hub.pull(set("bad.gguf"), PullListener.NONE).get("model");
        assertFalse(Files.isSymbolicLink(entry));
        Path blob = blob(f).toAbsolutePath().normalize();

        assertEquals(new Removal(8_000, List.of(entry, blob), false), hub.deleteFile(REPO, "bad.gguf"));
        assertFalse(Files.exists(blob));
    }

    @Test void whereLinksFailABlobAnotherEntryLinksStays() throws Exception {
        var f = fake.add(REPO, "bad.gguf", 4_000, true);
        FornaxHub hub = copying();
        Path entry = hub.pull(set("bad.gguf"), PullListener.NONE).get("model");
        Files.createSymbolicLink(entry.resolveSibling("same.gguf"), entry.getParent().relativize(blob(f)));

        assertEquals(new Removal(4_000, List.of(entry), false), hub.deleteFile(REPO, "bad.gguf"));
        assertTrue(Files.exists(blob(f)));
    }

    @Test void whereLinksFailABlobTheSizeOfACopyLeftStays() throws Exception {
        var bad = fake.add(REPO, "bad.gguf", 4_000, true);
        var other = fake.add(REPO, "other.gguf", 4_000, true);
        FornaxHub hub = copying();
        Path entry = hub.pull(set("bad.gguf"), PullListener.NONE).get("model");
        hub.pull(set("other.gguf"), PullListener.NONE);

        assertEquals(new Removal(4_000, List.of(entry), false), hub.deleteFile(REPO, "bad.gguf"));
        assertTrue(Files.exists(blob(bad)), "other.gguf's copy may be of it: no hashing to tell");
        assertTrue(Files.exists(blob(other)));
    }

    @Test void whereLinksFailABlobOfAnotherSizeStays() throws Exception {
        fake.add(REPO, "bad.gguf", 4_000, true);
        var other = fake.add(REPO, "other.gguf", 3_000, true);
        FornaxHub hub = copying();
        Path entry = hub.pull(set("bad.gguf"), PullListener.NONE).get("model");
        hub.pull(set("other.gguf"), PullListener.NONE);
        Files.delete(entry.resolveSibling("other.gguf"));   // its blob is linked by nothing now, but isn't the deleted copy's size

        assertEquals(8_000, hub.deleteFile(REPO, "bad.gguf").bytesFreed());
        assertTrue(Files.exists(blob(other)));
    }

    @Test void whereLinksFailABlobAPullHoldsStays() throws Exception {
        var f = fake.add(REPO, "bad.gguf", 4_000, true);
        FornaxHub hub = copying();
        Path entry = hub.pull(set("bad.gguf"), PullListener.NONE).get("model");
        Process p = holding(lockOf(f.etag()));
        try {
            assertEquals(new Removal(4_000, List.of(entry), false), hub.deleteFile(REPO, "bad.gguf"));
        } finally {
            release(p);
        }
        assertTrue(Files.exists(blob(f)));
    }

    @Test void whereLinksFailACopyWhoseBlobIsAlreadyGoneIsDeletedAlone() throws Exception {
        var f = fake.add(REPO, "bad.gguf", 4_000, true);
        FornaxHub hub = copying();
        Path entry = hub.pull(set("bad.gguf"), PullListener.NONE).get("model");
        Files.delete(blob(f));
        Files.delete(blob(f).getParent());

        assertEquals(new Removal(4_000, List.of(entry), false), hub.deleteFile(REPO, "bad.gguf"));
    }

    @Test void whereLinksFailAPartialDownloadTheSizeOfTheCopyStays() throws Exception {
        fake.add(REPO, "bad.gguf", 4_000, true);
        FornaxHub hub = copying();
        hub.pull(set("bad.gguf"), PullListener.NONE);
        Path incomplete = partial("e".repeat(64), "other.gguf", 4_000, 9_000);

        assertEquals(8_000, hub.deleteFile(REPO, "bad.gguf").bytesFreed());
        assertTrue(Files.exists(incomplete), "a pull's, not a blob");
    }

    @Test void whereLinksFailAModelsLastFileTakesItsCardsBlobToo() throws Exception {
        fake.add(REPO, "one-Q4_0.gguf", 3_000, true);
        fake.add(REPO, ModelCard.FILE, 100, false);
        FornaxHub hub = copying();
        Path card = hub.fetch(REPO + ":one-Q4_0.gguf", PullListener.NONE).get("gguf").resolveSibling(ModelCard.FILE);
        assertTrue(Files.isRegularFile(card, java.nio.file.LinkOption.NOFOLLOW_LINKS));

        Removal r = hub.deleteFile(REPO, "one-Q4_0.gguf");
        assertEquals(6_200, r.bytesFreed(), "each copy and the blob it was made from");
        assertTrue(r.removed().contains(card), r.removed().toString());
        assertFalse(Files.exists(cache.resolve(FOLDER)), "the repo it emptied goes too");
    }

    @Test void aSnapshotThatIsALinkIsNotEntered() throws Exception {
        fake.add(REPO, "bad.gguf", 4_000, true);
        hub().pull(set("bad.gguf"), PullListener.NONE);
        Path away = Files.createDirectories(dir.resolve("away"));
        Path theirs = Files.writeString(away.resolve("bad.gguf"), "not the cache's");
        Files.createSymbolicLink(cache.resolve(FOLDER + "/snapshots/" + "0".repeat(40)), away);

        assertEquals(4_000, hub().deleteFile(REPO, "bad.gguf").bytesFreed());
        assertTrue(Files.exists(theirs));
    }

    @Test void snapshotsThatAreALinkAreNotEntered() throws Exception {
        Path away = Files.createDirectories(dir.resolve("away/" + "0".repeat(40)));
        Path theirs = Files.writeString(away.resolve("bad.gguf"), "not the cache's");
        Files.createDirectories(cache.resolve(FOLDER));
        Files.createSymbolicLink(cache.resolve(FOLDER + "/snapshots"), away.getParent());

        assertEquals(new Removal(0, List.of(), false), hub().deleteFile(REPO, "bad.gguf"));
        assertTrue(Files.exists(theirs));
    }

    @Test void anEntryLinkingAPartialDownloadLeavesThePartial() throws Exception {
        String etag = "a".repeat(64);
        Path incomplete = partial(etag, "big.gguf", 300, 2_000);
        Path entry = cache.resolve(FOLDER + "/snapshots/" + "0".repeat(40) + "/big.gguf");
        Files.createDirectories(entry.getParent());
        Files.createSymbolicLink(entry, Path.of("../../blobs/" + etag + ".incomplete"));
        Process other = holding(lockOf(etag));
        try {
            hub().deleteFile(REPO, "big.gguf");
            assertTrue(Files.exists(incomplete), "the pull downloading it holds " + etag + ".lock, not the partial's name");
        } finally {
            release(other);
        }
    }

    @Test void aLinkOutOfTheSnapshotIsRefused() throws Exception {
        fake.add(REPO, "bad.gguf", 4_000, true);
        FornaxHub hub = hub();
        Path entry = hub.pull(set("bad.gguf"), PullListener.NONE).get("model");
        Path away = Files.createDirectories(dir.resolve("away"));
        Path theirs = Files.writeString(away.resolve("theirs.gguf"), "not the cache's");
        Files.createSymbolicLink(entry.getParent().resolve("escape"), away);

        assertThrows(IllegalArgumentException.class, () -> hub.deleteFile(REPO, "escape/theirs.gguf"));
        assertTrue(Files.exists(theirs));
    }

    @Test void anEntryLinkingOutOfTheCacheGoesAndWhatItLinksStays() throws Exception {
        fake.add(REPO, "bad.gguf", 4_000, true);
        FornaxHub hub = hub();
        Path entry = hub.pull(set("bad.gguf"), PullListener.NONE).get("model");
        Path theirs = Files.writeString(dir.resolve("theirs.txt"), "not the cache's");
        Path away = Files.createDirectories(dir.resolve("away"));
        Path inAway = Files.writeString(away.resolve("theirs.gguf"), "not the cache's");
        Path file = Files.createSymbolicLink(entry.resolveSibling("out"), theirs);
        Path folder = Files.createSymbolicLink(entry.resolveSibling("outdir"), away);

        assertEquals(new Removal(0, List.of(file), false), hub.deleteFile(REPO, "out"));
        assertEquals(new Removal(0, List.of(folder), false), hub.deleteFile(REPO, "outdir"));
        assertTrue(Files.exists(theirs));
        assertTrue(Files.exists(inAway));
    }

    /** An entry hard-linked to its blob (as a deduplicating tool leaves it) is the blob's bytes: deleting it frees none. */
    Path hardLinked(FornaxHub hub, String etag) throws Exception {
        Path entry = hub.pull(set("bad.gguf"), PullListener.NONE).get("model");
        Files.delete(entry);
        Files.createLink(entry, cache.resolve(FOLDER + "/blobs").resolve(etag));
        return entry;
    }

    @Test void deletingAnEntryHardLinkedToItsBlobFreesNothingButTheBlobLeftUnlinkedGoes() throws Exception {
        var f = fake.add(REPO, "bad.gguf", 4_000, true);
        FornaxHub hub = hub();
        Path entry = hardLinked(hub, f.etag());
        Path blob = blob(f).toAbsolutePath().normalize();

        assertEquals(new Removal(4_000, List.of(entry, blob), false), hub.deleteFile(REPO, "bad.gguf"));
    }

    @Test void evictingAnEntryHardLinkedToItsBlobFreesNothing() throws Exception {
        var f = fake.add(REPO, "bad.gguf", 4_000, true);
        FornaxHub hub = hub();
        hardLinked(hub, f.etag());

        assertEquals(0, hub.planEviction(set("bad.gguf"), List.of()).bytes());
        assertEquals(0, hub.evict(set("bad.gguf"), List.of()).bytesFreed());
    }

    @Test void deletingAFileWhoseBlobIsHardLinkedElsewhereFreesNothing() throws Exception {
        var f = fake.add(REPO, "bad.gguf", 4_000, true);
        FornaxHub hub = hub();
        Path entry = hub.pull(set("bad.gguf"), PullListener.NONE).get("model");
        Path blob = cache.resolve(FOLDER + "/blobs").resolve(f.etag());
        Path elsewhere = Files.createLink(dir.resolve("same-bytes.gguf"), blob);   // as a deduplicating tool leaves it

        assertEquals(new Removal(0, List.of(entry, blob), false), hub.deleteFile(REPO, "bad.gguf"));
        assertTrue(Files.exists(elsewhere));
    }

    @Test void evictingASetWhoseBlobIsHardLinkedElsewhereFreesNothing() throws Exception {
        var f = fake.add(REPO, "bad.gguf", 4_000, true);
        FornaxHub hub = hub();
        hub.pull(set("bad.gguf"), PullListener.NONE);
        Path blob = cache.resolve(FOLDER + "/blobs").resolve(f.etag());
        Path elsewhere = Files.createLink(dir.resolve("same-bytes.gguf"), blob);   // as a deduplicating tool leaves it

        assertEquals(0, hub.planEviction(set("bad.gguf"), List.of()).bytes());
        Eviction e = hub.evict(set("bad.gguf"), List.of());
        assertEquals(0, e.bytesFreed());
        assertTrue(e.removed().contains(blob), e.removed().toString());
        assertTrue(Files.exists(elsewhere));
    }
}
