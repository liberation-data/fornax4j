package org.fornax4j.hub;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.HfCache;
import org.fornax4j.hub.HubException.Reason;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.hub.ModelSet.Part;
import org.fornax4j.hub.ModelStatus.State;
import org.fornax4j.hub.ModelStatus.Where;
import org.fornax4j.hub.PullProgress.Phase;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

class FornaxHubTest {
    static final String REPO = "test-org/Model-GGUF", OTHER = "other/vae-repo";

    @TempDir Path dir;
    FakeHub fake;
    Path cache;

    @BeforeEach void start() throws Exception {
        fake = new FakeHub();
        cache = dir.resolve("hub");
    }

    @AfterEach void stop() { fake.close(); }

    FornaxHub hub() { return hub(fake.token).build(); }

    FornaxHub.Builder hub(String token) {
        return FornaxHub.builder().cacheRoot(cache).endpoint(fake.endpoint()).token(token).modelFolders(ModelFolders.none())
                .offline(false).reserveBytes(0).retryDelay(Duration.ofMillis(10)).catalogue(List.of());
    }

    static ModelSet set(String id, Part... parts) { return ModelSet.of(id, Kind.IMAGE, id, "test", parts); }

    /**
     * The usual hub's fine-tune sets, and so {@code Fornax.open}'s and a server of an app's own, are the account's,
     * where the shared server's are, whatever -Dfornax.home or FORNAX_HOME (which the build sets) say (#1261); a
     * builder's {@code sets} or {@code home} still names another, {@code sets} first.
     */
    @Test void theUsualHubsSetsAreTheAccountsUnlessTheBuilderNamesOthers() {
        Path account = TestAccountHome.HOME.resolve(".local/share/fornax/sets");
        String before = System.getProperty(FornaxHome.PROPERTY);
        System.setProperty(FornaxHome.PROPERTY, dir.resolve("app").toString());
        try {
            assertEquals(account, FornaxHub.standard().setsFolder(), "FornaxHub.standard()");
            assertEquals(account, org.fornax4j.LocalRuntime.Settings.defaults().hub().setsFolder(),
                    "Fornax.open()'s");
            assertEquals(account, FornaxHub.builder().cacheRoot(cache).build().setsFolder(), "a server's own, built");
            assertEquals(dir.resolve("mine"), FornaxHub.builder().sets(dir.resolve("mine")).build().setsFolder());
            assertEquals(dir.resolve("own/sets"), FornaxHub.builder().home(dir.resolve("own")).build().setsFolder());
            assertEquals(dir.resolve("mine"), FornaxHub.builder().home(dir.resolve("own")).sets(dir.resolve("mine"))
                    .build().setsFolder(), "sets wins over home");
        } finally {
            if (before == null) System.clearProperty(FornaxHome.PROPERTY); else System.setProperty(FornaxHome.PROPERTY, before);
        }
    }

    /**
     * The shared server's view of a hub (#1261): another cache, the token from the model cache's token file alone
     * (never the one the hub was given, nor HF_TOKEN), the account's sets and the config's model folders (never the
     * hub's); its other settings kept, and the Hub and offline setting the hub's builder was given.
     */
    @Test void forSharedTakesTheCacheTokenFileSetsAndFolders() throws Exception {
        var folders = new ModelFolders(List.of(dir.resolve("folder")));
        var configured = new ModelFolders(List.of(dir.resolve("comfy/models")));
        var hub = FornaxHub.builder().cacheRoot(dir.resolve("a")).modelFolders(folders).offline(true)
                .endpoint(java.net.URI.create("http://127.0.0.1:9")).token("the-apps-token", "the app").build();
        Path models = java.nio.file.Files.createDirectories(dir.resolve("models"));
        var shared = hub.forShared(models.resolve("hub"), models.resolve("token"), dir.resolve("account/sets"),
                configured);
        assertEquals(models.resolve("hub"), shared.cacheRoot());
        assertEquals(dir.resolve("a"), hub.cacheRoot(), "the first is as it was");
        assertEquals(folders.dirs(), hub.modelFolders().dirs(), "the first is as it was");
        assertEquals(configured.dirs(), shared.modelFolders().dirs(), "the config's folders, not the hub's");
        assertEquals(dir.resolve("account/sets"), shared.setsFolder());
        assertTrue(shared.offline(), "an offline setting the builder was given is kept");
        assertTrue(shared.toString().endsWith(", http://127.0.0.1:9]"), "so is an endpoint: " + shared);
        assertTrue(hub.sendsToken());
        assertFalse(shared.sendsToken(), "no token file: no token, not the app's");
        java.nio.file.Files.writeString(models.resolve("token"), "hf_shared\n");
        assertTrue(hub.forShared(models.resolve("hub"), models.resolve("token"), dir.resolve("account/sets"),
                configured).sendsToken());
        assertTrue(HubToken.file(models.resolve("token")).get().from().contains(models.resolve("token").toString()));
        assertEquals("hf_shared", HubToken.file(models.resolve("token")).get().token().reveal());
    }

    /** With neither given, the shared hub asks the default Hub, online: never HF_ENDPOINT or HF_HUB_OFFLINE. */
    @Test void forSharedIsOnTheDefaultHubOnlineUnlessGivenOthers() {
        var shared = FornaxHub.builder().cacheRoot(dir.resolve("a")).build()
                .forShared(dir.resolve("hub"), dir.resolve("token"), dir.resolve("sets"), ModelFolders.none());
        assertFalse(shared.offline());
        assertTrue(shared.toString().endsWith(", " + FornaxHub.DEFAULT_ENDPOINT + "]"), shared.toString());
        assertEquals(List.of(), shared.modelFolders().dirs());
    }

    /**
     * For the shared server (#1274): the Hub and offline setting it is handed (shared-server.properties', or the
     * default) where the hub's builder was given neither; each one the builder was given wins, apart.
     */
    @Test void forSharedUnlessGivenTakesTheHubAndOfflineItIsHandedUnlessGivenThem() {
        var mirror = java.net.URI.create("https://mirror.example");
        var none = FornaxHub.builder().cacheRoot(dir.resolve("a")).build()
                .forSharedUnlessGiven(locations(mirror, true), dir.resolve("sets"));
        assertEquals(mirror, none.endpoint(), "not given: the one handed");
        assertTrue(none.offline(), "not given: the one handed");
        assertTrue(none.toString().endsWith(", https://mirror.example]"), none.toString());

        var given = FornaxHub.builder().endpoint(java.net.URI.create("http://127.0.0.1:9/")).offline(false).build()
                .forSharedUnlessGiven(locations(mirror, true), dir.resolve("sets"));
        assertEquals(java.net.URI.create("http://127.0.0.1:9"), given.endpoint(), "given: the builder's");
        assertFalse(given.offline(), "given false: the builder's, over the true handed");

        var offlineOnly = FornaxHub.builder().offline(true).build().forSharedUnlessGiven(locations(URI_DEFAULT, false),
                dir.resolve("sets"));
        assertTrue(offlineOnly.offline(), "given true: the builder's, over the false handed");
        assertEquals(URI_DEFAULT, offlineOnly.endpoint(), "the endpoint not given: the one handed");

        var unusable = FornaxHub.builder().endpoint(java.net.URI.create("someone:pw@hub.example")).build();
        var e = assertThrows(IllegalArgumentException.class, unusable::endpoint);
        assertFalse(e.getMessage().contains("pw"), e.getMessage());
    }

    private static final java.net.URI URI_DEFAULT = java.net.URI.create(FornaxHub.DEFAULT_ENDPOINT);

    /** The shared server's locations as {@link #CONFIG} sets them: the Hub at {@code endpoint}, offline or not. */
    private org.fornax4j.api.SharedLocations locations(java.net.URI endpoint, boolean offline) {
        String from = CONFIG.toString();
        return new org.fornax4j.api.SharedLocations(dir.resolve("data"), from, dir.resolve("models"), from, List.of(),
                from, null, List.of(), from, null, null, endpoint, from, offline, from, java.util.Map.of(), from,
                null, CONFIG);
    }

    private static final Path CONFIG = Path.of("/etc/fornax4j/shared-server.properties");

    /**
     * Its index asks the Hub with the token its pulls send: for the shared cache, the token file's alone, so that
     * {@code fornax pull} reads a gated repo's files with the token it downloads them with (#1261).
     */
    @Test void itsIndexSendsTheTokenItsPullsDo() throws Exception {
        fake.add(REPO, "model-Q8_0.gguf", 1_000, true);
        fake.gate(REPO);
        Path file = java.nio.file.Files.writeString(dir.resolve("token"), fake.token + "\n");
        var hub = hub("hf_not_this_one").tokenFile(file).build();
        assertEquals(REPO, hub.index().info(REPO, "main").repo());
    }

    @Test void pullsIntoTheHuggingFaceCacheLayout() throws Exception {
        var model = fake.add(REPO, "model-Q8_0.gguf", 300_000, true);
        var readme = fake.add(OTHER, "sub/config.json", 1_234, false);   // a git file: its etag is the git blob sha1
        var set = set("two", Part.of("model", REPO, "model-Q8_0.gguf"), Part.of("config", OTHER, "sub/config.json"));

        Map<String, Path> files = hub().pull(set, PullListener.NONE);

        String commit = FakeHub.commit(REPO);
        Path repoDir = cache.resolve("models--test-org--Model-GGUF");
        Path snap = repoDir.resolve("snapshots").resolve(commit).resolve("model-Q8_0.gguf");
        assertEquals(snap, files.get("model"));
        assertTrue(Files.isSymbolicLink(snap));
        assertEquals(Path.of("../../blobs/" + model.etag()), Files.readSymbolicLink(snap));
        assertArrayEquals(model.content(), Files.readAllBytes(snap));
        assertEquals(commit, Files.readString(repoDir.resolve("refs/main")));
        Path cfg = cache.resolve("models--other--vae-repo/snapshots").resolve(FakeHub.commit(OTHER)).resolve("sub/config.json");
        assertEquals(Path.of("../../../blobs/" + readme.etag()), Files.readSymbolicLink(cfg));
        assertArrayEquals(readme.content(), Files.readAllBytes(files.get("config")));
        assertFalse(Files.exists(repoDir.resolve("blobs").resolve(model.etag() + ".incomplete")));
        assertEquals(List.of(), fake.cdnAuth, "the token stays with the Hub");

        // The same files, found again: no request at all.
        int heads = fake.heads.get();
        List<Phase> phases = new ArrayList<>();
        assertEquals(files, hub().pull(set, p -> phases.add(p.phase())));
        assertEquals(heads, fake.heads.get());
        assertEquals(List.of(Phase.PRESENT, Phase.PRESENT), phases);
        assertEquals(State.PRESENT, hub().status(set).state());
        assertEquals(Where.HF_CACHE, hub().status(set).parts().get(0).where());
    }

    @Test void aGitFileTheHubServesItselfIsSizedByContentLengthAndNamedByItsETag() throws Exception {
        var f = fake.add(REPO, "config.json", 3_000, false);
        fake.gitFilesDirect = true;
        var set = set("one", Part.of("c", REPO, "config.json"));

        assertEquals(3_000, hub().plan(set).items().get(0).size());
        Path p = hub().pull(set, PullListener.NONE).get("c");

        assertArrayEquals(f.content(), Files.readAllBytes(p));
        assertEquals(Path.of("../../blobs/" + f.etag()), Files.readSymbolicLink(p));
        assertEquals(1, fake.gets(f));
        assertEquals(State.PRESENT, hub().status(set).state());
    }

    @Test void anEmptyFileIsPulledToo() throws Exception {
        var f = fake.add(REPO, "added_tokens.json", 0, false);
        var set = set("empty", Part.of("t", REPO, "added_tokens.json"));

        Path p = hub().pull(set, PullListener.NONE).get("t");

        assertEquals(0, Files.size(p));
        assertEquals(Path.of("../../blobs/" + f.etag()), Files.readSymbolicLink(p));
        assertEquals(State.PRESENT, hub().status(set).state());
    }

    @Test void reportsProgressForABar() throws Exception {
        var a = fake.add(REPO, "a.gguf", 2_000_000, true);
        var b = fake.add(REPO, "b.gguf", 1_000_000, true);
        var set = set("bar", Part.of("a", REPO, "a.gguf"), Part.of("b", REPO, "b.gguf"));
        List<PullProgress> events = Collections.synchronizedList(new ArrayList<>());

        hub().pull(set, events::add);

        assertEquals(Phase.CHECKING, events.get(0).phase());
        PullProgress last = events.get(events.size() - 1);
        assertEquals(Phase.DONE, last.phase());
        assertEquals("b", last.part().role());
        assertEquals(1, last.index());
        assertEquals(2, last.count());
        long total = a.content().length + b.content().length;
        assertEquals(total, last.setBytesTotal());
        assertEquals(total, last.setBytesDone());
        assertEquals(1.0, last.fraction());
        assertTrue(last.bytesPerSecond() > 0);
        assertEquals(Duration.ZERO, last.eta().orElseThrow());
        assertTrue(events.stream().anyMatch(e -> e.phase() == Phase.DOWNLOADING));
        long prev = -1;
        for (PullProgress e : events) {
            assertTrue(e.setBytesDone() >= prev, "the bar never goes back");
            prev = e.setBytesDone();
        }
    }

    @Test void resumesADroppedTransferWithARangeRequest() throws Exception {
        var f = fake.add(REPO, "big.gguf", 500_000, true);
        fake.dropNextAfter.set(200_000);

        Map<String, Path> files = hub().pull(set("one", Part.of("model", REPO, "big.gguf")), PullListener.NONE);

        assertArrayEquals(f.content(), Files.readAllBytes(files.get("model")));
        assertEquals(1, fake.ranges.size(), fake.ranges.toString());
        long from = Long.parseLong(fake.ranges.get(0).replaceAll(".* bytes=(\\d+)-", "$1"));
        assertTrue(from > 0 && from <= 200_000, "resumed from the bytes that arrived: " + from);
        assertEquals(2, fake.gets(f));
        assertEquals(200_000 + 500_000 - from, fake.bytesServed.get(), "only the missing bytes were sent again");
    }

    @Test void aChunkedTransferThatEndsShortIsResumedNotDeleted() throws Exception {
        var f = fake.add(REPO, "big.gguf", 300_000, true);
        fake.chunked = true;   // no Content-Length, so the short body ends cleanly rather than with an error
        fake.dropNextAfter.set(100_000);

        Map<String, Path> files = hub().pull(set("one", Part.of("model", REPO, "big.gguf")), PullListener.NONE);

        assertArrayEquals(f.content(), Files.readAllBytes(files.get("model")));
        assertEquals(List.of(f.etag() + " bytes=100000-"), fake.ranges);
    }

    @Test void aConnectionThatDropsOftenButMakesProgressEachTimeKeepsGoing() throws Exception {
        var f = fake.add(REPO, "big.gguf", 300_000, true);
        fake.chunked = true;
        fake.dropEveryAfter = 10_000;   // thirty short responses, far more than five

        Map<String, Path> files = hub().pull(set("one", Part.of("model", REPO, "big.gguf")), PullListener.NONE);

        assertArrayEquals(f.content(), Files.readAllBytes(files.get("model")));
        assertEquals(30, fake.gets(f));
    }

    @Test void aTransferThatStopsGettingAnywhereGivesUpAfterFiveTriesAndKeepsThePartialFile() throws Exception {
        var f = fake.add(REPO, "big.gguf", 300_000, true);
        var set = set("one", Part.of("model", REPO, "big.gguf"));
        fake.chunked = true;
        fake.dropEveryAfter = 10_000;
        fake.stallAt = 50_000;   // five tries that add bytes, then five that add none

        IOException e = assertThrows(IOException.class, () -> hub().pull(set, PullListener.NONE));

        assertFalse(e instanceof HubException, "a connection that keeps failing is not the Hub's answer: " + e);
        assertEquals(10, fake.gets(f), "five tries with progress, then five without, then it gives up");
        Path part = new CacheLayout(cache).incomplete(REPO, f.etag());
        assertEquals(50_000, Files.size(part), "each attempt's bytes are kept");

        fake.dropEveryAfter = 0;
        fake.stallAt = 0;
        Map<String, Path> files = hub().pull(set, PullListener.NONE);
        assertArrayEquals(f.content(), Files.readAllBytes(files.get("model")));
        assertTrue(fake.ranges.contains(f.etag() + " bytes=50000-"), "the next pull resumes: " + fake.ranges);
    }

    @Test void aPathWithSpacesUnicodeAndReservedCharactersIsEncoded() throws Exception {
        var a = fake.add(REPO, "dir one/naïve #1+2%.gguf", 1, true);
        var b = fake.add(REPO, "sub/x y?.json", 1, false);
        var set = set("odd", Part.of("a", REPO, a.path()), Part.of("b", REPO, b.path()));

        Map<String, Path> files = hub().pull(set, PullListener.NONE);

        assertArrayEquals(a.content(), Files.readAllBytes(files.get("a")));
        assertArrayEquals(b.content(), Files.readAllBytes(files.get("b")));
        assertEquals(State.PRESENT, hub().status(set).state());
    }

    @Test void aCancelledPullLeavesAPartialFileThatTheNextPullResumes() throws Exception {
        var f = fake.add(REPO, "big.gguf", 1_000_000, true);
        var set = set("one", Part.of("model", REPO, "big.gguf"));
        fake.pauseMillis = 20;
        CountDownLatch someBytes = new CountDownLatch(1);

        PullTask task = hub().pullAsync(set, p -> { if (p.bytesDone() > 100_000) someBytes.countDown(); });
        assertTrue(someBytes.await(30, TimeUnit.SECONDS));
        task.cancel();
        assertThrows(CancellationException.class, () -> task.result().get(30, TimeUnit.SECONDS));

        var status = hub().status(set);
        assertEquals(State.PARTIAL, status.state());
        var part = status.parts().get(0);
        assertEquals(State.PARTIAL, part.state());
        assertEquals(1_000_000, part.size(), "the expected size is known from the pull that started it");
        long partial = part.bytesOnDisk();
        assertTrue(partial > 100_000 && partial < 1_000_000, "partial: " + partial);
        assertEquals(partial, hub().plan(set).items().get(0).bytesOnDisk());
        assertEquals(1_000_000 - partial, hub().plan(set).bytesToDownload());

        fake.pauseMillis = 0;
        Map<String, Path> files = hub().pull(set, PullListener.NONE);
        assertArrayEquals(f.content(), Files.readAllBytes(files.get("model")));
        assertEquals(List.of(f.etag() + " bytes=" + partial + "-"), fake.ranges);
        assertEquals(State.PRESENT, hub().status(set).state());
    }

    @Test void interruptingABlockingPullCancelsIt() throws Exception {
        fake.add(REPO, "big.gguf", 1_000_000, true);
        fake.pauseMillis = 20;
        var set = set("one", Part.of("model", REPO, "big.gguf"));
        List<Throwable> thrown = new ArrayList<>();
        CountDownLatch someBytes = new CountDownLatch(1);
        Thread t = Thread.ofPlatform().start(() -> {
            try { hub().pull(set, p -> { if (p.bytesDone() > 0) someBytes.countDown(); }); }
            catch (Throwable e) { thrown.add(e); }
        });
        assertTrue(someBytes.await(30, TimeUnit.SECONDS));
        t.interrupt();
        t.join(30_000);
        assertFalse(t.isAlive());
        assertInstanceOf(CancellationException.class, thrown.get(0));
        assertEquals(State.PARTIAL, hub().status(set).state());
    }

    @Test void aWrongChecksumDeletesTheDownload() throws Exception {
        var f = fake.add(REPO, "model.gguf", 100_000, true);
        fake.corrupt(f);
        var set = set("one", Part.of("model", REPO, "model.gguf"));

        var e = assertThrows(HubException.class, () -> hub().pull(set, PullListener.NONE));

        assertEquals(Reason.CHECKSUM_MISMATCH, e.reason());
        assertTrue(e.getMessage().contains(f.etag()), e.getMessage());
        Path blobs = cache.resolve("models--test-org--Model-GGUF/blobs");
        assertFalse(Files.exists(blobs.resolve(f.etag())));
        assertFalse(Files.exists(blobs.resolve(f.etag() + ".incomplete")));
        assertEquals(State.MISSING, hub().status(set).state());
    }

    @Test void aWrongGitBlobHashIsCaughtToo() throws Exception {
        var f = fake.add(REPO, "config.json", 5_000, false);
        fake.corrupt(f);
        var e = assertThrows(HubException.class, () -> hub().pull(set("one", Part.of("c", REPO, "config.json")), PullListener.NONE));
        assertEquals(Reason.CHECKSUM_MISMATCH, e.reason());
        assertTrue(e.getMessage().contains("git blob sha1"), e.getMessage());
    }

    /**
     * A hub that reads one token file alone (the shared server's and {@code fornax}'s, #1261), with none in it, says to
     * put one in that file, not to set HF_TOKEN, which it never reads: its pulls and its index alike.
     */
    @Test void aHubOnATokenFileSaysToPutATokenInIt() throws Exception {
        fake.add("gated/LTX", "vae.safetensors", 10_000, true);
        fake.gate("gated/LTX");
        Path file = dir.resolve("hf/token");
        var set = set("ltx", Part.of("vae", "gated/LTX", "vae.safetensors"));
        var hub = hub(null).tokenFile(file).build();

        var e = assertThrows(HubException.class, () -> hub.pull(set, PullListener.NONE));
        assertEquals(Reason.ACCESS_DENIED, e.reason());
        assertTrue(e.getMessage().contains("then put a token in " + file + " (or run HF_HOME=" + file.getParent()
                + " hf auth login), with a token from "), e.getMessage());
        assertFalse(e.getMessage().contains("HF_TOKEN"), e.getMessage());

        var index = assertThrows(HubException.class, () -> hub.index().info("gated/LTX", "main"));
        assertTrue(index.getMessage().contains("put a token in " + file), index.getMessage());
        assertFalse(index.getMessage().contains("HF_TOKEN"), index.getMessage());
    }

    @Test void aGatedRepoWithoutATokenSaysToAcceptItsTerms() throws Exception {
        fake.add("gated/LTX", "vae.safetensors", 10_000, true);
        fake.gate("gated/LTX");
        var set = set("ltx", Part.of("vae", "gated/LTX", "vae.safetensors"));

        var e = assertThrows(HubException.class, () -> hub(null).build().pull(set, PullListener.NONE));
        assertEquals(Reason.ACCESS_DENIED, e.reason());
        assertEquals("gated/LTX", e.repo());
        assertTrue(e.getMessage().contains("Accept its terms on " + fake.endpoint() + "/gated/LTX"), e.getMessage());
        assertTrue(e.getMessage().contains("HF_TOKEN"), e.getMessage());

        var wrong = assertThrows(HubException.class, () -> hub("hf_wrong").build().pull(set, PullListener.NONE));
        assertEquals(Reason.ACCESS_DENIED, wrong.reason());
        assertTrue(wrong.getMessage().contains("A token was sent"), wrong.getMessage());

        assertTrue(Files.exists(hub().pull(set, PullListener.NONE).get("vae")));
        assertEquals(List.of(), fake.cdnAuth, "the token stays with the Hub");
    }

    @Test void aHubSaysWhetherItSendsAToken() {
        assertTrue(hub("hf_given").build().sendsToken());
        assertFalse(hub(null).build().sendsToken(), "a hub given no token sends none, HF_TOKEN or not");
        assertFalse(hub(" ").build().sendsToken(), "nor one given a blank one");
    }

    /**
     * A Hub address without a host, user and password and all, doesn't stop the hub being built: what is in the cache
     * is served, and each use of the Hub refuses the address without repeating it.
     */
    @Test void anUnusableEndpointServesTheCacheAndIsRefusedWhenTheHubIsNeeded() throws Exception {
        fake.add(REPO, "model-Q8_0.gguf", 1_000, true);
        var set = set("one", Part.of("model", REPO, "model-Q8_0.gguf"));
        Map<String, Path> files = hub().pull(set, PullListener.NONE);
        int heads = fake.heads.get();
        String password = "pa55-in-the-endpoint";
        var bad = hub(null).endpoint(java.net.URI.create("someone:" + password + "@hub.example")).build();
        assertFalse(bad.toString().contains(password), bad.toString());
        assertEquals(files, bad.pull(set, PullListener.NONE));
        assertEquals(files.get("model"), bad.fetch(REPO + ":Q8_0", PullListener.NONE).get("gguf"));
        assertEquals(State.PRESENT, bad.status(set).state());
        var missing = set("two", Part.of("model", OTHER, "vae.gguf"));
        for (org.junit.jupiter.api.function.Executable use : List.<org.junit.jupiter.api.function.Executable>of(
                () -> bad.plan(missing), () -> bad.pull(missing, PullListener.NONE), () -> bad.fetch(OTHER + ":Q4_K_M", PullListener.NONE),
                () -> bad.pullAsync(missing, PullListener.NONE).result().join())) {
            Throwable e = assertThrows(RuntimeException.class, use);
            if (e instanceof java.util.concurrent.CompletionException c) e = c.getCause();
            assertInstanceOf(IllegalArgumentException.class, e);
            assertEquals("a Hub's URL has a host, as https://huggingface.co has", e.getMessage());
        }
        assertEquals(heads, fake.heads.get());
    }

    @Test void aMissingFileOrRepoIsNotFound() {
        fake.add(REPO, "model.gguf", 10, true);
        var file = assertThrows(HubException.class, () -> hub().pull(set("x", Part.of("m", REPO, "nope.gguf")), PullListener.NONE));
        assertEquals(Reason.NOT_FOUND, file.reason());
        var repo = assertThrows(HubException.class, () -> hub().pull(set("x", Part.of("m", "no/such-repo", "m.gguf")), PullListener.NONE));
        assertEquals(Reason.NOT_FOUND, repo.reason());
        assertTrue(repo.getMessage().startsWith("no/such-repo: no such repo"), repo.getMessage());
    }

    @Test void followsARenamedRepoButKeepsTheNameAskedFor() throws Exception {
        var f = fake.add("Comfy-Org/Flux-2-Dev", "split_files/vae/flux2-vae.safetensors", 20_000, true);
        fake.rename("Comfy-Org/flux2-dev", "Comfy-Org/Flux-2-Dev");
        Path p = hub().pull(set("vae", Part.of("vae", "Comfy-Org/flux2-dev", "split_files/vae/flux2-vae.safetensors")), PullListener.NONE).get("vae");
        assertTrue(p.startsWith(cache.resolve("models--Comfy-Org--flux2-dev")), p.toString());
        assertArrayEquals(f.content(), Files.readAllBytes(p));
    }

    @Test void checksFreeDiskSpaceBeforeDownloading() {
        var f = fake.add(REPO, "model.gguf", 10_000, true);
        var e = assertThrows(HubException.class, () -> hub(fake.token).reserveBytes(Long.MAX_VALUE / 2).build()
                .pull(set("one", Part.of("m", REPO, "model.gguf")), PullListener.NONE));
        assertEquals(Reason.DISK_SPACE, e.reason());
        assertTrue(e.getMessage().contains("needs 10 KB"), e.getMessage());
        assertEquals(0, fake.gets(f));
    }

    @Test void offlineFailsAtOnceForAMissingPart() {
        fake.add(REPO, "model.gguf", 10, true);
        var e = assertThrows(HubException.class, () -> hub(null).offline(true).build()
                .pull(set("one", Part.of("m", REPO, "model.gguf")), PullListener.NONE));
        assertEquals(Reason.OFFLINE, e.reason());
        assertEquals(0, fake.heads.get());
    }

    /**
     * A Hub a hub can't reach is named where it acts, its listing's and its pull's alike, with how that hub is made
     * offline, decided as it was built (#1274): HF_HUB_OFFLINE for one that reads the environment, the config's file for
     * the shared server's, offline(true) for one its app built offline(...).
     */
    @Test void aHubItCantReachIsNamedWithHowThatHubGoesOffline() throws Exception {
        int port;
        try (var socket = new java.net.ServerSocket(0)) { port = socket.getLocalPort(); }   // closed again: nothing listens
        var closed = java.net.URI.create("http://127.0.0.1:" + port);
        var s = set("one", Part.of("m", REPO, "model.gguf"));
        var cases = new java.util.LinkedHashMap<FornaxHub, String>();
        cases.put(FornaxHub.builder().catalogue(List.of()).build().forSharedUnlessGiven(locations(closed, false),
                dir.resolve("sets")), "with offline = true in " + CONFIG);
        cases.put(FornaxHub.builder().cacheRoot(cache).endpoint(closed).offline(false).catalogue(List.of()).build(),
                "with the app's hub built offline(true)");
        if (System.getenv("HF_HUB_OFFLINE") == null)
            cases.put(FornaxHub.builder().cacheRoot(cache).endpoint(closed).catalogue(List.of()).build(),
                    "with HF_HUB_OFFLINE=1");
        cases.forEach((h, how) -> {
            for (Executable e : List.<Executable>of(() -> h.pull(s, PullListener.NONE), () -> h.index().info(REPO, "main"))) {
                var x = assertThrows(HubException.class, e);
                assertEquals(Reason.UNREACHABLE, x.reason(), x.getMessage());
                assertTrue(x.getMessage().startsWith("couldn't reach " + closed + " (") && x.getMessage().endsWith(
                        "). Check the network connection; " + how + ", Fornax4j uses only what is already downloaded."),
                        x.getMessage());
            }
        });
    }

    /**
     * An offline refusal names what made the hub offline (#1274): the app's offline(true), or what the hub was handed
     * with it, such as shared-server.properties' offline; never HF_HUB_OFFLINE, which didn't.
     */
    @Test void anOfflineRefusalNamesWhatMadeItOffline() {
        fake.add(REPO, "model.gguf", 10, true);
        var s = set("one", Part.of("m", REPO, "model.gguf"));
        var app = hub(null).offline(true).build();
        String why = "offline = true in " + CONFIG;
        var shared = FornaxHub.builder().catalogue(List.of()).build().forSharedUnlessGiven(locations(URI_DEFAULT, true),
                dir.resolve("sets"));
        var given = hub(null).offline(true, why).build();
        for (var c : List.of(Map.entry(app, "the app's hub is offline (offline(true))"), Map.entry(shared, why),
                Map.entry(given, why))) {
            FornaxHub h = c.getKey();
            for (Executable e : List.<Executable>of(() -> h.pull(s, PullListener.NONE), () -> h.index().info(REPO, "main"),
                    () -> h.index().derived(REPO, null, 5))) {
                String m = assertThrows(HubException.class, e).getMessage();
                assertTrue(m.contains(c.getValue()), m);
                assertFalse(m.contains("HF_HUB_OFFLINE"), m);
            }
        }
        assertEquals(0, fake.heads.get());
    }

    @Test void twoPullsOfTheSameFileAtOnceDownloadItOnce() throws Exception {
        var f = fake.add(REPO, "big.gguf", 400_000, true);
        fake.pauseMillis = 10;
        var set = set("one", Part.of("model", REPO, "big.gguf"));
        List<Phase> second = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch firstStarted = new CountDownLatch(1);

        PullTask a = hub().pullAsync(set, p -> { if (p.phase() == Phase.DOWNLOADING) firstStarted.countDown(); });
        assertTrue(firstStarted.await(30, TimeUnit.SECONDS));
        PullTask b = hub().pullAsync(set, p -> second.add(p.phase()));   // another FornaxHub: only the lock file joins them

        Path pa = a.result().get(60, TimeUnit.SECONDS).get("model"), pb = b.result().get(60, TimeUnit.SECONDS).get("model");
        assertEquals(pa, pb);
        assertArrayEquals(f.content(), Files.readAllBytes(pa));
        assertEquals(1, fake.gets(f));
        assertTrue(second.contains(Phase.WAITING), second.toString());
        assertFalse(second.contains(Phase.DOWNLOADING), second.toString());
    }

    /**
     * A pull interrupted while another of the same file waits on its lock (a video job's set, its job deleted, while a
     * download of the set was asked for too: #605) stops alone: the waiting one takes the lock over, resumes from the
     * partial file, and ends with the whole file.
     */
    @Test void interruptingAPullThatAnotherWaitsOnLetsTheOtherTakeItOver() throws Exception {
        var f = fake.add(REPO, "big.gguf", 1_000_000, true);
        fake.pauseMillis = 20;
        var set = set("one", Part.of("model", REPO, "big.gguf"));
        List<Throwable> thrown = new ArrayList<>();
        CountDownLatch someBytes = new CountDownLatch(1), waiting = new CountDownLatch(1);
        Thread t = Thread.ofPlatform().start(() -> {
            try { hub().pull(set, p -> { if (p.bytesDone() > 0) someBytes.countDown(); }); }
            catch (Throwable e) { thrown.add(e); }
        });
        assertTrue(someBytes.await(30, TimeUnit.SECONDS));
        PullTask other = hub().pullAsync(set, p -> { if (p.phase() == Phase.WAITING) waiting.countDown(); });
        assertTrue(waiting.await(30, TimeUnit.SECONDS), "the other pull waits on the first's lock");
        t.interrupt();
        t.join(30_000);
        assertFalse(t.isAlive());
        assertInstanceOf(CancellationException.class, thrown.get(0));

        fake.pauseMillis = 0;
        assertArrayEquals(f.content(), Files.readAllBytes(other.result().get(60, TimeUnit.SECONDS).get("model")));
        assertEquals(2, fake.gets(f), "the other pull resumed what the first left");
        assertTrue(fake.ranges.stream().anyMatch(r -> r.startsWith(f.etag() + " bytes=") && !r.endsWith("bytes=0-")), fake.ranges.toString());
        assertEquals(State.PRESENT, hub().status(set).state());
    }

    @Test void whereLinksFailAPullThatWaitedUsesTheOthersCopyAndDoesNotCopyAgain() throws Exception {
        var f = fake.add(REPO, "big.gguf", 400_000, true);
        fake.pauseMillis = 10;
        var set = set("one", Part.of("model", REPO, "big.gguf"));
        List<Phase> second = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch firstStarted = new CountDownLatch(1);

        FornaxHub ha = hub(), hb = hub();
        ha.cacheLayout().copyInsteadOfLinking();
        hb.cacheLayout().copyInsteadOfLinking();
        PullTask a = ha.pullAsync(set, p -> { if (p.phase() == Phase.DOWNLOADING) firstStarted.countDown(); });
        assertTrue(firstStarted.await(30, TimeUnit.SECONDS));
        PullTask b = hb.pullAsync(set, p -> second.add(p.phase()));

        Path pa = a.result().get(60, TimeUnit.SECONDS).get("model"), pb = b.result().get(60, TimeUnit.SECONDS).get("model");
        assertEquals(pa, pb);
        assertArrayEquals(f.content(), Files.readAllBytes(pb));
        assertTrue(second.contains(Phase.WAITING), second.toString());
        assertFalse(second.contains(Phase.COPYING), "the first pull's copy is whole: " + second);
    }

    @Test void aPullInAnotherProcessIsWaitedFor() throws Exception {
        var f = fake.add(REPO, "big.gguf", 400_000, true);
        fake.pauseMillis = 25;   // 25 chunks: about 0.6 s of transfer, after the other JVM's start
        List<String> cmd = List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), PullMain.class.getName(),
                cache.toString(), fake.endpoint().toString(), REPO, "big.gguf");
        Process other = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (fake.gets(f) == 0 && System.nanoTime() < deadline) Thread.sleep(20);
            assertEquals(1, fake.gets(f), "the other process started downloading");

            List<Phase> phases = Collections.synchronizedList(new ArrayList<>());
            Path p = hub().pull(set("one", Part.of("model", REPO, "big.gguf")), p2 -> phases.add(p2.phase())).get("model");

            assertTrue(other.waitFor(60, TimeUnit.SECONDS));
            String out = new String(other.getInputStream().readAllBytes());
            assertEquals(0, other.exitValue(), out);
            assertTrue(out.contains("pulled " + p), out);
            assertArrayEquals(f.content(), Files.readAllBytes(p));
            assertEquals(1, fake.gets(f), "downloaded once, by the other process");
            assertTrue(phases.contains(Phase.WAITING), phases.toString());
        } finally {
            other.destroyForcibly();
        }
    }

    @Test void findsPartsInAModelFolderAndDoesNotDownloadThem() throws Exception {
        fake.add(REPO, "flux.safetensors", 1_000, true);
        fake.add("Comfy-Org/flux2-dev", "split_files/vae/flux2-vae.safetensors", 1_000, true);
        Path comfy = dir.resolve("ComfyUI");
        Files.createDirectories(comfy.resolve("models/vae"));
        Files.write(comfy.resolve("models/vae/flux2-vae.safetensors"), new byte[7]);
        var set = set("flux", Part.of("diffusion_model", REPO, "flux.safetensors"),
                Part.of("vae", "Comfy-Org/flux2-dev", "split_files/vae/flux2-vae.safetensors"));
        FornaxHub hub = hub(fake.token).modelFolders(new ModelFolders(List.of(comfy))).build();

        var before = hub.status(set);
        assertEquals(State.PARTIAL, before.state());
        assertEquals(Where.MODEL_FOLDER, before.parts().get(1).where());
        assertEquals(7, before.parts().get(1).size());
        assertEquals(State.MISSING, before.parts().get(0).state());

        Map<String, Path> files = hub.pull(set, PullListener.NONE);
        assertEquals(comfy.resolve("models/vae/flux2-vae.safetensors"), files.get("vae"));
        assertEquals(1, fake.heads.get(), "only the missing part was asked about");
        assertEquals(files, hub.require(set));
    }

    @Test void aMissingNamelessProjectorsMessageSaysWhereToPutIt() throws Exception {
        Path folder = Files.createDirectories(dir.resolve("folder"));
        Files.write(folder.resolve("mmproj-F16.gguf"), new byte[7]);
        var set = set("vlm", Part.of("mmproj", REPO, "mmproj-F16.gguf"));
        FornaxHub hub = hub(fake.token).modelFolders(new ModelFolders(List.of(folder))).offline(true).build();
        for (Executable e : List.<Executable>of(() -> hub.require(set), () -> hub.pull(set, PullListener.NONE))) {
            String m = assertThrows(Exception.class, e).getMessage();
            assertTrue(m.contains(REPO + "/mmproj-F16.gguf"), m);
        }
        String named = assertThrows(Exception.class, () -> hub.require(set("v", Part.of("vae", REPO, "v.safetensors")))).getMessage();
        assertFalse(named.contains(REPO + "/"), named);
        FornaxHub noFolders = hub(fake.token).offline(true).build();
        String m = assertThrows(Exception.class, () -> noFolders.require(set)).getMessage();
        assertFalse(m.contains("model folder"), m);
    }

    @Test void theCacheComesBeforeAModelFolder() throws Exception {
        fake.add(OTHER, "split_files/vae/v.safetensors", 1_000, true);
        var set = set("v", Part.of("vae", OTHER, "split_files/vae/v.safetensors"));
        Path inCache = hub().pull(set, PullListener.NONE).get("vae");
        Path comfy = dir.resolve("ComfyUI");
        Files.createDirectories(comfy.resolve("vae"));
        Files.write(comfy.resolve("vae/v.safetensors"), new byte[7]);
        FornaxHub hub = hub(fake.token).modelFolders(new ModelFolders(List.of(comfy))).build();

        assertEquals(inCache, hub.find(set.parts().get(0)).orElseThrow());
        assertEquals(Where.HF_CACHE, hub.status(set).parts().get(0).where());
        assertEquals(1_000, hub.status(set).parts().get(0).size());
    }

    @Test void aResumedPullsNumbersCountThePartialFileAndNotThePresentPart() throws Exception {
        var a = fake.add(REPO, "a.gguf", 300_000, true);
        var b = fake.add(REPO, "b.gguf", 1_000_000, true);
        hub().pull(set("a", Part.of("a", REPO, "a.gguf")), PullListener.NONE);
        var set = set("ab", Part.of("a", REPO, "a.gguf"), Part.of("b", REPO, "b.gguf"));
        fake.pauseMillis = 20;
        CountDownLatch some = new CountDownLatch(1);
        PullTask t = hub().pullAsync(set, p -> { if (p.phase() == Phase.DOWNLOADING && p.bytesDone() > 100_000) some.countDown(); });
        assertTrue(some.await(30, TimeUnit.SECONDS));
        t.cancel();
        assertThrows(CancellationException.class, () -> t.result().join());
        fake.pauseMillis = 0;
        long partial = hub().status(set).parts().get(1).bytesOnDisk();

        PullPlan plan = hub().plan(set);
        assertEquals(b.content().length, plan.bytesTotal(), "the present part isn't in the total");
        assertEquals(b.content().length - partial, plan.bytesToDownload());
        assertEquals(a.content().length, plan.items().get(0).size());

        List<PullProgress> events = Collections.synchronizedList(new ArrayList<>());
        hub().pull(set, events::add);
        List<PullProgress> after = events.stream().filter(e -> e.phase() != Phase.CHECKING).toList();
        assertEquals(Phase.PRESENT, after.get(0).phase());
        assertEquals(partial, after.get(0).setBytesDone(), "the bar starts where the last pull stopped");
        long prev = -1;
        for (PullProgress e : after) {
            assertEquals(b.content().length, e.setBytesTotal());
            assertTrue(e.setBytesDone() >= prev, "the bar never goes back");
            prev = e.setBytesDone();
        }
        PullProgress last = after.get(after.size() - 1);
        assertEquals(Phase.DONE, last.phase());
        assertEquals(b.content().length, last.setBytesDone());
        assertEquals(1.0, last.fraction());
    }

    @Test void requireNamesTheMissingParts() {
        var set = set("flux", Part.of("vae", REPO, "vae.safetensors"));
        var e = assertThrows(IllegalStateException.class, () -> hub().require(set));
        assertTrue(e.getMessage().contains("vae (" + REPO + " vae.safetensors)"), e.getMessage());
        assertTrue(e.getMessage().contains("fornax pull flux"), e.getMessage());
    }

    @Test void anAlternativeSourceAlreadyInTheCacheCounts() throws Exception {
        fake.add("second/repo", "te.safetensors", 1_000, true);
        hub().pull(set("x", Part.of("llm", "second/repo", "te.safetensors")), PullListener.NONE);
        int heads = fake.heads.get();
        var part = Part.anyOf("llm", new ModelSet.Source("first/repo", "te.safetensors"), new ModelSet.Source("second/repo", "te.safetensors"));
        assertTrue(hub().pull(set("y", part), PullListener.NONE).get("llm").toString().contains("models--second--repo"));
        assertEquals(heads, fake.heads.get());
    }

    @Test void evictKeepsWhatAnotherSetOnDiskUses() throws Exception {
        var vae = fake.add(OTHER, "vae.safetensors", 3_000, true);
        var ditA = fake.add(REPO, "a.gguf", 5_000, true);
        var ditB = fake.add(REPO, "b.gguf", 7_000, true);
        var a = set("a", Part.of("dit", REPO, "a.gguf"), Part.of("vae", OTHER, "vae.safetensors"));
        var b = set("b", Part.of("dit", REPO, "b.gguf"), Part.of("vae", OTHER, "vae.safetensors"));
        FornaxHub hub = hub(fake.token).catalogue(List.of(a, b)).build();
        hub.pull(a, PullListener.NONE);
        hub.pull(b, PullListener.NONE);

        Eviction ea = hub.evict(a);
        assertEquals(5_000, ea.bytesFreed());
        assertEquals(List.of("vae"), ea.kept().stream().map(Part::role).toList());
        assertEquals(State.MISSING, hub.status(a).parts().get(0).state());
        assertEquals(State.PRESENT, hub.status(b).state());
        Path blobs = cache.resolve("models--test-org--Model-GGUF/blobs");
        assertFalse(Files.exists(blobs.resolve(ditA.etag())));
        assertTrue(Files.exists(blobs.resolve(ditB.etag())));

        Eviction eb = hub.evict(b);
        assertEquals(10_000, eb.bytesFreed());
        assertEquals(List.of(), eb.kept());
        assertEquals(State.MISSING, hub.status(b).state());
        assertFalse(Files.exists(cache.resolve("models--test-org--Model-GGUF")), "an empty repo folder goes too");
        assertFalse(Files.exists(cache.resolve("models--other--vae-repo")));
        assertNotNull(vae);
    }

    @Test void planNamesTheSmallerSetThatEvictingTheLargerWouldBreak() throws Exception {
        fake.add(REPO, "lm.gguf", 1_000, true);
        fake.add(REPO, "dit.gguf", 2_000, true);
        fake.add(OTHER, "vae.safetensors", 3_000, true);
        Part lm = Part.of("lm", REPO, "lm.gguf"), dit = Part.of("dit", REPO, "dit.gguf"), vae = Part.of("vae", OTHER, "vae.safetensors");
        var small = set("small", dit, vae);   // all of its files are in large, as ace-step-turbo's are in ace-step
        var large = set("large", lm, dit, vae);
        var unfinished = set("unfinished", lm, Part.of("x", REPO, "never-pulled.gguf"));
        FornaxHub hub = hub(fake.token).catalogue(List.of(small, large, unfinished)).build();
        hub.pull(large, PullListener.NONE);

        EvictionPlan plan = hub.planEviction(large);
        assertEquals(List.of("small"), plan.breaks().stream().map(ModelSet::id).toList(), "unfinished isn't complete, so isn't named");
        assertEquals(List.of(), plan.kept());
        assertEquals(6_000, plan.bytes());
        assertEquals(State.PRESENT, hub.status(large).state(), "a plan deletes nothing");
        assertEquals(State.PRESENT, hub.status(small).state());

        Eviction e = hub.evict(large);
        assertEquals(Set.copyOf(plan.files()), Set.copyOf(e.removed()));
        assertEquals(plan.bytes(), e.bytesFreed());
        assertEquals(State.MISSING, hub.status(small).state(), "evict itself doesn't ask: the plan is where to see this");
    }

    @Test void evictingTheSmallerSetKeepsTheLargerSetsFiles() throws Exception {
        fake.add(REPO, "lm.gguf", 1_000, true);
        fake.add(REPO, "dit.gguf", 2_000, true);
        Part lm = Part.of("lm", REPO, "lm.gguf"), dit = Part.of("dit", REPO, "dit.gguf");
        var small = set("small", dit);
        var large = set("large", lm, dit);
        FornaxHub hub = hub(fake.token).catalogue(List.of(small, large)).build();
        hub.pull(large, PullListener.NONE);

        EvictionPlan plan = hub.planEviction(small);
        assertEquals(List.of(), plan.breaks());
        assertEquals(List.of("dit"), plan.kept().stream().map(Part::role).toList());
        assertEquals(List.of(), plan.files());
        assertEquals(0, hub.evict(small).bytesFreed());
        assertEquals(State.PRESENT, hub.status(large).state());
    }

    @Test void twoSetsThatShareEveryFileCanStillBeRemoved() throws Exception {
        fake.add(REPO, "model.gguf", 4_000, true);
        var a = set("a", Part.of("m", REPO, "model.gguf"));
        var b = set("b", Part.of("model", REPO, "model.gguf"));
        FornaxHub hub = hub(fake.token).catalogue(List.of(a, b)).build();
        hub.pull(a, PullListener.NONE);

        EvictionPlan plan = hub.planEviction(a);
        assertEquals(List.of("b"), plan.breaks().stream().map(ModelSet::id).toList());
        assertEquals(4_000, plan.bytes());
        assertEquals(4_000, hub.evict(a).bytesFreed());
        assertEquals(State.MISSING, hub.status(b).state());
        assertFalse(Files.exists(cache.resolve("models--test-org--Model-GGUF")));
    }

    @Test void aSetWhoseFileIsInAModelFolderTooIsntBroken() throws Exception {
        fake.add(REPO, "model.gguf", 4_000, true);
        Path folder = Files.createDirectories(dir.resolve("models"));
        Files.write(folder.resolve("model.gguf"), new byte[10]);
        var a = set("a", Part.of("m", REPO, "model.gguf"));
        var b = set("b", Part.of("model", REPO, "model.gguf"));
        FornaxHub hub = hub(fake.token).modelFolders(new ModelFolders(List.of(folder))).catalogue(List.of(a, b)).build();
        hub.pull(a, PullListener.NONE);

        assertEquals(List.of(), hub.planEviction(a).breaks());
    }

    @Test void aSetWithTheFileInAnotherSourcesRepoTooIsntBroken() throws Exception {
        fake.add(REPO, "model.gguf", 4_000, true);
        fake.add(OTHER, "model.gguf", 4_000, true);
        var a = set("a", Part.of("m", REPO, "model.gguf"));
        var b = set("b", Part.anyOf("model", new ModelSet.Source(REPO, "model.gguf"), new ModelSet.Source(OTHER, "model.gguf")));
        FornaxHub hub = hub(fake.token).catalogue(List.of(a, b)).build();
        hub.pull(a, PullListener.NONE);
        hub.pull(set("c", Part.of("model", OTHER, "model.gguf")), PullListener.NONE);

        assertEquals(List.of(), hub.planEviction(a).breaks());
        hub.evict(a);
        assertEquals(State.PRESENT, hub.status(b).state());
    }

    @Test void aPartialTwoPartsShareIsPlannedOnce() throws Exception {
        var set = set("two", Part.of("a", REPO, "big.gguf"), Part.of("b", REPO, "big.gguf"));
        String etag = "b".repeat(64);
        Path incomplete = cache.resolve("models--test-org--Model-GGUF/blobs").resolve(etag + ".incomplete");
        Files.createDirectories(incomplete.getParent());
        Files.write(incomplete, new byte[300]);
        Path pending = cache.resolve(".locks/models--test-org--Model-GGUF").resolve(etag + ".pending");
        Files.createDirectories(pending.getParent());
        Files.writeString(pending, "big.gguf\n2000\n");
        FornaxHub hub = hub();

        EvictionPlan plan = hub.planEviction(set);
        assertEquals(List.of(incomplete), plan.files());
        assertEquals(300, plan.bytes());
        assertEquals(plan.bytes(), hub.evict(set).bytesFreed());
    }

    @Test void aPendingNoteWithoutItsPartialFilePlansNothing() throws Exception {
        var set = set("one", Part.of("a", REPO, "big.gguf"));
        Path pending = cache.resolve(".locks/models--test-org--Model-GGUF").resolve("c".repeat(64) + ".pending");
        Files.createDirectories(pending.getParent());
        Files.writeString(pending, "big.gguf\n2000\n");
        FornaxHub hub = hub();

        EvictionPlan plan = hub.planEviction(set);
        assertEquals(List.of(), plan.files());
        assertEquals(0, plan.bytes());
        Eviction e = hub.evict(set);
        assertEquals(List.of(), e.removed());
        assertFalse(Files.exists(pending), "the stale note goes all the same");
    }

    @Test void evictRemovesOnlyTheSourceThePartResolvesTo() throws Exception {
        var first = fake.add("first/repo", "te.safetensors", 1_000, true);
        var second = fake.add("second/repo", "te.safetensors", 2_000, true);
        var part = Part.anyOf("llm", new ModelSet.Source("first/repo", "te.safetensors"), new ModelSet.Source("second/repo", "te.safetensors"));
        var set = set("y", part);
        FornaxHub hub = hub();
        // Another tool's download of the same file from the other repo, which Fornax did not pull for this set.
        hub.pull(set("x", Part.of("llm", "second/repo", "te.safetensors")), PullListener.NONE);
        hub.pull(set("z", Part.of("llm", "first/repo", "te.safetensors")), PullListener.NONE);
        assertTrue(hub.status(set).parts().get(0).path().toString().contains("models--first--repo"));

        Eviction e = hub.evict(set);
        assertEquals(1_000, e.bytesFreed());
        assertFalse(Files.exists(cache.resolve("models--first--repo")));
        assertTrue(Files.exists(cache.resolve("models--second--repo/blobs").resolve(second.etag())), "the other repo's file stays");
        assertTrue(hub.status(set).parts().get(0).path().toString().contains("models--second--repo"));
        assertNotNull(first);
    }

    @Test void evictRemovesAPartialOfAnotherSourceAndItsEmptiedRepo() throws Exception {
        fake.add("first/repo", "te.safetensors", 1_000, true);
        var part = Part.anyOf("llm", new ModelSet.Source("first/repo", "te.safetensors"), new ModelSet.Source("second/repo", "te.safetensors"));
        var set = set("y", part);
        FornaxHub hub = hub();
        hub.pull(set("z", Part.of("llm", "first/repo", "te.safetensors")), PullListener.NONE);
        // A Fornax pull of the same file from the second repo that stopped part way.
        String etag = "a".repeat(64);
        Path incomplete = cache.resolve("models--second--repo/blobs").resolve(etag + ".incomplete");
        Files.createDirectories(incomplete.getParent());
        Files.write(incomplete, new byte[300]);
        Path pending = cache.resolve(".locks/models--second--repo").resolve(etag + ".pending");
        Files.createDirectories(pending.getParent());
        Files.writeString(pending, "te.safetensors\n2000\n");

        EvictionPlan plan = hub.planEviction(set);
        assertTrue(plan.files().contains(incomplete), plan.files().toString());
        assertEquals(1_300, plan.bytes());
        Eviction e = hub.evict(set);
        assertEquals(Set.copyOf(plan.files()), Set.copyOf(e.removed()));
        assertEquals(1_300, e.bytesFreed());
        assertFalse(Files.exists(pending));
        assertFalse(Files.exists(cache.resolve("models--first--repo")));
        assertFalse(Files.exists(cache.resolve("models--second--repo")), "the repo the partial emptied goes too");
        assertEquals(State.MISSING, hub.status(set).state());
    }

    @Test void evictKeepsABlobAnotherSnapshotStillLinksTo() throws Exception {
        var f = fake.add(REPO, "model.gguf", 4_000, true);
        var set = set("one", Part.of("m", REPO, "model.gguf"));
        FornaxHub hub = hub();
        hub.pull(set, PullListener.NONE);
        // The same blob under another name, as an older snapshot (or `hf download` of a copy) can have it.
        Path other = cache.resolve("models--test-org--Model-GGUF/snapshots/0000000000000000000000000000000000000000/renamed.gguf");
        Files.createDirectories(other.getParent());
        Files.createSymbolicLink(other, Path.of("../../blobs/" + f.etag()));

        Eviction e = hub.evict(set);
        assertEquals(0, e.bytesFreed());
        assertTrue(Files.exists(cache.resolve("models--test-org--Model-GGUF/blobs").resolve(f.etag())));
        assertTrue(Files.isRegularFile(other));
        assertEquals(State.MISSING, hub.status(set).state());
    }

    @Test void evictRemovesAPartialDownload() throws Exception {
        fake.add(REPO, "big.gguf", 1_000_000, true);
        var set = set("one", Part.of("m", REPO, "big.gguf"));
        fake.pauseMillis = 20;
        CountDownLatch some = new CountDownLatch(1);
        PullTask t = hub().pullAsync(set, p -> { if (p.bytesDone() > 50_000) some.countDown(); });
        assertTrue(some.await(30, TimeUnit.SECONDS));
        t.cancel();
        assertThrows(CancellationException.class, () -> t.result().join());
        assertEquals(State.PARTIAL, hub().status(set).state());

        Eviction e = hub().evict(set);
        assertTrue(e.bytesFreed() > 0);
        assertEquals(State.MISSING, hub().status(set).state());
        assertFalse(Files.exists(cache.resolve("models--test-org--Model-GGUF")), "the emptied repo folder goes too");
    }

    @Test void aServerThatIgnoresRangeRestartsTheFileFromZero() throws Exception {
        var f = fake.add(REPO, "big.gguf", 500_000, true);
        fake.dropNextAfter.set(200_000);
        fake.ignoreRange = true;

        Map<String, Path> files = hub().pull(set("one", Part.of("model", REPO, "big.gguf")), PullListener.NONE);

        assertArrayEquals(f.content(), Files.readAllBytes(files.get("model")), "the 200 replaced the partial file, not appended to it");
        assertEquals(1, fake.ranges.size(), fake.ranges.toString());
        assertEquals(2, fake.gets(f));
    }

    @Test void aServerThatIgnoresRangeAndKeepsDroppingGivesUpOnceNoTryGetsFurther() {
        var f = fake.add(REPO, "big.gguf", 300_000, true);
        fake.ignoreRange = true;
        fake.chunked = true;
        fake.dropCycle = new long[] {20_000, 10_000};   // each restart from zero ends short, some shorter than the last
        var set = set("one", Part.of("model", REPO, "big.gguf"));

        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> assertThrows(IOException.class, () -> hub().pull(set, PullListener.NONE)));
        assertEquals(6, fake.gets(f), "one try reaches 20 000 bytes, five more get no further, then it gives up");
    }

    @Test void aPinnedCommitIsItsOwnSnapshotAndWritesNoRef() throws Exception {
        var f = fake.add(REPO, "model.gguf", 2_000, true);
        String commit = FakeHub.commit(REPO);
        var pinned = set("pinned", new Part("m", List.of(new ModelSet.Source(REPO, "model.gguf", commit))));

        Path p = hub().pull(pinned, PullListener.NONE).get("m");

        Path repoDir = cache.resolve("models--test-org--Model-GGUF");
        assertEquals(repoDir.resolve("snapshots").resolve(commit).resolve("model.gguf"), p);
        assertArrayEquals(f.content(), Files.readAllBytes(p));
        assertFalse(Files.exists(repoDir.resolve("refs")), "a commit is not a branch: no refs/<commit>");
        // A commit that isn't on disk is not satisfied by another snapshot.
        var other = set("other", new Part("m", List.of(new ModelSet.Source(REPO, "model.gguf", "1".repeat(40)))));
        assertEquals(State.MISSING, hub().status(other).state());
    }

    @Test void aPinnedFileIsCheckedAgainstItsOwnHashNotTheHubs() throws Exception {
        var f = fake.add(REPO, "model.gguf", 2_000, true);
        String commit = FakeHub.commit(REPO);
        var right = set("right", new Part("m", List.of(new ModelSet.Source(REPO, "model.gguf", commit, f.etag()))));
        var wrong = set("wrong", new Part("m", List.of(new ModelSet.Source(REPO, "model.gguf", commit, "0".repeat(64)))));

        var e = assertThrows(HubException.class, () -> hub().pull(wrong, PullListener.NONE));
        assertEquals(Reason.CHECKSUM_MISMATCH, e.reason());
        assertTrue(e.getMessage().contains("0".repeat(64)) && e.getMessage().contains(f.etag()), e.getMessage());
        assertEquals(0, fake.gets(f), "refused before any of it is downloaded");
        assertEquals(State.MISSING, hub().status(wrong).state());

        Path p = hub().pull(right, PullListener.NONE).get("m");
        assertArrayEquals(f.content(), Files.readAllBytes(p));
    }

    @Test void aPinnedFileAlreadyInAnotherSnapshotWithItsHashIsPresent() throws Exception {
        var f = fake.add(REPO, "model.gguf", 2_000, true);
        Path onMain = hub().pull(set("main", Part.of("m", REPO, "model.gguf")), PullListener.NONE).get("m");
        String later = "1".repeat(40);   // the repo has moved on since, the file unchanged

        var same = set("same", new Part("m", List.of(new ModelSet.Source(REPO, "model.gguf", later, f.etag()))));
        assertEquals(State.PRESENT, hub().status(same).state());
        assertEquals(onMain, hub().pull(same, PullListener.NONE).get("m"));
        assertEquals(1, fake.gets(f), "not downloaded again");

        var changed = set("changed", new Part("m", List.of(new ModelSet.Source(REPO, "model.gguf", later, "2".repeat(64)))));
        assertEquals(State.MISSING, hub().status(changed).state(), "another file at that path");
    }

    @Test void aPinnedFileWhoseBlobNoSnapshotLinksIsLinkedWithoutTheHub() throws Exception {
        var f = fake.add(REPO, "model.gguf", 2_000, true);
        Path onMain = hub().pull(set("main", Part.of("m", REPO, "model.gguf")), PullListener.NONE).get("m");
        Files.delete(onMain);
        Files.copy(cache.resolve("models--test-org--Model-GGUF/blobs").resolve(f.etag()), onMain);   // where links fail
        String later = "1".repeat(40);
        var pinned = set("pinned", new Part("m", List.of(new ModelSet.Source(REPO, "model.gguf", later, f.etag()))));
        assertEquals(State.MISSING, hub().status(pinned).state(), "a copy isn't known to be that file");

        int heads = fake.heads.get();
        var plan = hub().plan(pinned).items().getFirst();
        assertTrue(plan.needed(), "to be linked");
        assertEquals(List.of(later, f.etag(), 0L), List.of(plan.commit(), plan.etag(), plan.bytesToDownload()));
        assertEquals(heads, fake.heads.get(), "no request online either");
        Path p = hub(fake.token).offline(true).build().pull(pinned, PullListener.NONE).get("m");
        assertEquals(cache.resolve("models--test-org--Model-GGUF/snapshots").resolve(later).resolve("model.gguf"), p);
        assertArrayEquals(f.content(), Files.readAllBytes(p));
        assertEquals(heads, fake.heads.get(), "no request");
        assertEquals(1, fake.gets(f), "not downloaded again");
        assertEquals(State.PRESENT, hub().status(pinned).state());
    }

    @Test void aPinnedFilesPartialIsOnlyADownloadOfItsHash() throws Exception {
        String commit = "1".repeat(40), other = "c".repeat(64), mine = "d".repeat(64);
        Path incomplete = cache.resolve("models--test-org--Model-GGUF/blobs").resolve(other + ".incomplete");
        Files.createDirectories(incomplete.getParent());
        Files.write(incomplete, new byte[300]);
        Path pending = cache.resolve(".locks/models--test-org--Model-GGUF").resolve(other + ".pending");
        Files.createDirectories(pending.getParent());
        Files.writeString(pending, "big.gguf\n2000\n");   // another version of the file, half downloaded
        var pinned = set("pinned", new Part("m", List.of(new ModelSet.Source(REPO, "big.gguf", commit, mine))));
        var itsOwn = set("own", new Part("m", List.of(new ModelSet.Source(REPO, "big.gguf", commit, other))));
        FornaxHub hub = hub();

        assertEquals(State.MISSING, hub.status(pinned).state());
        assertEquals(State.PARTIAL, hub.status(itsOwn).state());
        assertEquals(List.of(), hub.planEviction(pinned).files());
        hub.evict(pinned);
        assertTrue(Files.exists(incomplete), "another version's partial stays");
        hub.evict(itsOwn);
        assertFalse(Files.exists(incomplete), "its own goes");
        assertFalse(Files.exists(pending));
    }

    @Test void aSourcesHashIsASha256() {
        String commit = "a".repeat(40);
        assertThrows(IllegalArgumentException.class, () -> new ModelSet.Source(REPO, "m.gguf", commit, "abc"));
        assertThrows(IllegalArgumentException.class, () -> new ModelSet.Source(REPO, "m.gguf", commit, "A".repeat(64)));
        assertTrue(new ModelSet.Source(REPO, "m.gguf", commit, "b".repeat(64)).pinned());
        var branch = assertThrows(IllegalArgumentException.class, () -> new ModelSet.Source(REPO, "m.gguf", "main", "b".repeat(64)),
                "a branch follows the repo, so no one hash is its file");
        assertTrue(branch.getMessage().contains("needs a commit"), branch.getMessage());
        assertThrows(IllegalArgumentException.class, () -> new ModelSet.Source(REPO, "m.gguf", "refs/pr/1", "b".repeat(64)));
        assertFalse(new ModelSet.Source(REPO, "m.gguf", commit).pinned(), "no hash to check it against");
    }

    @Test void whereLinksFailAPullCopiesCountingTheCopyAndSayingSo() throws Exception {
        int size = 3_000_000;
        var f = fake.add(REPO, "model.gguf", size, true);
        var set = set("one", Part.of("m", REPO, "model.gguf"));

        FornaxHub full = hub(fake.token).reserveBytes(Long.MAX_VALUE / 2).build();
        full.cacheLayout().copyInsteadOfLinking();
        var e = assertThrows(HubException.class, () -> full.pull(set, PullListener.NONE));
        assertEquals(Reason.DISK_SPACE, e.reason());
        assertTrue(e.getMessage().contains("needs " + FornaxHub.bytes(2L * size)), "the download and its copy: " + e.getMessage());

        FornaxHub h = hub();
        h.cacheLayout().copyInsteadOfLinking();
        List<PullProgress> seen = new ArrayList<>();
        Path p = h.pull(set, seen::add).get("m");
        assertFalse(Files.isSymbolicLink(p));
        assertArrayEquals(f.content(), Files.readAllBytes(p));
        assertTrue(seen.stream().anyMatch(x -> x.phase() == Phase.COPYING), "the copy is reported");
        assertEquals(Phase.DONE, seen.get(seen.size() - 1).phase());
        assertFalse(Files.exists(p.resolveSibling("model.gguf.copying")), "a copy is moved into place");
    }

    @Test void evictingAPinnedFileThatWasCopiedFreesItsBlobToo() throws Exception {
        var f = fake.add(REPO, "model.gguf", 2_000, true);
        var pinned = set("pinned", new Part("m", List.of(new ModelSet.Source(REPO, "model.gguf", FakeHub.commit(REPO), f.etag()))));
        FornaxHub h = hub();
        h.cacheLayout().copyInsteadOfLinking();
        h.pull(pinned, PullListener.NONE);
        Path blob = cache.resolve("models--test-org--Model-GGUF/blobs").resolve(f.etag()).toAbsolutePath().normalize();
        assertTrue(Files.isRegularFile(blob));

        var plan = h.planEviction(pinned, List.of());
        assertTrue(plan.files().stream().anyMatch(x -> x.toAbsolutePath().normalize().equals(blob)), "its blob is in the plan");
        h.evict(pinned, List.of());
        assertFalse(Files.exists(blob), "no snapshot links it, but it is the pinned file's");
        assertEquals(State.MISSING, h.status(pinned).state());
    }

    @Test void aCopyStoppedPartWayIsEvictedWithItsBlob() throws Exception {
        var f = fake.add(REPO, "model.gguf", 2_000, true);
        var pinned = set("pinned", new Part("m", List.of(new ModelSet.Source(REPO, "model.gguf", FakeHub.commit(REPO), f.etag()))));
        FornaxHub h = hub();
        h.cacheLayout().copyInsteadOfLinking();
        Path entry = h.pull(pinned, PullListener.NONE).get("m");
        Files.delete(entry);   // as a JVM killed while copying leaves it: the blob, and part of a copy beside the entry
        Path copying = entry.resolveSibling("model.gguf.copying");
        Files.write(copying, new byte[500]);
        Path blob = cache.resolve("models--test-org--Model-GGUF/blobs").resolve(f.etag());
        assertTrue(HfCache.files(cache, REPO).isEmpty(), "a copy not yet whole isn't a file of the repo");

        var plan = h.planEviction(pinned, List.of());
        assertTrue(plan.files().contains(copying), "the part-copy is in the plan: " + plan.files());
        assertEquals(500 + 2_000, plan.bytes(), "the part-copy and the blob");
        h.evict(pinned, List.of());
        assertFalse(Files.exists(copying), "the part-copy goes");
        assertFalse(Files.exists(blob), "and so does the blob, which nothing links");
    }

    @Test void evictLeavesTheCopyALivePullOfAPinnedFileIsMaking() throws Exception {
        var f = fake.add(REPO, "model.gguf", 3 * FornaxHub.COPY_CHUNK, true);
        assertEvictLeavesALiveCopy(set("pinned", new Part("m", List.of(new ModelSet.Source(REPO, "model.gguf", FakeHub.commit(REPO), f.etag())))),
                f.content());
    }

    @Test void evictLeavesTheCopyALivePullOfAnUnpinnedFileIsMaking() throws Exception {
        var f = fake.add(REPO, "model.gguf", 3 * FornaxHub.COPY_CHUNK, true);
        assertEvictLeavesALiveCopy(set("one", Part.of("m", REPO, "model.gguf")), f.content());
    }

    /** Pauses a pull while it copies, evicts its set from another hub, then lets the pull finish. */
    private void assertEvictLeavesALiveCopy(ModelSet set, byte[] content) throws Exception {
        FornaxHub h = hub();
        h.cacheLayout().copyInsteadOfLinking();
        CountDownLatch copying = new CountDownLatch(1), evicted = new CountDownLatch(1);
        PullTask t = h.pullAsync(set, p -> {
            if (p.phase() != Phase.COPYING || copying.getCount() == 0) return;
            copying.countDown();
            try { evicted.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        Path part = cache.resolve("models--test-org--Model-GGUF/snapshots").resolve(FakeHub.commit(REPO)).resolve("model.gguf.copying");
        try {
            assertTrue(copying.await(30, TimeUnit.SECONDS));
            assertTrue(Files.isRegularFile(part));
            FornaxHub other = hub();
            assertTrue(other.planEviction(set, List.of()).files().contains(part), "listed, as a blob under a held lock is");
            Eviction e = other.evict(set, List.of());
            assertTrue(Files.isRegularFile(part), "the live pull's copy is left");
            assertFalse(e.removed().contains(part), e.removed().toString());
        } finally {
            evicted.countDown();
        }
        Path p = t.result().get(60, TimeUnit.SECONDS).get("m");
        assertArrayEquals(content, Files.readAllBytes(p), "the pull moved its copy into place");
        assertFalse(Files.exists(part));
    }

    @Test void aCopyOfAnUnpinnedFileAKilledPullLeftIsEvictedUnderItsNotesLock() throws Exception {
        var f = fake.add(REPO, "model.gguf", 2_000, true);
        var set = set("one", Part.of("m", REPO, "model.gguf"));
        FornaxHub h = hub();
        h.cacheLayout().copyInsteadOfLinking();
        Path entry = h.pull(set, PullListener.NONE).get("m");
        Files.delete(entry);   // a JVM killed while copying: the blob, part of a copy, and the note a pull keeps till it links
        Path copying = entry.resolveSibling("model.gguf.copying");
        Files.write(copying, new byte[500]);
        h.cacheLayout().writePending(REPO, f.etag(), "model.gguf", 2_000);

        assertTrue(h.planEviction(set, List.of()).files().contains(copying));
        assertTrue(h.evict(set, List.of()).removed().contains(copying));
        assertFalse(Files.exists(copying));
        assertTrue(h.cacheLayout().pendings(REPO).isEmpty(), "and the note");
    }

    @Test void aPullThatMustWriteToACacheItCantSaysSo() throws Exception {
        fake.add(REPO, "model.gguf", 2_000, true);
        Files.createDirectories(cache);
        var perms = Files.getPosixFilePermissions(cache);
        Files.setPosixFilePermissions(cache, java.nio.file.attribute.PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assumeFalse(Files.isWritable(cache), "running as root");
            var e = assertThrows(HubException.class, () -> hub().pull(set("one", Part.of("m", REPO, "model.gguf")), PullListener.NONE));
            assertEquals(Reason.CACHE_NOT_WRITABLE, e.reason());
            assertTrue(e.getMessage().startsWith("the cache can't be written: " + cache + ": "), e.getMessage());
        } finally {
            Files.setPosixFilePermissions(cache, perms);
        }
    }

    @Test void aCancelledCopyLeavesNoPartCopy() throws Exception {
        fake.add(REPO, "model.gguf", 3 * FornaxHub.COPY_CHUNK, true);
        var set = set("one", Part.of("m", REPO, "model.gguf"));
        FornaxHub h = hub();
        h.cacheLayout().copyInsteadOfLinking();
        try {
            assertThrows(CancellationException.class, () -> h.pull(set, p -> {
                if (p.phase() == Phase.COPYING) Thread.currentThread().interrupt();
            }));
        } finally {
            Thread.interrupted();
        }
        Path snap = cache.resolve("models--test-org--Model-GGUF/snapshots").resolve(FakeHub.commit(REPO));
        assertFalse(Files.exists(snap.resolve("model.gguf.copying")), "the part-copy is deleted");
        assertFalse(Files.exists(snap.resolve("model.gguf")));
    }

    @Test void aPullOfWhatIsAllThereNeedsNoWritableCache() throws Exception {
        fake.add(REPO, "model.gguf", 2_000, true);
        var set = set("one", Part.of("m", REPO, "model.gguf"));
        Map<String, Path> files = hub().pull(set, PullListener.NONE);
        var perms = Files.getPosixFilePermissions(cache);
        Files.setPosixFilePermissions(cache, java.nio.file.attribute.PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assumeFalse(Files.isWritable(cache), "running as root");
            assertEquals(files, hub().pull(set, PullListener.NONE), "nothing to fetch: links aren't probed");
        } finally {
            Files.setPosixFilePermissions(cache, perms);
        }
    }

    @Test void aRevisionOrHubCommitThatLeavesTheCacheIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new ModelSet.Source(REPO, "m.gguf", "../../../outside"));
        assertThrows(IllegalArgumentException.class, () -> new ModelSet.Source(REPO, "m.gguf", "/etc/x"));
        assertDoesNotThrow(() -> new ModelSet.Source(REPO, "m.gguf", "refs/pr/1"));

        fake.add(REPO, "model.gguf", 2_000, true);
        fake.commitHeader = "../../../../outside";
        var e = assertThrows(HubException.class, () -> hub().pull(set("one", Part.of("m", REPO, "model.gguf")), PullListener.NONE));
        assertEquals(Reason.PROTOCOL, e.reason());
        assertFalse(Files.exists(dir.resolve("outside")));
        assertFalse(Files.exists(cache.resolve("outside")));
    }

    @Test void anotherThreadGivingUpOnALockDoesNotReleaseItForOtherProcesses() throws Exception {
        var f = fake.add(REPO, "big.gguf", 1_000_000, true);
        var set = set("one", Part.of("m", REPO, "big.gguf"));
        fake.pauseMillis = 20;
        CountDownLatch some = new CountDownLatch(1);
        PullTask t = hub().pullAsync(set, p -> { if (p.bytesDone() > 50_000) some.countDown(); });
        try {
            assertTrue(some.await(30, TimeUnit.SECONDS));
            // Evict, in this JVM, tries the downloading blob's lock and finds it held. Closing a channel on a file
            // drops every lock this process has on it, so the evict must not have opened (and closed) one.
            hub().evict(set);
            Path lock = cache.resolve(".locks/models--test-org--Model-GGUF/" + f.etag() + ".lock");
            Process probe = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("java.class.path"), LockProbe.class.getName(), lock.toString())
                    .redirectErrorStream(true).start();
            assertTrue(probe.waitFor(60, TimeUnit.SECONDS));
            assertEquals("held", new String(probe.getInputStream().readAllBytes()).trim());
        } finally {
            t.cancel();
        }
        assertThrows(CancellationException.class, () -> t.result().join());
    }

    /**
     * A plan asks the Hub only about the parts not on disk, each with a CHECKING event at its own index; takes a pinned
     * part's commit, hash and size from the Hub's answer, less what an interrupted download of it left, which the pull
     * resumes; and offline refuses at the first part not on disk, naming it, asking nothing (#1408).
     */
    @Test void aPlanAsksOnlyForMissingPartsAtTheirIndexAndResumesThePrimarysPartial() throws Exception {
        var a = fake.add(REPO, "a.gguf", 2_000, true);
        var b = fake.add(REPO, "b.gguf", 3_000, true);
        hub().pull(set("a", Part.of("a", REPO, "a.gguf")), PullListener.NONE);
        String commit = FakeHub.commit(REPO);
        var set = set("ab", Part.of("a", REPO, "a.gguf"),
                new Part("b", List.of(new ModelSet.Source(REPO, "b.gguf", commit, b.etag()))));
        Path incomplete = new CacheLayout(cache).incomplete(REPO, b.etag());
        Files.createDirectories(incomplete.getParent());
        Files.write(incomplete, java.util.Arrays.copyOf(b.content(), 700));

        int heads = fake.heads.get();
        var e = assertThrows(HubException.class, () -> hub(fake.token).offline(true).build().plan(set));
        assertEquals(Reason.OFFLINE, e.reason());
        assertTrue(e.getMessage().startsWith("ab: " + REPO + " b.gguf is not on disk, and "), e.getMessage());
        assertEquals(heads, fake.heads.get(), "offline asks nothing");

        var item = hub().plan(set).items().get(1);
        assertEquals(List.of(commit, b.etag(), 3_000L, 700L, 2_300L),
                List.of(item.commit(), item.etag(), item.size(), item.bytesOnDisk(), item.bytesToDownload()));
        assertEquals(heads + 1, fake.heads.get(), "one request, for the missing part only");

        List<PullProgress> events = Collections.synchronizedList(new ArrayList<>());
        Path p = hub().pull(set, events::add).get("b");
        var checks = events.stream().filter(x -> x.phase() == Phase.CHECKING).map(x -> List.of(x.part().role(), x.index(), x.count())).toList();
        assertEquals(List.of(List.<Object>of("b", 1, 2)), checks);
        assertArrayEquals(b.content(), Files.readAllBytes(p));
        assertTrue(fake.ranges.contains(b.etag() + " bytes=700-"), fake.ranges.toString());
        assertNotNull(a);
    }
}
