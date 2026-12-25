package org.fornax4j;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.List;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** Programs the forked-JVM tests run. They use libc rather than an engine, so they need no models or Fornax natives. */
final class ForkedMains {
    private static final Linker LINKER = Linker.nativeLinker();

    private static MethodHandle libc(String name, FunctionDescriptor fd) {
        return LINKER.downcallHandle(LINKER.defaultLookup().find(name).orElseThrow(), fd);
    }

    /**
     * qsort with a comparator upcall that throws, the way a throwing token consumer did. "raw": the exception escapes
     * the upcall, and the JVM dies. "guarded": the comparator does what Fornax's upcalls do (catch, record in the Call,
     * return normally), and the exception is thrown after qsort returns.
     */
    static final class ThrowingUpcall {
        static final IllegalStateException BOOM = new IllegalStateException("consumer failed");
        static volatile Call call;

        static int raw(MemorySegment a, MemorySegment b) { throw BOOM; }

        static int guarded(MemorySegment a, MemorySegment b) {
            try {
                throw BOOM;
            } catch (Throwable t) {
                call.fail(t);
                return 0;
            }
        }

        public static void main(String[] args) throws Throwable {
            MethodHandle qsort = libc("qsort", FunctionDescriptor.ofVoid(ADDRESS, JAVA_LONG, JAVA_LONG, ADDRESS));
            MethodHandle cmp = MethodHandles.lookup().findStatic(ThrowingUpcall.class, args[0],
                    MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class));
            try (var model = new ModelThread("qsort", () -> {}); Arena arena = Arena.ofConfined()) {
                MemorySegment stub = LINKER.upcallStub(cmp, FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS), arena);
                MemorySegment ints = arena.allocateFrom(JAVA_INT, 3, 1, 2);
                try {
                    model.run(c -> {
                        call = c;
                        try { qsort.invokeExact(ints, 3L, 4L, stub); } catch (Throwable t) { throw new RuntimeException(t); }
                        return null;
                    });
                    System.out.println("no exception");
                } catch (IllegalStateException e) {
                    System.out.println("surfaced=" + (e == BOOM ? 1 : 0));
                }
            }
            System.out.println("alive=1");
        }
    }

    /**
     * Virtual threads making native calls that each take 300 ms (usleep, standing in for a generation), with one
     * carrier thread, while a heartbeat virtual thread wakes every 5 ms. "blocking": the calls run on the virtual
     * threads (ModelThread.run, as the blocking model methods do) and pin the carrier. "async": they go through
     * ModelThread.submit and the virtual threads wait on the futures. Prints the heartbeat's longest gap.
     */
    static final class Pinning {
        public static void main(String[] args) throws Exception {
            MethodHandle usleep = libc("usleep", FunctionDescriptor.of(JAVA_INT, JAVA_INT));
            java.util.function.Function<Call, Integer> generation = c -> {
                try { return (int) usleep.invokeExact(300_000); } catch (Throwable t) { throw new RuntimeException(t); }
            };
            boolean async = args[0].equals("async");
            try (var model = new ModelThread("fake", () -> {})) {
                if (async) model.submit(generation).join();  // start the model thread outside the measurement
                var stop = new java.util.concurrent.atomic.AtomicBoolean();
                var maxGap = new java.util.concurrent.atomic.AtomicLong();
                Thread heartbeat = Thread.ofVirtual().start(() -> {
                    long last = System.nanoTime();
                    while (!stop.get()) {
                        try { Thread.sleep(5); } catch (InterruptedException e) { return; }
                        long now = System.nanoTime();
                        maxGap.accumulateAndGet((now - last) / 1_000_000, Math::max);
                        last = now;
                    }
                });
                Thread.sleep(100);
                long start = System.nanoTime();
                List<Thread> callers = new ArrayList<>();
                for (int i = 0; i < 4; i++)
                    callers.add(Thread.ofVirtual().start(() -> {
                        if (async) model.submit(generation).join();
                        else model.run(generation);
                    }));
                for (Thread t : callers) t.join();
                long total = (System.nanoTime() - start) / 1_000_000;
                stop.set(true);
                heartbeat.join();
                System.out.println("parallelism=" + System.getProperty("jdk.virtualThreadScheduler.parallelism"));
                System.out.println("totalMs=" + total);
                System.out.println("maxGapMs=" + maxGap.get());
            }
        }
    }

    /** Starts a worker (args "passed": through a launcher that passes it its channel), prints its pid, and dies without closing it: the worker must go too. */
    static final class WorkerParent {
        public static void main(String[] args) {
            var w = args.length > 0 && args[0].equals("passed") ? new Worker("orphan", Worker.Options.DEFAULT, new ChannelPassingLauncher(false))
                    : new Worker("orphan", Worker.Options.DEFAULT);
            w.open(TestService.class.getName(), null);
            System.out.println("worker=" + w.pid());
            System.out.flush();
            Runtime.getRuntime().halt(0);
        }
    }

    private ForkedMains() {}

    /**
     * The natives' latch (#1273) in a JVM of its own, as nothing can undo it in the tests' one, over a natives jar on
     * the classpath with fornax_a and fornax_b for two backends. "load-first": fornax_a found with cpu asked for, then
     * fornax_b with vulkan asked for, then a require of vulkan and one of cpu. "require-first": a config's require of
     * cpu with the CPU allowed, then fornax_a found, then a require of vulkan. Prints each file, property and refusal,
     * a line each.
     */
    static final class LatchedNatives {
        public static void main(String[] args) {
            if (args[0].equals("load-first")) {
                System.setProperty("fornax.backend", "cpu");
                System.out.println(NativeLibrary.find("fornax_a"));
                System.setProperty("fornax.backend", "vulkan");
                System.out.println(NativeLibrary.find("fornax_b"));
                System.out.println(refusal(() -> NativeLibrary.require("vulkan", null, "the config", "lib", "cpu")));
                System.out.println(refusal(() -> NativeLibrary.require("cpu", null, "the config", "lib", "cpu")));
                System.out.println(System.getProperty(org.fornax4j.api.SharedLocations.SERVER_PROPERTY));
            } else if (args[0].equals("neutral-first")) {
                System.out.println(NativeLibrary.find("fornax_n"));
                try {
                    NativeLibrary.find("fornax_missing");
                } catch (UnsatisfiedLinkError e) {
                    System.out.println("not found");
                }
                System.out.println(refusal(() -> NativeLibrary.require("vulkan", true, "the config", "lib", "cpu")));
                System.out.println(NativeLibrary.find("fornax_a"));
            } else {
                NativeLibrary.require("cpu", true, "the config", "the config's library-path", "the config's allow-cpu");
                System.out.println(System.getProperty("fornax.backend") + " " + System.getProperty("fornax.allowCpu")
                        + " " + System.getProperty(org.fornax4j.api.SharedLocations.SERVER_PROPERTY));
                System.out.println(NativeLibrary.find("fornax_a"));
                System.out.println(NativeLibrary.sharedLibraryAdvice());
                System.out.println(refusal(() -> NativeLibrary.require("vulkan", true, "another", null, null)));
            }
        }

        private static String refusal(Runnable r) {
            try {
                r.run();
                return "not refused";
            } catch (IllegalStateException e) {
                return e.getMessage();
            }
        }
    }

    /** BundledNatives.find for the library named, from a natives jar on the classpath; prints the file it gives. */
    static final class FindNatives {
        public static void main(String[] args) {
            System.out.println(BundledNatives.find(args[0]).orElseThrow());
        }
    }
}
