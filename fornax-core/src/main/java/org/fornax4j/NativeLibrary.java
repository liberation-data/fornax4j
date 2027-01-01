package org.fornax4j;

import org.fornax4j.gpu.GpuGate;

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
import java.util.List;
import java.util.Optional;

/**
 * Finds and binds one of Fornax's native libraries.
 *
 * <p>Search order for {@code libNAME.so} ({@code libNAME.dylib} on macOS, {@code NAME.dll} on Windows):
 * <ol>
 *   <li>system property {@code fornax.NAME.lib}: an exact file path</li>
 *   <li>each directory in system property {@code fornax.library.path}</li>
 *   <li>each directory in env {@code FORNAX_LIBRARY_PATH}</li>
 *   <li>a Fornax natives jar on the classpath ({@code org.fornax4j:fornax-natives-<os>-<arch>-<backend>}), unpacked to
 *   a per-version cache directory ({@link BundledNatives}); with several backends there, {@code -Dfornax.backend} or {@code FORNAX_BACKEND}
 *   picks one, else Metal, CUDA, HIP, Vulkan, CPU in that order. The first engine library a JVM loads fixes its
 *   backend for the JVM's life, as a library loads once a process: its later libraries come from the same backend's
 *   natives ({@link #require}). Set {@code -Dfornax.cache.dir} (or
 *   {@code FORNAX_CACHE_DIR}) to move the cache; by default it is {@code ~/.cache/fornax}, {@code ~/Library/Caches/fornax} or
 *   {@code %LOCALAPPDATA%\fornax\cache}</li>
 * </ol>
 * The paths of steps 1 to 3 must be absolute, and the platform's own search (LD_LIBRARY_PATH and the like) isn't used: a
 * library is code that runs in this process, and which one must not depend on the directory it is started in.
 *
 * <p>On Linux, a library built for a GPU (Vulkan, HIP, CUDA), and on Windows one built for Vulkan, refuses to start
 * on a machine where that GPU runtime finds no GPU, since its engine would otherwise run on the CPU without a word,
 * and says what to install. A CPU-light
 * model's load is let in there, to run on the CPU and say so ({@link #requireGpuFor}). Set
 * {@code -Dfornax.allowCpu=true} (or {@code FORNAX_ALLOW_CPU=true}) to run on the CPU anyway, read as each library
 * loads. Once a GPU build has run on the CPU so, that stays allowed for the JVM's life: the library stays loaded
 * ({@link #require}). See {@link GpuCheck}.
 *
 * <p>Before the first library loads, Fornax sets the engines' tunables that it gives a default to, as environment
 * variables the engines read (an existing environment variable always wins):
 * <ul>
 *   <li>{@code fornax.gpu.graphs} (default {@code false}): ggml's CUDA/HIP graph capture. ROCm schedules a HIP graph
 *   recursively, one stack frame per node, which overflows a JVM thread's stack on large models (LTX), so it is off.
 *   Sets {@code GGML_CUDA_DISABLE_GRAPHS}.</li>
 *   <li>{@code fornax.vulkan.maxNodesPerSubmit} (no default): graph nodes per Vulkan submission. Lower it (8) when long
 *   submissions hit the GPU driver's timeout. Sets {@code GGML_VK_MAX_NODES_PER_SUBMIT}.</li>
 *   <li>{@code fornax.gpu.submitBudgetMs} (default {@code 300}): the GPU time, in ms, one Vulkan submission may take.
 *   ggml times its submissions and sizes them to fit, and records a single op longer than that (a large matmul,
 *   convolution or im2col) in pieces with the same output, so no submission nears the GPU driver's timeout (amdgpu's
 *   is 2 s). {@code 0} turns it off. Sets {@code GGML_VK_SUBMIT_BUDGET_MS}.</li>
 *   <li>{@code fornax.onnxruntime.telemetry} (default {@code false}): ONNX Runtime's telemetry. Microsoft's own builds
 *   (1.29 on) send trace events to Microsoft by default, Linux and macOS included, and only a variable read as the
 *   library initialises stops all of them. Sets {@code ORT_DISABLE_TELEMETRY}.</li>
 * </ul>
 */
public final class NativeLibrary {
    private static final Linker LINKER = Linker.nativeLinker();

    private final String name;
    private final SymbolLookup lookup;
    private final Path path;
    private volatile Boolean gpuBuild;   // read from the file on first ask

    private NativeLibrary(String name, SymbolLookup lookup, Path path) {
        this.name = name;
        this.lookup = lookup;
        this.path = path;
    }

    /**
     * Whether this library is built for a GPU: it links a GPU runtime (Vulkan, HIP, CUDA or Metal), as its file says
     * ({@link #gpuRuntime}). False for a CPU build ({@code fornax.backend=cpu}), whose engine computes on the CPU, so its
     * calls take no turn of a {@link GpuGate}. Read from the file once, on the first ask.
     */
    public boolean gpuBuild() {
        Boolean g = gpuBuild;
        if (g == null) gpuBuild = g = GpuCheck.linksTo(path) != GpuCheck.Gpu.NONE;
        return g;
    }

    /**
     * Sets the engines' tunables (above) now, as {@link #load} does before the first library loads. For a library
     * loaded some other way than {@link #load} (ONNX Runtime's): call it before the library is opened ({@code dlopen}),
     * since a library may read its variables as it initialises.
     *
     * <p>It runs once per process, under a lock. {@code setenv} (glibc's and macOS's alike) isn't guaranteed safe
     * against a {@code getenv} running at the same moment in another thread; the JVM reads its environment once, at
     * start-up, so what could race is native code already loaded in another thread reading a variable in that
     * instant. That is the same exposure the engines' tunables have always had, and why they are set once, early,
     * and never changed after.
     */
    public static void applyTunables() {
        Tunables.apply();
    }

    /**
     * Library {@code name}, found ({@link #find}) and opened, and made sure a GPU build has a GPU ({@link GpuCheck}).
     * The first library opened this way fixes this JVM's backend ({@link #require}); finding a file opens nothing, and
     * a library that fails to open fixes nothing.
     */
    public static NativeLibrary load(String name) {
        Tunables.apply();
        NativeLibrary lib = openAndRecord(name);
        GpuCheck.requireGpu(lib.path, sharedAdvice());
        return lib;
    }

    /**
     * Where a model loaded on this library runs, decided for each load (#1436): true when it runs on the CPU for want of
     * a GPU. A GPU build on a machine whose GPU runtime finds no GPU runs a CPU-light model
     * ({@link org.fornax4j.hub.ModelSet.Kind#cpuLight(long)}) on the CPU, and logs "{@code model}: running on the CPU:
     * no GPU found"; it refuses any other model as {@link #load} refuses the library, unless {@code fornax.allowCpu}
     * lets it run there too. False for a CPU build, on macOS, with a GPU, and where Fornax can't tell. Bind the library
     * for a CPU-light model's load with {@link org.fornax4j.internal.CpuPlacement#light}, so that its first load, if
     * this is it, lets it in.
     *
     * @param model the model's name, as the log says it
     * @throws UnsatisfiedLinkError for a model that isn't CPU-light, with no GPU, the CPU not allowed
     */
    public boolean requireGpuFor(String model, boolean cpuLight) {
        return GpuCheck.requireGpuFor(path, model, cpuLight, NativesLatch.JVM, sharedAdvice(),
                message -> System.getLogger(NativeLibrary.class.getName()).log(System.Logger.Level.INFO, message));
    }

    /**
     * Library {@code name}, found and opened as {@link #load} does, but without its GPU check ({@link GpuCheck}): for a
     * process that only reads files through the library and runs no model on it, where the check would reach the GPU
     * driver for nothing. fornax-llama's header reader uses it, in the helper process that reads GGUF headers under
     * {@code fornax.isolation=process}. Don't run a model on a library opened this way: on a machine without a usable
     * GPU, a GPU build would run it on the CPU without a word.
     */
    public static NativeLibrary loadWithoutGpuCheck(String name) {
        Tunables.apply();
        return openAndRecord(name);
    }

    /**
     * Library {@code name}, found and opened, and its backend recorded as this JVM's if none was before
     * ({@link NativesLatch#opened}), under the latch's lock, so that a {@link #require} lands before the find or after
     * the record, never between the backend chosen and the library opened. Nothing is recorded if it fails to open.
     */
    private static NativeLibrary openAndRecord(String name) {
        synchronized (NativesLatch.JVM) {
            BundledNatives.Found found = found(name);
            NativeLibrary lib = openUnchecked(name, found.path());
            NativesLatch.JVM.opened(found.backend());
            return lib;
        }
    }

    /**
     * The file of library {@code name}, wherever {@link #load} would take it from: {@link #locate}'s places first, then
     * a natives jar on the classpath, extracted to the cache, of the backend this JVM's natives load with. A lookup,
     * not a load: it records nothing ({@link #require}). For a library loaded some other way than {@link #load} (ONNX
     * Runtime's): call {@link #applyTunables} before opening it.
     *
     * @throws UnsatisfiedLinkError if it is nowhere, saying where it was looked for
     */
    public static Path find(String name) {
        return found(name).path();
    }

    /** {@link #find}, with the backend of the natives jar the file was taken from: null for any other place. */
    private static BundledNatives.Found found(String name) {
        Optional<Path> located = locate(name);
        if (located.isPresent()) return new BundledNatives.Found(located.get(), null);
        return fromJar(name).orElseThrow(() -> new UnsatisfiedLinkError(notFound(name, System.mapLibraryName(name),
                searchDirs(), BundledNatives.platform(System.getProperty("os.name"), System.getProperty("os.arch")))));
    }

    /**
     * The file a natives jar on the classpath has of library {@code name}, extracted to the cache, of the backend this
     * JVM's natives load with ({@link NativesLatch#current}): the one they first loaded with, or before any has
     * loaded, the one its settings name now. For a look at the file, as {@link MemoryCheck} takes: nothing is
     * recorded. Empty when no jar has it.
     */
    static Optional<Path> bundled(String name) {
        return fromJar(name).map(BundledNatives.Found::path);
    }

    /** {@link #bundled}, with the backend the file was taken from: {@link #find}'s last step. */
    private static Optional<BundledNatives.Found> fromJar(String name) {
        NativesLatch.Choice choice = NativesLatch.JVM.current();
        try {
            return BundledNatives.find(name, choice.backend());
        } catch (UnsatisfiedLinkError e) {
            if (choice.named() || choice.backend() == null) throw e;
            UnsatisfiedLinkError u = new UnsatisfiedLinkError(e.getMessage() + " This JVM's natives are "
                    + choice.backend() + "'s, the backend its first library was taken from: natives load once per "
                    + "JVM, so its others are taken from the same backend.");
            u.initCause(e);
            throw u;
        }
    }

    /**
     * The folder holding a set of libraries that a natives jar on the classpath carries for every backend, under
     * {@code org/fornax4j/natives/<os>-<arch>/}, with {@code list} beside them naming each, as {@code natives.sha256}
     * does ({@code <sha256> <size> <name>} a line): ffmpeg's libraries and fornax-av's shim. They are extracted together
     * to the cache, as one library is by {@link #find}, so each finds the others beside it, and each is checked against
     * the list's size and SHA-256 every time. Empty when no jar on the classpath has {@code list} for this platform.
     *
     * @throws UnsatisfiedLinkError if the jar lacks a library it lists, one doesn't match the list, or the cache can't be written
     */
    public static Optional<Path> bundledSet(String list) {
        return BundledNatives.set(list);
    }

    /**
     * The GPU runtime the library file at {@code path} is built for: "Vulkan", "HIP (ROCm)", "CUDA" or "Metal". Read from
     * the file, without loading it. Empty for a CPU build, or a file that can't be read.
     */
    public static Optional<String> gpuRuntime(Path path) {
        return Optional.of(GpuCheck.linksTo(path)).filter(g -> g != GpuCheck.Gpu.NONE).map(g -> g.label);
    }

    /** The message when no copy of library {@code name} was found; on an Intel Mac, says there are no natives for one. */
    static String notFound(String name, String file, List<String> dirs, String platform) {
        String m = "Fornax could not find " + file + " (searched " + dirs + " and the classpath for a "
                + "fornax-natives jar). ";
        if (platform.equals("macos-x86_64"))
            return m + "Fornax runs on Macs with Apple silicon only, not Intel Macs: it has no natives for them. On an "
                    + "Apple-silicon Mac, run an arm64 (aarch64) JDK rather than an x86_64 one under Rosetta.";
        return m + "Add the org.fornax4j:fornax-natives-<os>-<arch>-<backend> dependency, or set "
                + "-Dfornax.library.path=<dir> (or FORNAX_LIBRARY_PATH) or -Dfornax." + name + ".lib=<file> to a full path.";
    }

    /**
     * Makes this JVM's natives load with {@code backend} and {@code allowCpu}, as a config asks of it ({@code source},
     * named in a refusal): the shared server's ({@code shared-server.properties}), before its engines first touch the
     * natives. Natives load once a process (#1273), so the first engine library opened ({@link #load}) fixes the
     * JVM's backend for its life, and every later library is taken from the same backend; and once a GPU build has run
     * there without a GPU ({@code fornax.allowCpu}), that can't be undone either. Finding a library's file
     * ({@link #find}), a library opened some other way (ONNX Runtime's), and one that fails to open fix nothing.
     *
     * <ul>
     *   <li>Refused when the JVM's natives already have another backend (or one of no backend it knows, found by
     *   {@code fornax.library.path} or the like, when a backend is asked), or when {@code allowCpu} is false and a
     *   GPU build already ran on the CPU.</li>
     *   <li>Else sets {@code fornax.backend} and {@code fornax.allowCpu} to them, each when given, for good, as the
     *   system properties Fornax reads before {@code FORNAX_BACKEND} and {@code FORNAX_ALLOW_CPU}, which its workers
     *   are given with its other {@code fornax.*} properties; with nothing loaded yet, the backend is the JVM's from
     *   then on. With advice, records {@code libraryAdvice} and {@code allowCpuAdvice}, which a library's failure to
     *   load, and a GPU build that finds no GPU, then say in place of the settings' own advice, and marks the JVM the
     *   shared server's ({@link org.fornax4j.api.SharedLocations#SERVER_PROPERTY}), so that its workers give the same:
     *   before a library has loaded or after.</li>
     * </ul>
     *
     * @param backend        the backend's name, as {@code FORNAX_BACKEND} names it; null asks for none
     * @param allowCpu       whether a GPU build may run on the CPU; null asks for neither
     * @param source         what asks, for a refusal: the config file, say
     * @param libraryAdvice  what a library that fails to load adds; null for nothing
     * @param allowCpuAdvice what a GPU build that finds no GPU says to run on the CPU anyway; null for the setting's own
     * @throws IllegalStateException when this JVM's natives already load with another backend, or a GPU build already
     *                               ran on the CPU and {@code allowCpu} is false, saying which, and what
     *                               {@code source} asks for
     */
    public static void require(String backend, Boolean allowCpu, String source, String libraryAdvice,
            String allowCpuAdvice) {
        NativesLatch.JVM.require(backend, allowCpu, java.util.Objects.requireNonNull(source, "source"), libraryAdvice,
                allowCpuAdvice);
    }

    /** Opens the library file at {@code path}, explaining a load failure ({@link GpuCheck#explainLoadFailure}). */
    private static NativeLibrary openUnchecked(String name, Path path) {
        SymbolLookup lookup;
        try {
            lookup = SymbolLookup.libraryLookup(path, Arena.global());
        } catch (IllegalArgumentException e) {
            String advice = sharedLibraryAdvice();
            try {
                GpuCheck.explainLoadFailure(path, e);
            } catch (UnsatisfiedLinkError explained) {
                if (advice == null) throw explained;
                UnsatisfiedLinkError u = new UnsatisfiedLinkError(explained.getMessage() + "\n\n" + advice);
                u.initCause(e);
                throw u;
            }
            if (advice != null) throw new IllegalArgumentException(e.getMessage() + "\n\n" + advice, e);
            throw e;
        }
        return new NativeLibrary(name, lookup, path);
    }

    /**
     * In the shared server, what a library that fails to load adds: its libraries are found by the {@code library-path}
     * its config sets, named with the file, never an app's {@code LD_LIBRARY_PATH} (#1261). Null elsewhere.
     */
    static String sharedLibraryAdvice() {
        NativesLatch.Advice advice = NativesLatch.JVM.advice();
        if (advice != null && advice.library() != null) return advice.library();
        var shared = workerOfSharedServer();
        return shared == null ? null : shared.libraryPathAdvice();
    }

    /**
     * What a GPU build that finds no GPU says in place of the setting's advice, in the shared server: the advice its
     * {@link #require} recorded, built from the locations it applied; in a worker of its, the config's, read again
     * ({@link #workerOfSharedServer}). Null elsewhere.
     */
    static String sharedAdvice() { return sharedAdvice(NativesLatch.JVM.advice()); }

    /** {@link #sharedAdvice()}, from {@code advice}: what a require recorded, or null for none. */
    static String sharedAdvice(NativesLatch.Advice advice) {
        if (advice != null)
            return java.util.stream.Stream.of(advice.library(), advice.allowCpu())
                    .filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.joining("\n\n"));
        var shared = workerOfSharedServer();
        return shared == null ? null : shared.libraryPathAdvice() + "\n\n" + shared.allowCpuAdvice();
    }

    /**
     * The shared server's locations, read again now, in a worker of the shared server's, which is given the mark its
     * {@link #require} set ({@link org.fornax4j.api.SharedLocations#SERVER_PROPERTY}) with its other {@code fornax.*}
     * properties but none of its advice; null elsewhere, and where they can't be read now.
     */
    static org.fornax4j.api.SharedLocations workerOfSharedServer() {
        if (!Boolean.getBoolean(org.fornax4j.api.SharedLocations.SERVER_PROPERTY)) return null;
        try {
            return org.fornax4j.api.SharedLocations.resolve();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Engine settings passed as environment variables, set once, before any engine reads them. */
    static final class Tunables {
        /** fornax.gpu.submitBudgetMs's default: well inside amdgpu's 2 s job timeout, a few percent of throughput (#1014). */
        static final String DEFAULT_SUBMIT_BUDGET_MS = "300";

        private static boolean applied;

        static synchronized void apply() {
            if (applied) return;
            applied = true;
            apply(System.getProperties());
        }

        /** The tunables from these properties (System's, except in tests), each set unless its variable already is. */
        static void apply(java.util.Properties properties) { apply(properties, Tunables::setDefault); }

        /** The variables these properties ask for, handed to set (setDefault, or a recorder in tests). */
        static void apply(java.util.Properties properties, java.util.function.BiConsumer<String, String> set) {
            if (!Boolean.parseBoolean(properties.getProperty("fornax.gpu.graphs", "false"))) set.accept("GGML_CUDA_DISABLE_GRAPHS", "1");
            String nodes = properties.getProperty("fornax.vulkan.maxNodesPerSubmit");
            if (nodes != null) set.accept("GGML_VK_MAX_NODES_PER_SUBMIT", nodes);
            set.accept("GGML_VK_SUBMIT_BUDGET_MS", properties.getProperty("fornax.gpu.submitBudgetMs", DEFAULT_SUBMIT_BUDGET_MS));
            if (!Boolean.parseBoolean(properties.getProperty("fornax.onnxruntime.telemetry", "false"))) set.accept("ORT_DISABLE_TELEMETRY", "1");
        }

        /**
         * setenv(name, value, 0): the process environment native code sees, unless it is already set. Windows' C
         * runtime has no setenv: there it's _putenv_s in ucrtbase, the runtime the engines' DLLs share.
         */
        static void setDefault(String name, String value) {
            if (System.getenv(name) != null) return;
            try (Arena arena = Arena.ofConfined()) {
                int rc;
                if (WINDOWS) {
                    // _putenv_s always overwrites (setenv's 0 doesn't), and System.getenv is the JVM's start-up copy:
                    // ask the runtime itself whether a value is already there.
                    if (nativeEnv(name) != null) return;
                    MethodHandle putenv = LINKER.downcallHandle(crt().find("_putenv_s").orElseThrow(),
                            FunctionDescriptor.of(java.lang.foreign.ValueLayout.JAVA_INT, java.lang.foreign.ValueLayout.ADDRESS,
                                    java.lang.foreign.ValueLayout.ADDRESS));
                    rc = (int) putenv.invokeExact(arena.allocateFrom(name), arena.allocateFrom(value));
                } else {
                    MethodHandle setenv = LINKER.downcallHandle(crt().find("setenv").orElseThrow(),
                            FunctionDescriptor.of(java.lang.foreign.ValueLayout.JAVA_INT, java.lang.foreign.ValueLayout.ADDRESS,
                                    java.lang.foreign.ValueLayout.ADDRESS, java.lang.foreign.ValueLayout.JAVA_INT));
                    rc = (int) setenv.invokeExact(arena.allocateFrom(name), arena.allocateFrom(value), 0);
                }
                if (rc != 0) throw new IllegalStateException("setting " + name + " failed (" + rc + ")");
            } catch (Throwable t) {
                throw new IllegalStateException("could not set " + name, t);
            }
        }

        private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).startsWith("windows");

        /** The C runtime's functions: the platform's default lookup, or on Windows the UCRT the engines link. */
        private static SymbolLookup crt() {
            return WINDOWS ? SymbolLookup.libraryLookup("ucrtbase", Arena.global()) : LINKER.defaultLookup();
        }

        /** getenv(name) as native code sees it (System.getenv is a snapshot taken at JVM start). */
        static String nativeEnv(String name) {
            try (Arena arena = Arena.ofConfined()) {
                MethodHandle getenv = LINKER.downcallHandle(crt().find("getenv").orElseThrow(),
                        FunctionDescriptor.of(java.lang.foreign.ValueLayout.ADDRESS, java.lang.foreign.ValueLayout.ADDRESS));
                return string((MemorySegment) getenv.invokeExact(arena.allocateFrom(name)));
            } catch (Throwable t) {
                throw new IllegalStateException(t);
            }
        }
    }

    /**
     * Where {@link #load} would find {@code libNAME} through Fornax's own settings (steps 1 to 3), without loading it.
     * Empty means {@code load} goes on to a natives jar.
     *
     * @throws UnsatisfiedLinkError if one of the settings is a relative path
     */
    public static Optional<Path> locate(String name) {
        String exact = System.getProperty("fornax." + name + ".lib");
        if (exact != null) return Optional.of(absolute("-Dfornax." + name + ".lib", exact));
        String file = System.mapLibraryName(name);
        for (String d : searchDirs()) absolute("fornax.library.path (or FORNAX_LIBRARY_PATH)", d);   // all of them, so that the order doesn't hide one
        for (String d : searchDirs()) {
            Path p = Path.of(d, file);
            if (Files.isRegularFile(p)) return Optional.of(p);
        }
        return Optional.empty();
    }

    private static Path absolute(String setting, String path) {
        Path p = Path.of(path);
        if (!p.isAbsolute())
            throw new UnsatisfiedLinkError(setting + " is a relative path, " + path + ", which would load whatever is there in the "
                    + "directory Fornax is started in. Give its full path, such as " + p.toAbsolutePath() + ".");
        return p;
    }

    /** The directories from {@code fornax.library.path} and {@code FORNAX_LIBRARY_PATH}, in search order. */
    public static List<String> searchDirs() {
        List<String> dirs = new ArrayList<>();
        addPath(dirs, System.getProperty("fornax.library.path"));
        addPath(dirs, System.getenv("FORNAX_LIBRARY_PATH"));
        return dirs;
    }

    private static void addPath(List<String> dirs, String path) {
        if (path == null || path.isBlank()) return;
        for (String d : path.split(java.io.File.pathSeparator)) if (!d.isBlank()) dirs.add(d);
    }

    public MethodHandle function(String symbol, FunctionDescriptor descriptor) {
        return optionalFunction(symbol, descriptor)
                .orElseThrow(() -> new UnsatisfiedLinkError(symbol + " not found in " + name));
    }

    /** {@link #function}, or empty when the library hasn't the symbol: for one only some builds or versions export. */
    public Optional<MethodHandle> optionalFunction(String symbol, FunctionDescriptor descriptor) {
        return lookup.find(symbol).map(addr -> LINKER.downcallHandle(addr, descriptor));
    }

    public static Linker linker() { return LINKER; }

    /**
     * {@code text} as a C string. One with a NUL in it is refused: C ends a string there, so the engine would be given
     * less than was asked for, or than was checked.
     */
    public static MemorySegment cString(Arena arena, String text) {
        int nul = text.indexOf('\0');
        if (nul >= 0) throw new IllegalArgumentException("the text has a NUL character (at " + nul + "), which an engine would take for its end");
        return arena.allocateFrom(text);
    }

    /** Reads a NUL-terminated C string, or null for NULL. */
    public static String string(MemorySegment s) {
        return s.equals(MemorySegment.NULL) ? null : s.reinterpret(Long.MAX_VALUE).getString(0);
    }

    /** A native string of n bytes, UTF-8, which may hold a NUL byte (null for a null pointer). */
    public static String string(MemorySegment s, long n) {
        if (s.equals(MemorySegment.NULL)) return null;
        return new String(s.reinterpret(n).toArray(ValueLayout.JAVA_BYTE), StandardCharsets.UTF_8);
    }
}
