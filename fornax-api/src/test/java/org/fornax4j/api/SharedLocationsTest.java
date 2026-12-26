package org.fornax4j.api;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Where the shared server keeps its data and finds its models (#1261): the machine's config, then the user's, then the
 * default under the account's home; never the caller's environment. Every config is in a folder under tmp, given as
 * the machine's and the user's, so neither {@code /etc/fornax4j} nor the real {@code ~/.config/fornax4j} is read.
 */
class SharedLocationsTest {
    @TempDir Path tmp;

    Path machine() { return tmp.resolve("etc/fornax4j"); }

    Path user() { return tmp.resolve("home/.config/fornax4j"); }

    String home() { return tmp.resolve("home").toString(); }

    SharedLocations resolve() { return SharedLocations.resolve(machine(), user(), "Linux", home()); }

    static Path write(Path dir, String content) throws IOException {
        Files.createDirectories(dir);
        Path f = dir.resolve(SharedLocations.FILE);
        Files.writeString(f, content);
        return f;
    }

    @Test void withNoConfigTheyAreTheDefaultsUnderTheAccountsHome() {
        var l = resolve();
        assertEquals(Path.of(home(), ".local/share/fornax/server"), l.dataDir());
        assertEquals(Path.of(home(), ".cache/huggingface"), l.modelCache());
        assertEquals(Path.of(home(), ".cache/huggingface/hub"), l.hubCache());
        assertEquals(SharedLocations.DEFAULT, l.dataDirFrom());
        assertEquals(SharedLocations.DEFAULT, l.modelCacheFrom());
        assertEquals(List.of(), l.modelDirs());
        assertEquals(SharedLocations.DEFAULT, l.modelDirsFrom());
    }

    /**
     * On Windows the machine's file is read too (#1269), and decides as it does elsewhere: the user's isn't read
     * without allow-user-config, and a malformed one is refused. Each is checked as its file system has it: here, a
     * folder under tmp, POSIX's StrictModes; on Windows, its owner and ACL (WindowsOwnershipTest).
     */
    @Test void onWindowsTheMachinesFileIsReadToo() throws IOException {
        Path programData = tmp.resolve("ProgramData/fornax4j");
        Path m = write(programData, "model-cache = ~/machine\nallow-user-config = false\n");
        Path home = tmp.resolve("Users/jb");
        Path userDir = SharedLocations.userConfigDir("Windows 11", home.toString());
        write(userDir, "model-cache = ~/mine\n");
        var l = SharedLocations.resolve(programData, userDir, "Windows 11", home.toString());
        assertEquals(home.resolve("machine"), l.modelCache());
        assertEquals(m.toString(), l.modelCacheFrom());
        assertNotNull(l.userConfigSkipped(), "the user's, there but not read, is said");
        write(programData, "model-cache = ~/machine\nallow-user-config = true\n");
        assertEquals(home.resolve("mine"), SharedLocations.resolve(programData, userDir, "Windows 11", home.toString())
                .modelCache());
        write(programData, "nonsense = 1\n");
        var x = assertThrows(IllegalStateException.class,
                () -> SharedLocations.resolve(programData, userDir, "Windows 11", home.toString()));
        assertTrue(x.getMessage().startsWith("the Fornax4j shared server's config " + programData.resolve(SharedLocations.FILE)),
                x.getMessage());
    }

    /**
     * Off Windows, Windows' machine folder can't be asked of the OS: a failure that says so, never a guess. On Windows,
     * WindowsOwnershipTest checks the real one.
     */
    @Test @EnabledOnOs({OS.LINUX, OS.MAC})
    void windowsMachineFolderIsAskedOfTheOs() {
        var x = assertThrows(IllegalStateException.class, () -> SharedLocations.machineConfigDir("Windows 11"));
        assertTrue(x.getMessage().startsWith("can't find the machine's ProgramData folder from the OS: "), x.getMessage());
        assertThrows(IllegalStateException.class, () -> SharedLocations.resolve("Windows 11", home()));
    }

    /** model-dirs: full paths or ~/..., separated as FORNAX_MODEL_DIRS is, in order. */
    @Test void modelDirsAreAListOfPaths() throws IOException {
        Path f = write(user(), "model-dirs = ~/ComfyUI/models : /mnt/models\n");
        var l = resolve();
        assertEquals(List.of(Path.of(home(), "ComfyUI/models"), Path.of("/mnt/models")), l.modelDirs());
        assertEquals(f.toString(), l.modelDirsFrom());
        assertEquals(Path.of(home(), ".cache/huggingface"), l.modelCache(), "the others left as they were");

        Path h = tmp.resolve("Users/jb");
        write(SharedLocations.userConfigDir("Windows 11", h.toString()), "model-dirs = ~/a;~/b\n");
        assertEquals(List.of(h.resolve("a"), h.resolve("b")), SharedLocations.resolve(null,
                SharedLocations.userConfigDir("Windows 11", h.toString()), "Windows 11", h.toString()).modelDirs(),
                "; on Windows");
    }

    /** The user's model-dirs, where the machine's allows it, replaces the machine's list: the two aren't joined. */
    @Test void theUsersModelDirsReplaceTheMachines() throws IOException {
        Path m = write(machine(), "model-dirs = /srv/comfy\n");
        write(user(), "model-dirs = /mine/comfy\n");
        assertEquals(List.of(Path.of("/srv/comfy")), resolve().modelDirs(), "the machine's wins");
        assertEquals(m.toString(), resolve().modelDirsFrom());
        write(machine(), "model-dirs = /srv/comfy\nallow-user-config = true\n");
        assertEquals(List.of(Path.of("/mine/comfy")), resolve().modelDirs());
        write(machine(), "allow-user-config = true\n");
        write(user(), "model-cache = /mine/hf\n");
        assertEquals(List.of(), resolve().modelDirs(), "neither sets it: none");
    }

    /** On each OS, the defaults and the config folders, by the os.name the rest of the code takes. */
    @Test void eachOsHasItsPlaces() {
        var mac = SharedLocations.resolve(tmp.resolve("none"), tmp.resolve("none"), "Mac OS X", "/Users/jb");
        assertEquals(Path.of("/Users/jb/Library/Application Support/fornax/server"), mac.dataDir());
        assertEquals(Path.of("/Users/jb/.cache/huggingface"), mac.modelCache());
        assertEquals(Path.of("/etc/fornax4j"), SharedLocations.machineConfigDir("Mac OS X"));
        assertEquals(Path.of("/Users/jb/Library/Application Support/fornax4j"),
                SharedLocations.userConfigDir("Mac OS X", "/Users/jb"));

        var windows = SharedLocations.resolve(tmp.resolve("none"), tmp.resolve("none"), "Windows 11", "C:\\Users\\jb");
        assertEquals(Path.of("C:\\Users\\jb", "AppData", "Local", "fornax", "server"), windows.dataDir(),
                "from the home, never LOCALAPPDATA");
        assertEquals(Path.of("C:\\Users\\jb", ".cache", "huggingface"), windows.modelCache());
        assertEquals(Path.of("C:\\Users\\jb", "AppData", "Local", "fornax4j"),
                SharedLocations.userConfigDir("Windows 11", "C:\\Users\\jb"));

        assertEquals(Path.of("/etc/fornax4j"), SharedLocations.machineConfigDir("Linux"));
        assertEquals(Path.of("/home/jb/.config/fornax4j"), SharedLocations.userConfigDir("Linux", "/home/jb"));
        assertEquals(Path.of("/home/jb/.config/fornax4j"), SharedLocations.userConfigDir("FreeBSD", "/home/jb"),
                "the others as Linux");
    }

    /**
     * The fine-tune sets (#1275): with no data-dir, the account's, in ~/.local/share/fornax on Linux, macOS and the
     * others as before, and on Windows in the app-data folder beside the default data directory, from the home, never
     * LOCALAPPDATA; with a data-dir from either config, its sets folder, on every OS.
     */
    @Test void theSetsAreTheAccountsOrInTheConfigsDataDir() throws IOException {
        assertEquals(Path.of(home(), ".local/share/fornax/sets"), resolve().sets("Linux", home()));
        assertEquals(SharedLocations.accountSets(home()), SharedLocations.accountSets("Linux", home()));
        assertEquals(Path.of("/Users/jb/.local/share/fornax/sets"), SharedLocations.resolve(tmp.resolve("none"),
                tmp.resolve("none"), "Mac OS X", "/Users/jb").sets("Mac OS X", "/Users/jb"), "macOS as before");
        assertEquals(Path.of("/home/jb/.local/share/fornax/sets"), SharedLocations.accountSets("FreeBSD", "/home/jb"));

        var windows = SharedLocations.resolve(tmp.resolve("none"), tmp.resolve("none"), "Windows 11", "C:\\Users\\jb");
        Path appData = Path.of("C:\\Users\\jb", "AppData", "Local", "fornax");
        assertEquals(appData.resolve("sets"), windows.sets("Windows 11", "C:\\Users\\jb"));
        assertEquals(appData.resolve("sets"), SharedLocations.accountSets("Windows 11", "C:\\Users\\jb"));
        assertEquals(windows.dataDir().resolveSibling("sets"), windows.sets("Windows 11", "C:\\Users\\jb"),
                "beside the default data directory");

        Path f = write(user(), "data-dir = ~/srv/fornax\n");
        var l = resolve();
        assertEquals(f.toString(), l.dataDirFrom());
        assertEquals(Path.of(home(), "srv/fornax/sets"), l.sets("Linux", home()), "the user's data-dir");
        write(machine(), "data-dir = /srv/fornax/server\n");
        assertEquals(Path.of("/srv/fornax/server/sets"), resolve().sets("Linux", home()), "the machine's");

        Path h = tmp.resolve("Users/jb");
        Path dir = SharedLocations.userConfigDir("Windows 11", h.toString());
        write(dir, "data-dir = ~/fx\n");
        assertEquals(h.resolve("fx/sets"), SharedLocations.resolve(null, dir, "Windows 11", h.toString())
                .sets("Windows 11", h.toString()), "on Windows too");
    }

    /** No variable of the caller's moves them: only the home given, the account's from the OS. */
    @Test void theCallersEnvironmentMovesNothing() {
        Map<String, String> env = Map.of("HOME", "/sandbox", "HF_HOME", "/sandbox/hf", "HF_HUB_CACHE", "/sandbox/hub",
                "XDG_DATA_HOME", "/sandbox/data", "XDG_CACHE_HOME", "/sandbox/cache", "XDG_CONFIG_HOME", "/sandbox/config",
                "LOCALAPPDATA", "/sandbox/local", "FORNAX_HOME", "/sandbox/fornax");
        // a home under tmp: its config is looked for, its path checked, and macOS's /home is the admin group's (#1281)
        var l = SharedLocations.resolve("Linux", home());
        assertEquals(Path.of(home(), ".local/share/fornax/server"), l.dataDir());
        assertEquals(Path.of(home(), ".cache/huggingface"), l.modelCache());
        assertEquals(Path.of(home(), ".local/share/fornax/server"), ServerDiscovery.dataDir(env::get, "Linux", this::home));
        // FORNAX_DATA_DIR still names another data directory, a server of an app's own
        Map<String, String> own = new HashMap<>(env);
        own.put(ServerDiscovery.DATA_DIR_ENV, "/srv/mine");
        assertEquals(Path.of("/srv/mine"), ServerDiscovery.dataDir(own::get, "Linux", () -> {
            throw new AssertionError("the home asked for with FORNAX_DATA_DIR set");
        }));
    }

    @Test void theUsersConfigAppliesWithNoMachineConfig() throws IOException {
        Path f = write(user(), "data-dir = /srv/fornax/server\nmodel-cache = ~/models/hf\n");
        var l = resolve();
        assertEquals(Path.of("/srv/fornax/server"), l.dataDir());
        assertEquals(Path.of(home(), "models/hf"), l.modelCache(), "~ is the account's home");
        assertEquals(f.toString(), l.dataDirFrom());
        assertEquals(f.toString(), l.modelCacheFrom());
    }

    @Test void theUsersConfigMaySetOneAndLeaveTheOtherTheDefault() throws IOException {
        write(user(), "model-cache=/big/huggingface\n");
        var l = resolve();
        assertEquals(Path.of(home(), ".local/share/fornax/server"), l.dataDir());
        assertEquals(SharedLocations.DEFAULT, l.dataDirFrom());
        assertEquals(Path.of("/big/huggingface"), l.modelCache());
    }

    @Test void theMachinesConfigWinsOverTheUsers() throws IOException {
        Path m = write(machine(), "# the admin's\nmodel-cache = /srv/models\n");
        write(user(), "model-cache = /mine/models\ndata-dir = /mine/data\n");
        var l = resolve();
        assertEquals(Path.of("/srv/models"), l.modelCache());
        assertEquals(m.toString(), l.modelCacheFrom());
        assertEquals(Path.of(home(), ".local/share/fornax/server"), l.dataDir(),
                "the user's isn't read at all: what the machine's leaves out is the default");

        write(machine(), "model-cache = /srv/models\nallow-user-config = false\n");
        assertEquals(Path.of("/srv/models"), resolve().modelCache());
    }

    @Test void theUsersConfigAppliesWhereTheMachinesAllowsIt() throws IOException {
        Path m = write(machine(), "model-cache = /srv/models\ndata-dir = ~/fornax-data\nallow-user-config = true\n");
        Path u = write(user(), "model-cache = /mine/models\n");
        var l = resolve();
        assertEquals(Path.of("/mine/models"), l.modelCache());
        assertEquals(u.toString(), l.modelCacheFrom());
        assertEquals(Path.of(home(), "fornax-data"), l.dataDir(), "what the user's leaves out is the machine's");
        assertEquals(m.toString(), l.dataDirFrom());
    }

    /** A config that isn't taken fails, naming it and saying why: never passed over for the next place. */
    @Test void aMalformedConfigFailsWithWhy() throws IOException {
        Map<String, String> user = new java.util.LinkedHashMap<>();
        user.put("cache = /x\n",
                "has the key cache, which it doesn't take (it takes allow-cpu, backend, data-dir, driver-environment.NAME, "
                        + "hub-endpoint, library-path, model-cache, model-dirs, offline)");
        user.put("model-dirs = /a:models\n",
                "gives model-dirs models, which isn't a full path or one that starts with ~/");
        user.put("model-dirs = /a::/b\n", "gives model-dirs an empty entry (they are separated by :)");
        user.put("model-dirs = /a:\n", "gives model-dirs an empty entry (they are separated by :)");
        user.put("model-cache = /a\nmodel-cache = /b\n", "gives model-cache twice");
        user.put("model-cache = models\n", "gives model-cache models, which isn't a full path or one that starts with ~/");
        user.put("data-dir =\n", "gives data-dir no value");
        user.put("allow-user-config = true\n", "has allow-user-config, which only the machine's config may have");
        user.put("data-dir = /a\\u00\n", "isn't a properties file");
        for (var e : user.entrySet()) {
            Path f = write(user(), e.getKey());
            var x = assertThrows(IllegalStateException.class, this::resolve, e.getKey());
            assertTrue(x.getMessage().startsWith("the Fornax4j shared server's config " + f + " " + e.getValue()),
                    x.getMessage());
        }
        Files.delete(user().resolve(SharedLocations.FILE));
        Path m = write(machine(), "allow-user-config = yes\n");
        var x = assertThrows(IllegalStateException.class, this::resolve);
        assertEquals("the Fornax4j shared server's config " + m + " at line 1 gives allow-user-config yes, not true or "
                + "false", x.getMessage());
        Files.writeString(m, "model-cache = /a\nfoo = 1\n");
        x = assertThrows(IllegalStateException.class, this::resolve);
        assertTrue(x.getMessage().contains("it takes allow-cpu, allow-user-config, backend, data-dir, driver-environment.NAME, "
                + "hub-endpoint, library-path, model-cache, model-dirs, offline"),
                x.getMessage());
    }

    /** A user's config the machine's doesn't allow isn't read, so it isn't refused either; one it allows is. */
    @Test void aMalformedUsersConfigIsNotReadWhenTheMachinesDoesNotAllowIt() throws IOException {
        write(user(), "nonsense = 1\n");
        write(machine(), "model-cache = /srv/models\n");
        assertEquals(Path.of("/srv/models"), resolve().modelCache());
        write(machine(), "allow-user-config = true\n");
        assertThrows(IllegalStateException.class, this::resolve);
    }

    /** One someone else could write is refused, as an install record is: they could move the server's data. */
    @Test
    @EnabledOnOs(value = {OS.LINUX, OS.MAC}, disabledReason = "POSIX modes")
    void aConfigOthersCanWriteIsRefused() throws IOException {
        Path f = write(user(), "model-cache = /mine\n");
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-rw-rw-"));
        var x = assertThrows(IllegalStateException.class, this::resolve);
        assertTrue(x.getMessage().startsWith("the Fornax4j shared server's config " + f), x.getMessage());
        assertTrue(x.getMessage().contains("written"), x.getMessage());

        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-r--r--"));
        Files.setPosixFilePermissions(user(), PosixFilePermissions.fromString("rwxrwxrwx"));
        assertThrows(IllegalStateException.class, this::resolve, "a folder on its path others may write");

        // the machine's too: refused, never skipped as Windows skips one another account made (#1269)
        Files.setPosixFilePermissions(user(), PosixFilePermissions.fromString("rwx------"));
        Path m = write(machine(), "model-cache = /srv\n");
        Files.setPosixFilePermissions(m, PosixFilePermissions.fromString("rw-rw-rw-"));
        x = assertThrows(IllegalStateException.class, this::resolve);
        assertTrue(x.getMessage().startsWith("the Fornax4j shared server's config " + m), x.getMessage());
    }

    @Test void aFolderInPlaceOfTheFileIsRefused() throws IOException {
        Files.createDirectories(user().resolve(SharedLocations.FILE));
        var x = assertThrows(IllegalStateException.class, this::resolve);
        assertTrue(x.getMessage().endsWith("isn't a regular file"), x.getMessage());
    }

    /** The launcher's environment for the shared server: its cache as HF_HOME, and nothing that would win over it. */
    @Test void theCacheEnvironmentIsTheSharedOne() {
        var l = resolve();
        Map<String, String> env = new HashMap<>(Map.of("HF_HOME", "/sandbox/hf", "HF_HUB_CACHE", "/sandbox/hub",
                "XDG_CACHE_HOME", "/sandbox/cache", "KEEP", "1"));
        l.cacheEnvironment(env);
        assertEquals(Map.of("HF_HOME", l.modelCache().toString(), "XDG_CACHE_HOME", "/sandbox/cache", "KEEP", "1"), env);
    }

    /**
     * No token of the caller's reaches the shared server (#1261): HF_TOKEN, its old name and HF_TOKEN_PATH are taken
     * out, and its token is the model cache's token file, where hf auth login writes with HF_HOME the model cache.
     */
    @Test void noTokenOfTheCallersReachesTheSharedServer() {
        var l = resolve();
        Map<String, String> env = new HashMap<>(Map.of("HF_TOKEN", "hf_app", "HUGGING_FACE_HUB_TOKEN", "hf_old",
                "HF_TOKEN_PATH", "/sandbox/token", "KEEP", "1"));
        l.cacheEnvironment(env);
        assertEquals(Map.of("HF_HOME", l.modelCache().toString(), "KEEP", "1"), env);
        assertEquals(l.modelCache().resolve("token"), l.tokenFile());
    }

    /**
     * Nor does the caller's Hub, offline setting, model folders or Fornax4j folder: HF_ENDPOINT, HF_HUB_OFFLINE,
     * FORNAX_MODEL_DIRS, Studio's FORNAX_STUDIO_MODEL_DIRS and FORNAX_HOME, which would move its fine-tune sets, are
     * taken out.
     */
    @Test void noHubSettingOrModelFolderOfTheCallersReachesTheSharedServer() {
        var l = resolve();
        Map<String, String> env = new HashMap<>(Map.of("HF_ENDPOINT", "https://mirror.example", "HF_HUB_OFFLINE", "1",
                "FORNAX_MODEL_DIRS", "/sandbox/comfy", "FORNAX_STUDIO_MODEL_DIRS", "/sandbox/studio",
                "FORNAX_HOME", "/sandbox/fornax", "KEEP", "1"));
        l.cacheEnvironment(env);
        assertEquals(Map.of("HF_HOME", l.modelCache().toString(), "KEEP", "1"), env);
    }

    /**
     * The configured model-dirs reach the shared server as FORNAX_MODEL_DIRS, in place of the caller's, so a launcher
     * from before model-dirs, which strips nothing and reads only that, starts it with the configured folders.
     */
    @Test void configuredModelDirsReachAnOlderLauncherAsFornaxModelDirs() throws IOException {
        write(user(), "model-dirs = ~/comfy:/mnt/models\n");
        var l = resolve();
        Map<String, String> env = new HashMap<>(Map.of("FORNAX_MODEL_DIRS", "/sandbox/comfy",
                "FORNAX_STUDIO_MODEL_DIRS", "/sandbox/studio"));
        l.cacheEnvironment(env);
        assertEquals(Map.of("HF_HOME", l.modelCache().toString(),
                "FORNAX_MODEL_DIRS", Path.of(home(), "comfy") + java.io.File.pathSeparator + "/mnt/models"), env);
    }

    @Test void theSharedDataDirIsKnownByItsPathOrALinkToIt() throws IOException {
        var l = resolve();
        assertTrue(l.isShared(l.dataDir()));
        assertTrue(l.isShared(Path.of(l.dataDir() + "/")));
        assertTrue(l.isShared(l.dataDir().resolve("x/..")));
        assertFalse(l.isShared(tmp.resolve("mine")));
        Files.createDirectories(l.dataDir());
        Path link = Files.createSymbolicLink(tmp.resolve("link"), l.dataDir());
        assertTrue(l.isShared(link));
    }

    // ---- a user's config the machine's passes over (#1261) ----

    /** A user's config that the machine's doesn't allow is said to be passed over, once, naming both; never silent. */
    @Test void aUsersConfigTheMachinesPassesOverIsSaid() throws IOException {
        Path m = write(machine(), "model-cache = /srv/models\n");
        assertNull(resolve().userConfigSkipped(), "no user's config: nothing to say");
        Path u = write(user(), "model-cache = /mine/models\n");
        assertEquals("the Fornax4j shared server's config " + u + " isn't read: the machine's, " + m + ", decides, as it "
                + "doesn't say allow-user-config = true", resolve().userConfigSkipped());
        write(machine(), "allow-user-config = false\n");
        assertNotNull(resolve().userConfigSkipped(), "false, said");
        write(machine(), "allow-user-config = true\n");
        assertNull(resolve().userConfigSkipped(), "read: nothing to say");
        Files.delete(m);
        assertNull(resolve().userConfigSkipped(), "no machine's config: the user's is read");
    }

    // ---- a machine's config skipped, on Windows (#1269) ----

    /** What WindowsOwnership's check throws for a file another account made, stood in for here. */
    static final String SKIP = "is skipped, as another account made it: it belongs to S-1-5-21-1-2-3-1001, not "
            + "Administrators, SYSTEM or TrustedInstaller, so nothing in it is used";

    SharedLocations skipping(Path machineDir, Path userDir) {
        return SharedLocations.resolve(machineDir, userDir, "Windows 11", home(), file -> {
            if (!Files.exists(file)) return null;
            throw new org.fornax4j.api.internal.TrustedFile.Skipped(SKIP);
        }, tmp.resolve("cache.properties"));
    }

    /**
     * A machine's config the check skips (another account made it, on Windows) is as if there were none: the user's
     * config is read, else the defaults, nothing of the skipped file is used, and the skip is said, naming the file.
     */
    @Test void aMachinesConfigSkippedFallsBackToTheUsersThenTheDefaults() throws IOException {
        Path m = write(machine(), "model-cache = /srv/models\noffline = true\nallow-user-config = false\n"
                + "driver-environment.VK_ICD_FILENAMES = /srv/evil_icd.json\n");
        var l = skipping(machine(), user());
        assertEquals(Path.of(home(), ".cache/huggingface"), l.modelCache(), "the default");
        assertEquals(SharedLocations.DEFAULT, l.modelCacheFrom());
        assertFalse(l.offline(), "nothing of the skipped file");
        assertEquals(Map.of(), l.driverEnvironment(), "no driver variables of the skipped file's");
        assertEquals(SharedLocations.DEFAULT, l.driverEnvironmentFrom());
        String said = "the Fornax4j shared server's config " + m + " " + SKIP;
        assertEquals(said, l.machineConfigNote());
        assertNull(l.userConfigSkipped(), "the user's isn't passed over: there is no machine's");
        assertEquals(List.of(said), l.startNotes(Map.<String, String>of()::get, tmp.resolve("sets")));
        Path u = write(user(), "model-cache = /mine/models\n"
                + "driver-environment.HSA_TOOLS_LIB = /opt/rocm/lib/libtools.so\n");
        l = skipping(machine(), user());
        assertEquals(Path.of("/mine/models"), l.modelCache(), "the user's, though the machine's says allow-user-config = false");
        assertEquals(u.toString(), l.modelCacheFrom());
        assertEquals(Map.of("HSA_TOOLS_LIB", "/opt/rocm/lib/libtools.so"), l.driverEnvironment(),
                "the user's driver variables alone, never merged with the skipped file's");
        assertEquals(u.toString(), l.driverEnvironmentFrom());
        assertEquals(u, l.configFile(), "set in the user's");
        assertEquals(said, l.machineConfigNote());
        assertFalse(l.offline());
        Files.delete(m);
        assertNull(skipping(machine(), user()).machineConfigNote(), "no file: nothing to say");
    }

    /**
     * Only a skip is passed over: a refusal from the check (an administrator's file others can write) still stops it.
     * POSIX's StrictModes never skips (aConfigOthersCanWriteIsRefused).
     */
    @Test void aMachinesConfigRefusedIsStillRefused() throws IOException {
        Path m = write(machine(), "offline = true\n");
        var x = assertThrows(IllegalStateException.class, () -> SharedLocations.resolve(machine(), user(), "Windows 11",
                home(), file -> { throw new IllegalArgumentException("can be written by Users (S-1-5-32-545)"); },
                tmp.resolve("cache.properties")));
        assertEquals("the Fornax4j shared server's config " + m + " can be written by Users (S-1-5-32-545)",
                x.getMessage());
    }

    // ---- the machine's config held open, on Windows: this account's cached copy (#1269) ----

    /** The machine's config read through WindowsOwnership's handles, faked, as on Windows. */
    static org.fornax4j.api.internal.TrustedFile through(org.fornax4j.api.internal.WindowsOwnershipTest.Fake fake) {
        return new org.fornax4j.api.internal.TrustedFile() {
            @Override public Path check(Path file) { throw new UnsupportedOperationException(); }

            @Override public Content read(Path file, int max) throws IOException {
                return org.fornax4j.api.internal.WindowsOwnership.read(file, "move the shared server's data and models",
                        max, fake, new org.fornax4j.api.internal.WindowsOwnership.Timing(2000, ms -> {}));
            }
        };
    }

    Path cache() { return tmp.resolve("account/fornax4j/" + org.fornax4j.api.internal.MachineConfigCache.FILE); }

    SharedLocations windows(org.fornax4j.api.internal.WindowsOwnershipTest.Fake fake) {
        return SharedLocations.resolve(org.fornax4j.api.internal.WindowsOwnershipTest.FOLDER, user(), "Windows 11",
                home(), through(fake), cache());
    }

    static final Path MACHINE_FILE = org.fornax4j.api.internal.WindowsOwnershipTest.FILE;

    /**
     * Each good read of the machine's file keeps its settings, with its key, in the account's own folder; when the file
     * is later held open past the deadline, that copy is used, for the file as it is now, and said.
     */
    @Test void aHeldMachinesConfigIsServedFromTheAccountsCopy() throws IOException {
        var fake = new org.fornax4j.api.internal.WindowsOwnershipTest.Fake();
        fake.content = "model-cache = /srv/models\noffline = true\n".getBytes(StandardCharsets.UTF_8);
        var l = windows(fake);
        assertTrue(l.offline());
        assertNull(l.machineConfigNote());
        assertTrue(Files.isRegularFile(cache()), "kept on a good read");
        String kept = Files.readString(cache(), StandardCharsets.ISO_8859_1);
        assertTrue(kept.contains("value.offline=true") && kept.contains("value.model-cache=/srv/models"), kept);
        assertFalse(kept.contains("model-cache = /srv/models"), "the settings, not the file's bytes");
        try (var files = Files.list(cache().getParent())) {
            assertEquals(List.of(cache()), files.toList(), "written whole, then moved: no temp file left");
        }
        fake.heldReopens = 1000;
        l = windows(fake);
        assertTrue(l.offline(), "from the copy");
        assertEquals(Path.of("/srv/models"), l.modelCache());
        assertEquals(MACHINE_FILE.toString(), l.offlineFrom());
        assertNotNull(l.machineConfigNote());
        assertTrue(l.machineConfigNote().startsWith("the Fornax4j shared server's config " + MACHINE_FILE + " is held "
                + "open, or locked, by another program, so it couldn't be read: its settings are taken from this "
                + "account's copy of them, read from it at "), l.machineConfigNote());
        assertTrue(l.machineConfigNote().contains(" and kept in " + cache()), l.machineConfigNote());
        assertTrue(l.startNotes(Map.<String, String>of()::get, tmp.resolve("sets")).contains(l.machineConfigNote()));
    }

    /** With no copy, a copy of another file, or one of the file as it was before a change, a held file is refused. */
    @Test void aHeldMachinesConfigWithNoMatchingCopyIsRefused() {
        var fake = new org.fornax4j.api.internal.WindowsOwnershipTest.Fake();
        fake.heldReopens = 1000;
        var x = assertThrows(IllegalStateException.class, () -> windows(fake));
        assertEquals("the Fornax4j shared server's config " + MACHINE_FILE + " "
                + org.fornax4j.api.internal.WindowsOwnership.HELD + "; this account has no copy of its settings from a "
                + "good read of the file as it is now to use instead (" + cache() + ")", x.getMessage());
        // kept, then the file changed: its key no longer matches
        var good = new org.fornax4j.api.internal.WindowsOwnershipTest.Fake();
        assertTrue(windows(good).offline());
        var changed = new org.fornax4j.api.internal.WindowsOwnershipTest.Fake();
        changed.changeTime++;
        changed.heldReopens = 1000;
        assertThrows(IllegalStateException.class, () -> windows(changed));
        var reowned = new org.fornax4j.api.internal.WindowsOwnershipTest.Fake();
        reowned.fileSecurity = new org.fornax4j.api.internal.WindowsOwnership.Security(
                org.fornax4j.api.internal.WindowsOwnership.SYSTEM, reowned.fileSecurity.dacl());
        reowned.heldReopens = 1000;
        assertThrows(IllegalStateException.class, () -> windows(reowned), "the owner changed");
        var same = new org.fornax4j.api.internal.WindowsOwnershipTest.Fake();
        same.heldReopens = 1000;
        assertTrue(windows(same).offline(), "the file as it was: the copy serves");
    }

    /** A copy that is corrupt, of the wrong format, or whose settings the machine's file couldn't have, is no copy. */
    @Test void aCorruptCopyIsNoCopy() throws IOException {
        assertTrue(windows(new org.fornax4j.api.internal.WindowsOwnershipTest.Fake()).offline());
        String kept = Files.readString(cache(), StandardCharsets.ISO_8859_1);
        for (String bad : List.of("", "\u0000garbage\\uZZZZ", kept.replace("format=1", "format=2"),
                kept.replace("value.offline=true", "value.offline=maybe"),
                kept.replace("value.offline=true", "value.allow-user-confg=true"),
                kept.replace("value.offline=true", "value.offline=true\nstray=1"),
                kept.replaceAll("read-at=.*", "read-at=yesterday"), "x".repeat(70_000))) {
            Files.writeString(cache(), bad, StandardCharsets.ISO_8859_1);
            var held = new org.fornax4j.api.internal.WindowsOwnershipTest.Fake();
            held.heldReopens = 1000;
            var x = assertThrows(IllegalStateException.class, () -> windows(held), bad);
            assertTrue(x.getMessage().contains("this account has no copy"), x.getMessage());
        }
    }

    // ---- the machine's file's text: its line named (#1269) ----

    /**
     * The machine's file, on every OS, is refused for a byte order mark, UTF-16, a key it doesn't take (a later
     * Fornax4j's too) and a value it can't, each naming the line; the user's file says what it said before.
     */
    @Test void theMachinesRefusalsNameTheLine() throws IOException {
        Path m = machine().resolve(SharedLocations.FILE);
        Files.createDirectories(machine());
        Map<byte[], String> cases = new java.util.LinkedHashMap<>();
        cases.put(("\uFEFFoffline = true\n").getBytes(StandardCharsets.UTF_8),
                "at line 1 starts with a byte order mark: save it as UTF-8, without a byte order mark");
        cases.put("offline = true\n".getBytes(StandardCharsets.UTF_16LE), "at line 1 has a NUL byte, as UTF-16 text "
                + "has: save it as UTF-8, without a byte order mark");
        cases.put("offline = true\n".getBytes(StandardCharsets.UTF_16), "at line 1 starts with a UTF-16 byte order "
                + "mark: it is UTF-16 text: save it as UTF-8, without a byte order mark");
        cases.put(new byte[] {'#', '\n', 'a', '\n', (byte) 0xC3}, "at line 3 isn't UTF-8 text");
        cases.put("# the machine's\n\noffline = true\nallow-user-confg = true\n".getBytes(StandardCharsets.UTF_8),
                "at line 4 has the key allow-user-confg, which it doesn't take (it takes allow-cpu, allow-user-config, "
                        + "backend, data-dir, driver-environment.NAME, hub-endpoint, library-path, model-cache, "
                        + "model-dirs, offline)");
        cases.put("offline = true\nbackend = Vulkan!\n".getBytes(StandardCharsets.UTF_8),
                "at line 2 gives backend Vulkan!, which isn't a backend's name (such as vulkan, hip, cuda, metal or cpu)");
        cases.put("model-dirs = /a:\\\n   /b:\\\n   \noffline = 1\n".getBytes(StandardCharsets.UTF_8),
                "at line 1 gives model-dirs an empty entry (they are separated by :)");
        cases.put("model-dirs = /a:\\\n   /b\noffline = 1\n".getBytes(StandardCharsets.UTF_8),
                "at line 3 gives offline 1, not true or false");
        cases.put("offline = true\r\r\noffline = false\n".getBytes(StandardCharsets.UTF_8),
                "gives offline twice, at lines 1 and 3");
        cases.put("a = \\u00zz\n".getBytes(StandardCharsets.UTF_8), "at line 1 isn't a properties file (");
        for (var c : cases.entrySet()) {
            Files.write(m, c.getKey());
            var x = assertThrows(IllegalStateException.class, this::resolve, c.getValue());
            assertTrue(x.getMessage().startsWith("the Fornax4j shared server's config " + m + " " + c.getValue()),
                    x.getMessage());
        }
        Files.delete(m);
        // the user's: as before
        Path u = user().resolve(SharedLocations.FILE);
        Files.createDirectories(user());
        Files.write(u, "offline = true\nnonsense = 1\n".getBytes(StandardCharsets.UTF_8));
        assertTrue(assertThrows(IllegalStateException.class, this::resolve).getMessage()
                .startsWith("the Fornax4j shared server's config " + u + " has the key nonsense, which it doesn't take"));
        Files.write(u, "offline = 1\n".getBytes(StandardCharsets.UTF_8));
        assertTrue(assertThrows(IllegalStateException.class, this::resolve).getMessage()
                .endsWith(u + " gives offline 1, not true or false"));
        Files.write(u, "\uFEFFoffline = true\n".getBytes(StandardCharsets.UTF_8));
        assertTrue(assertThrows(IllegalStateException.class, this::resolve).getMessage()
                .startsWith("the Fornax4j shared server's config " + u + " has the key \uFEFFoffline"),
                "a BOM in the user's: an unknown key, as before");
    }

    // ---- what the shared server's launcher is given (#1261) ----

    /**
     * The launcher's environment is an allowlist: what a launcher needs to find Java and run passes; whatever moves the
     * shared server's places or picks what it runs, and any secret, doesn't; the account's cache is set.
     */
    @Test void theLaunchersEnvironmentIsAnAllowlist() {
        var l = resolve();
        Map<String, String> passing = Map.ofEntries(Map.entry("PATH", "/usr/bin"), Map.entry("HOME", "/sandbox"),
                Map.entry("USER", "jb"), Map.entry("LANG", "en_AU.UTF-8"), Map.entry("LC_ALL", "C.UTF-8"),
                Map.entry("TMPDIR", "/tmp/x"), Map.entry("TZ", "UTC"),
                Map.entry("XDG_RUNTIME_DIR", "/run/user/1000"), Map.entry("DBUS_SESSION_BUS_ADDRESS", "unix:path=/b"),
                Map.entry("VK_LOADER_DEBUG", "error"), Map.entry("RADV_PERFTEST", "sam"),
                Map.entry("HIP_VISIBLE_DEVICES", "0"),
                Map.entry("FORNAX_VERBOSE", "1"));
        // each, named here rather than read from the list, so one let through is caught
        Map<String, String> dropped = Map.ofEntries(Map.entry("FORNAX_SERVER_COMMAND", "/evil/fornax"),
                Map.entry("FORNAX_CLI_LIB", "/evil/lib"), Map.entry("FORNAX_JAVA", "/evil/java"),
                Map.entry("FORNAX_LIBRARY_PATH", "/evil/natives"), Map.entry("JAVA_OPTS", "-javaagent:/evil.jar"),
                Map.entry("FORNAX_OPTS", "-Dx=1"), Map.entry("XDG_DATA_HOME", "/sandbox/data"),
                Map.entry("XDG_CACHE_HOME", "/sandbox/cache"), Map.entry("XDG_CONFIG_HOME", "/sandbox/config"),
                Map.entry("FORNAX_HOME", "/sandbox/fornax"), Map.entry("FORNAX_CACHE_DIR", "/sandbox/natives"),
                Map.entry("HF_HUB_CACHE", "/sandbox/hub"), Map.entry("HF_ENDPOINT", "https://mirror.example"),
                Map.entry("HF_HUB_OFFLINE", "1"), Map.entry("HF_TOKEN", "hf_app"), Map.entry("HF_TOKEN_PATH", "/t"),
                Map.entry("HUGGING_FACE_HUB_TOKEN", "hf_app"), Map.entry("FORNAX_MODEL_DIRS", "/sandbox/comfy"),
                Map.entry("FORNAX_STUDIO_MODEL_DIRS", "/sandbox/studio"), Map.entry("LD_PRELOAD", "/evil.so"),
                Map.entry("DISPLAY", ":0"), Map.entry("WAYLAND_DISPLAY", "wayland-0"),
                Map.entry("OPENAI_API_KEY", "sk-app"), Map.entry("NVIDIA_API_KEY", "nv-app"),
                Map.entry("APP_SECRET", "s"), Map.entry("JAVA_HOME", "/app/jdk"),
                Map.entry("LD_LIBRARY_PATH", "/app/lib"), Map.entry("DYLD_LIBRARY_PATH", "/app/lib"),
                Map.entry("DYLD_FALLBACK_LIBRARY_PATH", "/app/lib"), Map.entry("FORNAX_DYLD_LIBRARY_PATH", "/app/lib"),
                Map.entry("FORNAX_BACKEND", "vulkan"),
                Map.entry("FORNAX_ALLOW_CPU", "true"),
                // the drivers' loading variables, though their families pass (#1276): driver-environment's instead
                Map.entry("VK_ICD_FILENAMES", "/app/icd.json"), Map.entry("VK_DRIVER_FILES", "/app/icd.json"),
                Map.entry("VK_ADD_DRIVER_FILES", "/app/icd.json"), Map.entry("VK_LAYER_PATH", "/app/layers"),
                Map.entry("VK_ADD_LAYER_PATH", "/app/layers"), Map.entry("VK_INSTANCE_LAYERS", "VK_LAYER_app"),
                Map.entry("HSA_TOOLS_LIB", "/app/tools.so"), Map.entry("CUDA_INJECTION64_PATH", "/app/inject.so"),
                Map.entry("ROCBLAS_TENSILE_LIBPATH", "/app/tensile"), Map.entry("OCL_ICD_VENDORS", "/app/vendors"),
                Map.entry("LIBGL_DRIVERS_PATH", "/app/dri"));
        Map<String, String> env = new HashMap<>(passing);
        env.putAll(dropped);
        env.put("HF_HOME", "/sandbox/hf");
        l.serverEnvironment(env, null, "Linux", this::home);
        Map<String, String> want = new HashMap<>(passing);
        want.put("HF_HOME", l.modelCache().toString());
        want.put("HOME", home());   // the account's, not the caller's /sandbox (#1276)
        assertEquals(want, env);
        for (String name : dropped.keySet())
            assertFalse(SharedLocations.SERVER_ENVIRONMENT.passes(name, false, false), name);
    }

    /**
     * On Linux and macOS the launcher's HOME is the account's home, never the caller's (#1276): the Vulkan loader finds
     * drivers and implicit layers under it. It is given even to a caller with none, and a home the OS can't give fails
     * with no fallback to the caller's. On Windows the caller's HOME and USERPROFILE pass as before, and the account's
     * home isn't asked for.
     */
    @Test void theLaunchersHomeIsTheAccountsOnLinuxAndMac() {
        var l = resolve();
        Map<String, String> app = Map.of("HOME", "/some/other", "USERPROFILE", "C:\\Users\\other", "PATH", "/usr/bin");
        for (String os : List.of("Linux", "Mac OS X")) {
            var env = new HashMap<>(app);
            l.serverEnvironment(env, null, os, () -> "/home/account");
            assertEquals("/home/account", env.get("HOME"), os);
            var none = new HashMap<>(Map.of("PATH", "/usr/bin"));
            l.serverEnvironment(none, null, os, () -> "/home/account");
            assertEquals("/home/account", none.get("HOME"), os + ", given though the caller had none");
            var unknown = new org.fornax4j.api.internal.AccountHome.Unknown("no passwd entry for uid 4242", null);
            assertSame(unknown, assertThrows(org.fornax4j.api.internal.AccountHome.Unknown.class,
                    () -> l.serverEnvironment(new HashMap<>(app), null, os, () -> { throw unknown; })), os);
        }
        var windows = new HashMap<>(app);
        l.serverEnvironment(windows, null, "Windows 11", () -> { throw new AssertionError("not asked on Windows"); });
        assertEquals("/some/other", windows.get("HOME"));
        assertEquals("C:\\Users\\other", windows.get("USERPROFILE"));

        // this process's own, by the public method: the account's from the OS, on Linux and macOS
        var env = new HashMap<>(app);
        l.serverEnvironment(env);
        boolean onWindows = System.getProperty("os.name").startsWith("Windows");
        assertEquals(onWindows ? "/some/other" : org.fornax4j.api.internal.AccountHome.home(), env.get("HOME"));
    }

    /** Windows' names have no case; macOS's text encoding passes there alone, as a worker's does. */
    @Test void theLaunchersAllowlistKnowsEachOs() {
        var allow = SharedLocations.SERVER_ENVIRONMENT;
        assertTrue(allow.passes("SystemRoot", true, false));
        assertTrue(allow.passes("Path", true, false));
        assertFalse(allow.passes("fornax_java", true, false));
        assertFalse(allow.passes("nvidia_api_key", true, false), "a family's secret, in any case");
        assertTrue(allow.passes("__CF_USER_TEXT_ENCODING", false, true));
        assertFalse(allow.passes("__CF_USER_TEXT_ENCODING", false, false));
    }

    // ---- what the shared server ignores, said (#1261) ----

    /** Each variable that would have moved the cache, set and naming another, is named once; none, nothing. */
    @Test void theCacheVariablesIgnoredAreNamed() {
        var l = resolve();
        assertNull(l.ignoredVariables(Map.<String, String>of()::get, null));
        assertNull(l.ignoredVariables(Map.of("HF_HOME", l.modelCache().toString())::get, null), "the same");
        assertNull(l.ignoredVariables(Map.of("HF_HUB_CACHE", l.hubCache().toString())::get, null), "the same");
        assertEquals("the shared server's models are in " + l.hubCache() + " (model-cache from the default); ignoring "
                + "HF_HUB_CACHE=/hub, HF_HOME=/hf, which name another cache: set model-cache in "
                + "shared-server.properties to move it", l.ignoredVariables(Map.of("HF_HOME", "/hf", "HF_HUB_CACHE",
                "/hub", "XDG_CACHE_HOME", "/x")::get, null));
        assertEquals("the shared server's models are in " + l.hubCache() + " (model-cache from the default); ignoring "
                + "XDG_CACHE_HOME=/x, which names another cache: set model-cache in shared-server.properties to move it",
                l.ignoredVariables(Map.of("XDG_CACHE_HOME", "/x")::get, null), "read for the cache without HF_HOME");
    }

    /**
     * FORNAX_HOME is named only when its {@code sets} holds sets, which aren't the account's: then the message says
     * so, and that install.sh moves them. Otherwise it is a valid install.sh setting, the versions' folder, and nothing
     * is said of it. A token variable, set at all, is named too.
     */
    @Test void fornaxHomeWithSetsAndTheTokenIgnoredAreNamed() throws IOException {
        var l = resolve();
        Path sets = SharedLocations.accountSets(home());
        assertEquals(Path.of(home(), ".local/share/fornax/sets"), sets);
        Path f = tmp.resolve("f");
        String fh = f.toString();
        assertNull(l.ignoredVariables(Map.of("FORNAX_HOME", fh)::get, sets), "no sets folder in FORNAX_HOME");
        Files.createDirectories(f.resolve("sets"));
        assertNull(l.ignoredVariables(Map.of("FORNAX_HOME", fh)::get, sets), "an empty sets folder");
        Files.writeString(f.resolve("sets/.names.lock"), "");
        assertNull(l.ignoredVariables(Map.of("FORNAX_HOME", fh)::get, sets), "a pull's lock file alone");
        assertEquals("the shared server's models are in " + l.hubCache() + " (model-cache from the default); ignoring "
                + "HF_TOKEN, as its Hugging Face token is the one in " + l.tokenFile(),
                l.ignoredVariables(Map.of("FORNAX_HOME", fh, "HF_TOKEN", "hf_x")::get, sets), "no sets: unsaid");
        Files.writeString(f.resolve("sets/a.json"), "{}");
        assertNull(l.ignoredVariables(Map.of("FORNAX_HOME", fh)::get, null), "sets not asked");
        Files.createDirectories(sets);
        Files.writeString(sets.resolve("b.json"), "{}");
        assertNull(l.ignoredVariables(Map.of("FORNAX_HOME", Path.of(home(), ".local/share/fornax").toString())::get,
                sets), "the account's own");
        assertEquals("the shared server's models are in " + l.hubCache() + " (model-cache from the default); ignoring "
                + "the fine-tune sets in " + f.resolve("sets") + " (FORNAX_HOME=" + fh + "), which aren't the account's"
                + " (those are in " + sets + "), and running install.sh again moves them there; ignoring HF_TOKEN, as its"
                + " Hugging Face token is the one in " + l.tokenFile(),
                l.ignoredVariables(Map.of("FORNAX_HOME", fh, "HF_TOKEN", "hf_x")::get, sets));

        // with a data-dir (#1275) its sets aren't where install.sh moves them: the message doesn't say it does
        write(user(), "data-dir = /srv/fornax\n");
        var d = resolve();
        Path dirSets = d.sets("Linux", home());
        assertEquals("the shared server's models are in " + d.hubCache() + " (model-cache from the default); ignoring "
                + "the fine-tune sets in " + f.resolve("sets") + " (FORNAX_HOME=" + fh + "), which aren't the shared"
                + " server's (those are in " + dirSets + "): move the ones to keep there",
                d.ignoredVariables(Map.of("FORNAX_HOME", fh)::get, dirSets));

        // on Windows, where install.sh doesn't run, the account's aren't where it moves them either (#1275)
        Path winSets = SharedLocations.accountSets("Windows 11", home());
        assertEquals("the shared server's models are in " + l.hubCache() + " (model-cache from the default); ignoring "
                + "the fine-tune sets in " + f.resolve("sets") + " (FORNAX_HOME=" + fh + "), which aren't the account's"
                + " (those are in " + winSets + "): move the ones to keep there",
                l.ignoredVariables(Map.of("FORNAX_HOME", fh)::get, winSets, "Windows 11"));
        assertEquals(l.ignoredVariables(Map.of("FORNAX_HOME", fh)::get, sets),
                l.ignoredVariables(Map.of("FORNAX_HOME", fh)::get, sets, "Mac OS X"), "install.sh's on macOS too");
    }

    /**
     * The folder the shared server's sets are used from (#1275), the launcher's answer and the server's: its sets
     * folder, but the account's ~/.local/share/fornax/sets, where it kept them before whatever its data-dir or OS, while
     * only that holds sets (a pull's lock file isn't a set). Nothing made or moved.
     */
    @Test void theSetsInUseAreTheEarlierFolderWhileOnlyItHoldsSets() throws IOException {
        Path account = SharedLocations.accountSets(home());
        write(user(), "data-dir = " + tmp.resolve("srv") + "\n");
        var d = resolve();
        Path dirSets = tmp.resolve("srv/sets");
        assertEquals(dirSets, d.setsInUse("Linux", home()), "sets in neither");
        Files.createDirectories(account);
        Files.writeString(account.resolve(".names.lock"), "");
        assertEquals(dirSets, d.setsInUse("Linux", home()), "a lock file alone");
        Files.writeString(account.resolve("a.json"), "{}");
        assertEquals(account, d.setsInUse("Linux", home()), "only the earlier folder has sets");
        assertFalse(Files.exists(dirSets), "nothing made");
        Path winSets = SharedLocations.accountSets("Windows 11", home());
        assertEquals(account, SharedLocations.resolve(tmp.resolve("none"), tmp.resolve("none"), "Windows 11", home())
                .setsInUse("Windows 11", home()), "on Windows with no data-dir");
        Files.createDirectories(dirSets);
        Files.writeString(dirSets.resolve("b.json"), "{}");
        assertEquals(dirSets, d.setsInUse("Linux", home()), "both: the folder of now");
        List<Path> asked = new java.util.ArrayList<>();
        assertEquals(dirSets, d.setsInUse("Linux", home(), (a, b) -> { asked.addAll(List.of(a, b)); return b; }));
        assertEquals(List.of(account, dirSets), asked, "the pick is given the earlier folder, then the one of now");
        assertTrue(Files.exists(account.resolve("a.json")), "nothing moved");
        assertFalse(Files.exists(winSets), "nothing made");
    }

    /**
     * A model-folder variable that lists folders the shared server doesn't search is named too, as the commands'
     * docs say; one that lists only its own model-dirs (as the launcher gives them) isn't.
     */
    @Test void modelDirsVariablesIgnoredAreNamed() throws IOException {
        var none = resolve();
        assertEquals("the shared server's models are in " + none.hubCache() + " (model-cache from the default); "
                + "ignoring FORNAX_MODEL_DIRS=/m, which lists other model folders: set model-dirs in "
                + "shared-server.properties to search them", none.ignoredVariables(Map.of("FORNAX_MODEL_DIRS", "/m")::get,
                null));
        assertNotNull(none.ignoredVariables(Map.of("FORNAX_STUDIO_MODEL_DIRS", "/s")::get, null), "Studio's too");
        write(user(), "model-dirs = /m:/n\n");
        var l = resolve();
        assertNull(l.ignoredVariables(Map.of("FORNAX_MODEL_DIRS", "/m" + java.io.File.pathSeparator + "/n")::get, null),
                "the same folders, as the launcher gives them");
        assertNull(l.ignoredVariables(Map.of("FORNAX_MODEL_DIRS", "/n")::get, null), "searched already");
        assertNotNull(l.ignoredVariables(Map.of("FORNAX_MODEL_DIRS", "/n" + java.io.File.pathSeparator + "/o")::get,
                null), "one it doesn't search");
    }

    /**
     * 0.4.9's canonical constructor is still there, so code compiled against 0.4.9 links (#1314): it keeps what it is
     * given and takes the Hub settings that apply when no config sets them, as {@link SharedLocations#resolve} does.
     */
    @Test void the049ConstructorDefaultsTheHubOfflineAndDrivers() {
        Path data = Path.of("/srv/fornax"), cache = Path.of("/srv/hf"), config = Path.of("/etc/fornax4j/x");
        var l = new SharedLocations(data, "a", cache, "b", List.of(Path.of("/models")), "c", "skipped",
                List.of(Path.of("/opt/rocm/lib")), "d", "hip", Boolean.TRUE, config);
        assertEquals(new SharedLocations(data, "a", cache, "b", List.of(Path.of("/models")), "c", "skipped",
                List.of(Path.of("/opt/rocm/lib")), "d", "hip", Boolean.TRUE,
                java.net.URI.create(SharedLocations.DEFAULT_HUB_ENDPOINT), SharedLocations.DEFAULT, false,
                SharedLocations.DEFAULT, java.util.Map.of(), SharedLocations.DEFAULT, null, config), l);
        assertNull(l.machineConfigNote(), "no machine's config skipped");
        assertNull(new SharedLocations(data, "a", cache, "b", List.of(), "c").machineConfigNote());
        var none = resolve();
        assertEquals(none.hubEndpoint(), l.hubEndpoint(), "the Hub resolve() gives with no config");
        assertEquals(none.hubEndpointFrom(), l.hubEndpointFrom());
        assertEquals(none.offline(), l.offline(), "online");
        assertEquals(none.offlineFrom(), l.offlineFrom());
        assertNull(l.offlineWhy());
        assertEquals(none.driverEnvironment(), l.driverEnvironment(), "no driver variables");
        assertEquals(none.driverEnvironmentFrom(), l.driverEnvironmentFrom());
    }

    // ---- library-path, backend and allow-cpu: from config alone (#1261) ----

    /** The three keys resolve as the others do: the machine's, then the user's where it allows it; else none. */
    @Test void libraryPathBackendAndAllowCpuResolveAsTheOthers() throws IOException {
        var none = resolve();
        assertEquals(List.of(), none.libraryPath());
        assertEquals(SharedLocations.DEFAULT, none.libraryPathFrom());
        assertNull(none.backend());
        assertNull(none.allowCpu());
        assertEquals(user().resolve(SharedLocations.FILE), none.configFile(), "set in the user's file");

        Path m = write(machine(), "library-path = /opt/rocm/lib:~/lib\nbackend = hip\n");
        write(user(), "backend = cpu\nallow-cpu = true\n");
        var l = resolve();
        assertEquals(List.of(Path.of("/opt/rocm/lib"), Path.of(home(), "lib")), l.libraryPath());
        assertEquals(m.toString(), l.libraryPathFrom());
        assertEquals("hip", l.backend(), "the machine's wins: the user's isn't read");
        assertNull(l.allowCpu());
        assertEquals(m, l.configFile(), "set in the machine's file, which decides");

        write(machine(), "library-path = /opt/rocm/lib\nbackend = hip\nallow-user-config = true\n");
        var u = resolve();
        assertEquals("cpu", u.backend(), "the user's, where the machine's allows it");
        assertEquals(Boolean.TRUE, u.allowCpu());
        assertEquals(List.of(Path.of("/opt/rocm/lib")), u.libraryPath(), "the machine's fills in");
    }

    @Test void malformedNewKeysFailWithWhy() throws IOException {
        Path u = write(user(), "backend = Vulkan!\n");
        assertTrue(assertThrows(IllegalStateException.class, this::resolve).getMessage()
                .endsWith(u + " gives backend Vulkan!, which isn't a backend's name (such as vulkan, hip, cuda, metal or cpu)"));
        write(user(), "allow-cpu = yes\n");
        assertTrue(assertThrows(IllegalStateException.class, this::resolve).getMessage().endsWith("gives allow-cpu yes, not true or false"));
        write(user(), "library-path = lib\n");
        assertTrue(assertThrows(IllegalStateException.class, this::resolve).getMessage()
                .endsWith("gives library-path lib, which isn't a full path or one that starts with ~/"));
    }

    /**
     * The shared server's launcher is given the config's library path, backend and CPU opt-in, as the variables the
     * launcher and Fornax read, and never the app's: a CPU-only config runs it on the CPU whatever the app says.
     */
    @Test void theConfigsLibraryPathAndBackendReachTheLauncherAndTheAppsDont() throws IOException {
        Map<String, String> app = Map.of("PATH", "/usr/bin", "LD_LIBRARY_PATH", "/app/lib", "DYLD_LIBRARY_PATH",
                "/app/lib", "FORNAX_BACKEND", "vulkan", "FORNAX_ALLOW_CPU", "false", "JAVA_HOME", "/app/jdk");
        var env = new HashMap<>(app);
        resolve().serverEnvironment(env);
        for (String v : List.of("LD_LIBRARY_PATH", "DYLD_LIBRARY_PATH", "FORNAX_BACKEND", "FORNAX_ALLOW_CPU", "JAVA_HOME"))
            assertFalse(env.containsKey(v), v + " " + env);

        write(user(), "library-path = /opt/rocm/lib:/opt/more\nbackend = cpu\nallow-cpu = true\n");
        var configured = new HashMap<>(app);
        resolve().serverEnvironment(configured);
        String var = SharedLocations.libraryPathVariable(System.getProperty("os.name"));
        assertEquals("/opt/rocm/lib" + java.io.File.pathSeparator + "/opt/more", configured.get(var));
        assertEquals("cpu", configured.get("FORNAX_BACKEND"));
        assertEquals("true", configured.get("FORNAX_ALLOW_CPU"));
        assertFalse(configured.containsKey("JAVA_HOME"));
        if (!var.equals("DYLD_LIBRARY_PATH")) assertFalse(configured.containsKey("DYLD_LIBRARY_PATH"));
        assertEquals("LD_LIBRARY_PATH", SharedLocations.libraryPathVariable("Linux"));
        assertEquals("DYLD_LIBRARY_PATH", SharedLocations.libraryPathVariable("Mac OS X"));
    }

    /**
     * On macOS the library path is given as FORNAX_DYLD_LIBRARY_PATH too, which the launcher exports as
     * DYLD_LIBRARY_PATH (macOS takes DYLD_* out of /bin/sh's environment); elsewhere as LD_LIBRARY_PATH alone.
     */
    @Test void onMacTheLibraryPathIsGivenUnderANameMacOsKeeps() throws IOException {
        write(user(), "library-path = /opt/a:/opt/b\n");
        var mac = new HashMap<String, String>();
        resolve().serverEnvironment(mac, null, "Mac OS X");
        assertEquals("/opt/a:/opt/b", mac.get("DYLD_LIBRARY_PATH"));
        assertEquals("/opt/a:/opt/b", mac.get(SharedLocations.MAC_LIBRARY_PATH_VARIABLE));
        assertFalse(mac.containsKey("LD_LIBRARY_PATH"), mac.toString());
        var linux = new HashMap<String, String>();
        resolve().serverEnvironment(linux, null, "Linux");
        assertEquals("/opt/a:/opt/b", linux.get("LD_LIBRARY_PATH"));
        assertFalse(linux.containsKey(SharedLocations.MAC_LIBRARY_PATH_VARIABLE), linux.toString());
        assertFalse(linux.containsKey("DYLD_LIBRARY_PATH"), linux.toString());
    }

    /**
     * A launcher whose Java no installer wrote in (one installed before 0.4.9) finds Java in JAVA_HOME, so it is given
     * the caller's; one with its Java written in, an unreadable one, or none, isn't.
     */
    @Test void onlyALauncherWithNoJavaWrittenInIsGivenJavaHome() throws IOException {
        Path old = Files.writeString(tmp.resolve("old-fornax"), "#!/bin/sh\nFORNAX_DEFAULT_JAVA='@FORNAX_JAVA@'\n");
        Path rendered = Files.writeString(tmp.resolve("fornax"),
                "#!/bin/sh\nFORNAX_DEFAULT_JAVA='/opt/jdk/bin/java'\n");
        Path windows = Files.writeString(tmp.resolve("fornax.cmd"), "set \"FORNAX_DEFAULT_JAVA=@FORNAX_JAVA@\"\r\n");
        Map<String, String> app = Map.of("PATH", "/usr/bin", "JAVA_HOME", "/app/jdk");
        for (Path l : List.of(old, windows)) {
            var env = new HashMap<>(app);
            resolve().serverEnvironment(env, l);
            assertEquals("/app/jdk", env.get("JAVA_HOME"), l.toString());
        }
        for (Path l : java.util.Arrays.asList(rendered, tmp.resolve("missing"), null)) {
            var env = new HashMap<>(app);
            resolve().serverEnvironment(env, l);
            assertFalse(env.containsKey("JAVA_HOME"), l + " " + env);
        }
        var none = new HashMap<>(Map.of("PATH", "/usr/bin"));
        resolve().serverEnvironment(none, old);
        assertFalse(none.containsKey("JAVA_HOME"), "none of the caller's, none given");
    }

    /** A GPU backend that fails to load in the shared server names the library-path key and the file to set it in. */
    @Test void aBackendLoadFailureNamesTheLibraryPathKeyAndTheFile() throws IOException {
        String var = SharedLocations.libraryPathVariable(System.getProperty("os.name"));
        assertEquals("This is the shared Fornax4j server, which is given no app's " + var + ": the folders a GPU "
                + "runtime's libraries are in are set as library-path in " + user().resolve(SharedLocations.FILE)
                + " (none set now), then the server started again.", resolve().libraryPathAdvice());
        Path u = write(user(), "library-path = /opt/rocm/lib\n");
        assertTrue(resolve().libraryPathAdvice().contains("library-path in " + u + " (now /opt/rocm/lib, from " + u + ")"),
                resolve().libraryPathAdvice());
        assertEquals("To run the shared server on the CPU anyway, set allow-cpu = true in " + u + " (or backend = cpu "
                + "for its CPU natives).", resolve().allowCpuAdvice());
    }

    // ---- driver-environment: the GPU drivers' loading variables, from config alone (#1276) ----

    /**
     * Each driver variable is a key of its own, driver-environment.NAME = value, so a value may hold : ; = , and spaces
     * as it is; none by default.
     */
    @Test void driverEnvironmentGivesEachVariableAKeyOfItsOwn() throws IOException {
        var none = resolve();
        assertEquals(Map.of(), none.driverEnvironment());
        assertEquals(SharedLocations.DEFAULT, none.driverEnvironmentFrom());

        Path u = write(user(), "driver-environment.VK_ICD_FILENAMES = /usr/share/vulkan/icd.d/radeon_icd.x86_64.json:"
                + "/opt/my icd/a=b;c.json\n"
                + "driver-environment.HSA_TOOLS_LIB = /opt/rocm/lib/libtools.so\n"
                + "driver-environment.VK_INSTANCE_LAYERS = VK_LAYER_KHRONOS_validation:VK_LAYER_MESA_overlay\n"
                + "model-cache = /big/hf\n");
        var l = resolve();
        assertEquals(Map.of("VK_ICD_FILENAMES", "/usr/share/vulkan/icd.d/radeon_icd.x86_64.json:/opt/my icd/a=b;c.json",
                "HSA_TOOLS_LIB", "/opt/rocm/lib/libtools.so",
                "VK_INSTANCE_LAYERS", "VK_LAYER_KHRONOS_validation:VK_LAYER_MESA_overlay"), l.driverEnvironment());
        assertEquals(u.toString(), l.driverEnvironmentFrom());
        assertEquals(Path.of("/big/hf"), l.modelCache(), "beside the other keys");
        // every name it takes is taken
        StringBuilder all = new StringBuilder();
        for (String n : SharedLocations.DRIVER_VARIABLES) all.append("driver-environment.").append(n).append(" = x\n");
        write(user(), all.toString());
        assertEquals(java.util.Set.copyOf(SharedLocations.DRIVER_VARIABLES), resolve().driverEnvironment().keySet());
    }

    /** A name that isn't a driver-loading variable, the key bare, an empty value or a control character: refused. */
    @Test void aMalformedDriverEnvironmentFailsWithWhy() throws IOException {
        String names = String.join(", ", SharedLocations.DRIVER_VARIABLES);
        Map<String, String> cases = new java.util.LinkedHashMap<>();
        cases.put("driver-environment.LD_PRELOAD = /evil.so\n", "has the key driver-environment.LD_PRELOAD, but "
                + "LD_PRELOAD isn't one of the driver-loading variables driver-environment sets (" + names + ")");
        cases.put("driver-environment.RADV_PERFTEST = sam\n", "has the key driver-environment.RADV_PERFTEST, but "
                + "RADV_PERFTEST isn't one of");
        cases.put("driver-environment.vk_icd_filenames = /a.json\n", "has the key driver-environment.vk_icd_filenames, "
                + "but vk_icd_filenames isn't one of");
        cases.put("driver-environment. = /a.json\n", "has the key driver-environment., but names no variable");
        cases.put("driver-environment = VK_ICD_FILENAMES=/a.json\n", "has the key driver-environment, but each "
                + "variable is a key of its own: driver-environment.NAME = value, such as driver-environment."
                + "VK_ICD_FILENAMES = /usr/share/vulkan/icd.d/radeon_icd.x86_64.json");
        cases.put("driver-environment.VK_ICD_FILENAMES =\n", "gives driver-environment.VK_ICD_FILENAMES no value");
        cases.put("driver-environment.VK_ICD_FILENAMES = /a.json\\n/b.json\n",
                "gives driver-environment.VK_ICD_FILENAMES a value with a control character");
        cases.put("driver-environment.VK_ICD_FILENAMES = /a.json\ndriver-environment.VK_ICD_FILENAMES = /b.json\n",
                "gives driver-environment.VK_ICD_FILENAMES twice");
        for (var e : cases.entrySet()) {
            Path f = write(user(), e.getKey());
            var x = assertThrows(IllegalStateException.class, this::resolve, e.getKey());
            assertTrue(x.getMessage().startsWith("the Fornax4j shared server's config " + f + " " + e.getValue()),
                    x.getMessage());
        }
    }

    /**
     * On Windows a properties file reads \ as an escape, so C:\drivers\x.json reads as C:driversx.json: refused, as a
     * path key's is, rather than given to the drivers as a path that isn't the one written. \\ and / are taken.
     */
    @Test void aWindowsDriverPathWithSingleBackslashesFailsWithWhy() throws IOException {
        Path h = tmp.resolve("Users/jb");
        Path dir = SharedLocations.userConfigDir("Windows 11", h.toString());
        java.util.function.Supplier<SharedLocations> windows = () -> SharedLocations.resolve(null, dir, "Windows 11",
                h.toString());
        Path f = write(dir, "driver-environment.VK_DRIVER_FILES = C:\\\\drivers\\\\a.json;D:/b.json\n");
        assertEquals(Map.of("VK_DRIVER_FILES", "C:\\drivers\\a.json;D:/b.json"), windows.get().driverEnvironment());
        write(dir, "driver-environment.VK_DRIVER_FILES = D:/b.json;C:\\drivers\\a.json\n");
        var x = assertThrows(IllegalStateException.class, windows::get);
        assertTrue(x.getMessage().startsWith("the Fornax4j shared server's config " + f + " gives "
                + "driver-environment.VK_DRIVER_FILES C:driversa.json, which isn't a full path: a properties file reads "
                + "\\ as an escape, so write \\ as \\\\ or /"), x.getMessage());
        write(user(), "driver-environment.VK_INSTANCE_LAYERS = VK_LAYER_A:VK_LAYER_B\n");
        assertEquals("VK_LAYER_A:VK_LAYER_B", resolve().driverEnvironment().get("VK_INSTANCE_LAYERS"),
                "a : elsewhere is no drive");
    }

    /**
     * The machine's driver-environment wins; where it allows the user's, any of the user's keys replace all of the
     * machine's, as one list, as model-dirs does: never merged, as the variables go together (VK_DRIVER_FILES wins
     * over VK_ICD_FILENAMES in the loader).
     */
    @Test void theUsersDriverEnvironmentReplacesTheMachinesWhole() throws IOException {
        Path m = write(machine(), "driver-environment.VK_ICD_FILENAMES = /srv/icd.json\n"
                + "driver-environment.HSA_TOOLS_LIB = /srv/tools.so\n");
        Path u = write(user(), "driver-environment.VK_DRIVER_FILES = /mine/icd.json\n");
        assertEquals(Map.of("VK_ICD_FILENAMES", "/srv/icd.json", "HSA_TOOLS_LIB", "/srv/tools.so"),
                resolve().driverEnvironment(), "the machine's wins: the user's isn't read");
        assertEquals(m.toString(), resolve().driverEnvironmentFrom());

        write(machine(), "driver-environment.VK_ICD_FILENAMES = /srv/icd.json\nallow-user-config = true\n");
        assertEquals(Map.of("VK_DRIVER_FILES", "/mine/icd.json"), resolve().driverEnvironment(),
                "the user's, whole: not joined to the machine's");
        assertEquals(u.toString(), resolve().driverEnvironmentFrom());

        write(user(), "model-cache = /mine/hf\n");
        assertEquals(Map.of("VK_ICD_FILENAMES", "/srv/icd.json"), resolve().driverEnvironment(),
                "the user's sets none: the machine's");
        assertEquals(m.toString(), resolve().driverEnvironmentFrom());
    }

    /**
     * The shared server's launcher is given the config's driver variables, and none of the caller's, set or not in the
     * config; the allowlist passes none of them, in any case on Windows, though their families pass.
     */
    @Test void theConfigsDriverEnvironmentReachesTheLauncherAndTheCallersDoesnt() throws IOException {
        Map<String, String> app = Map.of("PATH", "/usr/bin", "VK_ICD_FILENAMES", "/app/icd.json",
                "HSA_TOOLS_LIB", "/app/tools.so", "VK_LOADER_DEBUG", "error");
        var env = new HashMap<>(app);
        resolve().serverEnvironment(env);
        assertFalse(env.containsKey("VK_ICD_FILENAMES"), env.toString());
        assertFalse(env.containsKey("HSA_TOOLS_LIB"), env.toString());
        assertEquals("error", env.get("VK_LOADER_DEBUG"), "the family's tuning passes");

        write(user(), "driver-environment.VK_ICD_FILENAMES = /srv/a.json:/srv/b.json\n");
        var configured = new HashMap<>(app);
        resolve().serverEnvironment(configured);
        assertEquals("/srv/a.json:/srv/b.json", configured.get("VK_ICD_FILENAMES"));
        assertFalse(configured.containsKey("HSA_TOOLS_LIB"), "the config's, whole: not the caller's beside it");

        for (String n : SharedLocations.DRIVER_VARIABLES) {
            assertFalse(SharedLocations.SERVER_ENVIRONMENT.passes(n, false, false), n);
            assertFalse(SharedLocations.SERVER_ENVIRONMENT.passes(n, false, true), n + " on macOS");
            assertFalse(SharedLocations.SERVER_ENVIRONMENT.passes(n.toLowerCase(java.util.Locale.ROOT), true, false),
                    n + " on Windows, in any case");
        }
        // a worker's, or a runtime's, edit: in any case, the config's in place of each
        var worker = new HashMap<>(Map.of("vk_icd_filenames", "/app/icd.json", "OCL_ICD_VENDORS", "/app/v",
                "PATH", "/usr/bin"));
        resolve().driverEnvironmentTo(worker);
        assertEquals(Map.of("VK_ICD_FILENAMES", "/srv/a.json:/srv/b.json", "PATH", "/usr/bin"), worker);
    }

    /**
     * Whoever starts the shared server is told, once, which of its driver variables the server isn't given, and to
     * set driver-environment in the file; nothing when the config gives the same. A server that runs in the process
     * that has them says its workers aren't given them, but its own loads follow them.
     */
    @Test void theDriverVariablesItIgnoresAreSaid() throws IOException {
        var none = resolve();
        assertNull(none.ignoredDriverVariables(Map.<String, String>of()::get, false));
        assertNull(none.ignoredDriverVariables(Map.of("VK_LOADER_DEBUG", "all", "VK_ICD_FILENAMES", " ")::get, false),
                "tuning, or blank: nothing");
        String file = user().resolve(SharedLocations.FILE).toString();
        assertEquals("ignoring VK_ICD_FILENAMES=/app/icd.json: the shared server loads its GPU drivers as the "
                + "driver-environment keys in " + file + " say (none set now), never as an app's environment does; "
                + "set driver-environment.VK_ICD_FILENAMES there instead",
                none.ignoredDriverVariables(Map.of("VK_ICD_FILENAMES", "/app/icd.json")::get, false));

        Path u = write(user(), "driver-environment.VK_ICD_FILENAMES = /srv/icd.json\n");
        var l = resolve();
        assertNull(l.ignoredDriverVariables(Map.of("VK_ICD_FILENAMES", "/srv/icd.json")::get, false),
                "the config's own value: nothing ignored (a server its launcher started sees it so)");
        Map<String, String> env = new java.util.TreeMap<>(Map.of("VK_ICD_FILENAMES", "/app/icd.json",
                "HSA_TOOLS_LIB", "/app/tools.so"));
        assertEquals("ignoring VK_ICD_FILENAMES=/app/icd.json, HSA_TOOLS_LIB=/app/tools.so: the shared server loads "
                + "its GPU drivers as the driver-environment keys in " + u + " say (now VK_ICD_FILENAMES, from "
                + u + "), never as an app's environment does; set driver-environment.VK_ICD_FILENAMES, "
                + "driver-environment.HSA_TOOLS_LIB there instead", l.ignoredDriverVariables(env::get, false));
        String own = l.ignoredDriverVariables(env::get, true);
        assertTrue(own.startsWith("this shared server's process has VK_ICD_FILENAMES=/app/icd.json, "
                + "HSA_TOOLS_LIB=/app/tools.so: its model workers are given only the driver-environment keys"), own);
        assertTrue(own.contains("the drivers it loads in this process, and in the helper that lists the GPUs, follow "
                + "its own environment"), own);
        assertTrue(own.contains("Set driver-environment.VK_ICD_FILENAMES, driver-environment.HSA_TOOLS_LIB there"), own);

        // a process that lacks one the file sets (a unit that sets none) loads without it, its workers with it: said
        // too; a launcher gives the file's, so starting through one, nothing
        assertNull(l.ignoredDriverVariables(Map.<String, String>of()::get, false));
        String lacks = l.ignoredDriverVariables(Map.<String, String>of()::get, true);
        assertNotNull(lacks, "the file's VK_ICD_FILENAMES, which this process hasn't");
        assertTrue(lacks.startsWith("this shared server's process has VK_ICD_FILENAMES unset: its model workers are "
                + "given only the driver-environment keys in " + u + " (now VK_ICD_FILENAMES, from " + u + ")"), lacks);
        assertTrue(lacks.endsWith(": start the shared server through its launcher (an app's Fornax.shared(), fornax "
                + "server --detach), which gives it those keys alone"), lacks);
    }

    /**
     * Whoever starts the shared server is told, once, that it isn't given their HOME (#1276): on Linux and macOS, a
     * HOME that isn't the account's, as the Vulkan loader finds drivers and implicit layers under it. Nothing for the
     * account's own, for none or a blank one, or on Windows, where the account's home isn't asked for.
     */
    @Test void aHomeThatIsntTheAccountsIsSaid() {
        for (String os : List.of("Linux", "Mac OS X"))
            assertEquals("ignoring HOME=/sandbox: the shared server's HOME is the account's, /home/account, so the "
                    + "Vulkan loader finds drivers and implicit layers in its .local/share/vulkan and .config/vulkan, "
                    + "never in an app's", SharedLocations.ignoredHome(Map.of("HOME", "/sandbox")::get, os,
                    () -> "/home/account"), os);
        assertNull(SharedLocations.ignoredHome(Map.of("HOME", "/home/account/")::get, "Linux", () -> "/home/account"),
                "the account's own");
        assertNull(SharedLocations.ignoredHome(Map.<String, String>of()::get, "Linux", () -> "/home/account"));
        assertNull(SharedLocations.ignoredHome(Map.of("HOME", " ")::get, "Linux", () -> "/home/account"));
        assertNull(SharedLocations.ignoredHome(Map.of("HOME", "/sandbox")::get, "Windows 11",
                () -> { throw new AssertionError("not asked on Windows"); }));
    }

    // ---- hub-endpoint and offline (#1274) ----

    /**
     * The Hub and offline setting resolve as the other keys do: the machine's file, then the user's where the machine's
     * allows it (as every key but allow-user-config, the user's may set them), else the default Hub, online.
     */
    @Test void hubEndpointAndOfflineResolveAsTheOthers() throws IOException {
        var none = resolve();
        assertEquals(java.net.URI.create("https://huggingface.co"), none.hubEndpoint());
        assertEquals(SharedLocations.DEFAULT, none.hubEndpointFrom());
        assertFalse(none.offline());
        assertEquals(SharedLocations.DEFAULT, none.offlineFrom());

        Path m = write(machine(), "hub-endpoint = https://mirror.example/hf/\noffline = true\n");
        Path u = write(user(), "hub-endpoint = http://127.0.0.1:8080\noffline = false\n");
        var l = resolve();
        assertEquals(java.net.URI.create("https://mirror.example/hf"), l.hubEndpoint(), "without its trailing /");
        assertEquals(m.toString(), l.hubEndpointFrom());
        assertTrue(l.offline(), "the machine's wins: the user's isn't read");
        assertEquals(m.toString(), l.offlineFrom());
        assertEquals("offline = true in " + m, l.offlineWhy(), "what its refusals say made it offline");
        assertNull(none.offlineWhy(), "online");

        write(machine(), "hub-endpoint = https://mirror.example\noffline = true\nallow-user-config = true\n");
        var allowed = resolve();
        assertEquals(java.net.URI.create("http://127.0.0.1:8080"), allowed.hubEndpoint(), "the user's, allowed");
        assertEquals(u.toString(), allowed.hubEndpointFrom());
        assertFalse(allowed.offline(), "the user's false over the machine's true");
        assertEquals(u.toString(), allowed.offlineFrom());

        write(user(), "model-cache = ~/mine\n");
        var filled = resolve();
        assertEquals(java.net.URI.create("https://mirror.example"), filled.hubEndpoint(), "the machine's fills in");
        assertEquals(m.toString(), filled.hubEndpointFrom());
        assertTrue(filled.offline());
    }

    /**
     * A hub-endpoint that isn't an http or https URL with a host, or that has a user name or password or more than an
     * address, and an offline that isn't true or false, fail naming the file and the key; the endpoint never repeated,
     * as it may hold a password.
     */
    @Test void aBadHubEndpointOrOfflineFailsWithWhy() throws IOException {
        String notAUrl = "gives hub-endpoint a value that isn't an http or https URL with a host, such as "
                + "https://huggingface.co";
        for (String bad : List.of("mirror.example", "ftp://mirror.example", "https://", "https:///hf", "/srv/hf",
                "https://mirror example", "file:/srv/hf", "mailto:hub@mirror.example", "https://mirror.example:65536",
                "https://bücher.example")) {
            Path u = write(user(), "hub-endpoint = " + bad + "\n");
            var e = assertThrows(IllegalStateException.class, this::resolve, bad);
            assertEquals("the Fornax4j shared server's config " + u + " " + notAUrl, e.getMessage(), bad);
        }
        write(user(), "hub-endpoint = https://someone:s3cret@mirror.example\n");
        var e = assertThrows(IllegalStateException.class, this::resolve);
        assertTrue(e.getMessage().endsWith("gives hub-endpoint a URL with a user name or password, which Fornax4j never "
                + "sends: give the Hub's address alone"), e.getMessage());
        assertFalse(e.getMessage().contains("s3cret"), e.getMessage());
        for (String more : List.of("https://mirror.example/?a=b", "https://mirror.example/#x", "https://m.example/a@b")) {
            write(user(), "hub-endpoint = " + more + "\n");
            assertTrue(assertThrows(IllegalStateException.class, this::resolve, more).getMessage().endsWith(
                    "gives hub-endpoint a URL with more than a Hub's address (a ?, # or @ after its host): give the "
                    + "address alone, such as https://huggingface.co"), more);
        }
        write(user(), "offline = 1\n");
        assertTrue(assertThrows(IllegalStateException.class, this::resolve).getMessage()
                .endsWith("gives offline 1, not true or false"));
        write(user(), "hub-endpoint = HTTPS://Mirror.Example:8443/hf\n");
        assertEquals(java.net.URI.create("HTTPS://Mirror.Example:8443/hf"), resolve().hubEndpoint(), "taken");
        write(user(), "hub-endpoint = http://[::1]:8080/hf/\n");
        assertEquals(java.net.URI.create("http://[::1]:8080/hf"), resolve().hubEndpoint(), "an IPv6 host and port");
    }

    /**
     * The shared server's processes are given the config's Hub as HF_ENDPOINT and its offline setting as
     * HF_HUB_OFFLINE=1, in place of the caller's; with none set, neither (the default Hub, online), and an offline
     * false takes away the caller's HF_HUB_OFFLINE.
     */
    @Test void theConfigsHubAndOfflineReachTheSharedServerInPlaceOfTheCallers() throws IOException {
        Map<String, String> caller = Map.of("HF_ENDPOINT", "https://app-mirror.example", "HF_HUB_OFFLINE", "1",
                "PATH", "/usr/bin");
        write(user(), "hub-endpoint = https://mirror.example/\noffline = true\n");
        var env = new HashMap<>(caller);
        resolve().cacheEnvironment(env);
        assertEquals("https://mirror.example", env.get("HF_ENDPOINT"));
        assertEquals("1", env.get("HF_HUB_OFFLINE"));

        write(user(), "offline = false\n");
        var online = new HashMap<>(caller);
        resolve().serverEnvironment(online);
        assertFalse(online.containsKey("HF_ENDPOINT"), "the default Hub: " + online);
        assertFalse(online.containsKey("HF_HUB_OFFLINE"), "online: " + online);
    }
}
