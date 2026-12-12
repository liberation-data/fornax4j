package org.fornax4j.jitllm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TornadoJvmTest {

    /** The SDK is -Dfornax.tornadovm.home, else TORNADOVM_HOME; a folder that isn't one, or none, says what to set. */
    @Test void findsTheSdkOrSaysWhatToSet(@TempDir Path dir) throws Exception {
        String before = System.getProperty("fornax.tornadovm.home");
        try {
            System.setProperty("fornax.tornadovm.home", dir.toString());
            var e = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, TornadoJvm::home);
            assertTrue(e.getMessage().contains("has no tornado-argfile: is it a TornadoVM SDK (8.2.0 or newer)?"), e.getMessage());
            Files.writeString(dir.resolve("tornado-argfile.template"), "-server\n");
            assertEquals(dir.toAbsolutePath().normalize(), TornadoJvm.home());
            String env = System.getenv("TORNADOVM_HOME");
            if (env == null || env.isBlank()) {   // blank is unset: then there is none
                System.setProperty("fornax.tornadovm.home", " ");
                e = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, TornadoJvm::home);
                assertTrue(e.getMessage().startsWith("jitllm needs a TornadoVM SDK: set TORNADOVM_HOME"), e.getMessage());
            }
        } finally {
            if (before == null) System.clearProperty("fornax.tornadovm.home"); else System.setProperty("fornax.tornadovm.home", before);
        }
    }

    @Test void usesTheSdksOwnArgfileWithoutTheWorkingDirectory(@TempDir Path sdk, @TempDir Path cache) throws Exception {
        Files.writeString(sdk.resolve("tornado-argfile"), "-server\n--module-path .:/sdk/share/java/tornado\n");
        Files.writeString(sdk.resolve("tornado-argfile.template"), "unused\n");
        String before = System.getProperty("fornax.cache.dir");
        System.setProperty("fornax.cache.dir", cache.toString());
        try {
            Path argfile = TornadoJvm.argfile(sdk);
            assertEquals(cache.resolve("tornadovm"), argfile.getParent());
            assertEquals("-server\n--module-path /sdk/share/java/tornado\n", Files.readString(argfile));
        } finally {
            if (before == null) System.clearProperty("fornax.cache.dir"); else System.setProperty("fornax.cache.dir", before);
        }
    }

    /**
     * A worker gets the argfile, jitllm's switches, the launcher's device memory budget when this JVM sets none, and
     * this JVM's jitllm.* and tornado.* properties, but not tornado.load.* ones.
     */
    @Test void aWorkerGetsTornadoVmsOptionsAndThisJvmsProperties(@TempDir Path sdk, @TempDir Path cache) throws Exception {
        Files.writeString(sdk.resolve("tornado-argfile"), "-server\n");
        String[] keys = {"fornax.tornadovm.home", "fornax.cache.dir", "jitllm.test.flag", "tornado.test.flag", "tornado.load.test"};
        String[] before = new String[keys.length];
        for (int i = 0; i < keys.length; i++) before[i] = System.getProperty(keys[i]);
        System.setProperty("fornax.tornadovm.home", sdk.toString());
        System.setProperty("fornax.cache.dir", cache.toString());
        System.setProperty("jitllm.test.flag", "a");
        System.setProperty("tornado.test.flag", "b");
        System.setProperty("tornado.load.test", "c");
        try {
            var args = TornadoJvm.workerArgs();
            assertTrue(args.getFirst().startsWith("@" + cache.resolve("tornadovm")), args.toString());
            assertTrue(args.containsAll(java.util.List.of("--add-modules", "jdk.incubator.vector", "-Duse.tornadovm=true",
                    "-Dtornado.tvm.maxbytecodesize=" + JitLlmModel.MAX_BYTECODE, "-Djitllm.test.flag=a",
                    "-Dtornado.test.flag=b")), args.toString());
            assertTrue(args.stream().noneMatch(a -> a.startsWith("-Dtornado.load.")), args.toString());
            if (System.getProperty("tornado.device.memory") == null)
                assertTrue(args.contains("-Dtornado.device.memory=" + TornadoJvm.DEVICE_MEMORY), args.toString());
        } finally {
            for (int i = 0; i < keys.length; i++)
                if (before[i] == null) System.clearProperty(keys[i]); else System.setProperty(keys[i], before[i]);
        }
    }

    @Test void dropsOnlyTheWorkingDirectoryFromTheModulePath() {
        assertEquals("--module-path /a:/b", TornadoJvm.withoutWorkingDirectory("--module-path .:/a:/b"));
        assertEquals("--module-path=/a", TornadoJvm.withoutWorkingDirectory("--module-path=.:/a"));
        assertEquals("-p C:\\a", TornadoJvm.withoutWorkingDirectory("-p .;C:\\a"));
        assertEquals("\"--module-path\" x", TornadoJvm.withoutWorkingDirectory("\"--module-path\" x"));
        assertEquals("--module-path \"/T SDK/share\"", TornadoJvm.withoutWorkingDirectory("--module-path \".:/T SDK/share\""));
        assertEquals("-cp .:/a\n--module-path ./mods:/b", TornadoJvm.withoutWorkingDirectory("-cp .:/a\n--module-path ./mods:/b"));
    }

    @Test void writesOneFromAReleaseSdksTemplate(@TempDir Path sdk, @TempDir Path cache) throws Exception {
        String before = System.getProperty("fornax.cache.dir");
        System.setProperty("fornax.cache.dir", cache.toString());
        try { writesOneFromTheTemplate(sdk, cache); }
        finally { if (before == null) System.clearProperty("fornax.cache.dir"); else System.setProperty("fornax.cache.dir", before); }
    }

    private static void writesOneFromTheTemplate(Path sdk, Path cache) throws Exception {
        Files.writeString(sdk.resolve("tornado-argfile.template"),
                "-Djava.library.path=${TORNADOVM_HOME}/lib\n--module-path .:${TORNADOVM_HOME}/share/java/tornado\n");
        Path argfile = TornadoJvm.argfile(sdk);
        assertEquals(cache.resolve("tornadovm"), argfile.getParent());
        if (Files.getFileStore(cache).supportsFileAttributeView("posix"))
            assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(argfile.getParent())));
        assertEquals("-Djava.library.path=" + sdk + "/lib\n--module-path " + sdk + "/share/java/tornado\n",
                Files.readString(argfile));
    }

    @Test void quotesAnSdkPathWithSpaces(@TempDir Path dir) throws Exception {
        Path sdk = Files.createDirectories(dir.resolve("Tornado SDKs").resolve("tornadovm"));
        String argfile = TornadoJvm.expand("# a comment with ${TORNADOVM_HOME}\n-server\n-Dfornax.sdk.lib=${TORNADOVM_HOME}/lib\n", sdk);
        assertEquals("# a comment with ${TORNADOVM_HOME}\n-server\n\"-Dfornax.sdk.lib=" + sdk + "/lib\"\n", argfile);
        // and the JVM reads it back as one option
        Path file = Files.writeString(dir.resolve("args"), argfile);
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "@" + file,
                "-XshowSettings:properties", "-version").redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes());
        assertEquals(0, p.waitFor(), out);
        assertTrue(out.contains("fornax.sdk.lib = " + sdk + "/lib"), out);
    }
}
