package org.fornax4j;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.function.Consumer;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/**
 * A service for the worker tests: echoes, streams, spins until cancelled, throws, and crashes the worker for real,
 * through libc (abort, and a write to an unmapped address), with no engine or model.
 */
public final class TestService implements WorkerService {
    private static final Linker LINKER = Linker.nativeLinker();
    private final int lanes;
    private final boolean slowClose, failingClose;
    /** The message a model fails with when its device was lost: the backend's own (patch 0025), passed on by the shim. */
    static final String DEVICE_LOST = "the model failed (rc=17): ggml_vulkan: the GPU device was lost; restart the application"
            + " (an isolation worker restarts itself)";
    /** What a load that finds the device lost fails with: an IllegalStateException, as LlamaModel's create throws. */
    static final String LOAD_LOST = "fornax_llama_create: ggml_vulkan: the GPU device was lost; restart the application"
            + " (an isolation worker restarts itself)";

    /**
     * config: a mode, "fail", "abort", "lanes:N" (N calls at once, as a model with slots runs them) or "slow-open:MS" (a
     * load that takes MS milliseconds), "lost" (a load that finds the device lost), "lostOnReload:PATH" (one whose load
     * in its second process finds the device lost; in its first and third it loads), "lostAbort" (a load that finds the
     * device lost, says so on standard error and aborts), or nothing.
     */
    public TestService(byte[] config) {
        String mode = config.length == 0 ? "" : new Wire.In(config).string();
        if (mode.startsWith("slow-open:")) {
            try { Thread.sleep(Long.parseLong(mode.substring(10))); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        lanes = mode.startsWith("lanes:") ? Integer.parseInt(mode.substring(6)) : 1;
        slowClose = mode.equals("slowClose");
        failingClose = mode.equals("failingClose");
        if (mode.equals("slow")) try { Thread.sleep(1500); } catch (InterruptedException e) { throw new IllegalStateException(e); }
        if (mode.equals("lost")) throw new IllegalStateException(LOAD_LOST);
        if (mode.startsWith("lostOnReload:")) {
            var marker = java.nio.file.Path.of(mode.substring(13));
            try {
                if (java.nio.file.Files.deleteIfExists(marker)) throw new IllegalStateException(LOAD_LOST);
                java.nio.file.Files.createFile(marker);
            } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        }
        if (mode.equals("fail")) throw new IllegalStateException("bad config");
        if (mode.equals("abort")) abort();  // a model that crashes its engine as it loads
        if (mode.equals("lostAbort")) {   // an engine that doesn't catch a lost device's throw: std::terminate prints it
            System.err.println("terminate called after throwing an instance of 'std::runtime_error'\n  what():  " + LOAD_LOST);
            abort();
        }
    }

    @Override public int lanes() { return lanes; }

    @Override public void close() {
        if (failingClose) throw new ModelFailedException("this model couldn't be freed");
        if (slowClose) try { Thread.sleep(1500); } catch (InterruptedException e) { throw new IllegalStateException(e); }
    }

    @Override public byte[] call(String method, byte[] args, Call call, Consumer<byte[]> events) {
        return switch (method) {
            case "echo" -> args;
            case "env" -> new Wire.Out().string(String.join("\n", System.getenv().keySet())).toBytes();
            case "var" -> new Wire.Out().string(System.getenv(new Wire.In(args).string())).toBytes();
            case "limits" -> {
                try { yield new Wire.Out().string(java.nio.file.Files.readString(java.nio.file.Path.of("/proc/self/limits"))).toBytes(); }
                catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
            }
            case "pid" -> new Wire.Out().longValue(ProcessHandle.current().pid()).toBytes();
            case "inherited" -> {   // what the worker's standard input is: the channel to its parent, passed by its launcher, or not
                try { yield new Wire.Out().string(String.valueOf(System.inheritedChannel())).toBytes(); }
                catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
            }
            case "sharedPayloads" -> new Wire.Out().longValue(Frames.SHARED_PAYLOADS.get()).toBytes();
            case "big" -> pattern(new Wire.In(args).integer());
            case "stream" -> {
                int n = new Wire.In(args).integer();
                for (int i = 0; i < n && !call.stopRequested(); i++) events.accept(new Wire.Out().integer(i).toBytes());
                yield new Wire.Out().string("done").toBytes();
            }
            case "spin" -> {
                events.accept(new Wire.Out().string("started").toBytes());
                long start = System.nanoTime();
                while (!call.stopRequested()) {
                    if (System.nanoTime() - start > 60_000_000_000L) throw new IllegalStateException("never cancelled");
                    Thread.onSpinWait();
                }
                yield new Wire.Out().string("stopped").toBytes();
            }
            case "throw" -> throw new IllegalArgumentException("bad argument: " + new Wire.In(args).string());
            case "modelFailed" -> throw new ModelFailedException("a computation in this model failed");
            case "deviceLost" -> throw new ModelFailedException(DEVICE_LOST);
            case "modelFailsLater" -> {
                try { Thread.sleep(500); } catch (InterruptedException e) { throw new IllegalStateException(e); }
                throw new ModelFailedException("a computation in this model failed");
            }
            case "streamThenModelFailed" -> {
                events.accept(new Wire.Out().integer(0).toBytes());
                throw new ModelFailedException("a computation in this model failed");
            }
            case "abort" -> { abort(); yield null; }
            case "segv" -> { segfault(); yield null; }
            case "exit" -> { Runtime.getRuntime().halt(3); yield null; }
            default -> throw new UnsupportedOperationException(method);
        };
    }

    /** n bytes of a pattern a test can check. */
    static byte[] pattern(int n) {
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) b[i] = (byte) (i * 31 + 7);
        return b;
    }

    /** libc abort(): SIGABRT, as a failed GGML_ASSERT does. */
    static void abort() {
        MethodHandle abort = LINKER.downcallHandle(LINKER.defaultLookup().find("abort").orElseThrow(), FunctionDescriptor.ofVoid());
        try { abort.invokeExact(); } catch (Throwable t) { throw new RuntimeException(t); }
    }

    /** libc memset on address 16: a SIGSEGV in native code, which the JVM can't recover from. */
    static void segfault() {
        MethodHandle memset = LINKER.downcallHandle(LINKER.defaultLookup().find("memset").orElseThrow(),
                FunctionDescriptor.of(ADDRESS, ADDRESS, JAVA_INT, JAVA_LONG));
        try { MemorySegment r = (MemorySegment) memset.invokeExact(MemorySegment.ofAddress(16), 0, 64L); }
        catch (Throwable t) { throw new RuntimeException(t); }
    }
}
