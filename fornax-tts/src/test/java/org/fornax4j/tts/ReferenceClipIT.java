package org.fornax4j.tts;

import org.fornax4j.Models;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.Audio;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** How short a reference clip may be. Each clip has a JVM of its own, as one the engine can't take aborts the process. */
@Models("voxcpm2")
class ReferenceClipIT {
    static final TtsModel.Weights W = TtsModel.Weights.VOXCPM2;
    @TempDir Path dir;

    @BeforeAll
    static void downloaded() { assumeTrue(W.downloaded(), "model not downloaded: " + W.downloadCommand()); }

    @Test
    void aClipOfOneSampleOnceResampledIsRefused() throws Exception {
        for (int[] clip : new int[][] {{1, 16000}, {3, 44100}}) {
            String said = speakLike(clip[0], clip[1]);
            assertTrue(said.startsWith("refused: ") && said.contains("too short"), clip[0] + " at " + clip[1] + ": " + said);
        }
    }

    @Test
    void aClipOfTwoSamplesIsTaken() throws Exception {
        String said = speakLike(2, 16000);
        assertTrue(said.startsWith("spoke"), said);
    }

    @Test
    void anImageIsRefused() throws Exception {
        Path png = dir.resolve("clip.png");
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(64, 64, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", png.toFile());
        String said = speakLike(png);
        assertTrue(said.startsWith("refused: ") && said.contains("not audio"), said);
    }

    /** A file mtmd can't decode runs no program: the PATH of the child JVM starts with ones that only leave a mark. */
    @Test
    @org.junit.jupiter.api.condition.DisabledOnOs(org.junit.jupiter.api.condition.OS.WINDOWS)
    void aClipThatCantBeDecodedIsHandedToNoProgram() throws Exception {
        for (String name : new String[] {"ffprobe", "ffmpeg"})
            assertTrue(Files.writeString(dir.resolve(name), "#!/bin/sh\necho " + name + " >> '" + dir.resolve("ran") + "'\nexit 1\n").toFile().setExecutable(true));
        Path clip = Files.writeString(dir.resolve("clip.mpd"), "<MPD profiles=\"urn:mpeg:dash:profile:isoff-on-demand:2011\"><Period/></MPD>");
        String said = speakLike(clip);
        assertTrue(said.startsWith("refused: "), said);
        assertFalse(Files.exists(dir.resolve("ran")), "a program was run");
    }

    /** What {@link #main} printed, given a clip of this many samples to speak like; its exit must be 0. */
    private String speakLike(int samples, int rate) throws Exception {
        float[] x = new float[samples];
        Arrays.fill(x, 0.1f);
        Path clip = dir.resolve(samples + "-" + rate + ".wav");
        Audio.ofMono(x, rate).writeWav(clip.toFile());
        return speakLike(clip);
    }

    private String speakLike(Path clip) throws Exception {
        Path out = dir.resolve("out"), err = dir.resolve("err");
        var b = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-Dfornax.library.path=" + System.getProperty("fornax.library.path"),
                "-cp", System.getProperty("java.class.path"), ReferenceClipIT.class.getName(), clip.toString())
                .redirectOutput(out.toFile()).redirectError(err.toFile());
        b.environment().merge("PATH", dir.toString(), (old, d) -> d + java.io.File.pathSeparator + old);
        Process p = b.start();
        if (!p.waitFor(3, TimeUnit.MINUTES)) {
            p.destroyForcibly();
            fail("no answer in 3 minutes: " + Files.readString(err));
        }
        assertEquals(0, p.exitValue(), () -> {
            try {
                return clip.getFileName() + " ended the process: " + Files.readString(err);
            } catch (java.io.IOException e) {
                return e.toString();
            }
        });
        return Files.readString(out).strip();
    }

    /** In the child JVM: speaks like the clip at args[0], and prints what came of it. */
    public static void main(String[] args) {
        try (var model = new TtsModel(W)) {
            model.speak("Hi.", "@" + args[0], TtsModel.Options.DEFAULT.withSeed(1), null);
            System.out.println("spoke");
        } catch (IllegalStateException e) {
            System.out.println("refused: " + e.getMessage());
        }
    }
}
