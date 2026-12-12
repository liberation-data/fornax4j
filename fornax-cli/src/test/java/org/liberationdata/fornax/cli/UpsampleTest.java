package org.liberationdata.fornax.cli;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.Json;
import org.liberationdata.fornax.api.internal.Requests;
import org.liberationdata.fornax.cli.Args.UsageException;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.HubException;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelFolders;
import org.liberationdata.fornax.hub.ModelSet;
import org.liberationdata.fornax.hub.ModelSet.Part;
import org.liberationdata.fornax.hub.ModelSet.Source;
import org.liberationdata.fornax.hub.RepoIndex;
import org.liberationdata.fornax.sd.PromptUpsampler;

import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * FLUX 3 Image Klein's prompt upsampler in the CLI (#773): {@code fornax pull flux3-klein --with pup} plans it with the
 * set, {@code fornax list} shows it under the set, {@code fornax rm} takes it with the set, and {@code fornax image
 * --upsample} refuses a set without one or one not pulled, and otherwise asks it (a stand-in here) and frees it before
 * drawing. The cache is a temporary folder of small stand-in files and the hub is offline: nothing is downloaded.
 */
class UpsampleTest {
    @TempDir Path root;
    Path cache;
    ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();
    final ModelSet klein = ModelCatalog.require("flux3-klein");

    @BeforeEach void setUp() { cache = root.resolve("hub"); }

    FornaxHub hub() { return FornaxHub.builder().cacheRoot(cache).modelFolders(ModelFolders.none()).offline(true).build(); }

    PrintStream ps(ByteArrayOutputStream b) { return new PrintStream(b, true, StandardCharsets.UTF_8); }

    String said(ByteArrayOutputStream b) { return b.toString(StandardCharsets.UTF_8); }

    /** A part's file in the cache at its source's commit, as a pull leaves it (a copy, not a link). */
    Path put(Part p, String content) throws Exception {
        Source s = p.primary();
        Path f = cache.resolve("models--" + s.repo().replace("/", "--")).resolve("snapshots").resolve(s.revision()).resolve(s.file());
        Files.createDirectories(f.getParent());
        return Files.writeString(f, content);
    }

    void putSet() throws Exception { for (Part p : klein.parts()) put(p, p.role()); }

    List<Part> pup() { return klein.optionalGroup(ModelCatalog.UPSAMPLER).orElseThrow().parts(); }

    /** The upsampler's files, its system prompts small stand-ins. */
    void putPup() throws Exception {
        for (Part p : pup()) put(p, p.role().equals(ModelCatalog.UPSAMPLER_PROMPTS)
                ? "{\"t2i\": \"DRAW-SYSTEM\", \"i2i\": \"EDIT-SYSTEM\"}" : p.role());
    }

    Pull puller() {
        return new Pull(hub(), new RepoIndex(URI.create("http://127.0.0.1:9"), null), ps(out), ps(out),
                new BufferedReader(new StringReader("")), false);
    }

    // ---- pull ----

    @Test void withNamesAnOptionalGroupOrIsRefused() {
        assertSame(klein, Pull.with(klein, null), "without --with: the set as it is");
        var with = Pull.with(klein, "pup");
        assertEquals(List.of("diffusion_model", "vae", "llm", "pup", "pup-mmproj", "pup-prompts"),
                with.parts().stream().map(Part::role).toList());
        assertEquals("flux3-klein has no optional upsampler; it has pup",
                assertThrows(UsageException.class, () -> Pull.with(klein, "upsampler")).getMessage());
        assertTrue(assertThrows(UsageException.class, () -> Pull.with(ModelCatalog.require("qwen3-4b"), "pup")).getMessage()
                .contains("qwen3-4b has no optional pup; it has no optional parts"));
        assertThrows(UsageException.class, () -> Pull.with(klein, " , "));
    }

    @Test void aPullWithoutWithIsWholeWithoutTheUpsampler() throws Exception {
        putSet();
        assertEquals(0, puller().run(Args.parse(List.of("flux3-klein"), Pull.OPTIONS, Set.of())));
        assertTrue(said(out).contains("Optional, not pulled: pup, FLUX 3 Image Klein prompt upsampler (fornax pull flux3-klein --with pup)"), said(out));
        assertTrue(said(out).contains("Try it: fornax image flux3-klein"), said(out));
        assertFalse(said(out).contains("--upsample"), said(out));
    }

    @Test void aPullWithTheGroupPlansItsFilesWithTheSets() throws Exception {
        putSet();   // the set is on disk: what the offline pull misses first is the upsampler's model
        var e = assertThrows(HubException.class, () -> puller().run(Args.parse(List.of("flux3-klein", "--with", "pup"), Pull.OPTIONS, Set.of())));
        assertEquals(HubException.Reason.OFFLINE, e.reason());
        assertTrue(e.getMessage().contains("unsloth/flux-3-image-klein-pup-GGUF flux-3-image-klein-pup-Q8_0.gguf is not on disk"), e.getMessage());
        assertTrue(said(out).contains("With pup: FLUX 3 Image Klein prompt upsampler (llama.cpp); License: Apache-2.0"), said(out));

        putPup();
        out.reset();
        assertEquals(0, puller().run(Args.parse(List.of("flux3-klein", "--with", "pup"), Pull.OPTIONS, Set.of())));
        assertTrue(said(out).contains("Try it: fornax image flux3-klein \"a brick kiln at dusk\" --upsample"), said(out));
    }

    @Test void withIsForAnAliasNotARepo() {
        var e = assertThrows(UsageException.class, () -> puller().run(Args.parse(List.of("acme/Tiny-GGUF", "--with", "pup"), Pull.OPTIONS, Set.of())));
        assertTrue(e.getMessage().contains("flux3-klein"), e.getMessage());
    }

    @Test void aRepoPullOfTheUpsamplersFileNamesItsSet() {
        var gguf = pup().get(0).primary();
        String hint = Pull.tryIt(gguf.repo(), gguf.file(), null, null);
        assertTrue(hint.contains("flux3-klein's pup") && hint.contains("fornax pull flux3-klein --with pup"), hint);
    }

    // ---- list and rm ----

    @Test void listShowsTheUpsamplerUnderTheSetPresentOrNot() throws Exception {
        putSet();
        assertEquals(0, Listing.run(hub(), ps(out)));
        assertTrue(said(out).contains("+ pup  FLUX 3 Image Klein prompt upsampler (optional; fornax pull flux3-klein --with pup): not downloaded"), said(out));
        assertFalse(said(out).lines().filter(l -> l.startsWith("Not downloaded")).anyMatch(l -> l.matches(".*\\bflux3-klein\\b.*")),
                "the set is downloaded without its optional part: " + said(out));

        putPup();
        out.reset();
        assertEquals(0, Listing.run(hub(), ps(out)));
        assertTrue(said(out).matches("(?s).*\\+ pup  [0-9.]+ [kMG]?B  FLUX 3 Image Klein prompt upsampler\\R.*"), said(out));
        assertFalse(said(out).contains("unsloth/flux-3-image-klein-pup-GGUF:"), "not another model to chat with: " + said(out));
    }

    @Test void rmRemovesTheUpsamplerWithTheSet() throws Exception {
        putSet();
        putPup();
        assertTrue(hub().status(klein.group(ModelCatalog.UPSAMPLER)).available());
        assertEquals(0, Remove.run(Args.parse(List.of("flux3-klein", "--yes"), Set.of(), Remove.FLAGS), hub(), ps(out),
                new BufferedReader(new StringReader("")), false));
        assertFalse(hub().status(klein).available());
        assertEquals(org.liberationdata.fornax.hub.ModelStatus.State.MISSING, hub().status(klein.group(ModelCatalog.UPSAMPLER)).state());
    }

    /**
     * The upsampler's GGUF pulled by reference alone, beside the image model: rm by reference removes it, as the image
     * model never needs it (only the rest of its group, on disk, would keep it).
     */
    @Test void rmByReferenceRemovesTheUpsamplersGgufTheSetDoesntNeed() throws Exception {
        putSet();
        Source gguf = pup().get(0).primary();
        Path f = put(pup().get(0), "part");
        assertEquals(0, Remove.run(Args.parse(List.of(gguf.repo() + ":" + gguf.file()), Set.of(), Remove.FLAGS), hub(), ps(out),
                new BufferedReader(new StringReader("")), false));
        assertFalse(said(out).contains("kept"), said(out));
        assertFalse(Files.exists(f));
        assertTrue(hub().status(klein).available());
    }

    @Test void rmNamesABrokenGroupAsAPersonWouldRestoreIt() {
        assertEquals("flux3-klein's pup (fornax pull flux3-klein --with pup)", Remove.name(klein.group(ModelCatalog.UPSAMPLER)));
        assertEquals("flux3-klein", Remove.name(klein));
    }

    @Test void aGroupNamedTwiceIsPulledOnce() {
        assertEquals(Pull.with(klein, "pup"), Pull.with(klein, "pup, pup,"));
    }

    // ---- image --upsample ----

    int image(String... argv) throws Exception {
        return Image.run(Args.parse(List.of(argv), Image.OPTIONS, Image.FLAGS), hub(), ps(out), ps(err));
    }

    @Test void upsampleOnASetWithoutOneNamesTheSetsThatHaveOne() {
        var e = assertThrows(UsageException.class, () -> image("flux2-klein", "a fox", "--upsample"));
        assertEquals("--upsample: flux2-klein has no prompt upsampler; flux3-klein has one", e.getMessage());
        assertTrue(Image.USAGE.contains("--upsample") && Image.USAGE.contains("flux3-klein; pull it once"), Image.USAGE);
    }

    @Test void upsampleWithoutTheUpsamplerPulledSaysHowToPullItAndDownloadsNothing() throws Exception {
        putSet();
        var e = assertThrows(Main.Failure.class, () -> image("flux3-klein", "a fox", "--upsample", "--out", root.resolve("a.png").toString()));
        assertEquals("flux3-klein's prompt upsampler is not downloaded: pull it with fornax pull flux3-klein --with pup, "
                + "or draw without --upsample.", e.getMessage());
        put(pup().get(0), "part");   // the model alone: not all of it
        e = assertThrows(Main.Failure.class, () -> image("flux3-klein", "a fox", "--upsample"));
        assertTrue(e.getMessage().startsWith("flux3-klein's prompt upsampler is only partly downloaded"), e.getMessage());
        assertFalse(Files.exists(root.resolve("a.png")));
    }

    /** A stand-in for the upsampler in llama.cpp: records what it was loaded with and asked, and whether it was freed. */
    static final class StandIn implements PromptUpsampler.Model {
        final List<String> requests = new ArrayList<>();
        final List<Integer> images = new ArrayList<>();
        Path gguf, mmproj;
        boolean closed;
        String caption = "A red fox sitting in tall grass at dusk, low sun from the left.";

        @Override public String chatJson(String requestJson, List<BufferedImage> imgs) {
            assertFalse(closed, "asked after it was freed");
            requests.add(requestJson);
            images.add(imgs.size());
            return "{\"message\": {\"content\": " + Json.quote("\n" + caption + "\n") + "}}";
        }

        @Override public void close() { closed = true; }
    }

    @Test void upsampleAsksTheUpsamplerPrintsItsPromptAndFreesItBeforeTheDraw() throws Exception {
        putSet();
        putPup();
        Map<String, Path> files = Image.upsamplerFiles("flux3-klein", hub());
        assertEquals(Set.of("pup", "pup-mmproj", "pup-prompts"), files.keySet());
        var model = new StandIn();
        Args a = Args.parse(List.of("--force"), Image.OPTIONS, Image.FLAGS);   // --force: no memory check of stand-in files

        String caption = Image.upsampled(a, files, "a fox", List.of(), ps(err), (gguf, mmproj) -> {
            model.gguf = gguf;
            model.mmproj = mmproj;
            return model;
        });
        assertEquals(model.caption, caption, "the model's answer, trimmed");
        assertTrue(model.closed, "freed before the image model loads");
        assertEquals(files.get("pup"), model.gguf);
        assertEquals(files.get("pup-mmproj"), model.mmproj);
        assertEquals("DRAW-SYSTEM", Json.get(Json.parse(model.requests.getLast()), "messages", 0, "content"));
        assertEquals(List.of(0), model.images);
        assertTrue(said(err).contains(model.caption), "printed, to see what was drawn: " + said(err));

        model.closed = false;   // loaded again for the next image
        Image.upsampled(a, files, "make it night", List.of(new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB)), ps(err),
                (g, m) -> model);
        assertEquals("EDIT-SYSTEM", Json.get(Json.parse(model.requests.getLast()), "messages", 0, "content"), "with --ref: an edit");
        assertEquals(List.of(0, 1), model.images);

        var job = new Image.Job("a fox", 1024, 1024, 16, 1.0, 7).withPrompt(caption);
        assertEquals(new Image.Job(caption, 1024, 1024, 16, 1.0, 7), job, "the same job, drawn with the caption");
    }

    @Test void anUpsamplerThatAnswersNothingOrTooMuchIsAFailure() throws Exception {
        putSet();
        putPup();
        Map<String, Path> files = Image.upsamplerFiles("flux3-klein", hub());
        var model = new StandIn();
        model.caption = "  ";
        Args a = Args.parse(List.of("--force"), Image.OPTIONS, Image.FLAGS);
        var e = assertThrows(Main.Failure.class, () -> Image.upsampled(a, files, "a fox", List.of(), ps(err), (g, m) -> model));
        assertEquals("the prompt upsampler gave no prompt", e.getMessage());
        assertTrue(model.closed, "freed even so");

        var job = new Image.Job("a fox", 1024, 1024, 16, 1.0, 7);
        assertThrows(Main.Failure.class, () -> job.withPrompt("a".repeat(Requests.MAX_IMAGE_PROMPT + 1)));
    }

    @Test void systemPromptsThatArentTheModelsAreAFailure() throws Exception {
        putSet();
        putPup();
        put(pup().get(2), "{\"t2i\": \"only one\"}");
        var files = Image.upsamplerFiles("flux3-klein", hub());
        Args a = Args.parse(List.of("--force"), Image.OPTIONS, Image.FLAGS);
        var e = assertThrows(Main.Failure.class, () -> Image.upsampled(a, files, "a fox", List.of(), ps(err), (g, m) -> new StandIn()));
        assertTrue(e.getMessage().endsWith("has no i2i system prompt"), e.getMessage());
    }
}
