package org.fornax4j.sd;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class FileAccessTest {
    static final int READ = 0, MODEL = FileAccess.READ_MODEL, WRITE = 2;
    @TempDir Path temp;
    Path dir, model, other;

    @BeforeEach
    void files() throws Exception {
        dir = temp.toRealPath();
        model = Files.createFile(dir.resolve("model.safetensors"));
        other = Files.createFile(dir.resolve("other.safetensors"));
    }

    @Test
    void onlyTheConfiguredFilesMayBeReadAndOnlyAsModels() {
        var files = new FileAccess(Map.of("diffusion_model_path", model.toString(), "prompt", other.toString(), "vae_path", ""));
        assertTrue(files.allows(model.toString(), MODEL));
        assertTrue(files.allows(dir + "/x/../model.safetensors", MODEL));
        for (int access : new int[] {READ, WRITE, 3, -1}) assertFalse(files.allows(model.toString(), access), "access " + access);
        for (String p : new String[] {other.toString(), dir.toString(), "/some/file", "", "model.safetensors", "\0"})
            assertFalse(files.allows(p, MODEL), p);
    }

    @Test
    void aLinkToAConfiguredFileIsThatFileAndALinkElsewhereIsNot() throws Exception {
        Path link = Files.createSymbolicLink(dir.resolve("link.safetensors"), model);
        var byLink = new FileAccess(Map.of("model_path", link.toString()));   // as the Hugging Face cache's snapshots are
        assertTrue(byLink.allows(link.toString(), MODEL));
        assertTrue(byLink.allows(model.toString(), MODEL));
        Path elsewhere = Files.createSymbolicLink(dir.resolve("elsewhere"), other);
        assertFalse(byLink.allows(elsewhere.toString(), MODEL));
    }

    @Test
    void aRequestsLorasAndPathsAreAllowedUntilItIsDone() {
        var files = new FileAccess(Map.of("model_path", model.toString()));
        Path lora = other;
        assertFalse(files.allows(lora.toString(), MODEL));
        files.request(Map.of(), List.of(new DiffusionModel.Lora(lora, 1)));
        assertTrue(files.allows(lora.toString(), MODEL));
        files.request(Map.of("hires.model_path", lora.toString()), List.of());
        assertTrue(files.allows(lora.toString(), MODEL));
        assertFalse(files.allows(lora.toString(), READ));
        files.requestDone();
        assertFalse(files.allows(lora.toString(), MODEL));
        assertTrue(files.allows(model.toString(), MODEL));
    }

    @Test
    void anIndexAllowsTheFilesItNamesAndADirectoryItsOwn() throws Exception {
        Path sub = Files.createDirectory(dir.resolve("sub"));
        Path index = Files.writeString(dir.resolve("plain.json"),
                "{\"weight_map\": {\"a\": \"m-00001-of-00002.safetensors\", \"b\": \"sub/x.safetensors\"}}");
        var files = new FileAccess(Map.of("model_path", index.toString()));
        assertTrue(files.allows(dir.resolve("m-00001-of-00002.safetensors").toString(), MODEL));
        assertTrue(files.allows(sub.resolve("x.safetensors").toString(), MODEL));
        for (Path p : new Path[] {other, model, dir.resolve("m-00002-of-00002.safetensors"), sub.resolve("y.safetensors")})
            assertFalse(files.allows(p.toString(), MODEL), p.toString());
        // a name like a shard's allows nothing beside it
        Path shard = Files.createFile(dir.resolve("cn-00001-of-00002.safetensors"));
        var one = new FileAccess(Map.of("control_net_path", shard.toString()));
        for (String n : new String[] {"other.safetensors", "cn-00002-of-00002.safetensors"})
            assertFalse(one.allows(dir.resolve(n).toString(), MODEL), n);
        Path broken = Files.writeString(dir.resolve("broken.json"), "{");
        assertTrue(new FileAccess(Map.of("model_path", broken.toString())).allows(broken.toString(), MODEL));
        Path d = Files.createDirectory(dir.resolve("diffusers"));
        var diffusers = new FileAccess(Map.of("model_path", d.toString()));
        assertTrue(diffusers.allows(d.resolve("unet/w.safetensors").toString(), MODEL));
        assertFalse(diffusers.allows(d + "/../other.safetensors", MODEL));
    }

    /** An index nested a million deep names nothing, as a broken one doesn't: no StackOverflowError. */
    @Test
    void aDeeplyNestedIndexNamesNothing() throws Exception {
        Path deep = Files.writeString(dir.resolve("model.safetensors.index.json"), "{\"weight_map\": " + "[".repeat(1_000_000));
        var files = new FileAccess(Map.of("model_path", deep.toString()));
        assertTrue(files.allows(deep.toString(), MODEL));
        assertFalse(files.allows(model.toString(), MODEL));
    }

    @Test
    void aTokenizerIsAConfiguredFile() {
        assertTrue(new FileAccess(Map.of("tokenizer", model.toString())).allows(model.toString(), MODEL));
        var two = new FileAccess(Map.of("tokenizer", "main=" + model + ",clip-l=" + other));
        assertTrue(two.allows(model.toString(), MODEL));
        assertTrue(two.allows(other.toString(), MODEL));
        assertFalse(two.allows(dir.resolve("third").toString(), MODEL));
    }

    /** As sd.cpp's parse_prompt_input: a marker is escaped by an odd number of backslashes, and its case matters. */
    @Test
    void textMayNotNameAFile() {
        for (String t : new String[] {"<image:a.png>", "a <image:/b> c", "<embedding:x>", "\\\\<image:a>", "\\<image:a> <image:b>",
                "<image:", "<<embedding:x>", "a\n<image:a>", "\\<image:<image:a>"}) {
            assertThrows(IllegalArgumentException.class, () -> new DiffusionModel.Request(t, 64, 64, 1, 1, 1), t);
            assertThrows(IllegalArgumentException.class, () -> new DiffusionModel.VideoRequest(t, 64, 64, 9, 8, 1, 1, 1), t);
            for (String key : new String[] {"prompt", "negative_prompt"}) {
                var extra = Map.<String, Object>of(key, t);
                var image = new DiffusionModel.Request("fine", 64, 64, 1, 1, 1, List.of(), extra);
                assertTrue(assertThrows(IllegalArgumentException.class, image::options).getMessage().startsWith(key), t);
                var video = new DiffusionModel.VideoRequest("fine", 64, 64, 9, 8, 1, 1, 1).withExtra(extra);
                assertThrows(IllegalArgumentException.class, () -> DiffusionModel.videoOptions(video), t);
            }
        }
        for (String t : new String[] {"", "an image: a cat", "<b>bold</b>", "\\<image:a>", "\\\\\\<embedding:a>", "< image:a>", "<IMAGE:a>", "<lora:x:1>"})
            assertDoesNotThrow(() -> new DiffusionModel.Request(t, 64, 64, 1, 1, 1).options(), t);
    }

    /** The callback itself, on a context: only one whose model file can't be opened, so nothing is loaded. */
    @Test
    void aNewModelHasItsFilesPolicyInstalled() {
        org.junit.jupiter.api.Assumptions.assumeTrue(libraryPresent(), "libstable-diffusion isn't built");
        var config = DiffusionModel.Config.builder().diffusionModel(model.toString()).build();
        try (var m = new DiffusionModel(config)) {
            m.denyAllForTest();
            var e = assertThrows(RuntimeException.class, () -> m.generate(new DiffusionModel.Request("a cat", 64, 64, 1, 1, 1)));
            assertTrue(e.getMessage().contains("denied"), e.getMessage());
        }
    }

    static boolean libraryPresent() {
        try { Sd.lastError(); return true; } catch (Throwable t) { return false; }
    }

    @Test
    void theUpcallRefusesWhatItCantReadRatherThanThrow() {
        var files = new FileAccess(Map.of("model_path", model.toString()));
        try (Arena a = Arena.ofConfined()) {
            assertTrue(files.onAccess(a.allocateFrom(model.toString()), MODEL, MemorySegment.NULL));
            assertFalse(files.onAccess(a.allocateFrom(other.toString()), MODEL, MemorySegment.NULL));
            assertFalse(files.onAccess(null, MODEL, MemorySegment.NULL));
        }
    }
}
