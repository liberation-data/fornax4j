package org.fornax4j;

import org.fornax4j.internal.CpuPlacement;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Makes sure an engine built for a GPU has one, so it never drops to the CPU without anyone noticing: on Linux for
 * Vulkan, HIP and CUDA builds, and on Windows for Vulkan builds (#134).
 *
 * <p>An engine built for Vulkan, HIP or CUDA still loads on a machine with no usable GPU (no driver, or no access to
 * the device), and ggml then runs everything on the CPU: many times slower, with no error. So after such a library
 * loads, Fornax asks the GPU runtime how many GPUs it can use, the way the engine will, and when the answer is none it
 * refuses with an error that says what to install. {@code -Dfornax.allowCpu=true} (or {@code FORNAX_ALLOW_CPU=true})
 * runs on the CPU anyway, with a loud warning. When Fornax can't tell (an unexpected error from the runtime, or a
 * device list chosen with {@code GGML_VK_VISIBLE_DEVICES}), it lets the engine decide. A CPU-light model (a small
 * embedding model or reranker) isn't refused: it loads on the CPU, saying so ({@link #requireGpuFor}, #1436).
 *
 * <p>A Vulkan build also can't load at all without the Vulkan loader ({@code libvulkan.so.1}, or {@code vulkan-1.dll}
 * on Windows); that failure gets the same advice. On Windows the GPU driver installs the loader, and with the loader
 * but no driver Vulkan reports no device, so both come down to the same missing driver. macOS always has Metal, so
 * none of this runs there.
 */
final class GpuCheck {
    static final String DOCS = "https://fornax4j.org/docs/gpu-drivers/";
    static final String ALLOW_CPU = "fornax.allowCpu";

    /** The GPU runtime a library links, found in the library's file by the runtime's library name, or Metal's function. */
    enum Gpu {
        // Metal's "library" is the function a Metal build imports: the framework's own name is in other libraries too.
        VULKAN("Vulkan", "libvulkan.so.1", "vulkan-1.dll"), HIP("HIP (ROCm)", "libamdhip64.so", null),
        CUDA("CUDA", "libcuda", null), METAL("Metal", "MTLCreateSystemDefaultDevice", null), NONE("", null, null);

        final String label;
        final String soname;
        /** The runtime's DLL, for the runtimes checked on Windows (only Vulkan so far); null for the rest. */
        final String dll;

        Gpu(String label, String soname, String dll) {
            this.label = label;
            this.soname = soname;
            this.dll = dll;
        }

        /** The runtime's library, as this system names it. */
        String library(boolean windows) {
            return windows ? dll : soname;
        }
    }

    private static final Set<Gpu> passed = EnumSet.noneOf(Gpu.class);

    private GpuCheck() {}

    /**
     * The GPU runtime the library at {@code lib} links, or NONE (a CPU build, or a file Fornax can't read): an ELF
     * library names its runtime's soname, and a Windows DLL its runtime's DLL, in upper or lower case. Only a Mac
     * library (Mach-O) is searched for Metal's function, so an ELF library or DLL that names it is never Metal.
     */
    static Gpu linksTo(Path lib) {
        List<Gpu> gpus = new ArrayList<>();
        List<byte[]> names = new ArrayList<>();
        for (Gpu g : List.of(Gpu.VULKAN, Gpu.HIP, Gpu.CUDA, Gpu.METAL)) {
            gpus.add(g);
            names.add(g.soname.getBytes(StandardCharsets.US_ASCII));
            if (g.dll != null) {
                for (String dll : List.of(g.dll, g.dll.toUpperCase(Locale.ROOT))) {
                    gpus.add(g);
                    names.add(dll.getBytes(StandardCharsets.US_ASCII));
                }
            }
        }
        byte[][] needles = names.toArray(byte[][]::new);
        int longest = 0;
        for (byte[] n : needles) longest = Math.max(longest, n.length);
        byte[] buf = new byte[1 << 20];
        boolean mac = false;
        int kept = 0;                                  // the tail of the last chunk, for a name split across chunks
        try (var in = Files.newInputStream(lib)) {
            for (int n; (n = in.read(buf, kept, buf.length - kept)) > 0; ) {
                int end = kept + n;
                if (kept == 0) mac = machO(buf, end);
                for (int g = 0; g < needles.length; g++) if ((mac || gpus.get(g) != Gpu.METAL) && contains(buf, end, needles[g])) return gpus.get(g);
                kept = Math.min(longest - 1, end);
                System.arraycopy(buf, end - kept, buf, 0, kept);
            }
        } catch (IOException e) {
            return Gpu.NONE;
        }
        return Gpu.NONE;
    }

    /** Whether these, a file's first bytes, are a 64-bit Mach-O library's, or a universal one's. */
    private static boolean machO(byte[] buf, int end) {
        if (end < 4) return false;
        int magic = java.nio.ByteBuffer.wrap(buf).getInt();
        return magic == 0xCFFAEDFE || magic == 0xCAFEBABE;
    }

    private static boolean contains(byte[] buf, int end, byte[] needle) {
        outer:
        for (int i = 0; i + needle.length <= end; i++) {
            for (int j = 0; j < needle.length; j++) if (buf[i + j] != needle[j]) continue outer;
            return true;
        }
        return false;
    }

    /**
     * Throws an error that names the missing Vulkan loader when that's why the library at {@code lib} failed to open
     * ({@code failure}); returns otherwise, for the caller to rethrow {@code failure}.
     */
    static void explainLoadFailure(Path lib, IllegalArgumentException failure, Predicate<String> loadable, boolean windows) {
        if (!checked(Gpu.VULKAN, windows) || linksTo(lib) != Gpu.VULKAN) return;
        String loader = Gpu.VULKAN.library(windows);
        if (loadable.test(loader)) return;
        UnsatisfiedLinkError e = new UnsatisfiedLinkError("Fornax could not load " + lib.getFileName() + ": it runs on "
                + "Vulkan, and this machine has no Vulkan loader (" + loader + ").\n\n" + install(Gpu.VULKAN, windows));
        e.initCause(failure);
        throw e;
    }

    static void explainLoadFailure(Path lib, IllegalArgumentException failure) {
        explainLoadFailure(lib, failure, GpuCheck::loadable, isWindows());
    }

    /** Whether Fornax checks this runtime here: every one but Metal on Linux, Vulkan on Windows, none on macOS. */
    static boolean checked(Gpu gpu, boolean windows) {
        return windows ? gpu.dll != null : isLinux() && gpu != Gpu.METAL;
    }

    /**
     * After the library at {@code lib} loads: refuses (or, if allowed, warns) when it is a GPU build with no GPU, with
     * {@code shared}, the shared server's advice, said in place of the setting's ({@link #decide}); null elsewhere.
     * Whether the CPU is allowed is read then, as {@code fornax.allowCpu} is set now, and a GPU build let run on it is
     * recorded for the JVM's life ({@link NativesLatch#runOnCpu}).
     */
    static void requireGpu(Path lib, String shared) { requireGpu(lib, NativesLatch.JVM, shared); }

    /** {@link #requireGpu(Path, String)}, recording a run on the CPU in {@code latch}: the JVM's, or a test's. */
    static synchronized void requireGpu(Path lib, NativesLatch latch, String shared) {
        if (!isLinux() && !isWindows()) return;
        Gpu gpu = linksTo(lib);
        if (gpu == Gpu.NONE || !checked(gpu, isWindows()) || passed.contains(gpu)) return;
        OptionalInt gpus = counted(gpu);
        // a CPU-light model's load (#1436): let in, for the load to say where it runs (requireGpuFor), not passed, so
        // that the next model's load is decided for itself
        if (CpuPlacement.light() && gpus.isPresent() && gpus.getAsInt() == 0) return;
        decide(gpu, lib.getFileName().toString(), gpus, latch::runOnCpu, GpuCheck::warn, shared);
        passed.add(gpu);
    }

    /**
     * For one model's load on the library at {@code lib}, once the library is loaded (#1436): whether {@code model}
     * runs on the CPU for want of a GPU, as {@link #place} decides it, refusing it as {@link #decide} does where it
     * isn't CPU-light and the CPU isn't allowed. False for a CPU build, on macOS, with a GPU, or where Fornax can't tell.
     * {@code say} is told where a CPU-light model runs.
     */
    static synchronized boolean requireGpuFor(Path lib, String model, boolean cpuLight, NativesLatch latch, String shared,
            Consumer<String> say) {
        if (!isLinux() && !isWindows()) return false;
        Gpu gpu = linksTo(lib);
        if (gpu == Gpu.NONE || !checked(gpu, isWindows())) return false;
        OptionalInt gpus = counted(gpu);
        if (gpus.isEmpty() || gpus.getAsInt() > 0) return false;
        if (!cpuLight && passed.contains(gpu)) return true;    // let run on the CPU as the library loaded, and said so
        boolean onCpu = place(gpu, lib.getFileName().toString(), model, cpuLight, gpus, latch::runOnCpu, say,
                GpuCheck::warn, shared);
        if (!cpuLight) passed.add(gpu);
        return onCpu;
    }

    /**
     * Where one model's load runs, given how many usable GPUs the runtime reported (empty: it couldn't tell), and
     * whether the model is CPU-light ({@link org.fornax4j.hub.ModelSet.Kind#cpuLight(long)}): true for the CPU. With a
     * GPU, or where Fornax can't tell, on the GPU, saying nothing. With none, a CPU-light model on the CPU, {@code say}
     * told "{@code model}: {@value CpuPlacement#NO_GPU}"; any other refused, or let run on the CPU with a warning, as
     * {@link #decide} does.
     */
    static boolean place(Gpu gpu, String lib, String model, boolean cpuLight, OptionalInt gpus, BooleanSupplier runOnCpu,
            Consumer<String> say, Consumer<String> warn, String shared) {
        if (gpus.isEmpty() || gpus.getAsInt() > 0) return false;
        if (cpuLight) {
            say.accept(model + ": " + CpuPlacement.NO_GPU);
            return true;
        }
        decide(gpu, lib, gpus, runOnCpu, warn, shared);
        return true;
    }

    /** How many GPUs each runtime has, counted once a JVM ({@link #counter}): the answer doesn't change while it runs. */
    private static final Map<Gpu, OptionalInt> counts = new EnumMap<>(Gpu.class);

    /** What counts a runtime's GPUs: {@link #gpus}, or a test's. */
    static Function<Gpu, OptionalInt> counter = GpuCheck::gpus;

    private static OptionalInt counted(Gpu gpu) { return counts.computeIfAbsent(gpu, counter); }

    /** Forgets what was counted and passed: for a test that makes up the GPUs. */
    static synchronized void forget() {
        counts.clear();
        passed.clear();
    }

    private static void warn(String message) {
        System.getLogger(GpuCheck.class.getName()).log(System.Logger.Level.WARNING, message);
    }

    /** Refuses (throws) or warns, given how many usable GPUs the runtime reported; empty means it couldn't tell. */
    static void decide(Gpu gpu, String lib, OptionalInt gpus, boolean allowCpu, Consumer<String> warn) {
        decide(gpu, lib, gpus, () -> allowCpu, warn, null);
    }

    /** {@link #decide(Gpu, String, OptionalInt, BooleanSupplier, Consumer, String)}, the CPU allowed or not. */
    static void decide(Gpu gpu, String lib, OptionalInt gpus, boolean allowCpu, Consumer<String> warn, String shared) {
        decide(gpu, lib, gpus, () -> allowCpu, warn, shared);
    }

    /**
     * Refuses (throws) or warns, given how many usable GPUs the runtime reported (empty: it couldn't tell); with
     * {@code shared}, in the shared server, said in place of the variables to set: its config's keys and file (#1261);
     * null elsewhere. {@code runOnCpu} is asked only when there is no GPU: whether the CPU is allowed, recording that a
     * GPU build ran on it ({@link NativesLatch#runOnCpu}).
     */
    static void decide(Gpu gpu, String lib, OptionalInt gpus, BooleanSupplier runOnCpu, Consumer<String> warn,
            String shared) {
        if (gpus.isEmpty() || gpus.getAsInt() > 0) return;
        if (runOnCpu.getAsBoolean()) {
            String bar = "*".repeat(100);
            warn.accept("\n" + bar + "\n  FORNAX IS RUNNING ON THE CPU. No GPU was found for " + lib + ", which is built for "
                    + gpu.label + ".\n  Everything will be many times slower. It runs anyway because " + ALLOW_CPU
                    + " is set.\n  To use your GPU, install its driver: " + DOCS + "\n" + bar);
            return;
        }
        throw new UnsatisfiedLinkError("Fornax found no GPU for " + lib + ", which is built for " + gpu.label + ". Without "
                + "one, it would run on the CPU, many times slower, so it won't start.\n\n" + install(gpu)
                + "\n\n" + (shared != null ? shared
                : "To run on the CPU anyway, set -D" + ALLOW_CPU + "=true (or FORNAX_ALLOW_CPU=true)."));
    }

    /** What to install, and how to check, for this runtime on this system. */
    static String install(Gpu gpu) {
        return install(gpu, isWindows());
    }

    static String install(Gpu gpu, boolean windows) {
        if (windows && gpu == Gpu.VULKAN) {
            return """
                    Install your GPU maker's own driver, which includes Vulkan:
                      AMD:     AMD Software (Adrenalin Edition), from amd.com
                      NVIDIA:  the Game Ready or Studio driver, from nvidia.com
                      Intel:   the Arc and Iris Xe graphics driver, from intel.com
                    The basic display driver, or an old one from Windows Update, may have no Vulkan.
                    Then check that your GPU is listed:  vulkaninfo --summary
                    """ + guide();
        }
        return switch (gpu) {
            case VULKAN -> """
                    Install your GPU's Vulkan driver:
                      Fedora:          sudo dnf install vulkan-loader mesa-vulkan-drivers vulkan-tools
                      Ubuntu, Debian:  sudo apt install libvulkan1 mesa-vulkan-drivers vulkan-tools
                      Arch:            sudo pacman -S vulkan-icd-loader vulkan-tools vulkan-radeon   (vulkan-intel for Intel)
                      openSUSE:        sudo zypper install libvulkan1 vulkan-tools libvulkan_radeon  (libvulkan_intel for Intel)
                    NVIDIA: install NVIDIA's driver, which includes Vulkan.
                    Then check that your GPU is listed:  vulkaninfo --summary
                    """ + guide();
            case HIP -> """
                    Install ROCm for your GPU, and make sure your user can reach it (the render and video groups):
                      sudo usermod -aG render,video $USER    (then log in again)
                    Then check that your GPU is listed:  rocminfo
                    """ + guide();
            case CUDA -> """
                    Install NVIDIA's driver for your GPU.
                    Then check that your GPU is listed:  nvidia-smi
                    """ + guide();
            case METAL, NONE -> guide();
        };
    }

    private static String guide() {
        return "Step by step, for your system: " + DOCS;
    }

    static boolean allowCpu() {
        String v = System.getProperty(ALLOW_CPU, System.getenv("FORNAX_ALLOW_CPU"));
        return v != null && (v.equalsIgnoreCase("true") || v.equals("1"));
    }

    /** How many GPUs the runtime can use, as the engine will count them; empty when Fornax can't tell. */
    static OptionalInt gpus(Gpu gpu) {
        try {
            return switch (gpu) {
                case VULKAN -> vulkanGpus();
                case HIP -> hipGpus();
                case CUDA -> cudaGpus();
                case METAL, NONE -> OptionalInt.empty();
            };
        } catch (Throwable t) {
            return OptionalInt.empty();
        }
    }

    private static final Linker LINKER = Linker.nativeLinker();
    private static final int VK_ERROR_INCOMPATIBLE_DRIVER = -9;
    private static final int VK_ERROR_INITIALIZATION_FAILED = -3;
    private static final int VK_INTEGRATED_GPU = 1, VK_DISCRETE_GPU = 2;

    /** ggml's default: the integrated and discrete GPUs (not software renderers such as lavapipe). */
    private static OptionalInt vulkanGpus() throws Throwable {
        if (System.getenv("GGML_VK_VISIBLE_DEVICES") != null) return OptionalInt.empty();
        try (Arena arena = Arena.ofConfined()) {
            SymbolLookup vk = SymbolLookup.libraryLookup(Gpu.VULKAN.library(isWindows()), arena);
            MethodHandle create = handle(vk, "vkCreateInstance", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            MethodHandle enumerate = handle(vk, "vkEnumeratePhysicalDevices", FunctionDescriptor.of(ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            MethodHandle properties = handle(vk, "vkGetPhysicalDeviceProperties", FunctionDescriptor.ofVoid(
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            MethodHandle destroy = handle(vk, "vkDestroyInstance", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS));

            MemorySegment info = arena.allocate(64, 8);           // VkInstanceCreateInfo, all zero but sType
            info.set(ValueLayout.JAVA_INT, 0, 1);                 // VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO
            MemorySegment instanceOut = arena.allocate(ValueLayout.ADDRESS);
            int rc = (int) create.invokeExact(info, MemorySegment.NULL, instanceOut);
            if (rc == VK_ERROR_INCOMPATIBLE_DRIVER || rc == VK_ERROR_INITIALIZATION_FAILED) return OptionalInt.of(0);
            if (rc != 0) return OptionalInt.empty();
            MemorySegment instance = instanceOut.get(ValueLayout.ADDRESS, 0);
            try {
                MemorySegment count = arena.allocate(ValueLayout.JAVA_INT);
                if ((int) enumerate.invokeExact(instance, count, MemorySegment.NULL) != 0) return OptionalInt.empty();
                int n = count.get(ValueLayout.JAVA_INT, 0);
                if (n == 0) return OptionalInt.of(0);
                MemorySegment devices = arena.allocate(ValueLayout.ADDRESS, n);
                int got = (int) enumerate.invokeExact(instance, count, devices);
                if (got != 0 && got != 5) return OptionalInt.empty();     // 5: VK_INCOMPLETE
                n = count.get(ValueLayout.JAVA_INT, 0);
                MemorySegment props = arena.allocate(1024, 8);    // VkPhysicalDeviceProperties is 824 bytes
                int gpus = 0;
                for (int i = 0; i < n; i++) {
                    properties.invokeExact(devices.getAtIndex(ValueLayout.ADDRESS, i), props);
                    int type = props.get(ValueLayout.JAVA_INT, 16);    // after apiVersion, driverVersion, vendorID, deviceID
                    if (type == VK_INTEGRATED_GPU || type == VK_DISCRETE_GPU) gpus++;
                }
                return OptionalInt.of(gpus);
            } finally {
                destroy.invokeExact(instance, MemorySegment.NULL);
            }
        }
    }

    /** hipGetDeviceCount; no device (100) and an old driver (35) mean none. */
    private static OptionalInt hipGpus() throws Throwable {
        return runtimeCount(List.of("libamdhip64.so.7", "libamdhip64.so.6", "libamdhip64.so"), null, "hipGetDeviceCount");
    }

    /** The CUDA driver API's cuInit then cuDeviceGetCount; no driver at all means none. */
    private static OptionalInt cudaGpus() throws Throwable {
        if (!loadable("libcuda.so.1")) return OptionalInt.of(0);
        return runtimeCount(List.of("libcuda.so.1"), "cuInit", "cuDeviceGetCount");
    }

    private static OptionalInt runtimeCount(List<String> names, String init, String count) throws Throwable {
        String found = names.stream().filter(GpuCheck::loadable).findFirst().orElse(null);
        if (found == null) return OptionalInt.empty();
        try (Arena arena = Arena.ofConfined()) {
            SymbolLookup lib = SymbolLookup.libraryLookup(found, arena);
            if (init != null) {
                int rc = (int) handle(lib, init, FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)).invokeExact(0);
                if (rc == 100 || rc == 35) return OptionalInt.of(0);
                if (rc != 0) return OptionalInt.empty();
            }
            MemorySegment n = arena.allocate(ValueLayout.JAVA_INT);
            int rc = (int) handle(lib, count, FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS)).invokeExact(n);
            if (rc == 100 || rc == 35) return OptionalInt.of(0);
            return rc == 0 ? OptionalInt.of(n.get(ValueLayout.JAVA_INT, 0)) : OptionalInt.empty();
        }
    }

    private static MethodHandle handle(SymbolLookup lib, String name, FunctionDescriptor fd) {
        return LINKER.downcallHandle(lib.find(name).orElseThrow(), fd);
    }

    private static boolean loadable(String name) {
        try {
            SymbolLookup.libraryLookup(name, Arena.global());
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean isLinux() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("linux");
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");
    }
}
