package org.fornax4j.hub;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.hub.ModelSet.Part;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** {@link FornaxHub#fetch} by model reference and alias, against a fake Hub. */
class FetchTest {
    static final String REPO = "org/Model-GGUF";
    @TempDir Path dir;
    FakeHub fake;
    Path cache;

    @BeforeEach void start() throws Exception {
        fake = new FakeHub();
        cache = dir.resolve("hub");
        fake.add(REPO, "m-Q4_K_M.gguf", 20_000, true);
        fake.add(REPO, "m-Q8_0.gguf", 30_000, true);
        fake.add(REPO, "mmproj-m-F16.gguf", 5_000, true);
        fake.add(REPO, "README.md", 100, false);
    }

    @AfterEach void stop() { fake.close(); }

    FornaxHub.Builder builder() {
        return FornaxHub.builder().cacheRoot(cache).endpoint(fake.endpoint()).token(null).modelFolders(ModelFolders.none())
                .offline(false).reserveBytes(0).retryDelay(Duration.ofMillis(10)).catalogue(List.of());
    }

    FornaxHub hub() { return builder().build(); }

    @Test void aTagDownloadsThatQuantAndTheNextFetchNeedsNoNetwork() throws Exception {
        Map<String, Path> files = hub().fetch(REPO + ":q4_k_m", PullListener.NONE);
        assertEquals(List.of("gguf"), List.copyOf(files.keySet()));
        assertEquals("m-Q4_K_M.gguf", files.get("gguf").getFileName().toString());
        assertEquals(20_000, Files.size(files.get("gguf")));
        assertEquals(List.of(REPO + "@main"), fake.listings);

        int heads = fake.heads.get();
        var offline = builder().offline(true).build();
        assertEquals(files, offline.fetch(REPO + ":Q4_K_M", PullListener.NONE));   // from the cache, no listing or HEAD
        assertEquals(1, fake.listings.size());
        assertEquals(heads, fake.heads.get());
    }

    @Test void aFileByName() throws Exception {
        assertEquals("README.md", hub().fetch(REPO + ":README.md", PullListener.NONE).get("model").getFileName().toString());
        assertEquals("m-Q8_0.gguf", hub().fetch(REPO + ":m-Q8_0.gguf", PullListener.NONE).get("gguf").getFileName().toString());
        // an mmproj isn't a model a tag picks, but by its name it is the file (a TTS model's mmproj is given this way)
        assertEquals("mmproj-m-F16.gguf", hub().fetch(REPO + ":mmproj-m-F16.gguf", PullListener.NONE).get("gguf").getFileName().toString());
    }

    @Test void aRepoWithOneModelNeedsNoTagAndTheMmprojIsntAModel() throws Exception {
        fake.add("solo/One-GGUF", "one-Q4_0.gguf", 1_000, true);
        fake.add("solo/One-GGUF", "mmproj-one.gguf", 1_000, true);
        assertEquals("one-Q4_0.gguf", hub().fetch("solo/One-GGUF", PullListener.NONE).get("gguf").getFileName().toString());
    }

    @Test void aSplitModelBringsEveryPart() throws Exception {
        fake.add("big/Split-GGUF", "Q6_K/big-Q6_K-00001-of-00002.gguf", 1_000, true);
        fake.add("big/Split-GGUF", "Q6_K/big-Q6_K-00002-of-00002.gguf", 1_000, true);
        Map<String, Path> files = hub().fetch("big/Split-GGUF:Q6_K", PullListener.NONE);
        assertEquals("big-Q6_K-00001-of-00002.gguf", files.get("gguf").getFileName().toString());
        assertTrue(Files.isRegularFile(files.get("Q6_K/big-Q6_K-00002-of-00002.gguf")));
        assertEquals(files.get("gguf").getParent(), files.get("Q6_K/big-Q6_K-00002-of-00002.gguf").getParent());
    }

    @Test void aPartlyDownloadedSplitModelIsFinishedNotUsed() throws Exception {
        fake.add("big/Split-GGUF", "big-00001-of-00002.gguf", 1_000, true);
        fake.add("big/Split-GGUF", "big-00002-of-00002.gguf", 1_000, true);
        hub().pull(ModelSet.of("p1", Kind.CHAT, "p1", "t", Part.of("gguf", "big/Split-GGUF", "big-00001-of-00002.gguf")), PullListener.NONE);
        Map<String, Path> files = hub().fetch("big/Split-GGUF", PullListener.NONE);
        assertTrue(Files.isRegularFile(files.get("big-00002-of-00002.gguf")));
        assertEquals(1, fake.listings.size());   // part 1 alone in the cache wasn't taken as the model
    }

    /** A part of a ComfyUI model set can't run alone: fetch refuses it before any HEAD or download (#889). */
    @Test void aPartOfAComfyUiSetIsRefusedBeforeAnyDownload() {
        fake.add("acme/Tune", "split/diffusion_models/tune-Q8_0.gguf", 1_000, true);
        fake.add("acme/Tune", "split/vae/tune-vae.safetensors", 1_000, true);
        for (String ref : List.of("acme/Tune", "acme/Tune:Q8_0", "acme/Tune:split/vae/tune-vae.safetensors")) {
            var e = assertThrows(IllegalArgumentException.class, () -> hub().fetch(ref, PullListener.NONE), ref);
            assertTrue(e.getMessage().contains("part of a ComfyUI model set") && e.getMessage().contains("Nothing was downloaded"), e.getMessage());
        }
        assertEquals(0, fake.heads.get());
        assertTrue(fake.gets.isEmpty());
        assertFalse(Files.exists(cache.resolve("models--acme--Tune")));
    }

    /**
     * A part already in the cache, as an engine's per-file reference downloads it ({@link ModelReferences#locate}), is
     * still no model to run alone: fetch refuses it from the cache too, while the engine's reference still takes it.
     */
    @Test void aPartInTheCacheIsRefusedToo() throws Exception {
        fake.add("acme/Tune", "split/diffusion_models/tune-Q8_0.gguf", 1_000, true);
        String ref = "acme/Tune:split/diffusion_models/tune-Q8_0.gguf";
        assertTrue(Files.isRegularFile(hub().pull(hub().resolve(ModelRef.parse(ref), false), PullListener.NONE).get("gguf")));
        int listings = fake.listings.size();
        for (String r : List.of("acme/Tune", "acme/Tune:Q8_0", ref)) {
            var e = assertThrows(IllegalArgumentException.class, () -> hub().fetch(r, PullListener.NONE), r);
            assertTrue(e.getMessage().contains("part of a ComfyUI model set"), e.getMessage());
        }
        assertEquals(listings, fake.listings.size(), "from the cache, no listing");
        assertEquals("tune-Q8_0.gguf", hub().resolve(ModelRef.parse(ref), false).parts().get(0).primary().file().replaceAll(".*/", ""));
    }

    /** A file in ComfyUI's checkpoints/ or LLM/ is a whole model, not one part of a set: fetched as any other. */
    @Test void aWholeModelInAComfyUiFolderIsFetched() throws Exception {
        fake.add("acme/Comfy-LLM", "LLM/qwen-Q4_K_M.gguf", 1_000, true);
        fake.add("acme/Comfy-Ckpt", "checkpoints/sd15-Q8_0.gguf", 1_000, true);
        assertTrue(Files.isRegularFile(hub().fetch("acme/Comfy-LLM:Q4_K_M", PullListener.NONE).get("gguf")));
        assertTrue(Files.isRegularFile(hub().fetch("acme/Comfy-Ckpt", PullListener.NONE).get("gguf")));
    }

    @Test void anAmbiguousTagNamesTheChoices() {
        fake.add(REPO, "m-UD-Q4_K_M.gguf", 1_000, true);
        var e = assertThrows(IllegalArgumentException.class, () -> hub().fetch(REPO + ":Q4_K_M", PullListener.NONE));
        assertTrue(e.getMessage().contains(REPO + ":m-UD-Q4_K_M.gguf") && e.getMessage().contains(REPO + ":m-Q4_K_M.gguf"), e.getMessage());
        var none = assertThrows(IllegalArgumentException.class, () -> hub().fetch(REPO, PullListener.NONE));
        assertTrue(none.getMessage().contains("several GGUF models"), none.getMessage());
    }

    @Test void aTagThatMatchesNothingListsTheModels() {
        var e = assertThrows(HubException.class, () -> hub().fetch(REPO + ":IQ2_XS", PullListener.NONE));
        assertEquals(HubException.Reason.NOT_FOUND, e.reason());
        assertTrue(e.getMessage().contains("m-Q8_0.gguf"), e.getMessage());
        var repo = assertThrows(HubException.class, () -> hub().fetch("no/Such-GGUF:Q4_K_M", PullListener.NONE));
        assertEquals(HubException.Reason.NOT_FOUND, repo.reason());
    }

    @Test void aRevisionAsksTheHubForIt() throws Exception {
        hub().fetch(REPO + "@" + FakeHub.commit(REPO) + ":Q8_0", PullListener.NONE);
        assertEquals(List.of(REPO + "@" + FakeHub.commit(REPO)), fake.listings);
        assertThrows(HubException.class, () -> hub().fetch(REPO + "@nope:Q8_0", PullListener.NONE));
    }

    @Test void aCommitInTheCacheNeedsNoHubOffline() throws Exception {
        String ref = REPO + "@" + FakeHub.commit(REPO) + ":Q8_0";
        Map<String, Path> files = hub().fetch(ref, PullListener.NONE);
        assertEquals(files, builder().offline(true).build().fetch(ref, PullListener.NONE));
        assertEquals(1, fake.listings.size());
    }

    @Test void aNamedRevisionIsntAnsweredByMainsOlderCopy() throws Exception {
        // an older main in the cache: snapshot "b...", refs/main naming it, its own m-Q8_0.gguf
        Path repo = cache.resolve("models--org--Model-GGUF"), old = repo.resolve("snapshots/" + "b".repeat(40) + "/m-Q8_0.gguf");
        Files.createDirectories(old.getParent());
        Files.writeString(old, "older");
        Files.createDirectories(repo.resolve("refs"));
        Files.writeString(repo.resolve("refs/main"), "b".repeat(40));
        Path got = hub().fetch(REPO + "@main:Q8_0", PullListener.NONE).get("gguf");
        assertEquals(30_000, Files.size(got));   // the commit main names on the Hub, downloaded
        assertEquals(List.of(REPO + "@main"), fake.listings);
    }

    @Test void anAliasFetchesItsWholeSet() throws Exception {
        var vlm = ModelSet.of("tiny-vl", Kind.VISION, "Tiny VL", "llama.cpp",
                Part.of("gguf", REPO, "m-Q4_K_M.gguf"), Part.of("mmproj", REPO, "mmproj-m-F16.gguf")).withAliases("tiny");
        var hub = builder().catalogue(List.of(vlm)).build();
        Map<String, Path> files = hub.fetch("TINY", PullListener.NONE);
        assertEquals(List.of("gguf", "mmproj"), List.copyOf(files.keySet()));
        assertTrue(fake.listings.isEmpty());   // an alias names its files: no listing
    }

    @Test void urlsAndNonsenseAreRefused() {
        var e = assertThrows(IllegalArgumentException.class, () -> hub().fetch(
                "https://huggingface.co/" + REPO + "/resolve/main/m-Q8_0.gguf", PullListener.NONE));
        assertTrue(e.getMessage().contains("use " + REPO + ":m-Q8_0.gguf"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> hub().fetch("not a model", PullListener.NONE));
    }

    @Test void isReferenceTellsPathsFromNames() throws Exception {
        var vlm = ModelSet.of("tiny-vl", Kind.VISION, "Tiny VL", "llama.cpp", Part.of("gguf", REPO, "m-Q4_K_M.gguf"));
        var hub = builder().catalogue(List.of(vlm)).build();
        Path real = Files.writeString(dir.resolve("x.gguf"), "");
        assertFalse(hub.isReference(real.toString()));
        assertFalse(hub.isReference("models/missing.gguf"));
        assertFalse(hub.isReference(""));
        assertTrue(hub.isReference("tiny-vl"));
        assertTrue(hub.isReference(REPO + ":Q8_0"));
        assertTrue(hub.isReference(REPO));
    }

    @Test void theListingGoesThroughTheBuildersClient() throws Exception {
        // a host only the client's proxy can reach: the listing must use the client given, as downloads do
        var viaProxy = java.net.http.HttpClient.newBuilder().followRedirects(java.net.http.HttpClient.Redirect.NEVER)
                .proxy(java.net.ProxySelector.of(new java.net.InetSocketAddress(fake.endpoint().getHost(), fake.endpoint().getPort())))
                .build();
        var hub = builder().endpoint(java.net.URI.create("http://hub.invalid")).httpClient(viaProxy).build();
        assertEquals("m-Q8_0.gguf", hub.resolve(ModelRef.parse(REPO + ":Q8_0")).parts().get(0).primary().file());
        assertEquals(List.of(REPO + "@main"), fake.listings);
    }

    /** A reference's file from the cache, for a header to be read without downloading: none until it's there. */
    @Test void cachedFindsADownloadedReferenceWithoutTheHub() throws Exception {
        var offline = builder().offline(true).build();
        assertEquals(Optional.empty(), offline.cached(ModelRef.parse(REPO + ":Q8_0")));
        Path got = hub().fetch(REPO + ":Q8_0", PullListener.NONE).get("gguf");
        int listings = fake.listings.size();
        assertEquals(Optional.of(got), offline.cached(ModelRef.parse(REPO + ":Q8_0")));
        assertEquals(Optional.of(got), offline.cached(ModelRef.parse(REPO + "@" + FakeHub.commit(REPO) + ":Q8_0")));
        assertEquals(Optional.empty(), offline.cached(ModelRef.parse(REPO + ":Q4_K_M")), "another quant isn't here");
        assertEquals(Optional.empty(), offline.cached(ModelRef.parse(REPO + "@main:Q8_0")), "a branch needs the Hub to name its commit");
        hub().fetch(REPO + ":Q4_K_M", PullListener.NONE);
        assertEquals(Optional.empty(), offline.cached(ModelRef.parse(REPO)), "a tag that picks several files names none");
        assertEquals(listings + 1, fake.listings.size(), "only the second fetch listed");
    }

    /** A split GGUF's first part, whose header holds the metadata; none until every part is here. */
    @Test void cachedNamesASplitGgufByItsFirstPart() throws Exception {
        fake.add("big/Split-GGUF", "Q6_K/big-Q6_K-00001-of-00002.gguf", 1_000, true);
        fake.add("big/Split-GGUF", "Q6_K/big-Q6_K-00002-of-00002.gguf", 1_000, true);
        Path first = hub().fetch("big/Split-GGUF:Q6_K", PullListener.NONE).get("gguf");
        var offline = builder().offline(true).build();
        assertEquals(Optional.of(first), offline.cached(ModelRef.parse("big/Split-GGUF:Q6_K")));
        Files.delete(first.resolveSibling("big-Q6_K-00002-of-00002.gguf"));
        assertEquals(Optional.empty(), offline.cached(ModelRef.parse("big/Split-GGUF:Q6_K")), "a part is missing");
    }

    /** A cache that can't be read has nothing to offer, rather than failing whoever only wanted to look. */
    @Test void cachedIsEmptyForACacheItCantRead() throws Exception {
        hub().fetch(REPO + ":Q8_0", PullListener.NONE);
        Path snapshots = cache.resolve("models--" + REPO.replace("/", "--")).resolve("snapshots");
        var mode = Files.getPosixFilePermissions(snapshots);
        Files.setPosixFilePermissions(snapshots, java.util.Set.of());
        try {
            org.junit.jupiter.api.Assumptions.assumeFalse(Files.isReadable(snapshots), "root reads anything");
            assertEquals(Optional.empty(), builder().offline(true).build().cached(ModelRef.parse(REPO + ":Q8_0")));
        } finally { Files.setPosixFilePermissions(snapshots, mode); }
    }

    // ---- cachedSet (#758) ----

    static List<String> files(ModelSet s) { return s.parts().stream().map(p -> p.primary().file()).toList(); }

    @Test void cachedSetTakesWhatATagPicksOrTheWholeRepoFromTheDiskAlone() throws Exception {
        hub().fetch(REPO + ":Q8_0", PullListener.NONE);
        hub().fetch(REPO + ":mmproj-m-F16.gguf", PullListener.NONE);
        int listings = fake.listings.size();
        var offline = builder().offline(true).build();
        assertEquals(List.of("m-Q8_0.gguf"), files(offline.cachedSet(ModelRef.parse(REPO + ":q8_0")).orElseThrow()));
        assertEquals(List.of("m-Q8_0.gguf"),
                files(offline.cachedSet(ModelRef.parse(REPO + "@" + FakeHub.commit(REPO) + ":Q8_0")).orElseThrow()));
        assertEquals(List.of("m-Q8_0.gguf", "mmproj-m-F16.gguf"), files(offline.cachedSet(ModelRef.parse(REPO)).orElseThrow()));
        assertEquals(Optional.empty(), offline.cachedSet(ModelRef.parse(REPO + ":Q4_K_M")), "not downloaded");
        assertEquals(Optional.empty(), offline.cachedSet(ModelRef.parse(REPO + "@" + "c".repeat(40) + ":Q8_0")), "another commit");
        assertEquals(Optional.empty(), offline.cachedSet(ModelRef.parse("no/Such-GGUF")));
        var branch = assertThrows(IllegalArgumentException.class, () -> offline.cachedSet(ModelRef.parse(REPO + "@main:Q8_0")));
        assertTrue(branch.getMessage().contains("at a commit"), branch.getMessage());
        assertEquals(listings, fake.listings.size(), "no Hub");
    }

    @Test void cachedSetTakesASplitGgufsPartsTogether() throws Exception {
        fake.add("big/Split-GGUF", "Q6_K/big-Q6_K-00001-of-00002.gguf", 1_000, true);
        fake.add("big/Split-GGUF", "Q6_K/big-Q6_K-00002-of-00002.gguf", 1_000, true);
        hub().fetch("big/Split-GGUF:Q6_K", PullListener.NONE);
        assertEquals(List.of("Q6_K/big-Q6_K-00001-of-00002.gguf", "Q6_K/big-Q6_K-00002-of-00002.gguf"),
                files(hub().cachedSet(ModelRef.parse("big/Split-GGUF:Q6_K")).orElseThrow()));
    }

    @Test void cachedSetNamesTheModelsAnAmbiguousTagMatches() throws Exception {
        fake.add(REPO, "m-UD-Q4_K_M.gguf", 1_000, true);
        hub().fetch(REPO + ":m-Q4_K_M.gguf", PullListener.NONE);
        hub().fetch(REPO + ":m-UD-Q4_K_M.gguf", PullListener.NONE);
        var e = assertThrows(IllegalArgumentException.class, () -> hub().cachedSet(ModelRef.parse(REPO + ":Q4_K_M")));
        assertTrue(e.getMessage().contains(REPO + ":m-UD-Q4_K_M.gguf") && e.getMessage().contains(REPO + ":m-Q4_K_M.gguf"), e.getMessage());
    }

    /** refs/main moved on to a commit not downloaded: the files in the older snapshot are still the reference's. */
    @Test void evictingACachedSetFindsFilesOutsideMainsSnapshotAndRemovesTheRepoFolder() throws Exception {
        hub().fetch(REPO + ":Q8_0", PullListener.NONE);
        hub().fetch(REPO + "@" + FakeHub.commit(REPO) + ":Q4_K_M", PullListener.NONE);
        Path repoDir = cache.resolve("models--org--Model-GGUF");
        Files.writeString(repoDir.resolve("refs/main"), "b".repeat(40));
        Files.createDirectories(repoDir.resolve(".no_exist/" + FakeHub.commit(REPO)));
        Files.writeString(repoDir.resolve(".no_exist/" + FakeHub.commit(REPO) + "/config.json"), "");
        FornaxHub hub = builder().offline(true).build();
        Eviction one = hub.evict(hub.cachedSet(ModelRef.parse(REPO + ":Q8_0")).orElseThrow());
        assertTrue(one.bytesFreed() >= 30_000, "freed " + one.bytesFreed());
        assertEquals(List.of("m-Q4_K_M.gguf"), files(hub.cachedSet(ModelRef.parse(REPO)).orElseThrow()));
        hub.evict(hub.cachedSet(ModelRef.parse(REPO)).orElseThrow());
        assertFalse(Files.exists(repoDir), "refs/ and .no_exist/ go with the last file");
    }

    /** A pull's card isn't one of the model's parts, so the first part is the GGUF; a card left alone is its own set. */
    @Test void aWholeReposCachedSetLeavesItsCardOutUnlessTheCardIsAllThereIs() throws Exception {
        hub().fetch(REPO + ":Q8_0", PullListener.NONE);
        Path snap = cache.resolve("models--org--Model-GGUF/snapshots/" + FakeHub.commit(REPO));
        assertTrue(Files.exists(snap.resolve(ModelCard.FILE)));
        FornaxHub hub = builder().offline(true).build();
        ModelSet set = hub.cachedSet(ModelRef.parse(REPO)).orElseThrow();
        assertEquals(List.of("m-Q8_0.gguf"), files(set));
        assertEquals("gguf", set.parts().get(0).role());
        ModelSet atCommit = hub.cachedSet(ModelRef.parse(REPO + "@" + FakeHub.commit(REPO))).orElseThrow();
        assertEquals(List.of("m-Q8_0.gguf"), files(atCommit));
        assertEquals(hub.planEviction(set).files(), hub.planEviction(atCommit).files());
        assertTrue(hub.planEviction(set).files().stream().anyMatch(p -> p.endsWith(ModelCard.FILE)), "the card goes with the model");

        Files.delete(snap.resolve("m-Q8_0.gguf"));
        ModelSet card = hub.cachedSet(ModelRef.parse(REPO)).orElseThrow();
        assertEquals(List.of(ModelCard.FILE), files(card));
        hub.evict(card);
        assertFalse(Files.exists(snap.resolve(ModelCard.FILE)));
    }

    @Test void offlineWithNothingCachedSaysSo() {
        var e = assertThrows(HubException.class, () -> builder().offline(true).build().fetch(REPO + ":Q8_0", PullListener.NONE));
        assertEquals(HubException.Reason.OFFLINE, e.reason());
    }

    /**
     * A GGUF pulled by reference brings its repo's model card into the same snapshot, at the commit the GGUF was
     * downloaded at (#758): what it says a header can't, such as that a language model is a text encoder.
     */
    @Test void aReferencesPullBringsItsCardIntoTheSameSnapshot() throws Exception {
        fake.add("enc/Klein-TE-GGUF", "te-Q4_K_M.gguf", GgufHeaderTest.gguf("general.architecture", "qwen3vl",
                "qwen3vl.embedding_length", 2560L, "qwen3vl.block_count", 36L, "tokenizer.ggml.model", "gpt2"), true);
        fake.add("enc/Klein-TE-GGUF", "README.md", ModelCardTest.ENCODER.getBytes(java.nio.charset.StandardCharsets.UTF_8), false);
        Path gguf = hub().fetch("enc/Klein-TE-GGUF", PullListener.NONE).get("gguf");
        Path card = gguf.resolveSibling(ModelCard.FILE);
        assertEquals(cache.resolve("models--enc--Klein-TE-GGUF/snapshots/" + FakeHub.commit("enc/Klein-TE-GGUF")), card.getParent());
        assertEquals(ModelCardTest.ENCODER, Files.readString(card));
        assertEquals(List.of("flux3-klein"),
                TextEncoders.imageSets(gguf).orElseThrow().stream().map(ModelSet::id).toList());

        int heads = fake.heads.get();   // a model already here is fetched without the Hub: no card asked for either
        hub().fetch("enc/Klein-TE-GGUF", PullListener.NONE);
        assertEquals(heads, fake.heads.get());
    }

    @Test void aRepoWithoutACardIsPulledAllTheSameAndAskedOnce() throws Exception {
        fake.add("solo/NoCard-GGUF", "one-Q4_0.gguf", 1_000, true);
        FornaxHub hub = hub();
        Path gguf = hub.fetch("solo/NoCard-GGUF", PullListener.NONE).get("gguf");
        assertEquals(1_000, Files.size(gguf));
        assertFalse(Files.exists(gguf.resolveSibling(ModelCard.FILE)));
        int heads = fake.heads.get();
        assertEquals(Optional.empty(), hub.pullCard("solo/NoCard-GGUF", gguf));
        assertEquals(heads, fake.heads.get(), "a card the Hub hasn't is asked for once by a hub");
        assertEquals(Optional.empty(), hub().pullCard("solo/NoCard-GGUF", gguf));
        assertEquals(heads + 1, fake.heads.get(), "another hub asks again");
    }

    @Test void aCardOverTheCapIsLeftOnTheHub() throws Exception {
        fake.add("big/Card-GGUF", "one-Q4_0.gguf", 1_000, true);
        var readme = fake.add("big/Card-GGUF", "README.md", (int) ModelCard.MAX_BYTES + 1, false);
        Path gguf = hub().fetch("big/Card-GGUF", PullListener.NONE).get("gguf");
        assertTrue(Files.isRegularFile(gguf));
        assertFalse(Files.exists(gguf.resolveSibling(ModelCard.FILE)));
        assertEquals(0, fake.gets(readme), "never downloaded");
    }

    @Test void pullCardBringsTheCardOfAModelDownloadedBefore() throws Exception {
        Path gguf = hub().fetch(REPO + ":Q8_0", PullListener.NONE).get("gguf");
        Path card = gguf.resolveSibling(ModelCard.FILE);
        assertTrue(Files.isRegularFile(card));
        Files.delete(card);   // as a pull from before cards were pulled left it
        assertEquals(Optional.of(card), hub().pullCard(REPO, gguf));
        assertEquals(100, Files.size(card));
        assertEquals(Optional.empty(), builder().offline(true).build().pullCard("other/Repo", gguf), "not that repo's snapshot");
        Path loose = Files.writeString(dir.resolve("loose.gguf"), "x");
        assertEquals(Optional.empty(), hub().pullCard(REPO, loose), "in no snapshot");
        Files.delete(card);
        assertEquals(Optional.empty(), builder().offline(true).build().pullCard(REPO, gguf), "offline: none pulled");
    }

    @Test void aCatalogueReposCardIsntPulled() throws Exception {
        var vlm = ModelSet.of("tiny-vl", Kind.VISION, "Tiny VL", "llama.cpp", Part.of("gguf", REPO, "m-Q4_K_M.gguf"));
        FornaxHub hub = builder().catalogue(List.of(vlm)).build();
        Path gguf = hub.fetch(REPO + ":Q8_0", PullListener.NONE).get("gguf");
        assertFalse(Files.exists(gguf.resolveSibling(ModelCard.FILE)));
        assertEquals(Optional.empty(), hub.pullCard(REPO, gguf), "nor by pullCard, as fornax pull of the repo asks");
        assertFalse(Files.exists(gguf.resolveSibling(ModelCard.FILE)));
    }

    /** A Hub that answers with another commit than the weights' snapshot gives no card, rather than one in another snapshot. */
    @Test void aCardOfAnotherCommitIsntTaken() throws Exception {
        Path gguf = hub().fetch(REPO + ":Q8_0", PullListener.NONE).get("gguf");
        Files.delete(gguf.resolveSibling(ModelCard.FILE));
        fake.commitHeader = "b".repeat(40);
        assertEquals(Optional.empty(), hub().pullCard(REPO, gguf));
        assertFalse(Files.exists(cache.resolve("models--org--Model-GGUF/snapshots/" + "b".repeat(40))));
    }

    /** A gated repo's card, asked for without a token (a model pulled before with one), is none: never a failure. */
    @Test void aGatedReposCardWithoutATokenIsNone() throws Exception {
        fake.gate(REPO);
        Path gguf = builder().token(fake.token).build().fetch(REPO + ":Q8_0", PullListener.NONE).get("gguf");
        Path card = gguf.resolveSibling(ModelCard.FILE);
        assertTrue(Files.isRegularFile(card), "pulled with the token");
        Files.delete(card);
        assertEquals(Optional.empty(), hub().pullCard(REPO, gguf));
    }
}
