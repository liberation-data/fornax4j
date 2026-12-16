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
    String home;
    ByteArrayOutputStream out, err;
    boolean offline;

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
        home = System.getProperty(FornaxHome.PROPERTY);
        System.setProperty(FornaxHome.PROPERTY, root.resolve("home").toString());   // ModelCatalog's lookups read it too
    }

    @AfterEach
    void stop() {
        fake.close();
        if (home == null) System.clearProperty(FornaxHome.PROPERTY); else System.setProperty(FornaxHome.PROPERTY, home);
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

    @Test void withoutAVariantThePullListsThemAndDownloadsNothing() {
        assertEquals(1, run("pull", "z-image-turbo", "--from", TUNE));
        assertTrue(err().contains("acme/Turbo has its diffusion_model in several variants: name one.") && err().contains("→ fornax pull z-image-turbo+acme/Turbo:<variant>"), err());
        assertTrue(err().contains("q4_k_m") && err().contains("q8_0"), err());
        assertTrue(err().matches("(?s).*vae +from z-image-turbo \\(the base\\).*"), err());
        assertFalse(Files.exists(root.resolve("hub")), "nothing downloaded");
        assertFalse(Files.exists(root.resolve("home/sets")));
    }

    @Test void aFineTuneIsPulledKeptListedAndRemovedByItsReference() throws Exception {
        assertEquals(0, run("pull", "z-image-turbo", "--from", TUNE, "--variant", "Q8_0", "--keep", "llm"), err());
        String o = out();
        assertTrue(o.startsWith(REF + ": Z-Image Turbo, acme/Turbo Q8_0 (fine-tune) (stable-diffusion.cpp)"), o);
        assertTrue(o.matches("(?s).*diffusion_model +from acme/Turbo split/diffusion_models/turbo-tune-Q8_0\\.gguf.*"), o);
        assertTrue(o.matches("(?s).*llm +from z-image-turbo \\(kept\\).*"), o);
        assertTrue(o.contains("License: the fine-tune's own license, on acme/Turbo's model card, applies to its parts too"), o);
        assertTrue(o.contains("Try it: fornax image " + REF + " \"a brick kiln at dusk\""), o);

        Path manifest;
        try (Stream<Path> l = Files.list(root.resolve("home/sets"))) { manifest = l.findFirst().orElseThrow(); }
        String json = Files.readString(manifest);
        assertTrue(json.contains("\"kept\": [\"llm\"]"), json);
        assertTrue(json.contains("\"commit\": \"" + FakeHub.commit(TUNE) + "\""), json);
        // the same string the pull took names it to every other lookup, the catalogue's too
        assertEquals(REF, ModelCatalog.byName(REF).orElseThrow().id());
        assertEquals(8, ModelCatalog.imageSteps(ModelCatalog.byName(REF).orElseThrow()));

        assertEquals(0, run("list"), err());
        assertTrue(out().matches("(?s).*Image \\(fornax image <alias>\\):.*" + java.util.regex.Pattern.quote(REF)
                + " .*Z-Image Turbo, acme/Turbo Q8_0 \\(fine-tune\\).*"), out());

        // its own file gone, the listing says how to pull it again as it was kept
        try (Stream<Path> w = Files.walk(root.resolve("hub"))) {
            for (Path p : w.filter(p -> p.getFileName().toString().endsWith(".gguf")).toList()) Files.delete(p);
        }
        assertEquals(0, run("list"), err());
        assertTrue(out().contains("partly downloaded (fornax pull " + REF + " --keep llm finishes it)"), out());

        assertEquals(0, run("rm", REF), err());
        assertTrue(out().startsWith(REF + ": freed "), out());
        assertTrue(ModelCatalog.byName(REF).isEmpty());
        assertTrue(Files.exists(root.resolve("models").resolve(ModelCatalog.require("z-image-turbo").part("vae").orElseThrow().primary().file())),
                "a model folder's files are never touched");
    }

    @Test void offlineAKeptFineTuneIsPulledAsItWasKeptWhateverTheOrderOfKeep() {
        assertEquals(0, run("pull", REF, "--keep", "llm,vae"), err());
        offline = true;
        assertEquals(0, run("pull", REF, "--keep", "vae,llm"), err());
        assertTrue(out().startsWith(REF + ": "), out());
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
