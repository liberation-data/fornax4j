package org.liberationdata.fornax.llama;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.LocalRuntime;
import org.liberationdata.fornax.api.ModelInfo;
import org.liberationdata.fornax.api.internal.SharedState;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.GgufHeaderTest;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelFolders;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Listing the catalogue's models reads no template (the catalogue declares their traits), so where no KV cache is sized
 * (a context of no known size) it doesn't load the engine library. Opening a GGUF by its path reads its chat template
 * through the library, and a listing sizes a chat model's KV cache through it, one slot or several, so they load it,
 * but neither starts a backend: a GPU's starts only with a model's load ({@code fornax_llama_backend_started}). In a JVM of its own, where nothing has loaded a model
 * before. With {@code fornax.isolation=process} the helper process reads them, and this JVM doesn't load the library at
 * all. Needs the built library; Linux, for {@code /proc/self/maps}.
 */
class ListingStartsNoBackendTest {
    @TempDir Path dir;

    /**
     * With the model's own context ({@code contextSize} 0), which this header doesn't say, there is no KV cache to size:
     * only the template read loads the library.
     */
    @Test
    void listingTheCataloguesLoadsNoLibraryAndOpeningOneStartsNoBackend() throws Exception {
        String out = listInAChild("-Dfornax.test.contextSize=0");
        assertTrue(out.contains("after listing: library=false"), "no template read for the catalogue's: " + out);
        assertTrue(out.contains("after: library=true backend=false"), "loaded to read the template, no backend: " + out);
        assertFalse(kvSized(out), "a context of no known size: sized by its file alone, no KV cache asked for: " + out);
    }

    /**
     * On one slot, a listing sizes a chat model with its KV cache for the default context too, read from the header
     * through the library: still no backend started.
     */
    @Test
    void listingWithOneSlotSizesTheKvCacheAndStartsNoBackend() throws Exception {
        String out = listInAChild();
        assertTrue(kvSized(out), "its KV cache asked for: " + out);
        assertTrue(out.contains("after listing: library=true"), "the header sized through the library: " + out);
        assertTrue(out.contains("after: library=true backend=false"), "no backend to size it: " + out);
    }

    /**
     * With fornax.isolation=process, the template is read in the helper process: this JVM doesn't load the library at
     * all, and lists the same.
     */
    @Test
    void underProcessIsolationListingLeavesTheLibraryOutOfThisJvm() throws Exception {
        String out = listInAChild("-Dfornax.isolation=process");
        assertTrue(out.contains("after: library=false"), "read in the helper, not here: " + out);
    }

    /** With fornax.isolation=process, the KV cache's size is read in the helper process too: still no library here. */
    @Test
    void underProcessIsolationKvSizingLeavesTheLibraryOutOfThisJvm() throws Exception {
        String out = listInAChild("-Dfornax.isolation=process", "-Dfornax.test.kvSizing=true");
        assertTrue(out.contains("kv: "), out);
        assertTrue(out.contains("after: library=false"), "read in the helper, not here: " + out);
    }

    /**
     * With slots, a listing sizes each chat model with its KV cache ({@code size_bytes}), read from the header through
     * the library: still no backend started.
     */
    @Test
    void listingWithSlotsSizesTheKvCacheAndStartsNoBackend() throws Exception {
        String out = listInAChild("-Dfornax.test.parallel=2");
        assertTrue(kvSized(out), "its KV cache asked for: " + out);
        assertTrue(out.contains("after: library=true backend=false"), "no backend to size it: " + out);
    }

    /** With slots and fornax.isolation=process, the listing's KV sizing is read in the helper: no library here. */
    @Test
    void underProcessIsolationListingWithSlotsLeavesTheLibraryOutOfThisJvm() throws Exception {
        String out = listInAChild("-Dfornax.isolation=process", "-Dfornax.test.parallel=2");
        assertTrue(kvSized(out), "its KV cache asked for: " + out);
        assertTrue(out.contains("after: library=false"), "read in the helper, not here: " + out);
    }

    /**
     * Whether the listing's {@code size_bytes} isn't its files' alone, and if not, that it is its files and the KV cache
     * its header says for the listing's slots ({@link #HEADER}: F16 keys and values in every layer, as the engine
     * estimates), exactly what a load would claim of the budget.
     */
    private static boolean kvSized(String out) {
        String line = out.lines().filter(l -> l.startsWith("sized: ")).findFirst().orElseThrow(() -> new AssertionError(out));
        String[] n = line.substring("sized: ".length()).split(" disk: ");
        long sized = Long.parseLong(n[0]), disk = Long.parseLong(n[1]);
        assertTrue(disk > 0, "on disk, so its files sized: " + out);
        if (sized == disk) return false;
        long tokens = Long.parseLong(out.lines().filter(l -> l.startsWith("kv tokens: ")).findFirst()
                .orElseThrow(() -> new AssertionError(out)).substring("kv tokens: ".length()));
        assertEquals(disk + 28 * tokens * 8 * (128 + 128) * 2, sized, "its files and its slots' KV cache: " + out);
        return true;
    }

    /**
     * A GGUF header with what the engine sizes a KV cache by: qwen3-0.6b's, without its template (so ChatML) or tensors.
     */
    private static final Object[] HEADER = {"general.architecture", "qwen3", "qwen3.block_count", 28L,
            "qwen3.embedding_length", 1024L, "qwen3.attention.head_count", 16L, "qwen3.attention.head_count_kv", 8L,
            "qwen3.attention.key_length", 128L, "qwen3.attention.value_length", 128L, "tokenizer.ggml.model", "gpt2"};

    /** Lists the models in a child JVM with {@code jvmArgs}, and checks what both kinds of listing share. */
    private String listInAChild(String... jvmArgs) throws Exception {
        String libs = System.getProperty("fornax.library.path");
        assumeTrue(libs != null && new File(libs, System.mapLibraryName("fornax_llama")).isFile(),
                "native library not built");
        assumeTrue(Files.isReadable(Path.of("/proc/self/maps")), "Linux only");
        Files.createDirectories(dir.resolve("models"));
        String file = ModelCatalog.require("qwen3-0.6b").parts().stream().filter(p -> p.role().equals("gguf")).findFirst()
                .orElseThrow().primary().file();
        Files.write(dir.resolve("models").resolve(file), GgufHeaderTest.gguf(HEADER));
        Files.write(dir.resolve("chat.gguf"), GgufHeaderTest.gguf(HEADER));   // not the catalogue's

        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-Dfornax.library.path=" + libs, "-Dfornax.allowCpu=true"));
        cmd.addAll(List.of(jvmArgs));
        cmd.addAll(List.of("-cp", System.getProperty("java.class.path"), Child.class.getName(), dir.toString()));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertTrue(p.waitFor(2, TimeUnit.MINUTES), "the child ended");
        System.out.println(out);
        assertEquals(0, p.exitValue(), out);
        assertTrue(out.contains("before: library=false"), "nothing loaded it before: " + out);
        String listed = out.lines().filter(l -> l.startsWith("listed: ")).findFirst().orElse("");
        assertTrue(listed.startsWith("listed: [ModelInfo[id=qwen3-0.6b, capabilities=["), out);
        assertEquals(Set.of("CHAT", "TOOLS", "THINKING", "DECIDE"),
                // the traits alone: a ModelInfo says its state, resident bytes and pin after them
                Set.of(listed.replaceAll(".*capabilities=\\[([^]]*)].*", "$1").split(", ")), "as the catalogue declares: " + out);
        // its header has no template, so ChatML, which has no tool-call format: tools through the generic format
        assertTrue(out.contains("opened: [CHAT, TOOLS, GENERIC_TOOLS, DECIDE]"), "its template read: " + out);
        return out;
    }

    /** Lists the models of a runtime over the model folder in args[0], and says what that loaded and started. */
    static final class Child {
        public static void main(String[] args) throws Exception {
            FornaxHub hub = FornaxHub.builder().cacheRoot(Path.of(args[0], "hf"))
                    .modelFolders(new ModelFolders(List.of(Path.of(args[0], "models")))).offline(true).token(null).build();
            try (var shared = new SharedState()) {
                var d = LocalRuntime.Settings.defaults(hub);
                int parallel = Integer.getInteger("fornax.test.parallel", 1);
                // 0: the model's own, which the header doesn't say, so no KV cache is sized
                int contextSize = Integer.getInteger("fornax.test.contextSize", d.contextSize());
                var settings = new LocalRuntime.Settings(d.hub(), d.budgetBytes(), d.idleTimeout(), contextSize, parallel,
                        d.models(), d.allowDownloads(), d.embeddings(), d.embeddingSha256(), d.wording(), d.pulls(), d.log());
                shared.get(LocalRuntime.class, () -> new LocalRuntime(settings));
                try (var provider = new LlamaProvider(shared)) {
                    System.out.println("before: library=" + libraryLoaded());
                    long t0 = System.nanoTime();
                    List<ModelInfo> listed = provider.models();
                    long t1 = System.nanoTime();
                    provider.models();
                    long t2 = System.nanoTime();
                    System.out.println("listed: " + listed);
                    System.out.println("kv tokens: " + settings.contextSize() * parallel);
                    System.out.println("sized: " + listed.getFirst().sizeBytes() + " disk: " + listed.getFirst().diskBytes());
                    System.out.printf("first listing %.1f ms, second %.2f ms%n", (t1 - t0) / 1e6, (t2 - t1) / 1e6);
                    System.out.println("after listing: library=" + libraryLoaded());
                    long t3 = System.nanoTime();
                    System.out.println("opened: " + provider.open(Path.of(args[0], "chat.gguf").toString()).capabilities());
                    System.out.printf("opened in %.1f ms (the library's load included)%n", (System.nanoTime() - t3) / 1e6);
                    if (Boolean.getBoolean("fornax.test.kvSizing")) {
                        Path gguf;
                        try (var files = Files.list(Path.of(args[0], "models"))) { gguf = files.findFirst().orElseThrow(); }
                        String kv;
                        try { kv = Long.toString(LlamaProvider.kvCacheBytes(gguf.toString(), 4096)); }
                        catch (IllegalStateException e) { kv = "unreadable (" + e.getMessage() + ")"; }
                        System.out.println("kv: " + kv);
                    }
                    System.out.println("after: library=" + libraryLoaded() + " backend=" + ChatTemplates.backendStarted());
                }
            }
        }

        private static boolean libraryLoaded() throws Exception {
            return Files.readString(Path.of("/proc/self/maps")).contains(System.mapLibraryName("fornax_llama"));
        }
    }
}
