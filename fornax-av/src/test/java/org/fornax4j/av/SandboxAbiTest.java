package org.fornax4j.av;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.fornax4j.Worker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** The Landlock ABI asked of the sandbox program: a settled answer kept, an interrupted ask asked again. */
@EnabledOnOs(OS.LINUX)
class SandboxAbiTest {

    /** A stand-in for fornax-av-sandbox: says {@code abi}, closes its output, then stays a while as {@code --abi} might. */
    private static Path program(Path dir, String script) throws IOException {
        Path p = dir.resolve(SandboxLauncher.PROGRAM);
        Files.writeString(p, "#!/bin/sh\n" + script + "\n");
        Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rwx------"));
        return p;
    }

    @Test
    void anInterruptedAskIsntKeptAndTheNextAskGetsTheAnswer(@TempDir Path dir) throws IOException {
        Path p = program(dir, "echo 6; exec sleep 2 >&- 2>&-");
        Thread.currentThread().interrupt();
        SandboxLauncher.Abi interrupted = SandboxLauncher.abi(p);
        assertTrue(Thread.interrupted(), "the interrupt is kept for the caller");
        assertEquals(-1, interrupted.abi());
        assertFalse(interrupted.settled());
        assertTrue(interrupted.why().startsWith("interrupted while asking"), interrupted.why());

        SandboxLauncher.Abi asked = SandboxLauncher.abi(p);
        assertEquals(6, asked.abi());
        assertTrue(asked.settled());
        program(dir, "echo 1");   // a settled answer is kept: the program isn't asked again
        assertEquals(6, SandboxLauncher.abi(p).abi());
    }

    @Test
    void anAnswerThatSaysThereIsNoProgramIsSettled(@TempDir Path dir) {
        SandboxLauncher.Abi none = SandboxLauncher.abi(dir.resolve(SandboxLauncher.PROGRAM));
        assertEquals(-1, none.abi());
        assertTrue(none.settled());
    }

    @Test
    void withNoAnswerFromTheCheckNoWorkerStartsUnconfinedEvenWhenToldToWarn(@TempDir Path dir) throws IOException {
        program(dir, "echo 6; exec sleep 2 >&- 2>&-");
        String before = System.getProperty(FfmpegNatives.PROPERTY);
        System.setProperty(FfmpegNatives.PROPERTY, dir.toString());
        try (AudioDecoder warning = AudioDecoder.open(Worker.Options.DEFAULT,
                Confinement.DEFAULT.withWhenUnconfined(Confinement.Unconfined.WARN))) {
            Thread.currentThread().interrupt();
            AudioDecoder.Unavailable unanswered = warning.unavailable().orElseThrow(
                    () -> new AssertionError("an unanswered check would start the worker unconfined"));
            assertTrue(Thread.interrupted());
            assertFalse(unanswered.settled());
            assertTrue(unanswered.reason().contains("it checks again next time"), unanswered.reason());
            assertEquals(java.util.Optional.empty(), warning.unavailable(), "asked again, the check answers ABI 6");
        } finally {
            if (before == null) System.clearProperty(FfmpegNatives.PROPERTY); else System.setProperty(FfmpegNatives.PROPERTY, before);
        }
    }
}
