package org.fornax4j.server;

import org.fornax4j.FakeNatives;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A plugin doesn't keep the server from finding the engines' libraries (#1259). A plugin's start, and the calls it
 * makes, run with its own class loader as the thread's context loader, and that loader sees only the plugin API, not
 * the natives jar on the server's class path. The voice plugin lists the server's models as it starts, and the listing
 * reads each chat GGUF's header through fornax-llama's library, which was then looked for through that loader alone:
 * not found, and the class holding it failed for the life of the JVM.
 *
 * <p>Here a provider standing for the server's finds a library as the plugin lists its models, from a natives jar
 * made for the test ({@link FakeNatives}), with no library of the engines' needed: in a JVM of its own
 * ({@link PluginNatives}), as the jar has to be on the class path the server is loaded from. {@link PluginNativesIT}
 * does the same with a real natives jar, through a chat GGUF's header, as the server reads it.
 */
class PluginNativesTest {
    @TempDir Path dir;

    @Test void aLibraryIsFoundFromTheNativesJarOnAPluginsThread() throws Exception {
        Path jar = FakeNatives.jar(dir.resolve("natives.jar"), "fornax_plugin_test", "a library");
        String out = fork(dir, jar, dir.resolve("cache"), "find", "fornax_plugin_test");
        assertTrue(out.contains("context fornax-plugin-lister\n"), "not on the plugin's thread:\n" + out);
        String found = out.lines().filter(l -> l.startsWith("found ")).findFirst().orElseThrow(() -> new AssertionError(out));
        assertEquals("a library", Files.readString(Path.of(found.substring("found ".length()))));
        assertTrue(out.contains("event models []\n"), out);
    }

    /**
     * {@link PluginNatives} in a JVM of its own, in a folder of its own in {@code dir}, with {@code natives} on its class
     * path and no library folder: the library is taken from the jar, extracted to {@code cache} (null: the
     * environment's, else the user's). What it printed, once it exits 0.
     */
    static String fork(Path dir, Path natives, Path cache, String mode, String... args) throws IOException, InterruptedException {
        Path work = Files.createDirectories(dir.resolve("fork-" + mode));
        if (ApiKeys.posix()) Files.setPosixFilePermissions(work, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED"));
        if (cache != null) cmd.add("-Dfornax.cache.dir=" + cache);
        cmd.addAll(List.of("-cp", System.getProperty("java.class.path") + File.pathSeparator + natives,
                PluginNatives.class.getName(), mode, work.toString()));
        cmd.addAll(List.of(args));
        // to a file, not a pipe read to its end, so a JVM that hangs is waited for at most the time given, then ended
        Path log = work.resolve("out.txt");
        var pb = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(log.toFile());
        pb.environment().remove("FORNAX_LIBRARY_PATH");
        pb.environment().remove("FORNAX_BACKEND");   // the jar's one backend, whatever this JVM's is
        Process p = pb.start();
        if (!p.waitFor(5, TimeUnit.MINUTES)) {
            p.destroyForcibly().waitFor(30, TimeUnit.SECONDS);   // gone before the folder is deleted
            throw new AssertionError("the forked server hung:\n" + new String(Files.readAllBytes(log), StandardCharsets.UTF_8));
        }
        String out = new String(Files.readAllBytes(log), StandardCharsets.UTF_8).replace("\r\n", "\n");
        System.out.println("---- forked PluginNatives " + mode + " (exit " + p.exitValue() + ")\n" + out);
        assertEquals(0, p.exitValue(), out);
        return out;
    }
}
