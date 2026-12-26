package org.fornax4j.api;

import org.fornax4j.api.internal.AccountHome;
import org.fornax4j.api.internal.MachineConfigCache;
import org.fornax4j.api.internal.TrustedFile;
import org.fornax4j.api.internal.WindowsOwnership;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;

/**
 * Where the shared server (#1261) keeps its data and finds its models: settings of the machine and the account, never
 * of the app that starts it. The launcher ({@code fornax server --detach}), the server and {@link ServerDiscovery} all
 * resolve them here, so any app, whatever its environment, finds and starts the same server. For each of the data
 * directory, the model cache, the model folders and the Hub, the first of:
 * <ol>
 *   <li>the machine's config, {@value #FILE} in {@code /etc/fornax4j} (Linux, macOS and the others) or
 *       {@code %ProgramData%\fornax4j} (Windows), which an administrator writes. It wins over the user's, unless it
 *       says {@code allow-user-config = true};
 *   <li>the user's config, {@value #FILE} in {@code ~/.config/fornax4j} (Linux and the others),
 *       {@code ~/Library/Application Support/fornax4j} (macOS) or {@code ~\AppData\Local\fornax4j} (Windows);
 *   <li>the default: the data directory {@link ServerDiscovery#defaultDataDir} gives with no environment, the
 *       Hugging Face home {@code ~/.cache/huggingface}, no model folders, and the Hub
 *       {@value #DEFAULT_HUB_ENDPOINT}, online.
 * </ol>
 * {@code ~} is the account's home from the OS's record of it ({@link AccountHome}): its passwd entry on Linux and
 * macOS, its profile folder on Windows; never {@code HOME} or {@code user.home}, which whoever starts the JVM sets.
 * No environment variable of the caller's moves either place: not {@code HOME}, {@code USERPROFILE},
 * {@code HF_HOME}, {@code HF_HUB_CACHE}, {@code XDG_DATA_HOME}, {@code XDG_CACHE_HOME},
 * {@code LOCALAPPDATA}, {@code FORNAX_HOME} or {@code FORNAX_MODEL_DIRS}. {@value ServerDiscovery#DATA_DIR_ENV} and
 * {@code --data-dir} still
 * name another data directory, and so another server: one of an app's own, whose cache is its own environment's.
 *
 * <p>The file is a {@link Properties} file of these keys, nothing else taken, and none given twice:
 * <pre>
 * # the shared server's data directory: its pins, its discovery file (server.json), its fine-tune sets (sets)
 * data-dir = /srv/fornax/server
 * # the Hugging Face home whose hub folder holds the models: what HF_HOME would name
 * model-cache = ~/models/huggingface
 * # model folders searched after the cache, as FORNAX_MODEL_DIRS lists them: separated by : (; on Windows)
 * model-dirs = ~/ComfyUI/models:/mnt/models
 * # folders the GPU runtime's libraries are found in, given as LD_LIBRARY_PATH (DYLD_LIBRARY_PATH on macOS)
 * library-path = /opt/rocm/lib
 * # the natives to run on, as FORNAX_BACKEND names them, and whether a GPU build may run on the CPU (FORNAX_ALLOW_CPU)
 * backend = vulkan
 * allow-cpu = false
 * # the Hub models are downloaded from, as HF_ENDPOINT names it, and whether to ask it at all (HF_HUB_OFFLINE)
 * hub-endpoint = https://hf-mirror.example
 * offline = false
 * # the GPU drivers' loading variables the shared server and its workers are given, one key each, as NAME = value
 * driver-environment.VK_ICD_FILENAMES = /usr/share/vulkan/icd.d/radeon_icd.x86_64.json
 * # the machine's config only: whether a user's config may set these instead (default false)
 * allow-user-config = true
 * </pre>
 * A path, each of {@code model-dirs}' too, is a full one, or starts with {@code ~/}. A key the user's file gives
 * replaces the machine's, where the machine's allows it: {@code model-dirs} too, as a whole list, never merged; and
 * the user's {@value #DRIVER_ENVIRONMENT} keys, any at all, replace all of the machine's, as one list. On
 * POSIX a file is taken only as an install record is: it and every
 * folder on its path root's or this user's and written by no one else, as sshd's StrictModes has it, as whoever else
 * could write it could move the server's data, where it loads plugins from, to a folder of theirs. On Windows the
 * machine's is taken only when it and its folder are owned by Administrators, SYSTEM or TrustedInstaller, and their
 * ACLs let no one else write them, by SID ({@link WindowsOwnership}). A file that breaks
 * any of this is a failure that names it and says why ({@link IllegalStateException}), never passed over: whoever
 * wrote it meant it. Except on Windows, where any user can make the machine's folder: a file no administrator was
 * involved with (its folder another account's, the file not an administrator's) is skipped, as if there were no
 * machine's file, and said ({@link #machineConfigNote}); whenever an administrator was involved and the file can't be
 * trusted or read, it is refused. A right file another program keeps from being read for about two seconds is taken
 * from this account's copy of its last good read, when that copy is of the file as it is now, and said; else refused
 * ({@link MachineConfigCache}). The machine's file, on every OS, is refused for a byte order mark, UTF-16, a key it
 * doesn't take or a value it can't, naming the line. An account whose home the OS can't give is an
 * {@link AccountHome.Unknown}.
 *
 * @param dataDir        the shared server's data directory; its {@code sets} the fine-tune sets when a config sets
 *                       it ({@link #sets})
 * @param dataDirFrom    where that came from: a config file's path, or {@code "the default"}
 * @param modelCache     the Hugging Face home the shared server reads and downloads models in ({@code HF_HOME}): its
 *                       {@code hub} folder is the cache itself
 * @param modelCacheFrom where that came from, as {@code dataDirFrom}
 * @param modelDirs      the model folders the shared server searches after its cache, in order: what
 *                       {@code FORNAX_MODEL_DIRS} lists for a server of an app's own; empty for none
 * @param modelDirsFrom  where those came from, as {@code dataDirFrom}
 * @param userConfigSkipped what to say, once, when the user's config is there but not read, as the machine's doesn't
 *                       allow it ({@value #ALLOW_USER_CONFIG}): else a user who wrote one would see it ignored unsaid;
 *                       null when there is nothing to say
 * @param libraryPath    the folders the shared server's GPU runtime libraries are found in ({@value #LIBRARY_PATH}),
 *                       given to it as {@code LD_LIBRARY_PATH} ({@code DYLD_LIBRARY_PATH} on macOS); empty for none
 * @param libraryPathFrom where those came from, as {@code dataDirFrom}
 * @param backend        the natives the shared server runs ({@value #BACKEND}), as {@code FORNAX_BACKEND} names
 *                       them; null for Fornax4j's own choice
 * @param allowCpu       whether a GPU build of the shared server may run on the CPU ({@value #ALLOW_CPU}), as
 *                       {@code FORNAX_ALLOW_CPU} says; null for unset (no)
 * @param hubEndpoint    the Hub the shared server downloads models from ({@value #HUB_ENDPOINT}), as {@code HF_ENDPOINT}
 *                       names one: by default {@value #DEFAULT_HUB_ENDPOINT}; without a trailing {@code /}
 * @param hubEndpointFrom where that came from, as {@code dataDirFrom}
 * @param offline        whether the shared server asks the Hub nothing ({@value #OFFLINE}), as {@code HF_HUB_OFFLINE}
 *                       says: by default false
 * @param offlineFrom    where that came from, as {@code dataDirFrom}
 * @param driverEnvironment the GPU drivers' loading variables the shared server and its workers are given
 *                       ({@value #DRIVER_ENVIRONMENT}), by name, each one of {@link #DRIVER_VARIABLES}; empty for none
 * @param driverEnvironmentFrom where those came from, as {@code dataDirFrom}
 * @param machineConfigNote what to say, once, of the machine's config on Windows (#1269): skipped, as no
 *                       administrator was involved with it (the file, who owns what, and the fix; nothing in it is
 *                       used), or taken from this account's copy of its last good read, as another program kept it
 *                       from being read; null when there is nothing to say
 * @param configFile     the file these are set in for this account: the user's, or the machine's when that doesn't
 *                       allow the user's; for a message that says where to set one; null when not known
 */
public record SharedLocations(Path dataDir, String dataDirFrom, Path modelCache, String modelCacheFrom,
        List<Path> modelDirs, String modelDirsFrom, String userConfigSkipped, List<Path> libraryPath,
        String libraryPathFrom, String backend, Boolean allowCpu, java.net.URI hubEndpoint, String hubEndpointFrom,
        boolean offline, String offlineFrom, Map<String, String> driverEnvironment, String driverEnvironmentFrom,
        String machineConfigNote, Path configFile) {
    public SharedLocations {
        Objects.requireNonNull(dataDir, "dataDir");
        Objects.requireNonNull(modelCache, "modelCache");
        Objects.requireNonNull(hubEndpoint, "hubEndpoint");
        modelDirs = List.copyOf(modelDirs);
        libraryPath = List.copyOf(libraryPath);
        driverEnvironment = java.util.Collections.unmodifiableMap(new TreeMap<>(driverEnvironment));
    }

    /**
     * These locations, with no user's config passed over, no library path, backend, CPU setting or driver variable,
     * and the default Hub, online.
     */
    public SharedLocations(Path dataDir, String dataDirFrom, Path modelCache, String modelCacheFrom,
            List<Path> modelDirs, String modelDirsFrom) {
        this(dataDir, dataDirFrom, modelCache, modelCacheFrom, modelDirs, modelDirsFrom, null, List.of(), DEFAULT,
                null, null, java.net.URI.create(DEFAULT_HUB_ENDPOINT), DEFAULT, false, DEFAULT, Map.of(), DEFAULT,
                null, null);
    }

    /**
     * The canonical constructor of 0.4.9, before {@code hubEndpoint}, {@code offline} (#1274) and
     * {@code driverEnvironment} (#1276) were components, kept so that code compiled against 0.4.9 still links (#1314):
     * these locations with what applies when no config sets those keys, the default Hub
     * ({@value #DEFAULT_HUB_ENDPOINT}), online and no driver variables, each from {@value #DEFAULT}, and no machine's
     * config skipped.
     */
    public SharedLocations(Path dataDir, String dataDirFrom, Path modelCache, String modelCacheFrom,
            List<Path> modelDirs, String modelDirsFrom, String userConfigSkipped, List<Path> libraryPath,
            String libraryPathFrom, String backend, Boolean allowCpu, Path configFile) {
        this(dataDir, dataDirFrom, modelCache, modelCacheFrom, modelDirs, modelDirsFrom, userConfigSkipped, libraryPath,
                libraryPathFrom, backend, allowCpu, java.net.URI.create(DEFAULT_HUB_ENDPOINT), DEFAULT, false, DEFAULT,
                Map.of(), DEFAULT, null, configFile);
    }

    /** The config file's name, in the machine's folder and in the user's. */
    public static final String FILE = "shared-server.properties";

    /** The key that sets the data directory. */
    public static final String DATA_DIR = "data-dir";

    /** The key that sets the model cache, a Hugging Face home: what {@code HF_HOME} would name. */
    public static final String MODEL_CACHE = "model-cache";

    /**
     * The key that sets the model folders, searched after the cache: what {@code FORNAX_MODEL_DIRS} lists, separated as
     * it is, by {@code :} ({@code ;} on Windows).
     */
    public static final String MODEL_DIRS = "model-dirs";

    /**
     * The key that sets the folders the GPU runtime's libraries are found in, separated as {@value #MODEL_DIRS} is: the
     * shared server is given them as {@code LD_LIBRARY_PATH} ({@code DYLD_LIBRARY_PATH} on macOS), never the caller's.
     */
    public static final String LIBRARY_PATH = "library-path";

    /** The key that names the natives the shared server runs: what {@code FORNAX_BACKEND} names ({@code vulkan}, {@code cpu}). */
    public static final String BACKEND = "backend";

    /** The key that lets a GPU build run on the CPU, {@code true} or {@code false}: what {@code FORNAX_ALLOW_CPU} says. */
    public static final String ALLOW_CPU = "allow-cpu";

    /**
     * The prefix of the keys that give the shared server, its workers and its launcher a GPU driver's loading variable:
     * {@code driver-environment.NAME = value}, one key for each, {@code NAME} one of {@link #DRIVER_VARIABLES}. One key
     * a variable, rather than one key holding a list, as a value may hold any of {@code : ; , =} and spaces (a Vulkan
     * driver list is separated by {@code :}), so no separator could be told from a value's own. The value is given as
     * written: no {@code ~} is expanded, as it may be a list. The caller's own of these never reaches the shared server
     * (#1276): whichever app started it would decide which driver libraries it loads for every app that joins.
     */
    public static final String DRIVER_ENVIRONMENT = "driver-environment";

    /**
     * The variables {@value #DRIVER_ENVIRONMENT} sets: those that tell a GPU runtime which driver, layer or tool library
     * to load, or where to find its kernels, rather than tune one. Vulkan's loader's drivers and layers, ROCm's tools
     * library and rocBLAS's kernels, CUDA's injection library, the OpenCL ICD loader's vendors, and Mesa's GL drivers.
     * The shared server's launcher is given none of the caller's ({@link #SERVER_ENVIRONMENT} excludes them).
     */
    public static final List<String> DRIVER_VARIABLES = List.of(
            // Vulkan's loader: which drivers it loads
            "VK_ICD_FILENAMES", "VK_DRIVER_FILES", "VK_ADD_DRIVER_FILES", "VK_LOADER_DRIVERS_SELECT",
            "VK_LOADER_DRIVERS_DISABLE",
            // and which layers, from where
            "VK_LAYER_PATH", "VK_ADD_LAYER_PATH", "VK_IMPLICIT_LAYER_PATH", "VK_ADD_IMPLICIT_LAYER_PATH",
            "VK_INSTANCE_LAYERS", "VK_LOADER_LAYERS_ENABLE", "VK_LOADER_LAYERS_DISABLE", "VK_LOADER_LAYERS_ALLOW",
            // ROCm: the tools library the HSA runtime loads, and rocBLAS's kernels
            "HSA_TOOLS_LIB", "ROCBLAS_TENSILE_LIBPATH",
            // CUDA: the library the driver loads into each process
            "CUDA_INJECTION64_PATH",
            // OpenCL's ICD loader
            "OCL_ICD_VENDORS", "OCL_ICD_FILENAMES",
            // Mesa's GL drivers
            "LIBGL_DRIVERS_PATH", "MESA_LOADER_DRIVER_OVERRIDE");

    /**
     * The key that names the Hub the shared server downloads models from, an {@code http} or {@code https} URL with a
     * host, such as a mirror's: what {@code HF_ENDPOINT} names (#1274). Never an app's {@code HF_ENDPOINT}.
     */
    public static final String HUB_ENDPOINT = "hub-endpoint";

    /**
     * The key that keeps the shared server off the Hub, {@code true} or {@code false}: what {@code HF_HUB_OFFLINE}
     * says, for an air-gapped machine (#1274). Never an app's {@code HF_HUB_OFFLINE}.
     */
    public static final String OFFLINE = "offline";

    /** The Hub the shared server asks when no config names one ({@value #HUB_ENDPOINT}). */
    public static final String DEFAULT_HUB_ENDPOINT = "https://huggingface.co";

    /** The machine's config's key that lets a user's config set the others instead: {@code true} or {@code false}. */
    public static final String ALLOW_USER_CONFIG = "allow-user-config";

    /**
     * The system property, {@code true}, that a {@code FornaxServer} started as the shared server sets in its JVM as it
     * fixes the JVM's natives to its config's {@value #BACKEND} and {@value #ALLOW_CPU} ({@code NativeLibrary.require}),
     * which its workers are given with its other {@code fornax.*} properties: so that a GPU library that fails to load
     * in one of them says where the shared server's {@value #LIBRARY_PATH} and {@value #ALLOW_CPU} are set. Set once
     * and never cleared, as the natives' backend is kept for the JVM's life. Only messages read it. Not a setting.
     */
    public static final String SERVER_PROPERTY = "fornax.sharedServer";

    /** What a location that comes from no file came from. */
    public static final String DEFAULT = "the default";

    /** The most of a config read: a few lines are written, so anything far past that is no config. */
    static final int MAX_BYTES = 16 << 10;

    /**
     * The locations for this account on this machine: from its {@code os.name} and its home from the OS
     * ({@link AccountHome#home}), looked up now, on the first call in this JVM.
     *
     * @throws AccountHome.Unknown when the OS can't give the account's home
     */
    public static SharedLocations resolve() {
        String os = System.getProperty("os.name");
        return resolve(os, AccountHome.home());
    }

    /** {@link #resolve()} for the OS {@code osName} and the account's home {@code home}. */
    public static SharedLocations resolve(String osName, String home) {
        return resolve(machineConfigDir(osName), userConfigDir(osName, home), osName, home);
    }

    /**
     * {@link #resolve()} with the config folders given: the machine's {@code machineDir} and the user's
     * {@code userDir}, each holding {@value #FILE} or not; {@code machineDir} null for none. Each is checked as its
     * file system has it ({@link TrustedFile#machine}, {@link TrustedFile#account}).
     *
     * @throws IllegalStateException for a config there that isn't taken, naming it and saying why
     */
    public static SharedLocations resolve(Path machineDir, Path userDir, String osName, String home) {
        return resolve(machineDir, userDir, osName, home, MACHINE, userDir.resolve(MachineConfigCache.FILE));
    }

    /**
     * {@link #resolve(Path, Path, String, String)} with the machine's config checked by {@code machineCheck}: a
     * {@link TrustedFile.Skipped} from it passes the file over, said in {@link #machineConfigNote}, and the user's
     * config is read, then the defaults, as if there were no machine's. A {@link TrustedFile.Blocked} takes its
     * settings from {@code cache}, this account's copy of its last good read, when that is of the file as it is now,
     * and says so; else refuses it. Each good read with a key is kept there.
     */
    static SharedLocations resolve(Path machineDir, Path userDir, String osName, String home, TrustedFile machineCheck,
            Path cache) {
        Objects.requireNonNull(home, "home");
        Path machineFile = machineDir == null ? null : machineDir.resolve(FILE),
                userFile = userDir.resolve(FILE);
        String separator = pathSeparator(osName);
        Map<String, String> machine = null;
        String machineSkipped = null;
        if (machineFile != null) {
            try {
                Machine m = readMachine(machineFile, machineCheck, cache, home, separator);
                machine = m.values();
                machineSkipped = m.note();
            } catch (TrustedFile.Skipped e) {
                machineSkipped = CONFIG_FILE + " " + machineFile + " " + e.getMessage();
            }
        }
        boolean skipped = machine != null && !"true".equals(machine.get(ALLOW_USER_CONFIG));
        Map<String, String> user = skipped ? null : read(userFile, home, false, separator);
        String skippedNote = skipped && Files.exists(userFile, LinkOption.NOFOLLOW_LINKS)
                ? "the Fornax4j shared server's config " + userFile + " isn't read: the machine's, " + machineFile
                + ", decides, as it doesn't say " + ALLOW_USER_CONFIG + " = true" : null;
        var l = new SharedLocations(ServerDiscovery.defaultDataDir(osName, n -> null, home), DEFAULT,
                Path.of(home, ".cache", "huggingface"), DEFAULT, List.of(), DEFAULT, skippedNote, List.of(), DEFAULT,
                null, null, java.net.URI.create(DEFAULT_HUB_ENDPOINT), DEFAULT, false, DEFAULT, Map.of(), DEFAULT,
                machineSkipped,
                skipped ? machineFile : userFile);
        // the machine's, then the user's over it: read only when the machine's allows it, or there is none
        return l.over(machine, machineFile, home, separator).over(user, userFile, home, separator);
    }

    /**
     * These locations with what {@code config}, read from {@code file}, sets in their place, each key's value replacing
     * the one before; null sets nothing.
     */
    private SharedLocations over(Map<String, String> config, Path file, String home, String separator) {
        if (config == null) return this;
        String d = config.get(DATA_DIR), c = config.get(MODEL_CACHE), m = config.get(MODEL_DIRS),
                lp = config.get(LIBRARY_PATH), b = config.get(BACKEND), cpu = config.get(ALLOW_CPU),
                hub = config.get(HUB_ENDPOINT), off = config.get(OFFLINE);
        String from = String.valueOf(file);
        Map<String, String> drivers = new TreeMap<>();
        config.forEach((k, v) -> { if (k.startsWith(DRIVER_PREFIX)) drivers.put(k.substring(DRIVER_PREFIX.length()), v); });
        return new SharedLocations(d != null ? path(d, home) : dataDir, d != null ? from : dataDirFrom,
                c != null ? path(c, home) : modelCache, c != null ? from : modelCacheFrom,
                m != null ? entries(m, separator).stream().map(e -> path(e, home)).toList() : modelDirs,
                m != null ? from : modelDirsFrom, userConfigSkipped,
                lp != null ? entries(lp, separator).stream().map(e -> path(e, home)).toList() : libraryPath,
                lp != null ? from : libraryPathFrom, b != null ? b : backend,
                cpu != null ? Boolean.valueOf(cpu) : allowCpu, hub != null ? hubUri(hub) : hubEndpoint,
                hub != null ? from : hubEndpointFrom, off != null ? Boolean.parseBoolean(off) : offline,
                off != null ? from : offlineFrom,
                // any of the file's replace all of those before, as one list, as model-dirs' do: never merged
                drivers.isEmpty() ? driverEnvironment : drivers, drivers.isEmpty() ? driverEnvironmentFrom : from,
                machineConfigNote, configFile);
    }

    /** What starts each {@value #DRIVER_ENVIRONMENT} key: the key, then a dot, then the variable's name. */
    private static final String DRIVER_PREFIX = DRIVER_ENVIRONMENT + ".";

    /** How a list of paths is separated on {@code osName}: as {@code FORNAX_MODEL_DIRS} is, {@code ;} on Windows. */
    private static String pathSeparator(String osName) { return windows(osName) ? ";" : ":"; }

    /** {@value #MODEL_DIRS}' entries, trimmed: an empty one is kept, so that {@link #parse} refuses it. */
    private static List<String> entries(String value, String separator) {
        return java.util.Arrays.stream(value.split(java.util.regex.Pattern.quote(separator), -1)).map(String::strip)
                .toList();
    }

    /** The variable that names a Hugging Face home, whose {@code hub} folder is the model cache. */
    public static final String HF_HOME = "HF_HOME";

    /**
     * The variables that move a server's Hugging Face cache: {@code HF_HUB_CACHE}, which wins over {@code HF_HOME}, and
     * {@code HF_HOME}. {@code XDG_CACHE_HOME} isn't among them: it is read for the cache only without {@code HF_HOME},
     * and for other caches (the natives') too.
     */
    public static final List<String> HF_CACHE_VARIABLES = List.of("HF_HUB_CACHE", HF_HOME);

    /**
     * Sets {@code env}, a shared server's environment, to find its models in {@link #modelCache}: that as
     * {@value #HF_HOME}, and none of the rest of {@link #HF_CACHE_VARIABLES}, nor any of {@link #HF_TOKEN_VARIABLES},
     * {@link #HUB_VARIABLES}, {@link #FORNAX_HOME_VARIABLES} or {@link #MODEL_DIRS_VARIABLES}, but for {@link #modelDirs}, when there are any, as
     * {@code FORNAX_MODEL_DIRS} (separated by {@link java.io.File#pathSeparator}): a server of this version reads them
     * from {@link #modelDirs} and ignores it, while a launcher from before {@value #MODEL_DIRS} starts one that reads
     * only it. Likewise {@link #hubEndpoint}, when a config names it, as {@code HF_ENDPOINT}, and {@link #offline}, when
     * true, as {@code HF_HUB_OFFLINE=1}, for what the shared server's processes read of them (its workers'
     * {@code FornaxHub.standard()}); unset, they mean the default Hub, online. How the launcher starts the shared server
     * on the account's cache, its token, its Hub and its model folders, whatever the caller's environment says.
     */
    public void cacheEnvironment(Map<String, String> env) {
        env.keySet().removeAll(HF_CACHE_VARIABLES);
        env.keySet().removeAll(HF_TOKEN_VARIABLES);
        env.keySet().removeAll(HUB_VARIABLES);
        env.keySet().removeAll(FORNAX_HOME_VARIABLES);
        env.keySet().removeAll(MODEL_DIRS_VARIABLES);
        env.put(HF_HOME, modelCache.toString());
        if (!modelDirs.isEmpty()) env.put(MODEL_DIRS_VARIABLES.getFirst(), String.join(java.io.File.pathSeparator,
                modelDirs.stream().map(Path::toString).toList()));
        if (!DEFAULT.equals(hubEndpointFrom)) env.put(HUB_VARIABLES.getFirst(), hubEndpoint.toString());
        if (offline) env.put(HUB_VARIABLES.get(1), "1");
    }

    /**
     * Makes {@code env}, a copy of the caller's environment, the shared server's launcher's: only the variables
     * {@link #SERVER_ENVIRONMENT} passes, then the account's model cache and model folders ({@link #cacheEnvironment}).
     * So nothing of one app's moves the shared server's locations or picks what it runs: not {@code FORNAX_JAVA},
     * {@code FORNAX_CLI_LIB}, {@code FORNAX_LIBRARY_PATH}, {@code JAVA_OPTS}, {@code FORNAX_OPTS},
     * {@code FORNAX_SERVER_COMMAND}, {@code XDG_DATA_HOME}, {@code FORNAX_HOME}, the Hugging Face variables,
     * {@code FORNAX_MODEL_DIRS} or the GPU drivers' loading variables ({@link #DRIVER_VARIABLES}: the
     * {@value #DRIVER_ENVIRONMENT} keys' in their place, {@link #driverEnvironmentTo}); and none of its secrets. On
     * Linux and macOS its {@code HOME} is the account's home from the OS ({@link AccountHome#home}), never the caller's
     * (#1276): with no {@code XDG_*} folder passed, the Vulkan loader finds drivers and implicit layers under
     * {@code $HOME/.local/share/vulkan} and {@code $HOME/.config/vulkan}, so an app with a {@code HOME} of its own (a
     * sandbox's) would otherwise decide them for every app that joins. On Windows the caller's {@code USERPROFILE} and
     * the rest pass as before: the shared server's places come from the profile's known folder there (#1261), and the
     * Vulkan loader finds drivers and layers in the registry. Say what is ignored ({@link #launcherNotes}) first, from the caller's
     * environment.
     *
     * @throws AccountHome.Unknown on Linux and macOS, when the OS can't give the account's home: there is no fallback
     *                             to the caller's {@code HOME}
     */
    public void serverEnvironment(Map<String, String> env) { serverEnvironment(env, null); }

    /**
     * {@link #serverEnvironment(Map)} for the launcher {@code launcher} (null for none): one whose Java no installer
     * wrote in ({@link #findsJavaInJavaHome}) is given the caller's {@code JAVA_HOME} too, as it finds its Java there
     * or on {@code PATH}, which passes anyway; so an install from before 0.4.9 with Java only in {@code JAVA_HOME} still
     * starts. On macOS the {@value #LIBRARY_PATH} is given as {@value #MAC_LIBRARY_PATH_VARIABLE} as well, which the
     * launcher exports as {@code DYLD_LIBRARY_PATH} before it runs java: macOS takes {@code DYLD_*} out of the
     * environment of a protected program such as {@code /bin/sh}, the launcher's shell.
     *
     * @throws AccountHome.Unknown on Linux and macOS, when the OS can't give the account's home
     */
    public void serverEnvironment(Map<String, String> env, Path launcher) {
        serverEnvironment(env, launcher, System.getProperty("os.name"));
    }

    /** {@link #serverEnvironment(Map, Path)} on the OS {@code osName} names. */
    void serverEnvironment(Map<String, String> env, Path launcher, String osName) {
        serverEnvironment(env, launcher, osName, AccountHome::home);
    }

    /**
     * {@link #serverEnvironment(Map, Path)} on the OS {@code osName} names, with {@code accountHome} the account's
     * home, asked for on Linux and macOS alone.
     */
    void serverEnvironment(Map<String, String> env, Path launcher, String osName,
            java.util.function.Supplier<String> accountHome) {
        String javaHome = env.get(JAVA_HOME);
        SERVER_ENVIRONMENT.keep(env);
        if (!windows(osName)) env.put(HOME, accountHome.get());
        if (javaHome != null && launcher != null && findsJavaInJavaHome(launcher)) env.put(JAVA_HOME, javaHome);
        cacheEnvironment(env);
        driverEnvironmentTo(env);
        if (backend != null) env.put(BACKEND_VARIABLE, backend);
        if (allowCpu != null) env.put(ALLOW_CPU_VARIABLE, allowCpu.toString());
        if (!libraryPath.isEmpty()) {
            String var = libraryPathVariable(osName), value = String.join(pathSeparator(osName),
                    libraryPath.stream().map(Path::toString).toList());
            env.put(var, value);
            if (var.startsWith("DYLD_")) env.put(MAC_LIBRARY_PATH_VARIABLE, value);
        }
    }

    private static final String JAVA_HOME = "JAVA_HOME";

    /** The variable the shared server is given the account's home as, on Linux and macOS ({@link #serverEnvironment}). */
    private static final String HOME = "HOME";

    /**
     * Sets {@code env}, the environment of the shared server or of a worker it starts, to load the GPU drivers its
     * config says: none of {@link #DRIVER_VARIABLES} that {@code env} has (in any case, for Windows' sake), then each of
     * {@link #driverEnvironment}. How the launcher starts the shared server ({@link #serverEnvironment}), and how a
     * shared server's runtime starts its workers, on the account's drivers whatever the caller's environment says.
     */
    public void driverEnvironmentTo(Map<String, String> env) {
        env.keySet().removeIf(SharedLocations::isDriverVariable);
        env.putAll(driverEnvironment);
    }

    /** Whether {@code name} is one of {@link #DRIVER_VARIABLES}, in any case. */
    private static boolean isDriverVariable(String name) {
        return DRIVER_VARIABLES.contains(name.toUpperCase(Locale.ROOT));
    }

    /**
     * What to say of the GPU drivers' loading variables ({@link #DRIVER_VARIABLES}) {@code env} sets that the shared
     * server isn't given, as its {@value #DRIVER_ENVIRONMENT} keys don't say the same: each set, not blank, with a value
     * other than {@link #driverEnvironment}'s; null for none. {@code thisProcess} for a shared server that runs in the
     * process whose environment {@code env} is (a {@code FornaxServer} an app builds, {@code fornax server} run
     * in a shell or an installed service), whose model workers are given {@link #driverEnvironment}, but whose own
     * process, and the helper worker every runtime in its JVM shares (which lists the GPUs), load the drivers its
     * environment says: then each of {@link #driverEnvironment} {@code env} lacks too (a unit that sets none); else
     * for an app or command that starts it through the launcher, which gives it {@link #driverEnvironment} alone.
     */
    public String ignoredDriverVariables(java.util.function.UnaryOperator<String> env, boolean thisProcess) {
        List<String> ignored = new ArrayList<>(), unset = new ArrayList<>();
        for (String name : DRIVER_VARIABLES) {
            String v = blankAsNone(env.apply(name));
            if (v != null && !v.equals(driverEnvironment.get(name))) ignored.add(name + "=" + v);
            else if (v == null && thisProcess && driverEnvironment.containsKey(name)) unset.add(name + " unset");
        }
        if (ignored.isEmpty() && unset.isEmpty()) return null;
        String file = String.valueOf(configFile != null ? configFile : FILE),
                set = driverEnvironment.isEmpty() ? "none set now" : "now " + String.join(", ",
                        driverEnvironment.keySet()) + ", from " + driverEnvironmentFrom,
                keys = String.join(", ", ignored.stream().map(i -> DRIVER_PREFIX + i.substring(0, i.indexOf('='))).toList());
        String which = String.join(", ", ignored);
        return thisProcess
                ? "this shared server's process has " + String.join(", ", java.util.stream.Stream.concat(
                        ignored.stream(), unset.stream()).toList()) + ": its model workers are given only the "
                        + DRIVER_ENVIRONMENT + " keys in " + file + " (" + set + "), but the drivers it loads in this "
                        + "process, and in the helper that lists the GPUs, follow its own environment"
                        + (ignored.isEmpty() ? ": start" : ". Set " + keys + " there, and start") + " the shared server "
                        + "through its launcher (an app's Fornax.shared(), fornax server --detach), which gives it those "
                        + "keys alone"
                : "ignoring " + which + ": the shared server loads its GPU drivers as the " + DRIVER_ENVIRONMENT
                        + " keys in " + file + " say (" + set + "), never as an app's environment does; set " + keys
                        + " there instead";
    }

    /**
     * What to say of {@code env}'s {@code HOME}, which the shared server isn't given on Linux and macOS
     * ({@link #serverEnvironment}, #1276): one set, not blank, that isn't the account's home {@code accountHome}, as
     * the Vulkan loader finds drivers and implicit layers under it; null for none, and on Windows, where it passes and
     * {@code accountHome} isn't asked for. For an app or command that starts the shared server through its launcher.
     *
     * @throws AccountHome.Unknown on Linux and macOS, for a {@code HOME} set, when the OS can't give the account's home
     */
    public static String ignoredHome(java.util.function.UnaryOperator<String> env, String osName,
            java.util.function.Supplier<String> accountHome) {
        String home = blankAsNone(env.apply(HOME));
        if (windows(osName) || home == null) return null;
        String account = accountHome.get();
        if (same(Path.of(home), Path.of(account))) return null;
        return "ignoring HOME=" + home + ": the shared server's HOME is the account's, " + account + ", so the "
                + "Vulkan loader finds drivers and implicit layers in its .local/share/vulkan and .config/vulkan, "
                + "never in an app's";
    }

    /**
     * What an app or command that starts the shared server through its launcher says of its own environment that the
     * launcher isn't given ({@link #serverEnvironment}): {@link #ignoredVariables} (its fine-tune sets {@code sets}),
     * {@link #ignoredDriverVariables} and {@link #ignoredHome}, each that has something to say. The one list, beside
     * {@link #serverEnvironment}, of what that replaces with a word: a variable it comes to replace is said here.
     *
     * @throws AccountHome.Unknown as {@link #ignoredHome} does
     */
    public List<String> launcherNotes(java.util.function.UnaryOperator<String> env, Path sets, String osName,
            java.util.function.Supplier<String> accountHome) {
        return java.util.stream.Stream.of(ignoredVariables(env, sets, osName), ignoredDriverVariables(env, false),
                ignoredHome(env, osName, accountHome)).filter(Objects::nonNull).toList();
    }

    /**
     * The variable the macOS launcher exports as {@code DYLD_LIBRARY_PATH} just before it runs java, which macOS keeps
     * as it isn't a {@code DYLD_*} one. A launcher from before 0.4.9 doesn't read it, so the shared server it starts on
     * macOS has no {@value #LIBRARY_PATH}.
     */
    static final String MAC_LIBRARY_PATH_VARIABLE = "FORNAX_DYLD_LIBRARY_PATH";

    /** A launcher's Java placeholder that no installer replaced: {@code bin/fornax}'s, and {@code bin/fornax.cmd}'s. */
    private static final java.util.regex.Pattern UNRENDERED_JAVA =
            java.util.regex.Pattern.compile("FORNAX_DEFAULT_JAVA='?@FORNAX_JAVA@");

    /**
     * Whether {@code launcher} is a {@code bin/fornax} whose Java no installer wrote in (its {@code @FORNAX_JAVA@}
     * placeholder unrendered, as install.sh before 0.4.9 left it, and as it leaves it when it finds no Java 22 or
     * newer), so it finds its Java in {@code JAVA_HOME}, else on {@code PATH}. False for one that can't be read.
     */
    static boolean findsJavaInJavaHome(Path launcher) {
        try (InputStream in = Files.newInputStream(launcher)) {
            return UNRENDERED_JAVA.matcher(new String(in.readNBytes(1 << 16), StandardCharsets.ISO_8859_1)).find();
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** The variable {@value #BACKEND} is given as. */
    static final String BACKEND_VARIABLE = "FORNAX_BACKEND";

    /** The variable {@value #ALLOW_CPU} is given as. */
    static final String ALLOW_CPU_VARIABLE = "FORNAX_ALLOW_CPU";

    /** The variable {@value #LIBRARY_PATH} is given as on {@code osName}: {@code DYLD_LIBRARY_PATH} on macOS, else {@code LD_LIBRARY_PATH}. */
    static String libraryPathVariable(String osName) {
        return osName != null && osName.toLowerCase(Locale.ROOT).startsWith("mac") ? "DYLD_LIBRARY_PATH" : "LD_LIBRARY_PATH";
    }

    /**
     * What a failure to load a GPU backend in the shared server adds, so its fix is where the shared server reads it:
     * the {@value #LIBRARY_PATH} key and the file to set it in ({@link #configFile}), as the caller's
     * {@code LD_LIBRARY_PATH} doesn't reach it.
     */
    public String libraryPathAdvice() {
        String var = libraryPathVariable(System.getProperty("os.name"));
        return "This is the shared Fornax4j server, which is given no app's " + var + ": the folders a GPU runtime's "
                + "libraries are in are set as " + LIBRARY_PATH + " in " + (configFile != null ? configFile : FILE)
                + (libraryPath.isEmpty() ? " (none set now)" : " (now " + String.join(pathSeparator(
                        System.getProperty("os.name")), libraryPath.stream().map(Path::toString).toList())
                        + ", from " + libraryPathFrom + ")") + ", then the server started again.";
    }

    /**
     * What a GPU build of the shared server that finds no GPU says to run on the CPU anyway: {@value #ALLOW_CPU} in the
     * file ({@link #configFile}), as the caller's {@code FORNAX_ALLOW_CPU} doesn't reach it.
     */
    public String allowCpuAdvice() {
        return "To run the shared server on the CPU anyway, set " + ALLOW_CPU + " = true in "
                + (configFile != null ? configFile : FILE) + " (or " + BACKEND + " = cpu for its CPU natives).";
    }

    /**
     * What the shared server's launcher is given of its caller's environment ({@link #serverEnvironment}): the system's
     * basics (programs, home, temporary files, locale; Windows' own), what {@code fornax server --detach} needs to
     * start it as a user service ({@code XDG_RUNTIME_DIR}, {@code DBUS_SESSION_BUS_ADDRESS}), the drivers' and
     * engines' tuning settings, and Fornax's that tune, rather than choose, how it runs. Not what chooses its Java
     * ({@code JAVA_HOME}, {@code FORNAX_JAVA}: install.sh writes the Java it found into the launcher; but
     * {@code JAVA_HOME} for a launcher with none written in, {@link #serverEnvironment(Map, Path)}), its libraries
     * ({@code LD_LIBRARY_PATH}, {@code DYLD_*}: the {@value #LIBRARY_PATH} key), or its natives ({@code FORNAX_BACKEND},
     * {@code FORNAX_ALLOW_CPU}: the {@value #BACKEND} and {@value #ALLOW_CPU} keys), each set from config alone
     * ({@link #serverEnvironment}). Not the display's ({@code DISPLAY}, {@code WAYLAND_DISPLAY}): a server has none,
     * and one app's would
     * order the GPUs differently from the next's. Not the drivers' loading variables either ({@link #DRIVER_VARIABLES},
     * excluded from their families, #1276): which driver libraries the shared server loads, for every app that joins
     * it, are the {@value #DRIVER_ENVIRONMENT} keys'. The caller's {@code HOME} passes on Windows alone: on Linux and
     * macOS {@link #serverEnvironment} gives the account's in its place.
     */
    static final org.fornax4j.api.internal.EnvironmentAllowlist SERVER_ENVIRONMENT =
            new org.fornax4j.api.internal.EnvironmentAllowlist(Set.of(
                    "PATH", "HOME", "USER", "LOGNAME", "SHELL", "TMPDIR", "TMP", "TEMP", "LANG", "LANGUAGE", "TZ",
                    "TZDIR", "XDG_RUNTIME_DIR", "DBUS_SESSION_BUS_ADDRESS", "DRI_PRIME", "NODEVICE_SELECT",
                    // Windows
                    "SYSTEMROOT", "SYSTEMDRIVE", "WINDIR", "COMSPEC", "PATHEXT", "OS", "USERPROFILE", "USERNAME",
                    "HOMEDRIVE", "HOMEPATH", "APPDATA", "LOCALAPPDATA", "PROGRAMDATA", "ALLUSERSPROFILE", "PUBLIC",
                    "PROGRAMFILES", "PROGRAMFILES(X86)", "PROGRAMW6432", "COMMONPROGRAMFILES",
                    "COMMONPROGRAMFILES(X86)", "COMMONPROGRAMW6432", "NUMBER_OF_PROCESSORS", "PROCESSOR_ARCHITECTURE",
                    "PROCESSOR_IDENTIFIER", "PROCESSOR_LEVEL", "PROCESSOR_REVISION",
                    // Fornax's, by name: tuning only. Never where (FORNAX_CACHE_DIR, FORNAX_LIBRARY_PATH), what it
                    // runs (FORNAX_BACKEND, FORNAX_ALLOW_CPU: the backend and allow-cpu keys set them)
                    "FORNAX_ACESTEP_VAE_CHUNK", "FORNAX_VERBOSE"),
                    List.of("LC_", "VK_", "VULKAN_", "DISABLE_LAYER_", "ENABLE_LAYER_", "MESA_", "GALLIUM_", "LIBGL_",
                            "EGL_", "RADV_", "ACO_", "AMDVLK_", "ANV_", "INTEL_", "NVK_", "AMD_", "AMDGPU_", "HSA_",
                            "ROCR_", "ROCM_", "ROC_", "HIP_", "ROCBLAS_", "TENSILE_", "GPU_", "CUDA_", "NVIDIA_",
                            "__GL_", "__NV_", "__VK_", "METAL_", "MTL_", "OCL_", "ZE_", "ONEAPI_", "SYCL_", "GGML_",
                            "LLAMA_", "MTMD_", "STEMS_", "OMP_", "GOMP_", "KMP_", "MKL_", "OPENBLAS_", "MALLOC_"),
                    Set.copyOf(DRIVER_VARIABLES));

    /** The variables that give a Hugging Face token: ignored by the shared server, which reads {@link #tokenFile}. */
    private static final List<String> TOKEN_VALUES = List.of("HF_TOKEN", "HUGGING_FACE_HUB_TOKEN");

    /**
     * What to say of the variables in {@code env} that would move a model cache, a token or fine-tune sets elsewhere,
     * and that the shared server ignores, as it reads these locations: each that is set and names another place,
     * {@code HF_HUB_CACHE} ({@link #hubCache}), {@code HF_HOME} ({@link #modelCache}), {@code XDG_CACHE_HOME} when
     * {@code HF_HOME} isn't set (it is read for the cache only then), {@code FORNAX_HOME} when its {@code sets} holds sets and isn't
     * {@code sets} (the shared server's, {@link #setsInUse}; null not to ask), as those aren't the account's (with a
     * {@value #DATA_DIR}, the shared server's; either way, where install.sh moves them only on Linux and macOS, as only
     * there it runs and keeps them in its folder), each of {@link #MODEL_DIRS_VARIABLES} that
     * lists a folder not in {@link #modelDirs}, and {@code HF_TOKEN} or
     * {@code HUGGING_FACE_HUB_TOKEN}, set at all ({@link #tokenFile} is read in their place); null for none. The one
     * message the launcher, {@code fornax server} and {@code fornax}'s other commands say, each once.
     */
    public String ignoredVariables(java.util.function.UnaryOperator<String> env, Path sets) {
        return ignoredVariables(env, sets, System.getProperty("os.name"));
    }

    /** {@link #ignoredVariables(java.util.function.UnaryOperator, Path)} on the OS {@code osName}. */
    String ignoredVariables(java.util.function.UnaryOperator<String> env, Path sets, String osName) {
        List<String> cache = new ArrayList<>();
        String hubCache = blankAsNone(env.apply("HF_HUB_CACHE")), hfHome = blankAsNone(env.apply(HF_HOME)),
                xdg = blankAsNone(env.apply("XDG_CACHE_HOME")), fornaxHome = blankAsNone(env.apply("FORNAX_HOME"));
        if (hubCache != null && !same(expandHome(hubCache), hubCache())) cache.add("HF_HUB_CACHE=" + hubCache);
        if (hfHome != null && !same(expandHome(hfHome), modelCache)) cache.add("HF_HOME=" + hfHome);
        if (hfHome == null && xdg != null && !same(expandHome(xdg).resolve("huggingface"), modelCache))
            cache.add("XDG_CACHE_HOME=" + xdg);
        Path otherSets = sets == null || fornaxHome == null ? null : fornaxHomeSets(fornaxHome, sets);
        boolean setsMoved = otherSets != null;
        List<String> tokens = TOKEN_VALUES.stream().filter(n -> blankAsNone(env.apply(n)) != null).toList();
        List<String> folders = new ArrayList<>();
        for (String name : MODEL_DIRS_VARIABLES) {
            String v = blankAsNone(env.apply(name));
            if (v != null && java.util.Arrays.stream(v.split(java.util.regex.Pattern.quote(java.io.File.pathSeparator)))
                    .map(String::strip).filter(e -> !e.isEmpty()).anyMatch(e -> !searched(e))) folders.add(name + "=" + v);
        }
        if (cache.isEmpty() && !setsMoved && tokens.isEmpty() && folders.isEmpty()) return null;
        StringBuilder b = new StringBuilder("the shared server's models are in " + hubCache() + " (" + MODEL_CACHE
                + " from " + modelCacheFrom + ")");
        if (!cache.isEmpty()) b.append("; ignoring ").append(String.join(", ", cache)).append(", which name")
                .append(cache.size() == 1 ? "s" : "").append(" another cache: set ").append(MODEL_CACHE).append(" in ")
                .append(FILE).append(" to move it");
        if (!folders.isEmpty()) b.append("; ignoring ").append(String.join(", ", folders)).append(", which list")
                .append(folders.size() == 1 ? "s" : "").append(" other model folders: set ").append(MODEL_DIRS)
                .append(" in ").append(FILE).append(" to search them");
        if (setsMoved) b.append("; ignoring the fine-tune sets in ").append(otherSets).append(" (FORNAX_HOME=")
                .append(fornaxHome).append("), which aren't the ").append(DEFAULT.equals(dataDirFrom) ? "account's"
                        : "shared server's").append(" (those are in ").append(sets).append(DEFAULT.equals(dataDirFrom)
                        && !windows(osName) ? "), and running install.sh again moves them there"
                        : "): move the ones to keep there");
        if (!tokens.isEmpty()) b.append("; ignoring ").append(String.join(" and ", tokens))
                .append(", as its Hugging Face token is the one in ").append(tokenFile());
        return b.toString();
    }

    /**
     * {@code sets/} in {@code ~/.local/share/fornax} under the account's home {@code home}: the account's fine-tune
     * sets on Linux, macOS and the others, and where Windows kept them too before #1275 (now
     * {@link #accountSets(String, String)}). Never moved by {@code FORNAX_HOME} or {@code XDG_DATA_HOME}.
     */
    public static Path accountSets(String home) {
        return Path.of(home).resolve(".local").resolve("share").resolve("fornax").resolve("sets");
    }

    /**
     * The account's fine-tune sets on the OS {@code osName}, those of every app and of the shared server when no
     * config sets {@value #DATA_DIR} ({@link #sets}), under the account's home {@code home} (#1261): on Windows
     * {@code sets} in the app-data folder of the shared server's default data directory,
     * {@code ~\AppData\Local\fornax\sets}, beside its {@code server} ({@link ServerDiscovery#defaultDataDir} with no
     * environment, so never moved by {@code LOCALAPPDATA}), as the Linux one is beside it in
     * {@code ~/.local/share/fornax} (#1275); elsewhere {@link #accountSets(String)}.
     */
    public static Path accountSets(String osName, String home) {
        return windows(osName) ? ServerDiscovery.defaultDataDir(osName, n -> null, home).resolveSibling("sets")
                : accountSets(home);
    }

    /**
     * The shared server's fine-tune sets: {@code sets} in {@link #dataDir} when a config sets {@value #DATA_DIR}, so an
     * administrator who moves its data moves them with it (#1275); else the account's on the OS {@code osName}, under
     * the account's home {@code home} ({@link #accountSets(String, String)}). The folder used while sets kept before
     * #1275 are still found is {@link #setsInUse}.
     */
    public Path sets(String osName, String home) {
        return DEFAULT.equals(dataDirFrom) ? accountSets(osName, home) : dataDir.resolve("sets");
    }

    /**
     * The folder the shared server reads its fine-tune sets from and pulls them into, on the OS {@code osName}, under
     * the account's home {@code home}: {@link #sets}, or, while only it holds sets, {@link #accountSets(String)},
     * where the shared server kept them before #1275 whatever its config or OS ({@link #earlierOr}). It exists so
     * that one answer serves the launcher, which says what it ignores beside them ({@link #ignoredVariables}), and the
     * shared server and {@code fornax}'s commands, which use them (fornax-core's {@code FornaxHome.sharedSets}):
     * asked apart, the launcher said it ignored sets the server used.
     */
    public Path setsInUse(String osName, String home) { return setsInUse(osName, home, SharedLocations::earlierOr); }

    /**
     * {@link #setsInUse(String, String)} with {@code pick} choosing, from the earlier folder and {@link #sets} in that
     * order, as {@link #earlierOr} does: so that fornax-core's {@code FornaxHome.sharedSets} can settle the choice once
     * a process and warn of it, still asking here which two folders they are.
     */
    public Path setsInUse(String osName, String home, java.util.function.BinaryOperator<Path> pick) {
        return pick.apply(accountSets(home), sets(osName, home));
    }

    /**
     * {@code now}, the folder fine-tune sets are kept in now, or {@code earlier}, where an earlier Fornax4j kept them,
     * while only it holds sets ({@link #holdsSets}) and isn't {@code now} ({@link #same}): one of the two given. No
     * file is looked at when they are one folder by name, the usual case. Only looks: nothing is made, moved or
     * deleted, as a move that fails half-way, or races a pull, could lose a set. Public so that fornax-core's
     * {@code FornaxHome}, which finds every app's earlier sets too, decides as {@link #setsInUse} does.
     */
    public static Path earlierOr(Path earlier, Path now) {
        if (earlier.toAbsolutePath().normalize().equals(now.toAbsolutePath().normalize())) return now;
        return holdsSets(earlier) && !same(earlier, now) && !holdsSets(now) ? earlier : now;
    }

    /**
     * Whether {@code dir} is a folder with fine-tune sets in it: anything but the lock file a pull leaves behind
     * ({@link #SETS_LOCK}); false when it can't be listed. Follows a link to
     * list where it leads. Public so that fornax-core's {@code FornaxHome} warns of the sets {@link #earlierOr} passes
     * over by the same test.
     */
    public static boolean holdsSets(Path dir) {
        if (!Files.isDirectory(dir)) return false;
        try (var in = Files.list(dir)) {
            return in.anyMatch(p -> !p.getFileName().toString().equals(SETS_LOCK));
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /**
     * The file in a fine-tune sets' folder whose lock a pull holds while it writes a manifest, left behind: not a set
     * ({@link #holdsSets}). Its one home, fornax-core's {@code FineTunes} locks it by this name.
     */
    public static final String SETS_LOCK = ".names.lock";

    private static String blankAsNone(String s) { return s == null || s.isBlank() ? null : s; }

    /**
     * {@code sets/} in {@code fornaxHome} when it holds sets ({@link #holdsSets}) and isn't {@code sets}, the shared
     * server's: sets an earlier Fornax4j kept there, which the shared server doesn't read; else null, as
     * {@code FORNAX_HOME} is then only install.sh's place for the versions, nothing to warn of.
     */
    private static Path fornaxHomeSets(String fornaxHome, Path sets) {
        try {
            Path dir = expandHome(fornaxHome).resolve("sets");
            return same(dir, sets) || !holdsSets(dir) ? null : dir;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Whether the folder {@code dir}, as a model-folder variable lists it, is one of {@link #modelDirs}. */
    private boolean searched(String dir) {
        try {
            Path p = Path.of(dir);
            return modelDirs.stream().anyMatch(d -> same(p, d));
        } catch (InvalidPathException e) {
            return false;
        }
    }

    /** {@code path}, with a leading {@code ~} as {@code user.home}, as Python's {@code expanduser} (and HfCache) reads it. */
    private static Path expandHome(String path) {
        String p = path.strip();
        if (p.equals("~") || p.startsWith("~/") || p.startsWith("~" + java.io.File.separator))
            return Path.of(System.getProperty("user.home") + p.substring(1));
        return Path.of(p);
    }

    /**
     * The variables that say which Hub to ask and whether to ask it at all, {@code HF_ENDPOINT} and
     * {@code HF_HUB_OFFLINE}: no app's reaches the shared server, which asks its {@link #hubEndpoint} unless
     * {@link #offline}, so that no one app's mirror or offline setting is every app's.
     */
    public static final List<String> HUB_VARIABLES = List.of("HF_ENDPOINT", "HF_HUB_OFFLINE");

    /**
     * The variable that says where install.sh puts Fornax4j's versions, and that moved the fine-tune sets up to 0.4.8
     * ({@code FORNAX_HOME}): it doesn't reach the shared server, whose sets are in the account's own data folder, as
     * every app's are, or its config's {@value #DATA_DIR} ({@link #sets}).
     */
    public static final List<String> FORNAX_HOME_VARIABLES = List.of("FORNAX_HOME");

    /**
     * The variables that list model folders ({@code FORNAX_MODEL_DIRS}, and Studio's earlier
     * {@code FORNAX_STUDIO_MODEL_DIRS}): none reaches the shared server, whose folders are {@link #modelDirs}.
     */
    public static final List<String> MODEL_DIRS_VARIABLES = List.of("FORNAX_MODEL_DIRS", "FORNAX_STUDIO_MODEL_DIRS");

    /**
     * The variables that give a Hugging Face token, or the file it is in: none reaches the shared server, which reads
     * its token from {@link #tokenFile} alone, so no one app's token is every app's.
     */
    public static final List<String> HF_TOKEN_VARIABLES = List.of("HF_TOKEN", "HUGGING_FACE_HUB_TOKEN", "HF_TOKEN_PATH");

    /**
     * The shared server's Hugging Face token file: {@code token} in {@link #modelCache}, where {@code hf auth login}
     * writes it when {@code HF_HOME} is the model cache (the default one, {@code ~/.cache/huggingface}, without it).
     */
    public Path tokenFile() { return modelCache.resolve("token"); }

    /** {@link #modelCache}'s {@code hub} folder: the cache itself, as {@code HF_HUB_CACHE} would name it. */
    public Path hubCache() { return modelCache.resolve("hub"); }

    /**
     * What makes the shared server offline, as its refusals say it: {@code offline = true in <file>}; null when
     * {@link #offline} is false.
     */
    public String offlineWhy() { return offline ? OFFLINE + " = true in " + offlineFrom : null; }

    /**
     * Whether {@code dir} is {@link #dataDir}, the shared server's: compared as full, normalised paths, and by their
     * real paths too when both are there, so a link to it is it. A server for it is the shared server, whose model
     * cache is {@link #modelCache}; a server for any other is an app's own.
     */
    public boolean isShared(Path dir) { return same(dir, dataDir); }

    /**
     * The shared server's locations, {@code resolve}'s, when {@code dataDir}, a data directory a server is started for
     * with discovery on, is the shared server's ({@link #isShared}); else null, for a server of its own, whose
     * locations are its caller's. A config that isn't taken, or an account whose home the OS can't give
     * ({@link IllegalStateException} from {@code resolve}), leaves that unknown: it is said once to {@code warn}, as a
     * line that starts {@code warning: }, and the server starts as one of its own, as a named data directory does
     * ({@code --data-dir}, {@value ServerDiscovery#DATA_DIR_ENV}, a builder's).
     */
    public static SharedLocations forServer(Path dataDir, java.util.function.Supplier<SharedLocations> resolve,
            java.util.function.Consumer<String> warn) {
        SharedLocations l;
        try {
            l = resolve.get();
        } catch (IllegalStateException e) {
            warn.accept("warning: " + e.getMessage() + "; this server's data directory, " + dataDir
                    + ", is named, so it starts as a server of its own");
            return null;
        }
        return l.isShared(dataDir) ? l : null;
    }

    /**
     * What to say when the shared server's data directory, the default under the account's home {@code home}, isn't
     * there yet, but one where the rule before #1261 put it (under {@code XDG_DATA_HOME}, or on Windows
     * {@code LOCALAPPDATA}, read from {@code env}, which no longer move it) is: its pins would otherwise seem lost. Null
     * when this data directory comes from a config, the two are one, the old one isn't there, or the new one is.
     * Nothing is moved.
     */
    public String formerDataDir(java.util.function.UnaryOperator<String> env, String os, String home) {
        if (!DEFAULT.equals(dataDirFrom)) return null;
        Path former = ServerDiscovery.defaultDataDir(os, env, home);
        if (same(former, dataDir) || !Files.isDirectory(former) || Files.exists(dataDir, LinkOption.NOFOLLOW_LINKS))
            return null;
        return "the shared server's data directory is " + dataDir + " now, under the account's home, which "
                + (windows(os) ? "LOCALAPPDATA" : "XDG_DATA_HOME") + " no longer moves; the one it used before, " + former
                + ", is left as it is: to keep using it, set " + DATA_DIR + " = " + former + " in "
                + userConfigDir(os, home).resolve(FILE) + ", or move it to " + dataDir;
    }

    /**
     * What the shared server says at start of its locations, besides an older data directory ({@link #formerDataDir}):
     * a user's config the machine's passes over ({@link #userConfigSkipped}), which would otherwise be ignored unsaid,
     * what is said of the machine's config ({@link #machineConfigNote}), and what {@code env}
     * says that it ignores ({@link #ignoredVariables}, its fine-tune sets {@code sets}). Each once, as the server
     * starts once.
     */
    public List<String> startNotes(java.util.function.UnaryOperator<String> env, Path sets) {
        List<String> notes = new ArrayList<>();
        if (machineConfigNote != null) notes.add(machineConfigNote);
        if (userConfigSkipped != null) notes.add(userConfigSkipped);
        String ignored = ignoredVariables(env, sets);
        if (ignored != null) notes.add(ignored);
        return notes;
    }

    /** Whether {@code a} and {@code b} name one folder: the same full normalised path, or the same real path. */
    public static boolean same(Path a, Path b) {
        Path x = a.toAbsolutePath().normalize(), y = b.toAbsolutePath().normalize();
        if (x.equals(y)) return true;
        try { return Files.exists(x) && Files.exists(y) && Files.isSameFile(x, y); }
        catch (IOException | SecurityException e) { return false; }
    }

    /**
     * The machine's config folder: {@code fornax4j} in the machine's {@code ProgramData} on Windows, found from the OS
     * ({@link WindowsOwnership#programData}), never from {@code %ProgramData%}; {@code /etc/fornax4j} elsewhere.
     *
     * @throws IllegalStateException on Windows, when the OS can't give its {@code ProgramData}
     */
    public static Path machineConfigDir(String osName) {
        return windows(osName) ? WindowsOwnership.programData().resolve("fornax4j") : Path.of("/etc", "fornax4j");
    }

    /**
     * The user's config folder under the account's home {@code home}: {@code ~/Library/Application Support/fornax4j}
     * on macOS, Apple's place for an app's own files, beside the data directory's {@code fornax} folder;
     * {@code ~\AppData\Local\fornax4j} on Windows, the local, not roaming, folder, as the config names this machine's
     * disks, and found from the home rather than {@code LOCALAPPDATA}, which a caller's environment can move;
     * {@code ~/.config/fornax4j} elsewhere, the XDG default, never {@code XDG_CONFIG_HOME}, for the same reason.
     */
    public static Path userConfigDir(String osName, String home) {
        String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
        if (os.startsWith("mac")) return Path.of(home, "Library", "Application Support", "fornax4j");
        if (os.startsWith("windows")) return Path.of(home, "AppData", "Local", "fornax4j");
        return Path.of(home, ".config", "fornax4j");
    }

    private static boolean windows(String osName) {
        return osName != null && osName.toLowerCase(Locale.ROOT).startsWith("windows");
    }

    /** {@code value} as a path: a full one, or {@code ~/...} under {@code home}; checked by {@link #parse} already. */
    private static Path path(String value, String home) {
        if (value.equals("~")) return Path.of(home);
        if (value.startsWith("~/") || value.startsWith("~\\")) return Path.of(home, value.substring(2));
        return Path.of(value);
    }

    /**
     * The settings the config at {@code file} makes; null when there is none.
     *
     * @throws IllegalStateException for one there that isn't taken
     */
    static Map<String, String> read(Path file, String home, boolean machine, String separator) {
        return read(file, machine ? MACHINE : ACCOUNT, home, machine, separator);
    }

    /**
     * {@link #read(Path, String, boolean, String)}, the file checked by {@code check}.
     *
     * @throws TrustedFile.Skipped   for one {@code check} passes over: as it says, a phrase after the file's name
     * @throws IllegalStateException for one there that isn't taken
     */
    private static Map<String, String> read(Path file, TrustedFile check, String home, boolean machine,
            String separator) {
        TrustedFile.Content c;
        try {
            c = fetch(file, check);
        } catch (TrustedFile.Blocked e) {
            throw refused(file, e.getMessage());
        }
        return c == null ? null : taken(file, c.bytes(), home, machine, separator);
    }

    /**
     * What the machine's config makes, and what to say of it.
     *
     * @param values its settings; null for none
     * @param note   what to say of it, once ({@link #machineConfigNote}); null for nothing
     */
    private record Machine(Map<String, String> values, String note) {}

    /**
     * The machine's config at {@code file}, checked by {@code check}: its settings, kept in {@code cache} when it is
     * read with a key; or, when it is taken but another program keeps it from being read in time
     * ({@link TrustedFile.Blocked}), the settings kept there from a read of the file as it is now, said; else refused.
     *
     * @throws TrustedFile.Skipped   for one {@code check} passes over
     * @throws IllegalStateException for one there that isn't taken
     */
    private static Machine readMachine(Path file, TrustedFile check, Path cache, String home, String separator) {
        TrustedFile.Content c;
        try {
            c = fetch(file, check);
        } catch (TrustedFile.Blocked e) {
            MachineConfigCache.Copy copy = cache == null ? null : MachineConfigCache.load(cache, file, e.key());
            Map<String, String> values = copy == null ? null : cached(copy.values(), home, separator);
            if (values == null)
                throw refused(file, e.getMessage() + "; this account has no copy of its settings from a good read of "
                        + "the file as it is now to use instead" + (cache == null ? "" : " (" + cache + ")"));
            return new Machine(values, CONFIG_FILE + " " + file + " is held open, or locked, by another program, so it "
                    + "couldn't be read: its settings are taken from this account's copy of them, read from it at "
                    + copy.readAt() + " and kept in " + cache + ", which is of the file as it is now; the next start "
                    + "reads the file again");
        }
        if (c == null) return new Machine(null, null);
        Map<String, String> values = taken(file, c.bytes(), home, true, separator);
        if (c.key() != null && cache != null) MachineConfigCache.store(cache, file, c.key(), values);
        return new Machine(values, null);
    }

    /** A cached copy's settings, checked again as the machine's file's are; null when they aren't taken. */
    private static Map<String, String> cached(Map<String, String> values, String home, String separator) {
        Properties p = new Properties();
        p.putAll(values);
        java.io.StringWriter text = new java.io.StringWriter();
        try {
            p.store(text, null);
            return parse(text.toString(), home, true, separator);
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * What {@code check} reads of {@code file}; null for none there.
     *
     * @throws TrustedFile.Skipped   for one {@code check} passes over
     * @throws TrustedFile.Blocked   for one it takes but couldn't read in time
     * @throws IllegalStateException for one there that isn't taken
     */
    private static TrustedFile.Content fetch(Path file, TrustedFile check) {
        try {
            return check.read(file, MAX_BYTES);
        } catch (TrustedFile.Skipped | TrustedFile.Blocked e) {
            throw e;
        } catch (IllegalArgumentException e) {
            throw refused(file, e.getMessage());
        } catch (AccessDeniedException e) {
            throw refused(file, "can't be read by this user");
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            throw refused(file, "couldn't be read (" + e.getMessage() + ")");
        }
    }

    /**
     * The settings {@code bytes}, read from {@code file}, make.
     *
     * @throws IllegalStateException for ones that aren't taken
     */
    private static Map<String, String> taken(Path file, byte[] bytes, String home, boolean machine,
            String separator) {
        try {
            return parse(text(bytes, machine), home, machine, separator);
        } catch (IllegalArgumentException e) {
            throw refused(file, e.getMessage());
        }
    }

    private static IllegalStateException refused(Path file, String why) {
        return new IllegalStateException("the Fornax4j shared server's config " + file + " " + why);
    }

    /** What a refusal ({@link TrustedFile}) calls the file. */
    static final String CONFIG_FILE = "the Fornax4j shared server's config";

    /** What someone else who could write a config could do, as a refusal says it. */
    private static final String COULD = "move the shared server's data and models";

    /** How the machine's config is checked, and the user's ({@link TrustedFile}). */
    private static final TrustedFile MACHINE = TrustedFile.machine(CONFIG_FILE, COULD),
            ACCOUNT = TrustedFile.account(CONFIG_FILE, COULD);

    /**
     * {@code bytes} as text: at most {@link #MAX_BYTES}, in UTF-8. The machine's is refused, naming the line, for a
     * byte order mark, UTF-16 (a UTF-16 byte order mark, or a NUL byte, which UTF-16 text of ASCII has) and anything
     * that isn't UTF-8; the user's only for what isn't UTF-8.
     *
     * @throws IllegalArgumentException for bytes that aren't taken: why, as a phrase after the file's name
     */
    static String text(byte[] bytes, boolean machine) {
        if (bytes.length > MAX_BYTES) throw new IllegalArgumentException("is longer than " + MAX_BYTES + " bytes");
        String asUtf8 = ": save it as UTF-8, without a byte order mark";
        if (machine) {
            if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF)
                throw new IllegalArgumentException("at line 1 starts with a byte order mark" + asUtf8);
            if (bytes.length >= 2 && ((bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE
                    || (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF))
                throw new IllegalArgumentException("at line 1 starts with a UTF-16 byte order mark: it is UTF-16 text"
                        + asUtf8);
            for (int i = 0; i < bytes.length; i++)
                if (bytes[i] == 0)
                    throw new IllegalArgumentException("at line " + lineAt(bytes, i) + " has a NUL byte, as UTF-16 "
                            + "text has" + asUtf8);
        }
        CharsetDecoder d = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        java.nio.ByteBuffer in = java.nio.ByteBuffer.wrap(bytes);
        CharBuffer out = CharBuffer.allocate(bytes.length + 1);
        CoderResult r = d.decode(in, out, true);
        if (!r.isError()) r = d.flush(out);
        if (r.isError())
            throw new IllegalArgumentException(machine ? "at line " + lineAt(bytes, in.position()) + " isn't UTF-8 text"
                    : "isn't UTF-8 text");
        return out.flip().toString();
    }

    /** The line, from 1, that byte {@code at} of {@code bytes} is on: lines end at \n, \r\n or \r, as properties'. */
    private static int lineAt(byte[] bytes, int at) {
        int line = 1;
        for (int i = 0; i < at && i < bytes.length; i++) {
            if (bytes[i] == '\n') line++;
            else if (bytes[i] == '\r' && (i + 1 >= bytes.length || bytes[i + 1] != '\n')) line++;
        }
        return line;
    }

    /** The keys a config may have: the machine's, and the user's, which may not allow itself. */
    private static final Set<String> MACHINE_KEYS = Set.of(DATA_DIR, MODEL_CACHE, MODEL_DIRS, LIBRARY_PATH, BACKEND,
            ALLOW_CPU, HUB_ENDPOINT, OFFLINE, ALLOW_USER_CONFIG),
            USER_KEYS = Set.of(DATA_DIR, MODEL_CACHE, MODEL_DIRS, LIBRARY_PATH, BACKEND, ALLOW_CPU, HUB_ENDPOINT,
                    OFFLINE);

    /** A Windows path on a drive but not from its root, {@code C:x.json}: what {@code C:\\x.json} reads as unescaped. */
    private static final java.util.regex.Pattern DRIVE_RELATIVE = java.util.regex.Pattern.compile("[A-Za-z]:(?![\\\\/]).*");

    /** What {@value #BACKEND} takes: a natives jar's backend's name, as {@code FORNAX_BACKEND} does. */
    private static final java.util.regex.Pattern BACKEND_NAME = java.util.regex.Pattern.compile("[a-z][a-z0-9]*");

    /**
     * A config's settings from its text: only the keys it may have, each once, each with a value; a path a full one
     * or {@code ~/...}, as is each of {@value #MODEL_DIRS}' (separated by {@code separator}, none empty);
     * {@value #HUB_ENDPOINT} a Hub's URL ({@link #hubEndpointRefusal}); {@value #ALLOW_USER_CONFIG},
     * {@value #ALLOW_CPU} and {@value #OFFLINE} {@code true} or {@code false}; a {@value #DRIVER_ENVIRONMENT} key's
     * name one of {@link #DRIVER_VARIABLES}, its value any but one with a control character, which no variable could
     * hold, or on Windows a path on a drive not from its root ({@code C:x.json}, as {@code C:\x.json} unescaped reads).
     * The machine's ({@code machine}) refusals name the line, "at line 3 has the key allow-user-confg, which it doesn't
     * take (...)"; the user's are as they were. A key the machine's doesn't take is refused, a key of a later Fornax4j's
     * too, as an administrator's word is never dropped quietly.
     *
     * @throws IllegalArgumentException for anything else: why, as a phrase after the file's name
     */
    static Map<String, String> parse(String text, String home, boolean machine, String separator) {
        List<Setting> settings = settings(text, machine);
        Map<String, Integer> seen = new java.util.HashMap<>();
        for (Setting st : settings) {
            Integer before = seen.putIfAbsent(st.key(), st.line());
            if (before != null)   // the first would be dropped unsaid
                throw new IllegalArgumentException("gives " + st.key() + " twice"
                        + (machine ? ", at lines " + before + " and " + st.line() : ""));
        }
        Set<String> keys = machine ? MACHINE_KEYS : USER_KEYS;
        Map<String, String> m = new TreeMap<>();
        for (Setting st : settings) {
            try {
                check(st.key(), st.value(), keys, separator);
            } catch (IllegalArgumentException e) {
                throw machine ? new IllegalArgumentException("at line " + st.line() + " " + e.getMessage()) : e;
            }
            m.put(st.key(), st.value().strip());
        }
        return m;
    }

    /**
     * One key a config sets.
     *
     * @param line  the line, from 1, it starts on
     * @param key   the key
     * @param value its value, as properties read it
     */
    private record Setting(int line, String key, String value) {}

    /**
     * The keys {@code text} sets, in order, each with the line it starts on: its lines as properties read them, each
     * logical one (continued by an odd number of {@code \\} at its end) read on its own.
     *
     * @throws IllegalArgumentException for a line that isn't one properties read (a malformed {@code \\uXXXX})
     */
    private static List<Setting> settings(String text, boolean machine) {
        String[] lines = text.split("\r\n|\r|\n", -1);
        List<Setting> settings = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            String first = lines[i].replaceFirst("^[ \t\f]+", "");
            if (first.isEmpty() || first.charAt(0) == '#' || first.charAt(0) == '!') continue;
            int start = i;
            StringBuilder logical = new StringBuilder(lines[i]);
            while (continued(lines[i]) && i + 1 < lines.length) logical.append('\n').append(lines[++i]);
            Properties p = new Properties();
            try {
                p.load(new StringReader(logical.toString()));
            } catch (IOException | IllegalArgumentException e) {   // IAE: a malformed \\uXXXX
                throw new IllegalArgumentException((machine ? "at line " + (start + 1) + " " : "")
                        + "isn't a properties file (" + e.getMessage() + ")");
            }
            for (String k : p.stringPropertyNames()) settings.add(new Setting(start + 1, k, p.getProperty(k)));
        }
        return settings;
    }

    /** Whether {@code line} goes on to the next: it ends with an odd number of {@code \\}. */
    private static boolean continued(String line) {
        int n = 0;
        for (int i = line.length() - 1; i >= 0 && line.charAt(i) == '\\'; i--) n++;
        return n % 2 == 1;
    }

    /**
     * Why {@code key}, with {@code value}, isn't a setting a config with {@code keys} takes, thrown.
     *
     * @throws IllegalArgumentException why, as a phrase after the file's name
     */
    private static void check(String key, String value, Set<String> keys, String separator) {
        if (key.startsWith(DRIVER_PREFIX)) {
            String name = key.substring(DRIVER_PREFIX.length());
            if (!DRIVER_VARIABLES.contains(name))
                throw new IllegalArgumentException("has the key " + key + ", but " + (name.isEmpty() ? "names no "
                        + "variable" : name + " isn't") + " one of the driver-loading variables " + DRIVER_ENVIRONMENT
                        + " sets (" + String.join(", ", DRIVER_VARIABLES) + ")");
            String v = value.strip();
            if (v.isEmpty()) throw new IllegalArgumentException("gives " + key + " no value");
            if (v.chars().anyMatch(c -> c < 0x20 || c == 0x7f))
                throw new IllegalArgumentException("gives " + key + " a value with a control character");
            // on Windows (; separates a list there), C:\\x.json written C:\x.json reads as C:x.json: not the path written
            if (separator.equals(";")) for (String e : entries(v, separator))
                if (DRIVE_RELATIVE.matcher(e).matches())
                    throw new IllegalArgumentException("gives " + key + " " + e + ", which isn't a full path: a "
                            + "properties file reads \\ as an escape, so write \\ as \\\\ or /");
            return;
        }
        if (key.equals(DRIVER_ENVIRONMENT)) {
            throw new IllegalArgumentException("has the key " + DRIVER_ENVIRONMENT + ", but each variable is a key of "
                    + "its own: " + DRIVER_PREFIX + "NAME = value, such as " + DRIVER_PREFIX
                    + "VK_ICD_FILENAMES = /usr/share/vulkan/icd.d/radeon_icd.x86_64.json");
        }
        if (!keys.contains(key)) {
            throw new IllegalArgumentException(key.equals(ALLOW_USER_CONFIG)
                    ? "has " + ALLOW_USER_CONFIG + ", which only the machine's config may have"
                    : "has " + (key.isEmpty() ? "a line with no key" : "the key " + key) + ", which it doesn't take "
                    + "(it takes " + String.join(", ", java.util.stream.Stream.concat(keys.stream(),
                    java.util.stream.Stream.of(DRIVER_PREFIX + "NAME")).sorted().toList()) + ")");
        }
        String v = value.strip();
        if (v.isEmpty()) throw new IllegalArgumentException("gives " + key + " no value");
        if (key.equals(BACKEND)) {
            if (!BACKEND_NAME.matcher(v).matches())
                throw new IllegalArgumentException("gives " + key + " " + v + ", which isn't a backend's name "
                        + "(such as vulkan, hip, cuda, metal or cpu)");
        } else if (key.equals(HUB_ENDPOINT)) {
            String why = hubEndpointRefusal(v);
            if (why != null) throw new IllegalArgumentException("gives " + key + " " + why);
        } else if (key.equals(ALLOW_USER_CONFIG) || key.equals(ALLOW_CPU) || key.equals(OFFLINE)) {
            if (!v.equals("true") && !v.equals("false"))
                throw new IllegalArgumentException("gives " + key + " " + v + ", not true or false");
        } else if (key.equals(MODEL_DIRS) || key.equals(LIBRARY_PATH)) {
            for (String e : entries(v, separator)) {
                if (e.isEmpty()) throw new IllegalArgumentException("gives " + key + " an empty entry (they are "
                        + "separated by " + separator + ")");
                if (!fullPath(e)) throw new IllegalArgumentException("gives " + key + " " + e + ", which isn't a "
                        + "full path or one that starts with ~/");
            }
        } else if (!fullPath(v)) {
            throw new IllegalArgumentException("gives " + key + " " + v + ", which isn't a full path or one that "
                    + "starts with ~/");
        }
    }

    /**
     * Why {@code v} isn't a Hub's address for {@value #HUB_ENDPOINT}, as a phrase after {@code gives hub-endpoint}; null
     * for one that is: an {@code http} or {@code https} URL with a host, and nothing after its path. One with a user
     * name or password is refused, as Fornax4j never sends them; the value is never repeated, as it might
     * hold one.
     */
    static String hubEndpointRefusal(String v) {
        java.net.URI u;
        try { u = new java.net.URI(v); }
        catch (java.net.URISyntaxException e) { u = null; }
        String scheme = u == null ? null : u.getScheme();
        if (u == null || !u.isAbsolute() || u.isOpaque() || scheme == null
                || !scheme.equalsIgnoreCase("http") && !scheme.equalsIgnoreCase("https") || u.getHost() == null
                || u.getPort() > 65535)   // java.net.URI takes any digits as a port; no connection could
            return "a value that isn't an http or https URL with a host, such as " + DEFAULT_HUB_ENDPOINT;
        if (u.getRawUserInfo() != null)
            return "a URL with a user name or password, which Fornax4j never sends: give the Hub's address alone";
        if (u.getRawQuery() != null || u.getRawFragment() != null || u.getRawPath().contains("@"))
            return "a URL with more than a Hub's address (a ?, # or @ after its host): give the address alone, such as "
                    + DEFAULT_HUB_ENDPOINT;
        return null;
    }

    /** {@value #HUB_ENDPOINT}'s value, checked by {@link #parse} already, as a URI without a trailing {@code /}. */
    private static java.net.URI hubUri(String v) { return java.net.URI.create(v.replaceAll("/+$", "")); }

    /** Whether {@code v} is a full path, or {@code ~} or {@code ~/...} (the account's home). */
    private static boolean fullPath(String v) {
        if (v.equals("~") || v.startsWith("~/") || v.startsWith("~\\")) return true;
        try { return Path.of(v).isAbsolute(); }
        catch (InvalidPathException e) { return false; }
    }
}
