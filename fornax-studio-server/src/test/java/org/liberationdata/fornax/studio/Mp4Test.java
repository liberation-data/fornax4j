package org.liberationdata.fornax.studio;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.sd.Mp4;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** What a process the backend starts (ffmpeg) is given of its environment. */
class Mp4Test {
    @Test void aProcessItStartsIsNotGivenTheServersKey() throws Exception {
        assertNotNull(System.getenv("FORNAX_API_KEY"), "build.gradle sets it, to be kept from ffmpeg");
        var b = Mp4.process(List.of("sh", "-c", "echo \"key=${FORNAX_API_KEY:-none} secret=${FORNAX_STUDIO_SECRET:-none} path=${PATH:+set}\""));
        assertFalse(b.environment().containsKey("FORNAX_API_KEY"));
        assertFalse(b.environment().containsKey("FORNAX_STUDIO_SECRET"));
        assertTrue(b.environment().containsKey("PATH"), "the rest is given, as before");
        assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "a POSIX shell, to run one");
        var p = b.redirectErrorStream(true).start();
        assertEquals("key=none secret=none path=set", new String(p.getInputStream().readAllBytes()).strip());
        assertEquals(0, p.waitFor());
    }
}
