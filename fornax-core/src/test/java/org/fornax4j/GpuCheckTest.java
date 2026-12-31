package org.fornax4j;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class GpuCheckTest {
    /** How a Mac library begins. */
    private static final byte[] MACH_O = {(byte) 0xCF, (byte) 0xFA, (byte) 0xED, (byte) 0xFE};

    @TempDir Path dir;

    private Path lib(String name, byte[]... parts) throws IOException {
        Path p = dir.resolve(name);
        try (var out = Files.newOutputStream(p)) { for (byte[] part : parts) out.write(part); }
        return p;
    }

    private static byte[] ascii(String s) { return s.getBytes(StandardCharsets.US_ASCII); }

    @Test
    void seesWhichGpuRuntimeALibraryLinks() throws IOException {
        assertEquals(GpuCheck.Gpu.VULKAN, GpuCheck.linksTo(lib("a.so", ascii("\0libm.so.6\0libvulkan.so.1\0"))));
        assertEquals(GpuCheck.Gpu.HIP, GpuCheck.linksTo(lib("b.so", ascii("\0libhipblas.so.3\0libamdhip64.so.7\0"))));
        assertEquals(GpuCheck.Gpu.CUDA, GpuCheck.linksTo(lib("c.so", ascii("\0libcudart.so.12\0"))));
        assertEquals(GpuCheck.Gpu.NONE, GpuCheck.linksTo(lib("d.so", ascii("\0libm.so.6\0libgomp.so.1\0"))));
        assertEquals(GpuCheck.Gpu.NONE, GpuCheck.linksTo(dir.resolve("missing.so")));
    }

    @Test
    void saysTheRuntimeALibraryIsBuiltForInWords() throws IOException {
        assertEquals(Optional.of("Vulkan"), NativeLibrary.gpuRuntime(lib("v.so", ascii("\0libvulkan.so.1\0"))));
        assertEquals(Optional.of("HIP (ROCm)"), NativeLibrary.gpuRuntime(lib("h.so", ascii("\0libamdhip64.so.7\0"))));
        assertEquals(Optional.of("Metal"), NativeLibrary.gpuRuntime(lib("m.dylib", MACH_O, ascii("\0_MTLCreateSystemDefaultDevice\0"))));
        assertEquals(Optional.empty(), NativeLibrary.gpuRuntime(lib("c.so", ascii("\0libm.so.6\0"))));
        assertEquals(Optional.empty(), NativeLibrary.gpuRuntime(dir.resolve("missing.so")));
    }

    @Test
    void aLibraryThatNamesMetalsFunctionIsMetalOnlyOnAMac() throws IOException {
        byte[] metal = ascii("\0_MTLCreateSystemDefaultDevice\0"), gap = new byte[(1 << 20) + 5];
        assertEquals(GpuCheck.Gpu.NONE, GpuCheck.linksTo(lib("a.so", ascii("\177ELF"), metal)));
        // a chunk or more before the runtime it does link, which would otherwise go unchecked
        assertEquals(GpuCheck.Gpu.VULKAN, GpuCheck.linksTo(lib("b.so", ascii("\177ELF"), metal, gap, ascii("\0libvulkan.so.1\0"))));
        assertEquals(GpuCheck.Gpu.VULKAN, GpuCheck.linksTo(lib("c.dll", ascii("MZ"), metal, gap, ascii("\0vulkan-1.dll\0"))));
        assertEquals(GpuCheck.Gpu.METAL, GpuCheck.linksTo(lib("d.dylib", MACH_O, gap, metal)));
        assertEquals(GpuCheck.Gpu.METAL, GpuCheck.linksTo(lib("e.dylib", MACH_O, new byte[(1 << 20) - 4 - 10], metal)));
        assertEquals(GpuCheck.Gpu.METAL, GpuCheck.linksTo(lib("f.dylib", new byte[] {(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE}, metal)));
    }

    @Test
    void aFileTooShortToBeALibraryLinksNothing() throws IOException {
        for (int n = 0; n < 4; n++) assertEquals(GpuCheck.Gpu.NONE, GpuCheck.linksTo(lib("s" + n, java.util.Arrays.copyOf(MACH_O, n))));
    }

    @Test
    void neverChecksForMetal() {
        assertEquals(false, GpuCheck.checked(GpuCheck.Gpu.METAL, false));
        assertEquals(false, GpuCheck.checked(GpuCheck.Gpu.METAL, true));
    }

    @Test
    void seesThatAWindowsDllRunsOnVulkan() throws IOException {
        assertEquals(GpuCheck.Gpu.VULKAN, GpuCheck.linksTo(lib("a.dll", ascii("KERNEL32.dll\0vulkan-1.dll\0"))));
        assertEquals(GpuCheck.Gpu.VULKAN, GpuCheck.linksTo(lib("b.dll", ascii("KERNEL32.dll\0VULKAN-1.DLL\0"))));
        assertEquals(GpuCheck.Gpu.NONE, GpuCheck.linksTo(lib("c.dll", ascii("KERNEL32.dll\0msvcrt.dll\0"))));
    }

    @Test
    void checksVulkanOnWindowsAndEveryRuntimeOnLinux() {
        assertTrue(GpuCheck.checked(GpuCheck.Gpu.VULKAN, true));
        assertEquals(false, GpuCheck.checked(GpuCheck.Gpu.HIP, true));
        assertEquals(false, GpuCheck.checked(GpuCheck.Gpu.CUDA, true));
        boolean linux = System.getProperty("os.name").toLowerCase().startsWith("linux");
        for (GpuCheck.Gpu gpu : List.of(GpuCheck.Gpu.VULKAN, GpuCheck.Gpu.HIP, GpuCheck.Gpu.CUDA))
            assertEquals(linux, GpuCheck.checked(gpu, false), gpu.name());
    }

    @Test
    void namesTheMissingVulkanLoaderOnWindows() throws IOException {
        Path vulkan = lib("fornax_llama.dll", ascii("vulkan-1.dll"));
        IllegalArgumentException failure = new IllegalArgumentException("Cannot open library");
        UnsatisfiedLinkError e = assertThrows(UnsatisfiedLinkError.class, () -> GpuCheck.explainLoadFailure(vulkan, failure, n -> false, true));
        assertTrue(e.getMessage().contains("no Vulkan loader (vulkan-1.dll)"), e.getMessage());
        assertTrue(e.getMessage().contains("AMD Software (Adrenalin Edition)"), e.getMessage());
        assertTrue(!e.getMessage().contains("sudo"), e.getMessage());
        assertSame(failure, e.getCause());
        assertDoesNotThrow(() -> GpuCheck.explainLoadFailure(vulkan, failure, n -> true, true));
        // A CPU build, and a runtime Windows isn't checked for, rethrow the loader's own error.
        Path cpu = lib("fornax_tts.dll", ascii("KERNEL32.dll"));
        Path hip = lib("fornax_sd.dll", ascii("libamdhip64.so"));
        assertDoesNotThrow(() -> GpuCheck.explainLoadFailure(cpu, failure, n -> false, true));
        assertDoesNotThrow(() -> GpuCheck.explainLoadFailure(hip, failure, n -> false, true));
    }

    @Test
    void givesWindowsItsOwnVulkanAdvice() {
        String advice = GpuCheck.install(GpuCheck.Gpu.VULKAN, true);
        assertTrue(advice.contains("NVIDIA") && advice.contains("Intel") && advice.contains("vulkaninfo --summary"), advice);
        assertTrue(advice.contains(GpuCheck.DOCS), advice);
        assertTrue(!advice.contains("dnf") && !advice.contains("apt"), advice);
    }

    /**
     * A Vulkan loader with no driver behind it, as on a Windows machine whose GPU driver has no Vulkan: the loader
     * reports no driver, and Fornax counts no GPU. Simulated on Linux by pointing the loader at no driver manifest, in a
     * JVM of its own (the loader reads the variables once).
     */
    @Test
    void aVulkanLoaderWithNoDriverMeansNoGpu() throws Exception {
        assumeTrue(System.getProperty("os.name").toLowerCase().startsWith("linux"));
        assumeTrue(loads("libvulkan.so.1"));
        ProcessBuilder pb = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"), VulkanProbe.class.getName());
        pb.environment().remove("GGML_VK_VISIBLE_DEVICES");
        pb.environment().put("VK_ICD_FILENAMES", dir.resolve("none.json").toString());
        pb.environment().put("VK_DRIVER_FILES", dir.resolve("none.json").toString());
        pb.environment().remove("VK_ADD_DRIVER_FILES");   // added on top of VK_DRIVER_FILES, so it would bring a driver back
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertEquals(0, p.waitFor(), out);
        assertTrue(out.endsWith("gpus=OptionalInt[0]"), out);
    }

    /** Prints what {@link GpuCheck#gpus} says about Vulkan, for {@link #aVulkanLoaderWithNoDriverMeansNoGpu}. */
    static final class VulkanProbe {
        public static void main(String[] args) {
            System.out.println("gpus=" + GpuCheck.gpus(GpuCheck.Gpu.VULKAN));
        }
    }

    @Test
    void seesTheRuntimeAcrossAChunkBoundary() throws IOException {
        assertEquals(GpuCheck.Gpu.VULKAN, GpuCheck.linksTo(lib("e.so", new byte[(1 << 20) - 5], ascii("libvulkan.so.1"))));
    }

    @Test
    void refusesToRunAGpuBuildWithNoGpu() {
        UnsatisfiedLinkError e = assertThrows(UnsatisfiedLinkError.class,
                () -> GpuCheck.decide(GpuCheck.Gpu.VULKAN, "libfornax_llama.so", OptionalInt.of(0), false, m -> {}));
        assertTrue(e.getMessage().contains("Fornax found no GPU for libfornax_llama.so, which is built for Vulkan"), e.getMessage());
        assertTrue(e.getMessage().contains("sudo dnf install vulkan-loader mesa-vulkan-drivers vulkan-tools"), e.getMessage());
        assertTrue(e.getMessage().contains("vulkaninfo --summary"), e.getMessage());
        assertTrue(e.getMessage().contains(GpuCheck.DOCS), e.getMessage());
        assertTrue(e.getMessage().contains("-Dfornax.allowCpu=true"), e.getMessage());
    }

    /**
     * In the shared server (#1261), the refusal names its config's library-path and allow-cpu keys and their file, not
     * the variables, which no app's environment gives it; and a library that fails to load says the same.
     */
    @Test
    void inTheSharedServerTheRefusalNamesTheConfigsKeys() {
        var l = new org.fornax4j.api.SharedLocations(Path.of("/d"), "the default", Path.of("/c"), "the default",
                List.of(), "the default", null, List.of(), "the default", null, null,
                java.net.URI.create("https://huggingface.co"), "the default", false, "the default", java.util.Map.of(),
                "the default", null,
                Path.of("/home/jb/.config/fornax4j/shared-server.properties"));
        String shared = l.libraryPathAdvice() + "\n\n" + l.allowCpuAdvice();
        UnsatisfiedLinkError e = assertThrows(UnsatisfiedLinkError.class, () -> GpuCheck.decide(GpuCheck.Gpu.VULKAN,
                "libfornax_llama.so", OptionalInt.of(0), false, m -> {}, shared));
        assertTrue(e.getMessage().endsWith(shared), e.getMessage());
        assertTrue(e.getMessage().contains("library-path in /home/jb/.config/fornax4j/shared-server.properties"), e.getMessage());
        assertTrue(e.getMessage().contains("allow-cpu = true in /home/jb/.config/fornax4j/shared-server.properties"),
                e.getMessage());
        assertTrue(!e.getMessage().contains("FORNAX_ALLOW_CPU"), e.getMessage());

        assertEquals(null, NativeLibrary.sharedLibraryAdvice(), "not the shared server: nothing added");
        // a worker of the shared server's is marked so by the -D it is given (#1273), and reads its locations again:
        // the tests' account's (TestAccountHome); the server itself says what its require recorded (NativesLatchTest)
        System.setProperty(org.fornax4j.api.SharedLocations.SERVER_PROPERTY, "true");
        try {
            assertEquals(org.fornax4j.api.SharedLocations.resolve().libraryPathAdvice(),
                    NativeLibrary.sharedLibraryAdvice());
        } finally {
            System.clearProperty(org.fornax4j.api.SharedLocations.SERVER_PROPERTY);
        }
    }

    @Test
    void warnsLoudlyWhenTheCpuIsAllowed() {
        List<String> warnings = new ArrayList<>();
        GpuCheck.decide(GpuCheck.Gpu.HIP, "libstable-diffusion.so", OptionalInt.of(0), true, warnings::add);
        assertEquals(1, warnings.size());
        assertTrue(warnings.getFirst().contains("FORNAX IS RUNNING ON THE CPU"), warnings.getFirst());
        assertTrue(warnings.getFirst().contains("HIP (ROCm)"), warnings.getFirst());
    }

    @Test
    void staysQuietWithAGpuOrWhenItCantTell() {
        List<String> warnings = new ArrayList<>();
        assertDoesNotThrow(() -> GpuCheck.decide(GpuCheck.Gpu.VULKAN, "x.so", OptionalInt.of(1), false, warnings::add));
        assertDoesNotThrow(() -> GpuCheck.decide(GpuCheck.Gpu.VULKAN, "x.so", OptionalInt.empty(), false, warnings::add));
        assertEquals(List.of(), warnings);
    }

    @Test
    void namesTheMissingVulkanLoader() throws IOException {
        assumeTrue(System.getProperty("os.name").toLowerCase().startsWith("linux"));
        Path vulkan = lib("libfornax_llama.so", ascii("libvulkan.so.1"));
        IllegalArgumentException failure = new IllegalArgumentException("Cannot open library");
        UnsatisfiedLinkError e = assertThrows(UnsatisfiedLinkError.class, () -> GpuCheck.explainLoadFailure(vulkan, failure, n -> false, false));
        assertTrue(e.getMessage().contains("no Vulkan loader (libvulkan.so.1)"), e.getMessage());
        assertTrue(e.getMessage().contains("sudo apt install libvulkan1 mesa-vulkan-drivers"), e.getMessage());
        assertSame(failure, e.getCause());
    }

    @Test
    void leavesOtherLoadFailuresAlone() throws IOException {
        Path vulkan = lib("libfornax_sd.so", ascii("libvulkan.so.1"));
        Path cpu = lib("libfornax_tts.so", ascii("libm.so.6"));
        IllegalArgumentException failure = new IllegalArgumentException("Cannot open library");
        assertDoesNotThrow(() -> GpuCheck.explainLoadFailure(vulkan, failure, n -> true, false));
        assertDoesNotThrow(() -> GpuCheck.explainLoadFailure(cpu, failure, n -> false, false));
    }

    @Test
    void asksVulkanHowManyGpusItHas() throws IOException {
        assumeTrue(System.getProperty("os.name").toLowerCase().startsWith("linux"));
        assumeTrue(loads("libvulkan.so.1"));
        assumeTrue(System.getenv("GGML_VK_VISIBLE_DEVICES") == null);
        OptionalInt gpus = GpuCheck.gpus(GpuCheck.Gpu.VULKAN);
        assertTrue(gpus.isPresent(), "the probe couldn't tell");
        boolean renderNode;
        try (var nodes = Files.list(Path.of("/dev/dri")).filter(p -> p.getFileName().toString().startsWith("renderD"))) {
            renderNode = nodes.findAny().isPresent();
        } catch (IOException e) {
            renderNode = false;
        }
        if (!renderNode) assertEquals(0, gpus.getAsInt(), "no GPU device, yet Vulkan counted a GPU (llvmpipe?)");
    }

    @Test
    void noCudaDriverMeansNoGpu() {
        assumeTrue(System.getProperty("os.name").toLowerCase().startsWith("linux"));
        assumeTrue(!loads("libcuda.so.1"));
        assertEquals(OptionalInt.of(0), GpuCheck.gpus(GpuCheck.Gpu.CUDA));
    }

    @Test
    void allowsTheCpuOnlyWhenAskedTo() {
        assumeTrue(System.getenv("FORNAX_ALLOW_CPU") == null);
        String before = System.getProperty(GpuCheck.ALLOW_CPU);
        try {
            System.clearProperty(GpuCheck.ALLOW_CPU);
            assertEquals(false, GpuCheck.allowCpu());
            for (String yes : List.of("true", "TRUE", "1")) {
                System.setProperty(GpuCheck.ALLOW_CPU, yes);
                assertTrue(GpuCheck.allowCpu(), yes);
            }
            for (String no : List.of("false", "0", "yes")) {
                System.setProperty(GpuCheck.ALLOW_CPU, no);
                assertEquals(false, GpuCheck.allowCpu(), no);
            }
        } finally {
            if (before == null) System.clearProperty(GpuCheck.ALLOW_CPU);
            else System.setProperty(GpuCheck.ALLOW_CPU, before);
        }
    }

    @Test
    void leavesACpuBuildAlone() throws IOException {
        Path cpu = lib("libfornax_cpu.so", ascii("\0libm.so.6\0libgomp.so.1\0"));
        assertDoesNotThrow(() -> GpuCheck.requireGpu(cpu, null));
    }

    @Test
    void refusesAGpuBuildOnlyWhenTheRuntimeFindsNoGpu() throws IOException {
        assumeTrue(System.getProperty("os.name").toLowerCase().startsWith("linux"));
        assumeTrue(System.getenv("FORNAX_ALLOW_CPU") == null);
        Path vulkan = lib("libfornax_gpu.so", ascii("\0libvulkan.so.1\0"));
        String before = System.getProperty(GpuCheck.ALLOW_CPU);
        // the setting read live, as the JVM's latch reads it, but a run on the CPU recorded in a latch of the test's own
        var latch = new NativesLatch(() -> null, GpuCheck::allowCpu, (k, v) -> {});
        try {
            System.clearProperty(GpuCheck.ALLOW_CPU);
            if (GpuCheck.gpus(GpuCheck.Gpu.VULKAN).equals(OptionalInt.of(0))) {
                UnsatisfiedLinkError e = assertThrows(UnsatisfiedLinkError.class,
                        () -> GpuCheck.requireGpu(vulkan, latch, null));
                assertTrue(e.getMessage().contains("Fornax found no GPU for libfornax_gpu.so"), e.getMessage());
            } else {
                assertDoesNotThrow(() -> GpuCheck.requireGpu(vulkan, latch, null));
            }
            System.setProperty(GpuCheck.ALLOW_CPU, "true");
            assertDoesNotThrow(() -> GpuCheck.requireGpu(vulkan, latch, null));
            System.clearProperty(GpuCheck.ALLOW_CPU);
            assertDoesNotThrow(() -> GpuCheck.requireGpu(vulkan, latch, null),
                    "a runtime that passed once is not checked again");
        } finally {
            if (before == null) System.clearProperty(GpuCheck.ALLOW_CPU);
            else System.setProperty(GpuCheck.ALLOW_CPU, before);
        }
    }

    @Test
    void nativeLibraryExplainsOrRethrowsALoadFailure() throws IOException {
        assumeTrue(System.getProperty("os.name").toLowerCase().startsWith("linux"));
        Path broken = lib("libfornax_broken.so", ascii("not an ELF file, but it names libvulkan.so.1"));
        String property = "fornax.fornax_broken_test.lib";
        System.setProperty(property, broken.toString());
        try {
            Class<? extends Throwable> expected = loads("libvulkan.so.1") ? IllegalArgumentException.class : UnsatisfiedLinkError.class;
            assertThrows(expected, () -> NativeLibrary.load("fornax_broken_test"));
            assertThrows(expected, () -> NativeLibrary.loadWithoutGpuCheck("fornax_broken_test"), "explained the same");
        } finally {
            System.clearProperty(property);
        }
    }

    /**
     * A real library that names CUDA's, on a machine without CUDA: {@link NativeLibrary#load} refuses it as a GPU build
     * with no GPU, {@link NativeLibrary#loadWithoutGpuCheck} opens it.
     */
    @Test
    void loadWithoutGpuCheckSkipsTheCheck() throws IOException {
        assumeTrue(System.getProperty("os.name").toLowerCase().startsWith("linux"));
        assumeTrue(!loads("libcuda.so.1") && !GpuCheck.allowCpu());
        Path zlib = List.of("/usr/lib64/libz.so.1", "/lib/x86_64-linux-gnu/libz.so.1", "/usr/lib/libz.so.1").stream()
                .map(Path::of).filter(Files::isRegularFile).findFirst().orElse(null);
        assumeTrue(zlib != null, "no zlib to copy");
        Path cuda = lib("libfornax_cuda.so", Files.readAllBytes(zlib), ascii("\0libcuda.so.1\0"));
        assumeTrue(GpuCheck.linksTo(cuda) == GpuCheck.Gpu.CUDA);
        String property = "fornax.fornax_cuda_test.lib";
        System.setProperty(property, cuda.toString());
        try {
            UnsatisfiedLinkError e = assertThrows(UnsatisfiedLinkError.class, () -> NativeLibrary.load("fornax_cuda_test"));
            assertTrue(e.getMessage().contains("Fornax found no GPU for libfornax_cuda.so"), e.getMessage());
            assertDoesNotThrow(() -> NativeLibrary.loadWithoutGpuCheck("fornax_cuda_test"));
        } finally {
            System.clearProperty(property);
        }
    }

    private static boolean loads(String name) {
        try {
            java.lang.foreign.SymbolLookup.libraryLookup(name, java.lang.foreign.Arena.global());
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    // ---- CPU-light models (#1436) ----

    /** On a machine with no GPU, a CPU-light model runs on the CPU, and its load says so, naming it. */
    @Test
    void withNoGpuACpuLightModelRunsOnTheCpuAndSaysSo() {
        List<String> said = new ArrayList<>(), warned = new ArrayList<>();
        assertTrue(GpuCheck.place(GpuCheck.Gpu.VULKAN, "libfornax_llama.so", "bge-m3-q8_0.gguf", true, OptionalInt.of(0),
                () -> false, said::add, warned::add, null));
        assertEquals(List.of("bge-m3-q8_0.gguf: running on the CPU: no GPU found"), said);
        assertEquals(List.of(), warned, "no warning, and nothing refused");
    }

    /** A model that isn't CPU-light is refused there with today's error, word for word. */
    @Test
    void withNoGpuAModelThatIsntCpuLightIsRefusedAsBefore() {
        String today = assertThrows(UnsatisfiedLinkError.class, () -> GpuCheck.decide(GpuCheck.Gpu.VULKAN,
                "libfornax_llama.so", OptionalInt.of(0), false, m -> {})).getMessage();
        List<String> said = new ArrayList<>();
        UnsatisfiedLinkError e = assertThrows(UnsatisfiedLinkError.class, () -> GpuCheck.place(GpuCheck.Gpu.VULKAN,
                "libfornax_llama.so", "Qwen3-4B-Instruct-2507-Q4_K_M.gguf", false, OptionalInt.of(0), () -> false,
                said::add, m -> {}, null));
        assertEquals(today, e.getMessage());
        assertEquals(List.of(), said);
    }

    /** With fornax.allowCpu, any model runs on the CPU, with today's warning. */
    @Test
    void allowCpuStillRunsAnyModelOnTheCpu() {
        List<String> said = new ArrayList<>(), warned = new ArrayList<>();
        assertTrue(GpuCheck.place(GpuCheck.Gpu.HIP, "libfornax_llama.so", "Qwen3-4B-Instruct-2507-Q4_K_M.gguf", false,
                OptionalInt.of(0), () -> true, said::add, warned::add, null));
        assertEquals(1, warned.size());
        assertTrue(warned.getFirst().contains("FORNAX IS RUNNING ON THE CPU"), warned.getFirst());
        assertEquals(List.of(), said);
    }

    /** With a GPU, or where Fornax can't tell, every model runs on the GPU, and nothing is said. */
    @Test
    void withAGpuEveryModelRunsOnIt() {
        List<String> said = new ArrayList<>(), warned = new ArrayList<>();
        for (boolean light : List.of(true, false))
            for (OptionalInt gpus : List.of(OptionalInt.of(1), OptionalInt.empty()))
                assertEquals(false, GpuCheck.place(GpuCheck.Gpu.VULKAN, "libfornax_llama.so", "m.gguf", light, gpus,
                        () -> false, said::add, warned::add, null), light + " " + gpus);
        assertEquals(List.of(), said);
        assertEquals(List.of(), warned);
    }

    /**
     * With no GPU, a GPU build's library loads for a CPU-light model's load, which runs on the CPU and says so; a load
     * of any other model after it is still refused with today's error, though the library is loaded; and without the
     * CPU-light model's load first, the library is refused as before.
     */
    @Test
    void withNoGpuTheLibraryLoadsForACpuLightModelOnlyAndAnotherModelAfterIsRefused() throws IOException {
        assumeTrue(System.getProperty("os.name").toLowerCase().startsWith("linux"));
        assumeTrue(!GpuCheck.allowCpu());
        Path vulkan = lib("libfornax_light.so", ascii("\0libvulkan.so.1\0"));
        var latch = new NativesLatch(() -> null, () -> false, (k, v) -> {});
        var counter = GpuCheck.counter;
        GpuCheck.counter = g -> OptionalInt.of(0);
        GpuCheck.forget();
        try {
            assertThrows(UnsatisfiedLinkError.class, () -> GpuCheck.requireGpu(vulkan, latch, null), "as before");
            assertDoesNotThrow(() -> org.fornax4j.internal.CpuPlacement.light(() -> {
                GpuCheck.requireGpu(vulkan, latch, null);
                return null;
            }));
            List<String> said = new ArrayList<>();
            assertTrue(GpuCheck.requireGpuFor(vulkan, "bge-m3-q8_0.gguf", true, latch, null, said::add));
            assertEquals(List.of("bge-m3-q8_0.gguf: running on the CPU: no GPU found"), said);
            UnsatisfiedLinkError e = assertThrows(UnsatisfiedLinkError.class,
                    () -> GpuCheck.requireGpuFor(vulkan, "Qwen3-4B.gguf", false, latch, null, said::add));
            assertTrue(e.getMessage().startsWith("Fornax found no GPU for libfornax_light.so, which is built for Vulkan"),
                    e.getMessage());
            assertEquals(false, latch.ranOnCpu(), "a CPU-light model's run isn't the CPU allowed");
        } finally {
            GpuCheck.counter = counter;
            GpuCheck.forget();
        }
    }

    /**
     * With a GPU, a CPU-light model's load goes to the GPU as any other's does, its library loaded as any other's, and
     * nothing is said of the CPU.
     */
    @Test
    void withAGpuACpuLightModelsLoadGoesToTheGpu() throws IOException {
        assumeTrue(System.getProperty("os.name").toLowerCase().startsWith("linux"));
        Path vulkan = lib("libfornax_light_gpu.so", ascii("\0libvulkan.so.1\0"));
        var latch = new NativesLatch(() -> null, () -> false, (k, v) -> {});
        var counter = GpuCheck.counter;
        GpuCheck.counter = g -> OptionalInt.of(1);
        GpuCheck.forget();
        try {
            assertDoesNotThrow(() -> org.fornax4j.internal.CpuPlacement.light(() -> {
                GpuCheck.requireGpu(vulkan, latch, null);
                return null;
            }));
            List<String> said = new ArrayList<>();
            assertFalse(GpuCheck.requireGpuFor(vulkan, "bge-m3-q8_0.gguf", true, latch, null, said::add));
            assertFalse(GpuCheck.requireGpuFor(vulkan, "Qwen3-4B.gguf", false, latch, null, said::add));
            assertEquals(List.of(), said);
            assertFalse(latch.ranOnCpu());
        } finally {
            GpuCheck.counter = counter;
            GpuCheck.forget();
        }
    }

    @Test
    void givesEachRuntimeItsOwnAdvice() {
        assertTrue(GpuCheck.install(GpuCheck.Gpu.HIP).contains("rocminfo"));
        assertTrue(GpuCheck.install(GpuCheck.Gpu.CUDA).contains("nvidia-smi"));
    }
}
