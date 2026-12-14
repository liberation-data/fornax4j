package org.fornax4j.av;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * The worker's shared-memory folder, on Linux: private to it (made 0700, this user's, checked before use by this
 * process and by fornax-av-sandbox, which refuse any other); nothing run from it (LandlockTest runs one planted there);
 * and deleted after use, when the decoder closes and when its worker dies.
 */
@EnabledOnOs(OS.LINUX)
class SharedFolderTest {
    static AudioDecoder confined() {
        Natives.assumeBundled();
        assumeTrue(Confined.full(), "this kernel's Landlock hasn't ABI 4: no fornax-av-sandbox start to test");
        return AudioDecoder.open();
    }

    @Test void itIsPrivateToTheWorker() throws Exception {
        try (AudioDecoder d = confined()) {
            d.decode(Natives.fixture("tone-s16.wav"), Decode.DEFAULT);
            Path shared = d.launcher().lastShared();
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(shared)));
            assertEquals(Files.getAttribute(Path.of("/proc/self"), "unix:uid"), Files.getAttribute(shared, "unix:uid"));
            assertFalse(Files.isSymbolicLink(shared));
        }
    }

    @Test void itIsDeletedWhenTheDecoderCloses() {
        Path shared;
        try (AudioDecoder d = confined()) {
            d.decode(Natives.fixture("tone.flac"), Decode.DEFAULT);
            shared = d.launcher().lastShared();
            assertTrue(Files.isDirectory(shared));
        }
        assertFalse(Files.exists(shared), shared + " is gone once the decoder has closed");
    }

    @Test void itIsDeletedWhenTheWorkerDies() throws Exception {
        try (AudioDecoder d = confined()) {
            d.decode(Natives.fixture("tone-s16.wav"), Decode.DEFAULT);
            Path first = d.launcher().lastShared();
            long pid = d.worker().pid();
            ProcessHandle.of(pid).orElseThrow().destroyForcibly();   // a crash, as the OS ends it: SIGKILL, no time to tidy up
            ProcessHandle.of(pid).ifPresent(p -> p.onExit().orTimeout(10, TimeUnit.SECONDS).join());
            for (int i = 0; i < 200 && Files.exists(first); i++) Thread.sleep(25);
            assertFalse(Files.exists(first), first + " is gone once its worker has died");
            // and the next decode has a new one, as private
            assertEquals(8000, d.decode(Natives.fixture("tone-s16.wav"), Decode.DEFAULT).sampleRate());
            Path second = d.launcher().lastShared();
            assertNotEquals(first, second);
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(second)));
        }
    }

    @Test void thisProcessRefusesOneThatIsntPrivate(@TempDir Path dir) throws Exception {
        Path open = Files.createDirectory(dir.resolve("open"), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Files.setPosixFilePermissions(open, PosixFilePermissions.fromString("rwxr-xr-x"));
        assertTrue(assertThrows(IllegalStateException.class, () -> SandboxLauncher.checkPrivate(open)).getMessage().contains("rwxr-xr-x"));
        Path link = Files.createSymbolicLink(dir.resolve("link"), Files.createDirectory(dir.resolve("private"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))));
        assertTrue(assertThrows(IllegalStateException.class, () -> SandboxLauncher.checkPrivate(link)).getMessage().contains("a link"));
        SandboxLauncher.checkPrivate(dir.resolve("private"));
    }

    @Test void theLauncherRefusesOneThatIsntPrivate(@TempDir Path dir) throws Exception {
        Natives.assumeBundled();
        Path program = SandboxLauncher.program(FfmpegNatives.folder());
        assumeTrue(SandboxLauncher.abi(program).abi() >= 4, "this kernel's Landlock hasn't ABI 4");
        Path open = Files.createDirectory(dir.resolve("open"));
        Files.setPosixFilePermissions(open, PosixFilePermissions.fromString("rwxrwxrwx"));
        Run r = run(program, open);
        assertEquals(4, r.exit, r.out);
        assertTrue(r.out.contains("has mode 0777, not 0700"), r.out);
        Path priv = Files.createDirectory(dir.resolve("private"));
        Files.setPosixFilePermissions(priv, PosixFilePermissions.fromString("rwx------"));
        Path link = Files.createSymbolicLink(dir.resolve("link"), priv);
        r = run(program, link);
        assertEquals(4, r.exit, r.out);
        assertTrue(r.out.contains("not a link"), r.out);
        r = run(program, priv);
        assertEquals(0, r.exit, "a private one it takes: " + r.out);
    }

    @Test void theLauncherRunsOnlyWhatItMayRun() throws Exception {
        Natives.assumeBundled();
        Path program = SandboxLauncher.program(FfmpegNatives.folder());
        Path dir = Files.createTempDirectory("fornax-av-launcher-test");
        try {
            Process p = new ProcessBuilder(program.toString(), "--write", dir.toString(), "--exec", "/bin/true", "--", "/bin/false").redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(2, p.waitFor(), out);
            assertTrue(out.contains("isn't one of the --exec files"), out);
        } finally {
            Files.deleteIfExists(dir);
        }
    }

    record Run(int exit, String out) {}

    /** The launcher, confining itself with folder as its --write folder, then running java -version. */
    static Run run(Path program, Path folder) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        List<String> cmd = new ArrayList<>(List.of(program.toString()));
        cmd.addAll(SandboxLauncher.rules(FfmpegNatives.folder(), System.getProperty("java.class.path")));
        cmd.addAll(List.of("--write", folder.toString(), "--", java, "-version"));
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Run(p.waitFor(), out);
    }
}
