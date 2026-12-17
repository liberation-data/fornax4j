package org.fornax4j.cli;

import org.fornax4j.hub.FakeHub;
import org.fornax4j.hub.FornaxHome;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.ModelSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.fornax4j.hub.WeightFiles.gguf;
import static org.fornax4j.hub.WeightFiles.safetensors;
import static org.fornax4j.hub.WeightFiles.shape;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code fornax pull} of a community fine-tune of a catalogue set (#890), then {@code list} and {@code rm} of it, against
 * a fake Hub on localhost. The base, Z-Image Turbo, is on disk already in a model folder (small files with the headers
 * the fine-tune's are held to), so the only repo asked is the fine-tune's. No network, no GPU.
 */
class PullFineTuneTest {
    static final String TUNE = "acme/Turbo";
    static final String REF = "z-image-turbo+acme/Turbo:q8_0";

    @TempDir Path root;
    FakeHub fake;
    String home, memoryCheck;
    ByteArrayOutputStream out, err;
    boolean offline;
    /** This machine's fit for {@link #pull}, a set's bytes in; null for the check's own (off in these tests). */
    java.util.function.LongFunction<org.fornax4j.MemoryCheck.Fit> fit;

    @BeforeEach
    void start() throws Exception {
        ModelSet turbo = ModelCatalog.require("z-image-turbo");
        Path folder = root.resolve("models");
        Map<String, byte[]> base = Map.of(
                "diffusion_model", safetensors("model.diffusion_model.layers.0.attn.weight", "BF16", shape(16, 8),
                        "model.diffusion_model.final.bias", "BF16", shape(16)),
                "vae", safetensors("decoder.conv_in.weight", "BF16", shape(4, 4, 3, 3)),
                "llm", safetensors("model.embed_tokens.weight", "BF16", shape(64, 32), "model.layers.0.mlp.weight", "BF16", shape(32, 32)));
        for (var p : turbo.parts()) {
            Path f = folder.resolve(p.primary().file());   // at its path in the repo, where a model folder is searched first
            Files.createDirectories(f.getParent());
            Files.write(f, base.get(p.role()));
        }
        fake = new FakeHub();
        byte[] tuned = gguf(Map.of("general.architecture", "lumina2"), "layers.0.attn.weight", shape(16, 8), "final.bias", shape(16));
        fake.add(TUNE, "split/diffusion_models/turbo-tune-Q4_K_M.gguf", tuned, true);
        fake.add(TUNE, "split/diffusion_models/turbo-tune-Q8_0.gguf", java.util.Arrays.copyOf(tuned, tuned.length + 3), true);
        fake.add(TUNE, "README.md", "# Turbo tune\n".getBytes(StandardCharsets.UTF_8), false);
        memoryCheck = System.getProperty(org.fornax4j.MemoryCheck.PROPERTY);
        System.setProperty(org.fornax4j.MemoryCheck.PROPERTY, "off");   // the offer's fit, the same on every machine
        home = System.getProperty(FornaxHome.PROPERTY);
        System.setProperty(FornaxHome.PROPERTY, root.resolve("home").toString());   // ModelCatalog's lookups read it too
    }

    @AfterEach
    void stop() {
        fake.close();
        if (home == null) System.clearProperty(FornaxHome.PROPERTY); else System.setProperty(FornaxHome.PROPERTY, home);
        if (memoryCheck == null) System.clearProperty(org.fornax4j.MemoryCheck.PROPERTY);
        else System.setProperty(org.fornax4j.MemoryCheck.PROPERTY, memoryCheck);
    }

    FornaxHub hub() {
        return FornaxHub.builder().cacheRoot(root.resolve("hub")).home(root.resolve("home")).endpoint(fake.endpoint())
                .token((String) null).modelFolders(new ModelFolders(List.of(root.resolve("models")))).reserveBytes(0)
                .retryDelay(Duration.ofMillis(10)).offline(offline).build();
    }

    int run(String... argv) {
        out = new ByteArrayOutputStream();
        err = new ByteArrayOutputStream();
        return Main.run(argv, this::hub, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    String out() { return out.toString(StandardCharsets.UTF_8); }

    String err() { return err.toString(StandardCharsets.UTF_8); }

    /** Not at a terminal, a pull with no variant lists them, takes the largest, and says so (#931). */
    @Test void withoutAVariantThePullListsThemAndTakesTheLargest() {
        assertEquals(0, run("pull", "z-image-turbo", "--from", TUNE), err());
        String o = out();
        assertTrue(o.startsWith("acme/Turbo\nWhich precision? (the diffusion model; the rest follows)\n"), o);
        assertTrue(o.matches("(?s).*\n    q4_k_m +\\d+ B\n.*"), o);
        assertTrue(o.matches("(?s).*\n    q8_0 +\\d+ B  the largest; free memory isn't known here   ← recommended\n.*"), o);
        assertTrue(o.contains("Taking q8_0, the largest; name another with :VARIANT or --variant.\n"), o);
        assertTrue(o.contains("\nready as \""), o);
    }

    /** At a terminal, the variant is asked, then the download, Enter taking the recommended one; --yes asks neither. */
    @Test void atATerminalTheVariantAndTheDownloadAreAsked() throws Exception {
        String o = pull("q4_k_m\ny\n", "z-image-turbo", "--from", TUNE);
        assertTrue(o.contains("Enter for q8_0, or type one: "), o);
        assertTrue(o.matches("(?s).*\nPlan\n  diffusion_model  q4_k_m +\\d+ B  fine-tune\n.*"), o);
        assertTrue(o.matches("(?s).*Download [0-9.]+ [kM]?B\\? \\[Y/n\\] .*"), o);
        // the notes: after the plan, before the download is asked, once, and nothing to accept
        assertTrue(o.matches("(?s).*\nPlan\n.*\nCheck the licence: [^\n]*acme/Turbo: not stated; [^\n]*\n"
                + "Community fine-tunes can make content the original wouldn't\\.\nDownload .*"), o);
        assertTrue(o.contains("\nready as \""), o);

        o = pull("", "z-image-turbo", "--from", TUNE);   // end of input at the variant's prompt
        assertTrue(o.endsWith("or type one: \nNothing was downloaded.\n"), o);

        o = pull("\nn\n", "z-image-turbo", "--from", TUNE);   // Enter for q8_0, then no
        assertTrue(o.contains("Download ") && o.endsWith("Nothing was downloaded.\n"), o);
        assertFalse(o.contains("ready as"), o);

        o = pull("", "z-image-turbo", "--from", TUNE, "--yes");
        assertFalse(o.contains("[Y/n]") || o.contains("Enter for"), o);
        assertTrue(o.contains("Taking q8_0") && o.contains("\nready as \""), o);
        assertEquals(1, o.split("Check the licence: ", -1).length - 1, o);   // printed once, and the pull goes on
        assertEquals(1, o.split("Community fine-tunes can ", -1).length - 1, o);
    }

    /** A variant named at a terminal is still asked to download; end of input at that question is no. */
    @Test void aNamedVariantAtATerminalIsAskedToDownloadAndEndOfInputIsNo() throws Exception {
        String o = pull("", "z-image-turbo", "--from", TUNE, "--variant", "q4_k_m");
        assertFalse(o.contains("Which precision?"), o);
        assertTrue(o.contains("Download ") && o.endsWith("[Y/n] Nothing was downloaded.\n"), o);
        assertFalse(o.contains("ready as"), o);
    }

    /** {@code fornax pull org/repo} of a repo whose card names a catalogue set's model: that set's fine-tune (#931). */
    @Test void aRepoWhoseCardNamesASetsModelIsPulledAsItsFineTune() throws Exception {
        fake.cardData(TUNE, "{\"base_model\": \"" + ModelCatalog.require("z-image-turbo").parts().get(0).primary().repo() + "\"}");
        String o = pull(false, "", TUNE + ":q8_0");
        assertTrue(o.startsWith("acme/Turbo is a fine-tune of z-image-turbo's model: pulled as a set beside it\n"), o);
        assertTrue(o.contains("\nready as \""), o);
        // --keep is a fine-tune's: taken here as it is after --from
        o = pull(false, "", TUNE, "--variant", "q8_0", "--keep", "llm");
        assertTrue(o.contains("z-image-turbo+acme/Turbo:q8_0: Z-Image Turbo, acme/Turbo Q8_0 (fine-tune)"), o);
        var e = assertThrows(Args.UsageException.class, () -> pull(false, "", TUNE + ":q8_0", "--variant", "q4_k_m"));
        assertTrue(e.getMessage().startsWith("give the variant once: "), e.getMessage());
        // a tag that names a file is no variant: the repo's file, as any repo's
        o = pull(false, "", TUNE + ":README.md");
        assertFalse(o.contains("is a fine-tune of"), o);
    }

    /** A repo with one file for the diffusion model: no choice, and where it doesn't fit, a warning naming the set. */
    @Test void aSingleVariantThatDoesntFitIsPulledWithAWarning() throws Exception {
        fake.add("acme/One", "split/diffusion_models/one.gguf", gguf(Map.of("general.architecture", "lumina2"),
                "layers.0.attn.weight", shape(16, 8), "final.bias", shape(16)), true);
        fit = b -> org.fornax4j.MemoryCheck.Fit.TOO_LARGE;
        String o = pull(false, "", "z-image-turbo", "--from", "acme/One");
        assertFalse(o.contains("Which precision?"), o);
        assertTrue(o.contains("\nz-image-turbo+acme/One: more than this machine has for it\n"), o);
        assertTrue(o.contains("\nready as \""), o);
    }

    /**
     * A variant named that only another part has doesn't settle the diffusion model: the pull is refused as the plan
     * says, listing the variants, never swapped for the recommended one.
     */
    @Test void aVariantNamedThatDoesntSettleTheDiffusionModelIsRefused() throws Exception {
        fake.add(TUNE, "split/text_encoders/turbo-enc-bf16.safetensors", safetensors("model.embed_tokens.weight", "BF16",
                shape(64, 32), "model.layers.0.mlp.weight", "BF16", shape(32, 32)), true);
        var offer = hub().offerFineTune(org.fornax4j.hub.FineTuneRef.parse("z-image-turbo+acme/Turbo:bf16"), List.of(),
                b -> org.fornax4j.MemoryCheck.Fit.FITS);
        assertTrue(offer.options().isEmpty(), offer.options().toString());
        for (boolean terminal : new boolean[] {false, true}) {
            var e = assertThrows(Main.Failure.class, () -> pull(terminal, "\ny\n", "z-image-turbo+acme/Turbo:bf16"));
            assertTrue(e.getMessage().contains("q8_0"), e.getMessage());
        }
        assertFalse(Files.exists(root.resolve("home/sets")), "nothing kept");
    }

    /** A variant whose part doesn't load for the set is marked so in the list, and refused when typed. */
    @Test void aVariantThatDoesntLoadIsMarkedAndRefusedWhenTyped() throws Exception {
        fake.add(TUNE, "split/diffusion_models/turbo-tune-F16.gguf", gguf(Map.of("general.architecture", "lumina2"),
                "layers.0.attn.weight", shape(16, 9), "final.bias", shape(16)), true);
        String o = pull("\nn\n", "z-image-turbo", "--from", TUNE);   // Enter for q8_0, then no
        assertTrue(o.matches("(?s).*\n  x f16 +\\d+ B  its diffusion model doesn't fit this model\n.*"), o);
        assertTrue(o.contains("Enter for q8_0"), o);
        assertThrows(Main.Failure.class, () -> pull("f16\n", "z-image-turbo", "--from", TUNE));
        assertFalse(Files.exists(root.resolve("home/sets")), "nothing kept");
    }

    /** A set on disk already: listed as downloaded, and pulled again at a terminal without asking to download. */
    @Test void aSetDownloadedAlreadyIsntAskedToDownload() throws Exception {
        pull(false, "", REF);
        String o = pull("\n", "z-image-turbo", "--from", TUNE);   // Enter for q8_0
        assertTrue(o.matches("(?s).*\n    q8_0 +\\d+ B  [^\n]*already downloaded[^\n]*\n.*"), o);
        assertFalse(o.contains("[Y/n]"), o);
        assertTrue(o.contains("\nready as \""), o);
    }

    /** A variant typed in another case is the one listed; one not listed is a usage error, nothing downloaded. */
    @Test void aVariantTypedAtTheTerminalIsTakenInAnyCase() throws Exception {
        assertTrue(pull("Q4_K_M\ny\n", "z-image-turbo", "--from", TUNE).contains("\nready as \""));
        assertThrows(Args.UsageException.class, () -> pull("q5_k\n", "z-image-turbo", "--from", TUNE));
    }

    /**
     * Where no variant fits this machine: piped, the pull fails naming how to take one anyway; at a terminal, Enter
     * cancels and a variant typed is pulled all the same. A variant named that doesn't fit is pulled with a warning.
     */
    @Test void whereNoVariantFitsNoneIsTakenUnasked() throws Exception {
        fit = b -> org.fornax4j.MemoryCheck.Fit.TOO_LARGE;
        var e = assertThrows(Main.Failure.class, () -> pull(false, "", "z-image-turbo", "--from", TUNE));
        assertEquals("None of acme/Turbo's variants can be run here; name one to pull it anyway: z-image-turbo+acme/Turbo:<variant>",
                e.getMessage());
        assertThrows(Main.Failure.class, () -> pull("", "z-image-turbo", "--from", TUNE, "--yes"));

        String o = pull("\n", "z-image-turbo", "--from", TUNE);
        assertTrue(o.matches("(?s).*\n  x q8_0 +\\d+ B  more than this machine has for it\n.*"), o);
        assertTrue(o.endsWith("None fits here. Type one to pull it anyway, or Enter to cancel: Nothing was downloaded.\n"), o);
        assertFalse(Files.exists(root.resolve("home/sets")), "nothing kept");

        o = pull("q4_k_m\ny\n", "z-image-turbo", "--from", TUNE);
        assertTrue(o.contains("\nready as \""), o);
        o = pull(false, "", "z-image-turbo", "--from", TUNE, "--variant", "q8_0");
        assertTrue(o.contains("\nq8_0: more than this machine has for it\n") && o.contains("\nready as \""), o);
    }

    /**
     * Where no variant can be pulled by any name (its text encoder comes in other precisions, which no diffusion model
     * variant settles), the pull says why, as the plan does, and offers no name to type.
     */
    @Test void whereNoVariantCanBePulledThePlanSaysWhy() throws Exception {
        byte[] encoder = safetensors("model.embed_tokens.weight", "BF16", shape(64, 32), "model.layers.0.mlp.weight", "BF16", shape(32, 32));
        fake.add(TUNE, "split/text_encoders/turbo-enc-bf16.safetensors", encoder, true);
        fake.add(TUNE, "split/text_encoders/turbo-enc-fp8.safetensors", java.util.Arrays.copyOf(encoder, encoder.length), true);
        for (boolean terminal : new boolean[] {false, true}) {
            var e = assertThrows(Main.Failure.class, () -> pull(terminal, "q8_0\ny\n", "z-image-turbo", "--from", TUNE));
            assertFalse(e.getMessage().contains("pull it anyway"), e.getMessage());
            assertTrue(e.getMessage().contains("llm"), e.getMessage());
        }
        assertFalse(Files.exists(root.resolve("home/sets")), "nothing kept");
    }

    /**
     * Where the repo's own text encoder doesn't load for the base, each variant is marked so, with the pull that takes
     * the base's instead and what that means; none is taken unasked (#898).
     */
    @Test void aTextEncoderThatDoesntLoadIsOfferedTheBasesNotGivenIt() {
        fake.add(TUNE, "split/text_encoders/turbo-encoder.safetensors", safetensors("model.embed_tokens.weight", "BF16", shape(64, 40),
                "model.layers.0.mlp.weight", "BF16", shape(40, 40)), true);
        assertEquals(1, run("pull", "z-image-turbo", "--from", TUNE));
        String o = out();
        assertTrue(o.matches("(?s).*\n  x q8_0 +\\d+ B  its text encoder doesn't fit this model\n"
                + "      → use the base's text encoder instead: fornax pull z-image-turbo\\+acme/Turbo:q8_0 --keep llm\n.*"), o);
        assertTrue(o.contains("\n  With the base's part, results may differ from the fine-tune as published.\n"), o);
        assertFalse(o.contains("Taking "), o);
        assertTrue(err().contains("→ fornax pull z-image-turbo+acme/Turbo:q4_k_m --keep llm"), err());
        assertFalse(Files.exists(root.resolve("home/sets")), "nothing kept");

        // the pull offered takes the base's, and is ready
        assertEquals(0, run("pull", "z-image-turbo+acme/Turbo:q8_0", "--keep", "llm"), err());
        assertTrue(out().contains("\nready as \""), out());
    }

    /** Where only the smaller variant fits, it is recommended; with little room, the largest of those, said so. */
    @Test void theLargestThatFitsIsRecommended() throws Exception {
        long q8 = hub().offerFineTune(org.fornax4j.hub.FineTuneRef.parse(REF), List.of(), b -> org.fornax4j.MemoryCheck.Fit.FITS)
                .options().get(0).setBytes();
        fit = b -> b >= q8 ? org.fornax4j.MemoryCheck.Fit.NOT_NOW : org.fornax4j.MemoryCheck.Fit.FITS;
        String o = pull(false, "", "z-image-turbo", "--from", TUNE);
        assertTrue(o.matches("(?s).*\n    q4_k_m +\\d+ B  best quality that fits   ← recommended\n  x q8_0 +\\d+ B  more than is free now\n.*"), o);
        assertTrue(o.contains("Taking q4_k_m, the largest that fits;"), o);
        fit = b -> org.fornax4j.MemoryCheck.Fit.LITTLE_ROOM;
        o = pull(false, "", "z-image-turbo", "--from", TUNE);
        assertTrue(o.matches("(?s).*\n  ! q8_0 +\\d+ B  best quality that fits   ← recommended\n.*"), o);
    }

    /**
     * The fit is asked of the set's bytes with its working memory: a video set's clip besides its files, an image set's
     * files alone.
     */
    @Test void aVideoSetsFitCountsItsWorkingMemory() throws Exception {
        var p = new Pull(hub(), new org.fornax4j.hub.RepoIndex(fake.endpoint(), null), System.out, System.err,
                new java.io.BufferedReader(new java.io.StringReader("")), false);
        assertEquals(org.fornax4j.sd.VideoGeneration.ACTIVATION_BYTES, p.working(org.fornax4j.hub.FineTuneRef.parse("ltx-2.5-distilled+" + TUNE)));
        assertEquals(0, p.working(org.fornax4j.hub.FineTuneRef.parse(REF)));

        long q8 = hub().offerFineTune(org.fornax4j.hub.FineTuneRef.parse(REF), List.of(), b -> org.fornax4j.MemoryCheck.Fit.FITS)
                .options().get(0).setBytes();
        List<Long> asked = new java.util.concurrent.CopyOnWriteArrayList<>();
        fit = b -> { asked.add(b); return org.fornax4j.MemoryCheck.Fit.FITS; };
        pull(false, "", REF);
        assertEquals(List.of(q8), asked);
    }

    /** {@code --variant} on a repo pulled by name that isn't a fine-tune of a set: a usage error, nothing downloaded. */
    @Test void aVariantForARepoThatIsntAFineTuneIsMisused() {
        var e = assertThrows(Args.UsageException.class, () -> pull(false, "", TUNE, "--variant", "q8_0"));   // no base_model
        assertTrue(e.getMessage().contains("--variant is for a fine-tune of a set, and acme/Turbo isn't one"), e.getMessage());
        e = assertThrows(Args.UsageException.class, () -> pull(false, "", TUNE, "--as", "fox"));   // a name is a fine-tune's too
        assertTrue(e.getMessage().contains("--as is for a fine-tune of a set, and acme/Turbo isn't one"), e.getMessage());
        assertFalse(Files.exists(root.resolve("hub")), "nothing downloaded");
    }

    /** The pull as a person at a terminal runs it, {@code input} typed: what it printed. */
    private String pull(String input, String... argv) throws Exception { return pull(true, input, argv); }

    /** As {@link #pull(String, String...)}, at a terminal or not. */
    private String pull(boolean terminal, String input, String... argv) throws Exception {
        var bytes = new ByteArrayOutputStream();
        var ps = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        var p = new Pull(hub(), new org.fornax4j.hub.RepoIndex(fake.endpoint(), null), ps, ps,
                new java.io.BufferedReader(new java.io.StringReader(input)), terminal);
        if (fit != null) p.fit = fit;
        p.run(Args.parse(List.of(argv), Pull.OPTIONS, Pull.FLAGS));
        return bytes.toString(StandardCharsets.UTF_8);
    }

    /**
     * A pull gives the fine-tune a short name to run it by (#931): its repo's name, made unique with its variant; the
     * same set pulled again keeps it; --as picks another, checked before anything is downloaded; the name works where
     * the reference does, fornax list shows it beside the reference, and fornax rm by it removes the set and the name.
     */
    @Test void aPulledFineTuneIsNamedShortAndGoesByIt() throws Exception {
        assertEquals(0, run("pull", REF), err());
        assertTrue(out().endsWith("\nready as \"turbo\"\n→ fornax image turbo \"a brick kiln at dusk\"\n"), out());
        assertEquals(REF, ModelCatalog.byName("turbo").orElseThrow().id());
        assertEquals(REF, ModelCatalog.byName("Turbo").orElseThrow().id());   // as any name: case ignored
        assertEquals(REF, hub().named("turbo").orElseThrow().id());

        // another variant of the same repo: the name made unique with its variant
        assertEquals(0, run("pull", "z-image-turbo+acme/Turbo:q4_k_m"), err());
        assertTrue(out().contains("\nready as \"turbo-q4_k_m\"\n"), out());
        // the same set pulled again keeps its name
        assertEquals(0, run("pull", REF), err());
        assertTrue(out().contains("\nready as \"turbo\"\n"), out());

        // --as: another name for it, in place of the one it had
        assertEquals(0, run("pull", REF, "--as", "fox"), err());
        assertTrue(out().endsWith("\nready as \"fox\"\n→ fornax image fox \"a brick kiln at dusk\"\n"), out());
        assertTrue(ModelCatalog.byName("turbo").isEmpty(), "one name a set");
        // refused before anything is downloaded: taken, a catalogue set's, not a name's shape, not a fine-tune
        assertEquals(2, run("pull", "z-image-turbo+acme/Turbo:q4_k_m", "--as", "fox"));
        assertTrue(err().contains("fox names " + REF + " already"), err());
        assertEquals(2, run("pull", "z-image-turbo+acme/Turbo:q4_k_m", "--as", "qwen3-4b"));
        assertTrue(err().contains("qwen3-4b is a catalogue set's name"), err());
        assertEquals(2, run("pull", "z-image-turbo+acme/Turbo:q4_k_m", "--as", "Fox Den"));
        assertTrue(err().contains("can't be a name"), err());
        assertEquals(2, run("pull", "qwen3-4b", "--as", "q"));
        assertTrue(err().contains("--as is for a fine-tune"), err());

        assertEquals(0, run("list"), err());
        assertTrue(out().contains("  fox (" + REF + ")  "), out());
        assertTrue(out().contains("  turbo-q4_k_m (z-image-turbo+acme/Turbo:q4_k_m)  "), out());

        assertEquals(0, run("rm", "fox", "--dry-run"), err());
        assertTrue(out().startsWith("fox (" + REF + "): would free "), out());
        assertEquals(0, run("rm", "fox"), err());
        assertTrue(out().startsWith("fox (" + REF + "): freed "), out());
        assertTrue(ModelCatalog.byName("fox").isEmpty() && ModelCatalog.byName(REF).isEmpty(), "the set and its name gone");
        assertTrue(ModelCatalog.byName("turbo-q4_k_m").isPresent(), "the other kept");
        assertEquals(1, run("rm", "fox"));   // its name gone with it, and what rm takes said
        assertTrue(err().contains("No alias fox; fornax rm takes ") && err().contains("a fine-tune by its reference or short name"), err());
        // the reference still pulls it, named again
        assertEquals(0, run("pull", REF), err());
        assertTrue(out().contains("\nready as \"turbo\"\n"), out());
    }

    /** {@code fornax pull NAME} pulls the fine-tune its short name names again, as its reference would; --as renames it. */
    @Test void aFineTuneIsPulledAgainByItsShortName() throws Exception {
        assertEquals(0, run("pull", REF), err());
        assertEquals(0, run("pull", "turbo"), err());
        assertTrue(out().endsWith("\nready as \"turbo\"\n→ fornax image turbo \"a brick kiln at dusk\"\n"), out());
        assertEquals(0, run("pull", "turbo", "--as", "fox"), err());
        assertTrue(out().contains("\nready as \"fox\"\n"), out());
        assertEquals(REF, ModelCatalog.byName("fox").orElseThrow().id());
    }

    /**
     * A set kept unnamed (by an older Fornax4j) pulled again in a home that can't be written now: the pull, its files all
     * there, still succeeds, by its reference, saying it couldn't be named.
     */
    @Test void aPullThatCantNameTheSetEndsReadyByItsReference() throws Exception {
        assertEquals(0, run("pull", REF), err());
        Path sets = root.resolve("home/sets");
        Path manifest;
        try (Stream<Path> l = Files.list(sets)) { manifest = l.filter(f -> f.toString().endsWith(".json")).findFirst().orElseThrow(); }
        Files.writeString(manifest, Files.readString(manifest).replace("  \"name\": \"turbo\",\n", ""));
        Files.delete(sets.resolve(".names.lock"));
        assertTrue(sets.toFile().setWritable(false));
        try {
            org.junit.jupiter.api.Assumptions.assumeFalse(Files.isWritable(sets), "a user who can write anywhere");
            assertEquals(0, run("pull", REF), err());
            assertTrue(out().contains("\n" + REF + " couldn't be given a short name ("), out());
            assertTrue(out().endsWith("\nready as \"" + REF + "\"\n→ fornax image " + REF + " \"a brick kiln at dusk\"\n"), out());
        } finally {
            sets.toFile().setWritable(true);
        }
    }

    @Test void aFineTuneIsPulledKeptListedAndRemovedByItsReference() throws Exception {
        assertEquals(0, run("pull", "z-image-turbo", "--from", TUNE, "--variant", "Q8_0", "--keep", "llm"), err());
        String o = out();
        assertTrue(o.startsWith("acme/Turbo\n" + REF + ": Z-Image Turbo, acme/Turbo Q8_0 (fine-tune) (stable-diffusion.cpp)"), o);
        assertTrue(o.matches("(?s).*\n  diffusion_model  q8_0 +\\d+ B  fine-tune\n.*"), o);
        assertTrue(o.matches("(?s).*\n  llm  +[0-9.]+ kB  base \\(kept\\)  already downloaded\n.*"), o);
        assertTrue(o.contains("\nready as \""), o);
        assertTrue(o.contains("Check the licence: a fine-tune can carry different terms from its base (for example, no "
                + "commercial use). acme/Turbo: not stated; "), o);
        assertTrue(o.endsWith("\nready as \"turbo\"\n→ fornax image turbo \"a brick kiln at dusk\"\n"), o);

        Path manifest;
        try (Stream<Path> l = Files.list(root.resolve("home/sets"))) { manifest = l.filter(f -> f.toString().endsWith(".json")).findFirst().orElseThrow(); }
        String json = Files.readString(manifest);
        assertTrue(json.contains("\"kept\": [\"llm\"]"), json);
        assertTrue(json.contains("\"commit\": \"" + FakeHub.commit(TUNE) + "\""), json);
        // the same string the pull took names it to every other lookup, the catalogue's too
        assertEquals(REF, ModelCatalog.byName(REF).orElseThrow().id());
        assertEquals(8, ModelCatalog.imageSteps(ModelCatalog.byName(REF).orElseThrow()));

        assertEquals(0, run("list"), err());
        assertTrue(out().matches("(?s).*Image \\(fornax image <alias>\\):.*turbo \\(" + java.util.regex.Pattern.quote(REF)
                + "\\) .*Z-Image Turbo, acme/Turbo Q8_0 \\(fine-tune\\).*"), out());

        // its own file gone, the listing says how to pull it again as it was kept
        try (Stream<Path> w = Files.walk(root.resolve("hub"))) {
            for (Path p : w.filter(p -> p.getFileName().toString().endsWith(".gguf")).toList()) Files.delete(p);
        }
        assertEquals(0, run("list"), err());
        assertTrue(out().contains("partly downloaded (fornax pull " + REF + " --keep llm finishes it)"), out());

        assertEquals(0, run("rm", REF), err());
        assertTrue(out().startsWith("turbo (" + REF + "): freed "), out());   // by its reference, said with its name
        assertTrue(ModelCatalog.byName(REF).isEmpty() && ModelCatalog.byName("turbo").isEmpty());
        assertTrue(Files.exists(root.resolve("models").resolve(ModelCatalog.require("z-image-turbo").part("vae").orElseThrow().primary().file())),
                "a model folder's files are never touched");
    }

    @Test void offlineAKeptFineTuneIsPulledAsItWasKeptWhateverTheOrderOfKeep() {
        assertEquals(0, run("pull", REF, "--keep", "llm,vae"), err());
        offline = true;
        assertEquals(0, run("pull", REF, "--keep", "vae,llm"), err());
        assertTrue(out().contains("\n" + REF + ": "), out());
        // another --keep is another set, which offline can't be assembled
        assertEquals(1, run("pull", REF, "--keep", "llm"));
        assertTrue(err().contains("HF_HUB_OFFLINE"), err());
    }

    @Test void aPullThatCantKeepItsSetFailsSayingWhere() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(root.getFileSystem().supportedFileAttributeViews().contains("posix"),
                "permissions apply on POSIX file systems");
        Path sets = Files.createDirectories(root.resolve("home/sets"));
        var perms = Files.getPosixFilePermissions(sets);
        Files.setPosixFilePermissions(sets, java.nio.file.attribute.PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            org.junit.jupiter.api.Assumptions.assumeFalse(Files.isWritable(sets), "running as root");
            assertEquals(1, run("pull", REF));
            assertTrue(err().contains("fornax pull: " + REF + " couldn't be saved under " + sets + " ("), err());
            assertFalse(out().contains("kept in"), out());
        } finally {
            Files.setPosixFilePermissions(sets, perms);
        }
    }

    @Test void aMisusedOptionIsSaidBeforeAnyRequest() {
        assertEquals(2, run("pull", "qwen3-4b", "--variant", "q8_0"));
        assertTrue(err().contains("--variant is for a fine-tune of a set"), err());
        assertEquals(2, run("pull", REF, "--variant", "fp8"));
        assertTrue(err().contains("give the variant once"), err());
        assertEquals(2, run("pull", "acme/Thing", "--from", TUNE));
        assertTrue(err().contains("--from names a fine-tune of a set, and acme/Thing isn't one"), err());
        // a role to keep that the set hasn't, or none, is misused as --with's group is: usage, naming the set's parts
        assertEquals(2, run("pull", REF, "--keep", "upscaler"));
        assertTrue(err().contains("z-image-turbo has no part upscaler to keep; its parts are "), err());
        assertEquals(2, run("pull", REF, "--keep", ","));
        assertTrue(err().contains("--keep needs a role"), err());
        assertFalse(Files.exists(root.resolve("hub")), "nothing asked of the Hub, nor downloaded");
    }
}
