package org.liberationdata.fornax.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.GgufHeaderTest;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelFolders;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code fornax image --text-encoder} (#758): the replacement is checked against the set's own encoder from their
 * headers before anything loads, and takes its place among the files the engine is given. Small GGUF headers in a
 * temporary folder stand in for the models; nothing is downloaded or loaded.
 */
class TextEncoderOptionTest {
    @TempDir Path root;
    ByteArrayOutputStream err = new ByteArrayOutputStream();

    Path gguf(String name, String arch, long width, long layers) throws Exception {
        return Files.write(root.resolve(name), GgufHeaderTest.gguf("general.architecture", arch,
                arch + ".embedding_length", width, arch + ".block_count", layers, "general.type", "model"));
    }

    Models.Fetched klein() throws Exception {
        return new Models.Fetched("flux3-klein", ModelCatalog.require("flux3-klein"), Map.of(
                "diffusion_model", Files.writeString(root.resolve("dit.gguf"), "dit"),
                "vae", Files.writeString(root.resolve("vae.safetensors"), "vae"),
                "llm", gguf("Qwen3VL-4B-Instruct-Q4_K_M.gguf", "qwen3vl", 2560, 36)));
    }

    FornaxHub hub() {
        return FornaxHub.builder().cacheRoot(root.resolve("hub")).modelFolders(ModelFolders.none()).offline(true).build();
    }

    PrintStream errStream() { return new PrintStream(err, true, StandardCharsets.UTF_8); }

    @Test void aFineTuneOfTheSameShapeTakesTheEncodersPlace() throws Exception {
        Path tuned = gguf("tuned-Q8_0.gguf", "qwen3vl", 2560, 36);
        var files = Image.withEncoder(klein(), tuned.toString(), hub(), errStream());
        assertEquals(tuned, files.get("llm"));
        assertEquals(klein().files().get("diffusion_model"), files.get("diffusion_model"), "the rest as they were");
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("text encoder: tuned-Q8_0.gguf, in place of "
                + "Qwen3VL-4B-Instruct-Q4_K_M.gguf"), err.toString(StandardCharsets.UTF_8));
    }

    @Test void aSafetensorsEncoderOfTheSameShapeIsTaken() throws Exception {
        var json = new StringBuilder("{\"model.embed_tokens.weight\": {\"shape\": [10, 2560]}");
        for (int i = 0; i < 36; i++) json.append(", \"model.layers.").append(i).append(".a\": {\"shape\": [1]}");
        byte[] h = json.append('}').toString().getBytes(StandardCharsets.UTF_8);
        var b = java.nio.ByteBuffer.allocate(8 + h.length).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(h.length).put(h);
        Path st = Files.write(root.resolve("enc.safetensors"), b.array());
        assertEquals(st, Image.withEncoder(klein(), st.toString(), hub(), errStream()).get("llm"));
    }

    @Test void anotherModelIsRefusedNamingBothShapes() throws Exception {
        Path text = gguf("Qwen3-4B-Q8_0.gguf", "qwen3", 2560, 36);
        var e = assertThrows(Main.Failure.class, () -> Image.withEncoder(klein(), text.toString(), hub(), errStream()));
        assertTrue(e.getMessage().startsWith("Qwen3-4B-Q8_0.gguf doesn't fit in place of Qwen3VL-4B-Instruct-Q4_K_M.gguf: "
                + "it is qwen3, 2560 wide, 36 layers"), e.getMessage());
        assertTrue(e.getMessage().contains("flux3-klein needs a text encoder of the model it was trained with"), e.getMessage());
    }

    @Test void aFileThatIsNoModelIsRefused() throws Exception {
        Path notes = Files.writeString(root.resolve("notes.gguf"), "hello");
        var e = assertThrows(Main.Failure.class, () -> Image.withEncoder(klein(), notes.toString(), hub(), errStream()));
        assertTrue(e.getMessage().contains("isn't a text encoder Fornax4j can read"), e.getMessage());
    }

    @Test void anAliasOfAnotherKindIsRefusedBeforeAnyDownload() throws Exception {
        var e = assertThrows(Main.Failure.class, () -> Image.withEncoder(klein(), "kokoro", hub(), errStream()));
        assertTrue(e.getMessage().contains("image --text-encoder takes"), e.getMessage());
    }

    @Test void aVisionAliasGivesItsLanguageModelNotItsMmproj() throws Exception {
        var hub = hub();
        ModelsTest.put(hub.cacheRoot(), "Qwen/Qwen3-VL-4B-Instruct-GGUF", "Qwen3VL-4B-Instruct-Q4_K_M.gguf");
        ModelsTest.put(hub.cacheRoot(), "Qwen/Qwen3-VL-4B-Instruct-GGUF", "mmproj-Qwen3VL-4B-Instruct-Q8_0.gguf");
        Path cached = hub.cacheRoot().resolve("models--Qwen--Qwen3-VL-4B-Instruct-GGUF/snapshots/abc/Qwen3VL-4B-Instruct-Q4_K_M.gguf");
        Files.write(cached.toRealPath(), GgufHeaderTest.gguf("general.architecture", "qwen3vl",
                "qwen3vl.embedding_length", 2560L, "qwen3vl.block_count", 36L, "general.type", "model"));
        var files = Image.withEncoder(klein(), "qwen3-vl-4b", hub, errStream());
        assertEquals("Qwen3VL-4B-Instruct-Q4_K_M.gguf", files.get("llm").getFileName().toString());
    }

    @Test void aReferenceNotCachedOfflineIsRefusedBeforeAnyCheck() throws Exception {
        var e = assertThrows(Exception.class, () -> Image.withEncoder(klein(), "someone/Tuned-GGUF:Q8_0", hub(), errStream()));
        assertFalse(e instanceof IllegalStateException, e.toString());
        assertTrue(e.getMessage().contains("someone/Tuned-GGUF"), e.getMessage());
    }

    @Test void theOptionIsTakenAndInTheHelp() {
        assertTrue(Image.OPTIONS.contains("text-encoder"));
        assertTrue(Image.USAGE.contains("--text-encoder M"), Image.USAGE);
    }
}
