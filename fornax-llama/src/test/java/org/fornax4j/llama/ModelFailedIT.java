package org.fornax4j.llama;

import org.fornax4j.Models;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.fornax4j.HfCache;
import org.fornax4j.ModelFailedException;
import org.fornax4j.ModelPool;
import org.fornax4j.llama.LlamaModel.Message;
import org.fornax4j.llama.LlamaModel.Mode;
import org.fornax4j.llama.LlamaModel.Options;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.Arena;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A throw out of a compute, through the Java API: the model fails, its close frees it, and it can be loaded again. Needs a
 * test build of the library (CMAKE_EXTRA and CXX with -DFORNAX_TEST_THROW, and CXX with -DFORNAX_GPU_TEST_COUNTER too),
 * which no release is: skipped with any other. On the CPU, so that nothing is ever left running.
 */
@Timeout(300)
@Models("qwen3-0.6b")
class ModelFailedIT {
    private static MethodHandle throwAt;
    private String gguf;

    @BeforeEach void theTestBuild() {
        Path lib = Path.of(System.getProperty("fornax.library.path", "none"), System.mapLibraryName("fornax_llama"));
        assumeTrue(Files.isRegularFile(lib), "no " + lib);
        if (throwAt == null) {
            var f = SymbolLookup.libraryLookup(lib, Arena.global()).find("fornax_llama_test_throw_at");
            assumeTrue(f.isPresent(), "not a test build");
            throwAt = Linker.nativeLinker().downcallHandle(f.get(), FunctionDescriptor.ofVoid(ValueLayout.JAVA_INT));
        }
        throwAt(0);
        var chat = HfCache.find("Qwen/Qwen3-0.6B-GGUF", "Qwen3-0.6B-Q8_0.gguf");
        assumeTrue(chat.isPresent(), "model not downloaded: hf download Qwen/Qwen3-0.6B-GGUF Qwen3-0.6B-Q8_0.gguf");
        gguf = chat.get().toString();
    }

    private static void throwAt(int n) {
        try { throwAt.invokeExact(n); } catch (Throwable t) { throw new AssertionError(t); }
    }

    /** The nth compute, copy or wait throws, in this process or the caller's. */
    private static void anyAt(int n) {
        var f = SymbolLookup.libraryLookup(Path.of(System.getProperty("fornax.library.path"), System.mapLibraryName("fornax_llama")), Arena.global())
                .find("fornax_llama_test_any_at").orElseThrow();
        try { Linker.nativeLinker().downcallHandle(f, FunctionDescriptor.ofVoid(ValueLayout.JAVA_INT)).invokeExact(n); }
        catch (Throwable t) { throw new AssertionError(t); }
    }

    private static Options tokens(int n) { return Options.DEFAULT.withTemperature(0).withSeed(1).withMaxTokens(n); }

    private static final Options SHORT = tokens(4);

    private static String ask(LlamaModel m) { return m.complete("The sky is", SHORT, null).text(); }

    @Test void theCallFailsThenEveryOtherAndCloseReturns() {
        try (var other = new LlamaModel(gguf, 0, 512)) {
            var m = new LlamaModel(gguf, 0, 512);
            String before = ask(m);
            assertFalse(m.failed());
            throwAt(2);
            assertThrows(ModelFailedException.class, () -> ask(m));
            assertTrue(m.failed());
            assertThrows(ModelFailedException.class, () -> ask(m));
            assertThrows(ModelFailedException.class, () -> m.chat(List.of(Message.user("hi")), SHORT));
            assertEquals(before, ask(other), "another model in the process is as it was");
            m.close();
            assertFalse(m.keepsMemory(), "its close freed it");
            m.close();
            try (var again = new LlamaModel(gguf, 0, 512)) { assertEquals(before, ask(again), "and it loads again"); }
        }
    }

    /** A consumer that throws, in a call whose compute then throws too, mustn't hide that the model has failed. */
    @Test void aConsumersExceptionDoesntHideIt() {
        try (var m = new LlamaModel(gguf, 0, 512)) {
            assertThrows(ModelFailedException.class, () -> m.complete("The sky is", tokens(8), p -> throwAt(1)));
            assertTrue(m.failed());
        }
    }

    @Test void withSlotsEveryRequestRunningOrQueuedFails() {
        try (var m = new LlamaModel(gguf, 0, 512, 2)) {
            ask(m);
            throwAt(3);
            List<CompletableFuture<LlamaModel.Result>> all = new ArrayList<>();
            for (int i = 0; i < 5; i++) all.add(m.completeAsync("The sky is", List.of(), tokens(64)));
            for (var f : all) {
                var e = assertThrows(CompletionException.class, f::join);
                assertInstanceOf(ModelFailedException.class, e.getCause());
            }
            assertTrue(m.failed());
            assertThrows(ModelFailedException.class, () -> ask(m));
        }
    }

    @Models("qwen3-embedding-0.6b")
    @Test void anEmbeddingModel() {
        var w = LlamaModel.Weights.QWEN3_EMBEDDING_0_6B;
        var file = HfCache.find(w.repo, w.modelFile);
        assumeTrue(file.isPresent(), "no " + w);
        try (var m = new LlamaModel(file.get().toString(), 0, 512, Mode.EMBED)) {
            m.embed("a");
            throwAt(1);
            assertThrows(ModelFailedException.class, () -> m.embed("a"));
            assertThrows(ModelFailedException.class, () -> m.embed("x ".repeat(300)), "refused before its context grows");
            assertTrue(m.failed());
        }
    }

    /** Each failed model is freed, so the pool loads it again as often as it fails, and the new one answers as the first did. */
    @Test void aPoolLoadsItAnewEachTime() {
        try (var pool = new ModelPool(1L << 40, null)) {
            String before = null;
            for (int i = 0; i < 3; i++) {
                try (var l = pool.acquire("it", 1, () -> new LlamaModel(gguf, 0, 512))) {
                    String now = ask(l.model());
                    if (before != null) assertEquals(before, now);
                    before = now;
                    throwAt(1);
                    assertThrows(ModelFailedException.class, () -> ask(l.model()));
                }
            }
            try (var l = pool.acquire("it", 1, () -> new LlamaModel(gguf, 0, 512))) { assertEquals(before, ask(l.model())); }
        }
    }

    /**
     * A GPU failure that only a count says (Metal's, moved by hand here, on the call's own thread inside the call): the
     * model fails as for a throw, and isn't taken for a lost device, whose cause no test hook can note.
     */
    @Test void aCountedGpuFailureFailsItToo() {
        try (var m = new LlamaModel(gguf, 0, 512)) {
            var e = assertThrows(ModelFailedException.class, () -> m.complete("The sky is", tokens(8), p -> gpuFail()));
            assertTrue(e.getMessage().startsWith("the model failed (rc=17): "), e.getMessage());
            assertFalse(e.deviceLost());
            assertTrue(m.failed());
            assertThrows(ModelFailedException.class, () -> ask(m));
        }
    }

    private static void gpuFail() {
        var lib = SymbolLookup.libraryLookup(Path.of(System.getProperty("fornax.library.path"), System.mapLibraryName("fornax_llama")), Arena.global());
        try { Linker.nativeLinker().downcallHandle(lib.find("fornax_llama_test_gpu_fail").orElseThrow(), FunctionDescriptor.ofVoid()).invokeExact(); }
        catch (Throwable t) { throw new AssertionError(t); }
    }

    /** Arms the throw in a worker's own copy of the library. */
    public static final class Arm implements org.fornax4j.WorkerService {
        public Arm(byte[] config) {
            if (config.length > 1) { anyAt(config[1]); return; }
            var f = SymbolLookup.libraryLookup(Path.of(System.getProperty("fornax.library.path"), System.mapLibraryName("fornax_llama")), Arena.global())
                    .find("fornax_llama_test_throw_at").orElseThrow();
            try { Linker.nativeLinker().downcallHandle(f, FunctionDescriptor.ofVoid(ValueLayout.JAVA_INT)).invokeExact((int) config[0]); }
            catch (Throwable t) { throw new AssertionError(t); }
        }
        @Override public byte[] call(String m, byte[] a, org.fornax4j.Call c, java.util.function.Consumer<byte[]> e) { return a; }
        @Override public void close() {}
    }

    private static void arm(LlamaModel m, int n) { m.worker().open(Arm.class.getName(), new byte[]{(byte) n}).close(); }

    @Test void anIsolatedModelsWorkerIsEndedAndTheNextCallLoadsItAgain() {
        try (var m = LlamaModel.isolated(gguf, null, 0, 512)) {
            String before = ask(m);
            long pid = m.worker().pid();
            arm(m, 2);
            assertThrows(ModelFailedException.class, () -> ask(m));
            assertFalse(m.failed());
            assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "the memory went with it");
            assertEquals(before, ask(m));
            assertNotEquals(pid, m.worker().pid());
        }
    }

    @Test void anIsolatedModelWithSlots() {
        try (var m = LlamaModel.isolated(gguf, 0, 512, 2)) {
            String before = ask(m);
            arm(m, 3);
            List<CompletableFuture<LlamaModel.Result>> all = new ArrayList<>();
            for (int i = 0; i < 2; i++) all.add(m.completeAsync("The sky is", List.of(), tokens(64)));
            for (var f : all) assertThrows(CompletionException.class, f::join);
            assertFalse(m.failed());
            assertEquals(before, ask(m));
        }
    }

    /** A close whose own wait fails (another model lost the device) keeps what it holds, which a pool must count. */
    @Test void aCloseThatFailsKeepsItsMemory() {
        for (int slots = 1; slots <= 2; slots++) {
            var m = new LlamaModel(gguf, 0, 512, slots);
            ask(m);
            anyAt(1);
            m.close();
            anyAt(0);
            assertTrue(m.keepsMemory(), slots + " slots: it keeps its memory, which a pool must count");
            assertTrue(m.failed(), slots + " slots");
        }
        var m = new LlamaModel(gguf, 0, 512);
        ask(m);
        m.close();
        assertFalse(m.keepsMemory(), "one that was freed hasn't");
        assertFalse(m.failed());
    }

    /** A failed model's close frees it too, slots or not. */
    @Test void aFailedModelsCloseFreesIt() {
        for (int slots = 1; slots <= 2; slots++) {
            var m = new LlamaModel(gguf, 0, 512, slots);
            ask(m);
            throwAt(1);
            assertThrows(ModelFailedException.class, () -> ask(m));
            m.close();
            assertTrue(m.failed());
            assertFalse(m.keepsMemory(), slots + " slots");
        }
    }

    @Test void aWorkerKeepingOnesMemoryIsEnded() {
        try (var w = new org.fornax4j.Worker("close", org.fornax4j.Worker.Options.DEFAULT)) {
            var s = w.open(LlamaService.class.getName(), LlamaService.config(gguf, null, Mode.CHAT, 0, 512, 1, true));
            s.invoke("info", new byte[0]);
            long pid = w.pid();
            w.open(Arm.class.getName(), new byte[] {0, 1}).close();
            s.close();
            assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
        }
    }
}
