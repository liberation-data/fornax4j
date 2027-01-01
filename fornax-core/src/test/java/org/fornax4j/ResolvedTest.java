package org.fornax4j;

import org.fornax4j.api.Capability;
import org.fornax4j.hub.FakeHub;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.HubException;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.PullListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A model's name resolved to its files ({@link LocalModels#resolve}): every spelling of a model to the same value,
 * cached or not, at any commit that has the same bytes; a git file by git's hash; a blob's name taken as its hash only
 * in the Hub cache; files
 * downloaded after resolving checked against what was resolved; and nothing hashed or asked of the Hub by the calls that
 * don't resolve. Against a Hub on localhost ({@link FakeHub}), no models, no GPU.
 */
class ResolvedTest {
    static final String REPO = "Some-Org/Tiny-GGUF", FILE = "tiny-Q4_K_M.gguf";

    @TempDir Path dir;
    final List<String> logged = new CopyOnWriteArrayList<>();
    FakeHub fake;

    @BeforeEach void start() throws IOException { fake = new FakeHub(); }

    @AfterEach void stop() { fake.close(); }

    FornaxHub hub(Path cacheRoot) {
        return FornaxHub.builder().cacheRoot(cacheRoot).endpoint(fake.endpoint()).token(fake.token)
                .modelFolders(ModelFolders.none()).offline(false).reserveBytes(0).retryDelay(Duration.ofMillis(10)).build();
    }

    LocalModels models(FornaxHub hub, boolean allowDownloads, String... configured) {
        return new LocalModels(hub, new ModelPool(1L << 30, null), List.of(configured), allowDownloads, Map.of(), Map.of(),
                PullListener.NONE, logged::add, LocalModels.Wording.IN_PROCESS);
    }

    static String sha256(byte[] b) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    /**
     * A file in a Hugging Face cache laid out as the Hub's tools lay it out: {@code blobs/<blob>}, and a link to it at
     * {@code snapshots/<commit>/<path>}, with {@code refs/main} naming the commit.
     */
    static Path cached(Path root, String repo, String commit, String path, byte[] content, String blob) throws IOException {
        Path folder = root.resolve("models--" + repo.replace("/", "--"));
        Path b = Files.write(Files.createDirectories(folder.resolve("blobs")).resolve(blob), content);
        Path link = folder.resolve("snapshots").resolve(commit).resolve(path);
        Files.createDirectories(link.getParent());
        Files.createSymbolicLink(link, link.getParent().relativize(b));
        Files.createDirectories(folder.resolve("refs"));
        Files.writeString(folder.resolve("refs").resolve("main"), commit);
        return link;
    }

    /**
     * A reference with and without {@code @main}, at its commit, by quant tag in either case or by the file it picks, and
     * before and after it is downloaded: one model, so one value, its repo in lower case, at the Hub's commit, with the
     * Hub's SHA-256. Resolving downloads nothing, and finding it gives the file resolved.
     */
    @Test void everySpellingOfAReferenceResolvesAlikeCachedOrNot() throws Exception {
        byte[] content = InProcessDownloadTest.chatGguf(4096);
        fake.add(REPO, FILE, content, true);
        String commit = FakeHub.commit(REPO);
        var m = models(hub(dir.resolve("hf")), true);

        Resolved before = m.resolve(REPO + ":Q4_K_M", Capability.CHAT, true);
        assertFalse(before.onDisk(), "nothing downloaded by resolving");
        assertEquals(0, fake.contentRequests());
        Resolved.File f = before.files().getFirst();
        assertEquals(Optional.of("some-org/tiny-gguf"), f.repo());
        assertEquals(Optional.of(commit), f.commit());
        assertEquals(Optional.of(FILE), f.path());
        assertEquals(Resolved.By.SHA256, f.by());
        assertEquals(Optional.of(sha256(content)), f.sha256(), "the Hub's");
        for (String spelling : List.of(REPO + "@main:Q4_K_M", REPO + ":q4_k_m", REPO + ":" + FILE, REPO + "@" + commit + ":Q4_K_M"))
            assertEquals(before, m.resolve(spelling, Capability.CHAT, true), spelling);

        var found = m.find(before);
        Path file = found.file("gguf");
        assertArrayEquals(content, Files.readAllBytes(file));
        assertEquals(dir.resolve("hf").resolve("models--Some-Org--Tiny-GGUF/snapshots/" + commit + "/" + FILE),
                file.toAbsolutePath().normalize(), "the commit resolved");

        for (String spelling : List.of(REPO + ":Q4_K_M", REPO + "@main:Q4_K_M", REPO + ":" + FILE, REPO + "@" + commit + ":q4_k_m")) {
            Resolved after = m.resolve(spelling, Capability.CHAT, true);
            assertTrue(after.onDisk(), spelling);
            assertEquals(before, after, spelling + ": cached, the same model");
            assertEquals(Optional.of(sha256(content)), after.files().getFirst().sha256(), "its blob's name");
        }
        assertEquals(0, m.hashes().hashed(), "a blob in the cache is named for its hash: nothing read");
    }

    /** A repo named in another case is the same repo on the Hub, so the same model, though each cache keeps its own folder. */
    @Test void aRepoInAnotherCaseIsTheSameModel() throws Exception {
        byte[] content = InProcessDownloadTest.chatGguf(2048);
        String commit = "c".repeat(40), sha = sha256(content);
        cached(dir.resolve("a"), REPO, commit, FILE, content, sha);
        cached(dir.resolve("b"), REPO.toLowerCase(java.util.Locale.ROOT), commit, FILE, content, sha);
        Resolved upper = models(hub(dir.resolve("a")), false, REPO + ":Q4_K_M").resolve(REPO + ":Q4_K_M", Capability.CHAT, false);
        String lower = REPO.toLowerCase(java.util.Locale.ROOT) + ":q4_k_m";
        Resolved other = models(hub(dir.resolve("b")), false, lower).resolve(lower, Capability.CHAT, false);
        assertEquals(upper, other);
        assertEquals(upper.identity(), other.identity());
        assertEquals(0, fake.requests(), "both from the cache alone");
    }

    static String gitSha1(byte[] b) throws Exception {
        MessageDigest d = MessageDigest.getInstance("SHA-1");
        d.update(("blob " + b.length + "\0").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        return HexFormat.of().formatHex(d.digest(b));
    }

    /**
     * A small file the Hub keeps in git has git's hash, not a SHA-256: it is known by that, never by a missing hash,
     * and is the same file before it is downloaded, after (its snapshot entry a link to its blob), and as a copy in its
     * snapshot where links fail, hashed as git hashes it.
     */
    @Test void aGitFileIsKnownByGitsHashInEveryCacheState() throws Exception {
        String repo = "some-org/configs", commit = FakeHub.commit(repo);
        byte[] content = "{\"a\":1}".getBytes();
        fake.add(repo, "config.json", content, false);
        var m = models(hub(dir.resolve("hf")), true);
        Resolved before = m.resolve(repo + ":config.json", Capability.TRANSCRIPTION, true);
        Resolved.File f = before.files().getFirst();
        assertEquals(Resolved.By.GIT_SHA1, f.by());
        assertEquals(Optional.empty(), f.sha256());
        assertEquals(Optional.of(commit), f.commit(), "where it came from");
        assertEquals("git-sha1:" + gitSha1(content), f.id());

        m.find(before);
        Resolved linked = m.resolve(repo + ":config.json", Capability.TRANSCRIPTION, true);
        assertTrue(linked.onDisk());
        assertEquals(before, linked);
        assertEquals(Resolved.By.GIT_SHA1, linked.files().getFirst().by(), "its blob is named for git's hash");

        Path folder = dir.resolve("b").resolve("models--some-org--configs");   // where links fail: a copy, and its blob
        Files.write(Files.createDirectories(folder.resolve("blobs")).resolve(gitSha1(content)), content);
        Path copy = Files.write(Files.createDirectories(folder.resolve("snapshots").resolve(commit)).resolve("config.json"), content);
        Files.createDirectories(folder.resolve("refs"));
        Files.writeString(folder.resolve("refs").resolve("main"), commit);
        var c = models(hub(dir.resolve("b")), true, copy.toString());
        Resolved copied = c.resolve(repo + ":config.json", Capability.TRANSCRIPTION, true);
        assertTrue(copied.onDisk());
        assertEquals(before, copied);
        assertEquals(Optional.of(commit), copied.files().getFirst().commit());
        assertEquals(before, c.resolve(copy.toString(), Capability.TRANSCRIPTION, false), "by its path, the same");
    }

    /** The SHA-256 of {@link #CONFIG}, as {@code sha256sum} gives it. */
    static final String CONFIG_SHA256 = "015abd7f5cc57a2dd94b7590f04ad8084273905ee33ec5cebeae62276a97f862";

    /** A small file the Hub keeps in git: {@code {"a":1}}, whose git hash is {@code daa5053e...}. */
    static final byte[] CONFIG = "{\"a\":1}".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    /** A Hugging Face cache at {@code root} holding a git-kept file as a pull leaves it where links fail: its blob, and a copy. */
    static Path copiedGitFile(Path root, String repo, String commit, byte[] blob, byte[] copy) throws IOException {
        Path folder = root.resolve("models--" + repo.replace("/", "--"));
        Files.write(Files.createDirectories(folder.resolve("blobs")).resolve(gitSha1Unchecked(blob)), blob);
        Path c = Files.write(Files.createDirectories(folder.resolve("snapshots").resolve(commit)).resolve("config.json"), copy);
        Files.createDirectories(folder.resolve("refs"));
        Files.writeString(folder.resolve("refs").resolve("main"), commit);
        return c;
    }

    static String gitSha1Unchecked(byte[] b) {
        try { return gitSha1(b); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    /**
     * A git-kept file on disk has the SHA-256 of its bytes, linked to its blob or copied into its snapshot: worked out
     * only when asked, once, in the read that checks its git hash. Before its download it has none: the Hub gives only
     * git's hash, so a rule decides then on its repo, commit and path, and again on its SHA-256 once it is on disk.
     */
    @Test void aGitKeptFileOnDiskHasTheSha256OfItsBytes() throws Exception {
        assertEquals(CONFIG_SHA256, sha256(CONFIG), "the known value");
        String repo = "some-org/configs", commit = FakeHub.commit(repo);
        fake.add(repo, "config.json", CONFIG, false);
        var m = models(hub(dir.resolve("hf")), true);
        Resolved before = m.resolve(repo + ":config.json", Capability.TRANSCRIPTION, true);
        Resolved.File f = before.files().getFirst();
        assertEquals(Optional.empty(), f.sha256(), "not on disk: no SHA-256 yet");
        assertEquals(Optional.empty(), f.contentId());
        assertEquals("git-sha1:" + gitSha1(CONFIG), f.id(), "located by git's hash");
        assertEquals(Optional.of(repo), f.repo());
        assertEquals(Optional.of("config.json"), f.path());

        m.find(before);
        Resolved linked = m.resolve(repo + ":config.json", Capability.TRANSCRIPTION, true);
        var n = models(hub(dir.resolve("hf")), true);
        Resolved.File l = n.resolve(repo + ":config.json", Capability.TRANSCRIPTION, true).files().getFirst();
        assertEquals(linked, n.resolve(repo + ":config.json", Capability.TRANSCRIPTION, true));
        assertEquals(0, n.hashes().hashed(), "not hashed until asked");
        assertEquals(Optional.of(CONFIG_SHA256), l.sha256(), "linked: the SHA-256 of its bytes");
        assertEquals(1, n.hashes().hashed());
        assertEquals(Optional.of("sha256:" + CONFIG_SHA256), l.contentId());
        assertEquals(Optional.of(CONFIG_SHA256), l.sha256());
        assertEquals(1, n.hashes().hashed(), "once");
        assertEquals("git-sha1:" + gitSha1(CONFIG), l.id(), "its id as before its download");
        assertEquals(before, linked, "equal in every state of the cache");

        Path copy = copiedGitFile(dir.resolve("b"), repo, commit, CONFIG, CONFIG);
        var c = models(hub(dir.resolve("b")), true, copy.toString());
        Resolved copied = c.resolve(repo + ":config.json", Capability.TRANSCRIPTION, true);
        Resolved.File cf = copied.files().getFirst();
        assertEquals(Resolved.By.GIT_SHA1, cf.by());
        int read = c.hashes().hashed();
        assertEquals(Optional.of(CONFIG_SHA256), cf.sha256(), "copied: the SHA-256 of its bytes");
        assertEquals(Optional.of(CONFIG_SHA256), cf.sha256());
        assertEquals(read + 1, c.hashes().hashed(), "once");
        assertEquals(before, copied);
    }

    /**
     * {@link Resolved.File#contentId()} is {@code sha256:<hex>} of the bytes for every kind of file on disk: an LFS
     * blob, an LFS copy, a git-kept file linked or copied, and a file outside the Hub cache by its path; for an LFS file
     * not downloaded yet it is the Hub's SHA-256, and for a git-kept file not downloaded yet it is empty.
     */
    @Test void aContentIdIsASha256ForEveryFileOnDisk() throws Exception {
        byte[] gguf = InProcessDownloadTest.chatGguf(2048);
        String want = "sha256:" + sha256(gguf);
        fake.add(REPO, FILE, gguf, true);
        String repo = "some-org/configs";
        fake.add(repo, "config.json", CONFIG, false);
        var m = models(hub(dir.resolve("hf")), true);
        Resolved lfs = m.resolve(REPO + ":Q4_K_M", Capability.CHAT, true);
        Resolved git = m.resolve(repo + ":config.json", Capability.TRANSCRIPTION, true);
        assertEquals(Optional.of(want), lfs.files().getFirst().contentId(), "LFS, not on disk: the Hub's");
        assertEquals(Optional.empty(), git.files().getFirst().contentId(), "git-kept, not on disk: none yet");

        m.find(lfs);
        m.find(git);
        assertEquals(Optional.of(want), m.resolve(REPO + ":Q4_K_M", Capability.CHAT, false).files().getFirst().contentId(),
                "LFS blob");
        assertEquals(Optional.of("sha256:" + CONFIG_SHA256),
                m.resolve(repo + ":config.json", Capability.TRANSCRIPTION, true).files().getFirst().contentId(), "git blob");

        Path folder = dir.resolve("b").resolve("models--Some-Org--Tiny-GGUF");
        String commit = FakeHub.commit(REPO);
        Path lfsCopy = Files.write(Files.createDirectories(folder.resolve("snapshots").resolve(commit)).resolve(FILE), gguf);
        Files.createDirectories(folder.resolve("blobs"));
        Files.createDirectories(folder.resolve("refs"));
        Files.writeString(folder.resolve("refs").resolve("main"), commit);
        Path gitCopy = copiedGitFile(dir.resolve("b"), repo, FakeHub.commit(repo), CONFIG, CONFIG);
        var c = models(hub(dir.resolve("b")), true, lfsCopy.toString(), gitCopy.toString());
        assertEquals(Optional.of(want), c.resolve(REPO + ":Q4_K_M", Capability.CHAT, false).files().getFirst().contentId(),
                "LFS copy");
        assertEquals(Optional.of("sha256:" + CONFIG_SHA256),
                c.resolve(repo + ":config.json", Capability.TRANSCRIPTION, true).files().getFirst().contentId(), "git copy");

        Path local = Files.write(dir.resolve("local.gguf"), gguf);
        var p = models(hub(dir.resolve("hf")), false, local.toString());
        Resolved.File byPath = p.resolve(local.toString(), Capability.CHAT, false).files().getFirst();
        assertEquals(Resolved.By.PATH, byPath.by());
        assertEquals(Optional.of(want), byPath.contentId(), "a file by its path");
    }

    /**
     * Two git-kept files that claim the same git hash but hold different bytes have the same {@link Resolved.File#id()}
     * (git's hash, which locates a file), but never the same content id: a blob whose bytes aren't what its name says
     * is refused when its SHA-256 is worked out, a copy whose bytes aren't is known by their SHA-256, and a download
     * that finds such a blob in the cache is refused rather than given.
     */
    @Test void theSameGitHashWithOtherBytesNeverHasTheSameContentId() throws Exception {
        String repo = "some-org/configs", commit = FakeHub.commit(repo), git = gitSha1(CONFIG);
        byte[] other = "{\"a\":2}".getBytes(java.nio.charset.StandardCharsets.US_ASCII);   // the same size
        assertNotEquals(sha256(CONFIG), sha256(other));
        cached(dir.resolve("good"), repo, commit, "config.json", CONFIG, git);
        cached(dir.resolve("bad"), repo, commit, "config.json", other, git);   // other bytes under CONFIG's git hash
        Resolved.File good = models(hub(dir.resolve("good")), true)
                .resolve(repo + ":config.json", Capability.TRANSCRIPTION, true).files().getFirst();
        Resolved.File bad = models(hub(dir.resolve("bad")), true)
                .resolve(repo + ":config.json", Capability.TRANSCRIPTION, true).files().getFirst();
        assertEquals(good.id(), bad.id(), "the same git hash claimed: git's hash alone can't tell them apart");
        assertEquals(Optional.of("sha256:" + CONFIG_SHA256), good.contentId());
        var e = assertThrows(UncheckedIOException.class, bad::contentId, "its bytes aren't its blob's git hash");
        assertEquals(HubException.Reason.CHECKSUM_MISMATCH, ((HubException) e.getCause()).reason());
        assertThrows(UncheckedIOException.class, bad::sha256);

        // a copy whose bytes aren't its git hash's: known by their SHA-256, not as the file resolved
        Path copy = copiedGitFile(dir.resolve("copy"), repo, commit, CONFIG, other);
        var c = models(hub(dir.resolve("copy")), true, copy.toString());
        Resolved.File copied = c.resolve(repo + ":config.json", Capability.TRANSCRIPTION, true).files().getFirst();
        assertEquals(Resolved.By.SHA256, copied.by());
        assertEquals(Optional.of("sha256:" + sha256(other)), copied.contentId());
        assertNotEquals(good.id(), copied.id());

        // resolved before its download, then other bytes put under its blob's name: the download is refused
        fake.add(repo, "config.json", CONFIG, false);
        var m = models(hub(dir.resolve("hf")), true);
        Resolved r = m.resolve(repo + ":config.json", Capability.TRANSCRIPTION, true);
        Path blobs = Files.createDirectories(dir.resolve("hf").resolve("models--some-org--configs").resolve("blobs"));
        Files.write(blobs.resolve(git), other);
        var refused = assertThrows(UncheckedIOException.class, () -> m.find(r));
        assertEquals(HubException.Reason.CHECKSUM_MISMATCH, ((HubException) refused.getCause()).reason());
    }

    /**
     * A file the Hub keeps in LFS, copied into its snapshot where links fail, is the Hub's file: known by its SHA-256,
     * worked out from the copy only when asked, and once.
     */
    @Test void anLfsFileCopiedIntoItsSnapshotIsHashedWhenAsked() throws Exception {
        byte[] content = InProcessDownloadTest.chatGguf(4096);
        fake.add(REPO, FILE, content, true);
        Resolved hub = models(hub(dir.resolve("hf")), true).resolve(REPO + ":Q4_K_M", Capability.CHAT, true);
        String commit = FakeHub.commit(REPO);
        Path folder = dir.resolve("b").resolve("models--Some-Org--Tiny-GGUF");
        Path copy = Files.write(Files.createDirectories(folder.resolve("snapshots").resolve(commit)).resolve(FILE), content);
        Files.createDirectories(folder.resolve("blobs"));
        Files.createDirectories(folder.resolve("refs"));
        Files.writeString(folder.resolve("refs").resolve("main"), commit);
        var m = models(hub(dir.resolve("b")), false, copy.toString());
        int asked = fake.requests();
        Resolved copied = m.resolve(REPO + ":Q4_K_M", Capability.CHAT, false);
        assertEquals(asked, fake.requests(), "from the cache alone");
        Resolved.File f = copied.files().getFirst();
        assertEquals(Resolved.By.SHA256, f.by());
        assertEquals(Optional.of(commit), f.commit());
        assertEquals(0, m.hashes().hashed(), "not hashed until asked");
        assertEquals(hub, copied);
        assertEquals(1, m.hashes().hashed());
        assertEquals(hub, m.resolve(copy.toString(), Capability.CHAT, false), "by its path, the same");
        assertEquals(1, m.hashes().hashed(), "kept while unchanged");
        assertEquals(copy.toRealPath(), m.find(copied).file("gguf").toRealPath());
    }

    /**
     * A copy's identity is worked out once, at first need, and fixed from then on: printing it reads nothing, a set
     * holding it still holds it after the copy is rewritten, and the rewritten copy's SHA-256 is refused rather than
     * given as another.
     */
    @Test void aCopysIdentityIsFixedOnceKnown() throws Exception {
        byte[] content = InProcessDownloadTest.chatGguf(4096);
        fake.add(REPO, FILE, content, true);
        Resolved hub = models(hub(dir.resolve("hf")), true).resolve(REPO + ":Q4_K_M", Capability.CHAT, true);
        String commit = FakeHub.commit(REPO);
        Path folder = dir.resolve("b").resolve("models--Some-Org--Tiny-GGUF");
        Path copy = Files.write(Files.createDirectories(folder.resolve("snapshots").resolve(commit)).resolve(FILE), content);
        Files.createDirectories(folder.resolve("blobs"));
        Files.createDirectories(folder.resolve("refs"));
        Files.writeString(folder.resolve("refs").resolve("main"), commit);
        var m = models(hub(dir.resolve("b")), false, copy.toString());
        Resolved copied = m.resolve(REPO + ":Q4_K_M", Capability.CHAT, false);
        Resolved.File f = copied.files().getFirst();
        assertEquals("gguf=sha256:?", f.toString(), "not known yet");
        assertTrue(copied.toString().endsWith("gguf=sha256:?"), copied.toString());
        assertEquals(0, m.hashes().hashed(), "printing reads nothing");

        java.util.Set<Resolved> set = new java.util.HashSet<>(List.of(copied));
        int hash = copied.hashCode();
        assertEquals(1, m.hashes().hashed());
        assertEquals("gguf=sha256:" + sha256(content), f.toString(), "known now");

        Files.write(copy, InProcessDownloadTest.chatGguf(8192));   // rewritten since
        assertTrue(set.contains(copied), "the same value, so still held");
        assertEquals(hash, copied.hashCode());
        assertEquals(hub, copied);
        assertEquals("sha256:" + sha256(content), f.id());
        assertEquals(1, m.hashes().hashed(), "its identity read once");
        var refused = assertThrows(UncheckedIOException.class, f::sha256);
        assertEquals(HubException.Reason.CHECKSUM_MISMATCH, ((HubException) refused.getCause()).reason());
        assertEquals(hub, copied, "its identity holds still");
    }

    /**
     * A file laid out as the Hub cache lays files out, but outside the cache, is hashed when its SHA-256 is asked for:
     * its blob's name says nothing there. A file in the cache is its blob's name, read from nowhere.
     */
    @Test void aFileOutsideTheCacheIsHashedWhateverItsFoldersAreNamed() throws Exception {
        byte[] content = InProcessDownloadTest.chatGguf(1024);
        String named = "a".repeat(64), commit = "b".repeat(40);
        Path elsewhere = cached(dir.resolve("elsewhere"), "o/x", commit, "x.gguf", content, named);
        var hub = hub(dir.resolve("hf"));
        var m = models(hub, false, elsewhere.toString());
        Resolved r = m.resolve(elsewhere.toString(), Capability.CHAT, false);
        Resolved.File f = r.files().getFirst();
        assertEquals(Optional.empty(), f.repo(), "a local file");
        assertEquals("file:" + elsewhere.toRealPath(), f.id(), "by its real path");
        assertEquals(0, m.hashes().hashed(), "not hashed until asked");
        assertEquals(Optional.of(sha256(content)), f.sha256());
        assertEquals(1, m.hashes().hashed());

        Path inCache = cached(dir.resolve("hf"), "o/y", commit, "y.gguf", content, sha256(content));
        var n = models(hub, false, inCache.toString());
        assertEquals(Optional.of(sha256(content)), n.resolve(inCache.toString(), Capability.CHAT, false).files().getFirst().sha256());
        assertEquals(0, n.hashes().hashed(), "a blob in the cache is named for its contents");
        assertEquals(r.files().getFirst().role(), "gguf");
        assertEquals(elsewhere.toRealPath(), m.find(r).file("gguf"), "found as resolved: its real path");
    }

    /**
     * A path to a file of the Hub cache (its snapshot's link, the blob itself, or either through a linked folder) is the
     * Hub's file, as the reference to it resolves: one file, one identity, however it is named.
     */
    @Test void aPathIntoTheCacheIsTheReferencesFile() throws Exception {
        byte[] content = InProcessDownloadTest.chatGguf(2048);
        String commit = "c".repeat(40), sha = sha256(content);
        Path root = dir.resolve("hf");
        Path link = cached(root, REPO, commit, FILE, content, sha);
        Path blob = link.toRealPath();
        Path via = Files.createSymbolicLink(dir.resolve("via"), root);
        Path linkVia = via.resolve(root.relativize(link));
        var hub = hub(root);
        Resolved ref = models(hub, false, REPO + ":Q4_K_M").resolve(REPO + ":Q4_K_M", Capability.CHAT, false);
        for (Path p : List.of(link, blob, linkVia, via.resolve(root.toRealPath().relativize(blob)))) {
            var m = models(hub, false, p.toString());
            Resolved r = m.resolve(p.toString(), Capability.CHAT, false);
            assertEquals(ref, r, p.toString());
            assertEquals(ref.identity(), r.identity(), p.toString());
            assertEquals(Optional.of(sha), r.files().getFirst().sha256(), p.toString());
            assertEquals(blob, m.find(r).file("gguf"), "found as resolved: its real path");
            assertEquals(0, m.hashes().hashed(), "its blob's name: nothing read");
        }
    }

    /**
     * A split GGUF is all its files, by a path to its first file as by its reference: a path's model is loaded with
     * the later files beside it, so they are part of what it resolves to.
     */
    @Test void aSplitGgufByPathIsAllItsFilesAsByReference() throws Exception {
        byte[] first = InProcessDownloadTest.chatGguf(2048), second = new byte[]{4, 5, 6};
        String commit = "c".repeat(40), one = "tiny-Q4_K_M-00001-of-00002.gguf", two = "tiny-Q4_K_M-00002-of-00002.gguf";
        Path root = dir.resolve("hf");
        Path link = cached(root, REPO, commit, one, first, sha256(first));
        cached(root, REPO, commit, two, second, sha256(second));
        var hub = hub(root);
        Resolved ref = models(hub, false, REPO + ":Q4_K_M").resolve(REPO + ":Q4_K_M", Capability.CHAT, false);
        assertEquals(2, ref.files().size(), ref.toString());
        var m = models(hub, false, link.toString());
        Resolved byPath = m.resolve(link.toString(), Capability.CHAT, false);
        assertEquals(ref, byPath);
        Path loaded = m.find(byPath).file("gguf");   // loaded by its name, which finds its later file beside it
        assertEquals(2, GgufWeights.files(loaded).stream().filter(Files::isRegularFile).count(), loaded.toString());

        Path local = Files.createDirectories(dir.resolve("local"));   // outside the cache: by path, each file
        Files.write(local.resolve(one), first);
        Files.write(local.resolve(two), second);
        Resolved here = models(hub, false, local.resolve(one).toString()).resolve(local.resolve(one).toString(), Capability.CHAT, false);
        assertEquals(List.of("file:" + local.resolve(one).toRealPath(), "file:" + local.resolve(two).toRealPath()),
                here.files().stream().map(Resolved.File::id).toList());
    }

    /**
     * A split GGUF's first file named through a link is the files that load: the engine opens the file the link leads
     * to and finds the later files beside that, not beside the link, so those are the files it resolves to.
     */
    @Test void aSplitGgufThroughALinkIsTheFilesThatLoad() throws Exception {
        byte[] first = InProcessDownloadTest.chatGguf(2048);
        String one = "x-Q4_K_M-00001-of-00002.gguf", two = "x-Q4_K_M-00002-of-00002.gguf";
        Path real = Files.createDirectories(dir.resolve("R")), named = Files.createDirectories(dir.resolve("L"));
        Files.write(real.resolve(one), first);
        Files.write(real.resolve(two), new byte[]{'B'});
        Path link = Files.createSymbolicLink(named.resolve(one), real.resolve(one));
        Files.write(named.resolve(two), new byte[]{'A'});   // beside the link, but not what loads
        var hub = hub(dir.resolve("hf"));
        var m = models(hub, false, link.toString());
        Resolved r = m.resolve(link.toString(), Capability.CHAT, false);
        Path loaded = m.find(r).file("gguf");
        assertEquals(GgufWeights.files(loaded).stream().map(p -> "file:" + toReal(p)).toList(),
                r.files().stream().map(Resolved.File::id).toList(), "what it resolves to is what loads");
        assertEquals(List.of("file:" + real.resolve(one).toRealPath(), "file:" + real.resolve(two).toRealPath()),
                r.files().stream().map(Resolved.File::id).toList());
        Path direct = real.resolve(one);
        assertEquals(models(hub, false, direct.toString()).resolve(direct.toString(), Capability.CHAT, false), r,
                "the same as the file it leads to");
    }

    /** A link of another name to a split GGUF's first file is all the files that load with it, as that file is. */
    @Test void aLinkOfAnotherNameToASplitGgufIsAllItsFiles() throws Exception {
        byte[] first = InProcessDownloadTest.chatGguf(2048);
        String one = "x-Q4_K_M-00001-of-00002.gguf", two = "x-Q4_K_M-00002-of-00002.gguf";
        Path real = Files.createDirectories(dir.resolve("R"));
        Files.write(real.resolve(one), first);
        Files.write(real.resolve(two), new byte[]{'B'});
        Path link = Files.createSymbolicLink(dir.resolve("m.gguf"), real.resolve(one));
        var hub = hub(dir.resolve("hf"));
        var m = models(hub, false, link.toString());
        Resolved r = m.resolve(link.toString(), Capability.CHAT, false);
        Path loaded = m.find(r).file("gguf");
        assertEquals(GgufWeights.files(loaded).stream().map(p -> "file:" + toReal(p)).toList(),
                r.files().stream().map(Resolved.File::id).toList(), "both files load, so both are resolved");
        assertEquals(2, r.files().size(), r.toString());
        Path direct = real.resolve(one);
        assertEquals(models(hub, false, direct.toString()).resolve(direct.toString(), Capability.CHAT, false), r);
    }

    /** A split GGUF whose later file is no regular file (a link to a device) is refused when resolved, never read. */
    @Test void aSplitGgufWhoseLaterFileIsntARegularFileIsRefused() throws Exception {
        Path zero = Path.of("/dev/zero");
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.exists(zero), "a device to link to");
        String one = "x-Q4_K_M-00001-of-00002.gguf", two = "x-Q4_K_M-00002-of-00002.gguf";
        Path folder = Files.createDirectories(dir.resolve("models"));
        Files.write(folder.resolve(one), InProcessDownloadTest.chatGguf(2048));
        Files.createSymbolicLink(folder.resolve(two), zero);
        var m = models(hub(dir.resolve("hf")), false, folder.resolve(one).toString());
        var refused = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertThrows(UncheckedIOException.class,
                () -> m.resolve(folder.resolve(one).toString(), Capability.CHAT, false)));
        assertTrue(refused.getMessage().contains("isn't a regular file"), refused.getMessage());
        assertEquals(0, m.hashes().hashed());
    }

    static Path toReal(Path p) {
        try { return p.toRealPath(); } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    /**
     * A GGUF transcription model is the file in the role finding it gives it ({@code model}), by reference as by a path
     * to its file in the cache: one file, one identity, however it is named.
     */
    @Test void aTranscriptionGgufIsOneModelByReferenceOrPath() throws Exception {
        byte[] content = InProcessDownloadTest.chatGguf(2048);
        Path root = dir.resolve("hf");
        Path link = cached(root, REPO, "c".repeat(40), FILE, content, sha256(content));
        var hub = hub(root);
        String ref = REPO + ":" + FILE;
        Resolved byRef = models(hub, false, ref).resolve(ref, Capability.TRANSCRIPTION, false);
        Resolved byPath = models(hub, false, link.toString()).resolve(link.toString(), Capability.TRANSCRIPTION, false);
        assertEquals("model", byRef.files().getFirst().role(), "as finding it keys it");
        assertEquals(byRef, byPath);
        assertEquals(byRef.identity(), byPath.identity());
        var m = models(hub, false, ref);
        assertEquals(Map.of("model", link), m.find(m.resolve(ref, Capability.TRANSCRIPTION, false)).files());
    }

    /**
     * A blob two snapshots link to, named by itself, can't say which commit it came from, but is known by its SHA-256
     * (its name), as each snapshot's link is, which comes from its own commit.
     */
    @Test void aBlobOfSeveralSnapshotsIsKnownByItsSha256() throws Exception {
        byte[] content = InProcessDownloadTest.chatGguf(2048);
        String sha = sha256(content);
        Path root = dir.resolve("hf");
        Path first = cached(root, REPO, "c".repeat(40), FILE, content, sha);
        Path second = cached(root, REPO, "d".repeat(40), FILE, content, sha);
        Path blob = first.toRealPath();
        var hub = hub(root);
        var m = models(hub, false, blob.toString(), first.toString(), second.toString());
        Resolved.File bare = m.resolve(blob.toString(), Capability.CHAT, false).files().getFirst();
        assertEquals("sha256:" + sha, bare.id(), "by its contents, from its name");
        assertEquals(Optional.empty(), bare.commit(), "which of the commits it came from, a blob can't say");
        Resolved.File a = m.resolve(first.toString(), Capability.CHAT, false).files().getFirst();
        Resolved.File b = m.resolve(second.toString(), Capability.CHAT, false).files().getFirst();
        assertEquals(Optional.of("c".repeat(40)), a.commit());
        assertEquals(Optional.of("d".repeat(40)), b.commit());
        assertEquals(a, b, "the same bytes at two commits: one file");
        assertEquals(a, bare);
        assertEquals(0, m.hashes().hashed());
    }

    /**
     * A file the Hub serves with another hash after it was resolved isn't downloaded, and a download that doesn't match
     * its hash isn't given: either way nothing is found to load.
     */
    @Test void aDownloadThatDoesntMatchWhatWasResolvedIsRefused() throws Exception {
        var m = models(hub(dir.resolve("hf")), true);
        fake.add(REPO, FILE, InProcessDownloadTest.chatGguf(4096), true);
        Resolved r = m.resolve(REPO + ":Q4_K_M", Capability.CHAT, true);
        byte[] other = InProcessDownloadTest.chatGguf(4096);
        other[other.length - 1] = 7;
        fake.add(REPO, FILE, other, true);   // the same path, other contents, since it was resolved
        var e = assertThrows(UncheckedIOException.class, () -> m.find(r));
        assertEquals(HubException.Reason.CHECKSUM_MISMATCH, ((HubException) e.getCause()).reason());
        assertEquals(0, fake.contentRequests(), "refused before any download");

        Resolved now = m.resolve(REPO + ":Q4_K_M", Capability.CHAT, true);
        fake.corrupt(fake.add(REPO, FILE, other, true));
        var bad = assertThrows(UncheckedIOException.class, () -> m.find(now));
        assertEquals(HubException.Reason.CHECKSUM_MISMATCH, ((HubException) bad.getCause()).reason());
        try (Stream<Path> s = Files.walk(dir.resolve("hf"))) {
            assertTrue(s.noneMatch(p -> p.getFileName().toString().equals(FILE)), "nothing in a snapshot to load");
        }
    }

    /** The files an engine runs beside a model resolve as a model does, from the cache alone, and are found as resolved. */
    @Test void aCompanionResolvesFromTheCache() throws Exception {
        ModelSet vad = ModelCatalog.byName("silero-vad").orElseThrow();
        ModelSet.Source s = vad.parts().getFirst().primary();
        Path file = cached(dir.resolve("hf"), s.repo(), s.revision(), s.file(), new byte[]{1, 2, 3}, s.sha256());
        var m = models(hub(dir.resolve("hf")), false);
        Resolved r = m.resolveCompanion("silero-vad", ModelSet.Kind.VAD, false);
        assertEquals(Optional.empty(), r.use());
        assertEquals(Optional.of(s.sha256()), r.files().getFirst().sha256());
        assertEquals(Map.of("model", file), m.files(r));
        assertThrows(IllegalArgumentException.class, () -> m.find(r), "files beside a model, not a model");
        assertEquals(0, fake.requests());
    }

    /** Where nothing is downloaded, a model not on disk is refused as it is today, without asking the Hub. */
    @Test void withoutDownloadsAModelNotOnDiskIsRefusedUnasked() {
        fake.add(REPO, FILE, InProcessDownloadTest.chatGguf(1024), true);
        var m = models(hub(dir.resolve("hf")), true);
        assertThrows(UnknownModelException.class, () -> m.resolve(REPO + ":Q4_K_M", Capability.CHAT, false));
        assertEquals(0, fake.requests());
    }

    /**
     * The calls that don't resolve are as they were: finding a model by name, downloaded or not, hashes nothing, and
     * asks the Hub only what a download asks; a model found once, or in the cache, asks it nothing.
     */
    @Test void findingByNameHashesNothingAndAsksNothingMore() throws Exception {
        byte[] content = InProcessDownloadTest.chatGguf(4096);
        fake.add(REPO, FILE, content, true);
        var m = models(hub(dir.resolve("hf")), true);
        m.find(REPO + ":Q4_K_M", Capability.CHAT, true);
        int asked = fake.requests();
        m.find(REPO + ":Q4_K_M", Capability.CHAT, true);
        assertEquals(asked, fake.requests(), "found once: no Hub");
        Path local = Files.write(dir.resolve("local.gguf"), content);
        var cached = models(hub(dir.resolve("hf")), false, local.toString());
        cached.find(REPO + ":Q4_K_M", Capability.CHAT, true);
        cached.findDownloaded(local.toString(), Capability.CHAT);
        cached.use(local.toString());
        cached.here(LocalModels.USES);
        assertEquals(asked, fake.requests(), "in the cache: no Hub");
        assertEquals(0, m.hashes().hashed());
        assertEquals(0, cached.hashes().hashed(), "nothing hashed");

        cached.resolve(REPO + ":Q4_K_M", Capability.CHAT, false);
        assertEquals(asked, fake.requests(), "resolving what is cached asks nothing either");
        assertEquals(0, cached.hashes().hashed());
    }

    /**
     * A pinned file found in another snapshot, as the blob of the hash it is pinned with (the repo moved on, the file
     * didn't), is the file at the commit it is pinned at: as it resolves with only its blob on disk.
     */
    @Test void aPinnedFileInAnotherSnapshotIsAtItsPinnedCommit() throws Exception {
        ModelSet.Source s = ModelCatalog.byName("silero-vad").orElseThrow().parts().getFirst().primary();
        assertTrue(s.pinned());
        cached(dir.resolve("a"), s.repo(), "d".repeat(40), s.file(), new byte[]{1, 2, 3}, s.sha256());
        Resolved other = models(hub(dir.resolve("a")), false).resolveCompanion("silero-vad", ModelSet.Kind.VAD, false);
        assertEquals(Optional.of(s.revision()), other.files().getFirst().commit());
        Path b = dir.resolve("b").resolve("models--" + s.repo().replace("/", "--")).resolve("blobs");
        Files.write(Files.createDirectories(b).resolve(s.sha256()), new byte[]{1, 2, 3});
        assertEquals(models(hub(dir.resolve("b")), true).resolveCompanion("silero-vad", ModelSet.Kind.VAD, true), other);
        assertEquals(0, fake.requests());
    }

    /**
     * What an estimate of a catalogue set not downloaded is decided on, from the disk and the catalogue alone
     * ({@link LocalModels#resolvePinned}), is what its download is decided on, asking the Hub ({@link
     * LocalModels#resolveDownload}), with nothing of it on disk, a part on disk, and a part's blob in the cache unlinked:
     * a gate can't let one through and refuse the other (#1408).
     */
    @Test void anEstimateIsDecidedOnWhatItsDownloadIs() throws Exception {
        String repo = "Some-Org/Pinned-GGUF";
        String commit = FakeHub.commit(repo);
        byte[] model = "the model".getBytes(), mmproj = "the projector".getBytes();
        fake.add(repo, "m.gguf", model, true);
        fake.add(repo, "mmproj.gguf", mmproj, true);
        ModelSet set = ModelSet.of("pinned-vision", ModelSet.Kind.VISION, "pinned", "llama.cpp",
                new ModelSet.Part("gguf", List.of(new ModelSet.Source(repo, "m.gguf", commit, sha256(model)))),
                new ModelSet.Part("mmproj", List.of(new ModelSet.Source(repo, "mmproj.gguf", commit, sha256(mmproj)))));
        Path root = dir.resolve("hf");
        var m = models(hub(root), false);
        assertEquals(m.resolveDownload(set, Capability.VISION), m.resolvePinned(set, Capability.VISION).orElseThrow(),
                "nothing on disk");
        cached(root, repo, commit, "m.gguf", model, sha256(model));
        assertEquals(m.resolveDownload(set, Capability.VISION), m.resolvePinned(set, Capability.VISION).orElseThrow(),
                "a part on disk");
        Path blobs = root.resolve("models--" + repo.replace("/", "--")).resolve("blobs");
        Files.write(blobs.resolve(sha256(mmproj)), mmproj);
        assertEquals(m.resolveDownload(set, Capability.VISION), m.resolvePinned(set, Capability.VISION).orElseThrow(),
                "a part's blob unlinked");
    }

    /**
     * Where nothing is downloaded, a model found once whose file is gone since is refused, never resolved to a download:
     * finding it would download it.
     */
    @Test void withoutDownloadsAModelFoundOnceAndGoneSinceIsRefused() throws Exception {
        fake.add(REPO, FILE, InProcessDownloadTest.chatGguf(1024), true);
        var m = models(hub(dir.resolve("hf")), true);
        m.find(REPO + ":Q4_K_M", Capability.CHAT, true);
        try (Stream<Path> w = Files.walk(dir.resolve("hf"))) {
            for (Path p : w.sorted(java.util.Comparator.reverseOrder()).toList()) Files.delete(p);
        }
        int asked = fake.requests();
        assertThrows(UnknownModelException.class, () -> m.resolve(REPO + ":Q4_K_M", Capability.CHAT, false));
        assertEquals(asked, fake.requests(), "the Hub not asked");
    }

    /**
     * A reference resolved before it is downloaded has only its name to say what it is: found, its header is read, and
     * a reranker named for chat is refused as finding it by name refuses it.
     */
    @Test void aModelDownloadedWhenFoundIsRefusedByItsHeader() throws Exception {
        byte[] reranker = java.util.Arrays.copyOf(org.fornax4j.hub.GgufHeaderTest.gguf(
                "general.architecture", "qwen3", "qwen3.pooling_type", 4L), 4096);
        fake.add(REPO, FILE, reranker, true);
        var m = models(hub(dir.resolve("hf")), true);
        Resolved r = m.resolve(REPO + ":Q4_K_M", Capability.CHAT, true);
        var e = assertThrows(IllegalArgumentException.class, () -> m.find(r));
        assertTrue(e.getMessage().contains("reranker"), e.getMessage());
        assertTrue(m.found(Capability.CHAT, REPO + ":Q4_K_M").isEmpty(), "not kept as found");
    }

    /**
     * A repo whose {@code main} moved on to a commit that left the file as it was: the file is the same, cached at the
     * old commit or on the Hub at the new one, and only where it came from differs.
     */
    @Test void aFileUnchangedAcrossAMoveOfMainKeepsItsIdentity() throws Exception {
        byte[] content = InProcessDownloadTest.chatGguf(2048);
        fake.add(REPO, FILE, content, true);
        String old = "c".repeat(40);
        cached(dir.resolve("old"), REPO, old, FILE, content, sha256(content));
        Resolved cachedAtOld = models(hub(dir.resolve("old")), false, REPO + ":Q4_K_M").resolve(REPO + ":Q4_K_M", Capability.CHAT, false);
        Resolved onTheHubNow = models(hub(dir.resolve("new")), true).resolve(REPO + ":Q4_K_M", Capability.CHAT, true);
        assertEquals(Optional.of(old), cachedAtOld.files().getFirst().commit());
        assertEquals(Optional.of(FakeHub.commit(REPO)), onTheHubNow.files().getFirst().commit());
        assertEquals(cachedAtOld, onTheHubNow);
        assertEquals(cachedAtOld.identity(), onTheHubNow.identity());
    }

    /**
     * A path to a file in a snapshot at another commit than the reference's (one pinned to an older commit) is the
     * reference's file when its bytes are the same, and another file when they aren't.
     */
    @Test void aPathIntoAnotherSnapshotIsTheReferencesFileWhenItsBytesAre() throws Exception {
        byte[] content = InProcessDownloadTest.chatGguf(2048), changed = content.clone();
        changed[changed.length - 1] = 9;
        Path root = dir.resolve("hf");
        Path pinned = cached(root, REPO, "c".repeat(40), FILE, content, sha256(content));
        Path other = cached(root, REPO, "e".repeat(40), "tiny-Q8_0.gguf", changed, sha256(changed));
        cached(root, REPO, "d".repeat(40), FILE, content, sha256(content));   // main, now
        var hub = hub(root);
        Resolved ref = models(hub, false, REPO + ":Q4_K_M").resolve(REPO + ":Q4_K_M", Capability.CHAT, false);
        assertEquals(Optional.of("d".repeat(40)), ref.files().getFirst().commit());
        Resolved byPath = models(hub, false, pinned.toString()).resolve(pinned.toString(), Capability.CHAT, false);
        assertEquals(Optional.of("c".repeat(40)), byPath.files().getFirst().commit(), "where it came from");
        assertEquals(ref, byPath);
        assertNotEquals(ref, models(hub, false, other.toString()).resolve(other.toString(), Capability.CHAT, false));
    }

    /**
     * A file put in a model folder after the model was resolved, found by the download in its place, is the file
     * resolved when its bytes are, and refused when they aren't.
     */
    @Test void aFileInAModelFolderSinceIsTheFileResolvedWhenItsBytesAre() throws Exception {
        byte[] content = InProcessDownloadTest.chatGguf(4096), changed = content.clone();
        changed[changed.length - 1] = 7;
        fake.add(REPO, FILE, content, true);
        Path folders = dir.resolve("comfy");
        var hub = FornaxHub.builder().cacheRoot(dir.resolve("hf")).endpoint(fake.endpoint()).token(fake.token)
                .modelFolders(new ModelFolders(List.of(folders))).offline(false).reserveBytes(0)
                .retryDelay(Duration.ofMillis(10)).build();
        var m = models(hub, true);
        Resolved r = m.resolve(REPO + ":Q4_K_M", Capability.CHAT, true);
        Path put = Files.write(Files.createDirectories(folders.resolve(REPO)).resolve(FILE), changed);
        var e = assertThrows(UncheckedIOException.class, () -> m.find(r));
        assertEquals(HubException.Reason.CHECKSUM_MISMATCH, ((HubException) e.getCause()).reason());
        Files.write(put, content);
        assertEquals(Map.of("gguf", put), m.find(r).files());
        assertEquals(0, fake.contentRequests(), "nothing downloaded");

        // the documented limit: resolved now, the folder's file is known by its path, so the value differs from the one
        // resolved before it was there, and only sha256() is the same in both states
        Resolved now = m.resolve(REPO + ":Q4_K_M", Capability.CHAT, true);
        Resolved.File f = now.files().getFirst();
        assertEquals(Resolved.By.PATH, f.by());
        assertEquals("file:" + put.toRealPath(), f.id());
        assertNotEquals(r, now);
        assertEquals(r.files().getFirst().sha256(), f.sha256());
    }

    /**
     * A split GGUF resolved before it is downloaded is all its files, and is found with each downloaded beside the
     * first, at the commit resolved: as the same reference resolves once it is on disk.
     */
    @Test void aSplitGgufResolvedBeforeItsDownloadIsFoundWithEveryFile() throws Exception {
        byte[] first = InProcessDownloadTest.chatGguf(2048), second = new byte[]{4, 5, 6};
        fake.add(REPO, "tiny-Q4_K_M-00001-of-00002.gguf", first, true);
        fake.add(REPO, "tiny-Q4_K_M-00002-of-00002.gguf", second, true);
        var m = models(hub(dir.resolve("hf")), true);
        Resolved r = m.resolve(REPO + ":Q4_K_M", Capability.CHAT, true);
        assertFalse(r.onDisk());
        assertEquals(2, r.files().size(), r.toString());
        Path loaded = m.find(r).file("gguf");
        assertEquals(List.of(loaded, loaded.resolveSibling("tiny-Q4_K_M-00002-of-00002.gguf")), GgufWeights.files(loaded));
        assertArrayEquals(second, Files.readAllBytes(GgufWeights.files(loaded).get(1)));
        assertEquals(r, m.resolve(REPO + ":Q4_K_M", Capability.CHAT, false), "on disk now, the same model");
    }

    /**
     * Every catalogue set on disk (a vision model's projector, an image model's text encoder and VAE, a transcription
     * model's files, ONNX sets) resolves with no Hub, and is found with the files finding it by name gives it.
     */
    @Test void everyCatalogueSetOnDiskIsFoundAsResolved() throws Exception {
        Path root = dir.resolve("hf");
        int n = 0;
        for (ModelSet set : ModelCatalog.all())
            for (ModelSet.Part part : set.parts()) {
                ModelSet.Source s = part.primary();
                byte[] content = (set.id() + " " + part.role() + " " + n++).getBytes();
                String commit = s.revision().matches("[0-9a-f]{40}") ? s.revision() : FakeHub.commit(s.repo());
                Path link = root.resolve("models--" + s.repo().replace("/", "--")).resolve("snapshots").resolve(commit)
                        .resolve(s.file());
                if (!Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    cached(root, s.repo(), commit, s.file(), content, s.sha256() != null ? s.sha256() : sha256(content));
            }
        var m = models(hub(root), false);
        var kinds = java.util.EnumSet.noneOf(ModelSet.Kind.class);
        for (ModelSet set : ModelCatalog.all()) {
            Optional<Capability> use = LocalModels.USES.stream().filter(u -> {
                try { m.find(set.id(), u, false); return true; } catch (RuntimeException e) { return false; }
            }).findFirst();
            if (use.isEmpty()) continue;
            Resolved r = m.resolve(set.id(), use.get(), false);
            assertTrue(r.onDisk(), set.id());
            assertEquals(set.parts().size(), r.files().size(), set.id());
            assertEquals(m.findDownloaded(set.id(), use.get()).files(), m.find(r).files(), set.id());
            kinds.add(set.kind());
        }
        assertTrue(kinds.containsAll(List.of(ModelSet.Kind.CHAT, ModelSet.Kind.VISION, ModelSet.Kind.IMAGE,
                ModelSet.Kind.TRANSCRIPTION, ModelSet.Kind.DETECTION)), kinds.toString());
        assertEquals(0, fake.requests());
        assertEquals(0, m.hashes().hashed());
    }
}
