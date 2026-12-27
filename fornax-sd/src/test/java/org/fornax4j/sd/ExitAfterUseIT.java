package org.fornax4j.sd;

import org.fornax4j.Models;
import org.junit.jupiter.api.Test;
import org.fornax4j.HfCache;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A JVM that used stable-diffusion.cpp exits. Since its #2535 the library logs from a console thread and joins that
 * thread at exit; when the thread called the log upcall, the JVM had attached it, and the join and its detach waited
 * on each other for ever. Fornax registers its log callback to run on the thread that logs instead (sd.cpp's #2539).
 * Shown in a forked JVM, since a test JVM that hangs at exit takes its results with it. The fork's output also shows
 * the library drew no progress bars of its own on stdout, which an upscaler without a progress callback does: Fornax
 * sets one.
 * RealESRGAN_x4plus, when in the Hugging Face cache; skipped otherwise.
 */
@Models("Comfy-Org/Real-ESRGAN/RealESRGAN_x4plus.safetensors")
class ExitAfterUseIT {

    /** Loads the upscaler (which logs), upscales once over several tiles, closes it and exits, as Gradle's test worker does. */
    public static final class UseAndExit {
        public static void main(String[] args) {
            try (var up = new Upscaler(Path.of(args[0]), 16)) {
                up.upscale(new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB));
            }
            System.out.println("used");
            System.exit(0);
        }
    }

    @Test
    void aJvmThatUsedTheLibraryExits() throws Exception {
        var esrgan = HfCache.find("Comfy-Org/Real-ESRGAN", "RealESRGAN_x4plus.safetensors");
        assumeTrue(esrgan.isPresent(), "RealESRGAN_x4plus not downloaded");
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED"));
        System.getProperties().stringPropertyNames().stream().filter(k -> k.startsWith("fornax."))
                .forEach(k -> cmd.add("-D" + k + "=" + System.getProperty(k)));
        cmd.addAll(List.of("-cp", System.getProperty("java.class.path"), UseAndExit.class.getName(), esrgan.get().toString()));
        Path out = Files.createTempFile("exit-after-use", ".log");
        try {
            // Output to a file, not a pipe: reading a hung child's pipe would never end either.
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(out.toFile()).start();
            boolean exited = p.waitFor(2, TimeUnit.MINUTES);
            if (!exited) p.destroyForcibly().waitFor();
            String log = Files.readString(out);
            assertTrue(log.contains("used"), "the forked JVM didn't get through the upscale:\n" + log);
            assertTrue(exited, "the forked JVM used the library and then hung at exit:\n" + log);
            assertEquals(0, p.exitValue(), log);
            // Every bar starts with a carriage return; Windows ends each line with one too, so only a lone one counts.
            assertFalse(log.replace("\r\n", "\n").contains("\r") || log.contains("|="), "the library drew its own progress bars:\n" + log);
        } finally {
            Files.deleteIfExists(out);
        }
    }
}
