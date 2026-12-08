package org.liberationdata.fornax.sd;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.Audio;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@link Mp4#encode} with a stand-in ffmpeg (a shell script that notes what it was given): the command it runs, the
 * bytes it gives back, and its folder of frames and sound, deleted whether ffmpeg made the mp4 or not.
 */
class Mp4Test {
    @TempDir Path dir;

    /** A stand-in ffmpeg that writes its arguments to args.txt, one a line, then runs {@code then}. */
    private String ffmpeg(String then) throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "a POSIX shell, to run the stand-in");
        Path script = dir.resolve("ffmpeg");
        Files.writeString(script, "#!/bin/sh\nfor a in \"$@\"; do echo \"$a\"; done > '" + dir.resolve("args.txt") + "'\n"
                + then + "\n");
        assertTrue(script.toFile().setExecutable(true));
        return script.toString();
    }

    private static DiffusionModel.Video clip() {
        List<BufferedImage> frames = List.of(new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB),
                new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB));
        float[] tone = new float[800];
        return new DiffusionModel.Video(frames, 8, new Audio(tone, tone.clone(), 8000));
    }

    private List<String> args() throws Exception { return Files.readAllLines(dir.resolve("args.txt")); }

    /** The folder the frames went to: the parent of ffmpeg's first input. */
    private Path parts() throws Exception {
        List<String> a = args();
        return Path.of(a.get(a.indexOf("-i") + 1)).getParent().getParent();
    }

    @Test
    void givesTheMp4sBytesAndDeletesItsParts() throws Exception {
        // the last argument is the mp4 to write
        String ff = ffmpeg("for last; do :; done; printf mp4 > \"$last\"");
        assertArrayEquals("mp4".getBytes(), Mp4.encode(clip(), ff, true));
        List<String> a = args();
        assertTrue(a.contains("aac"), "with the sound: " + a);
        assertFalse(Files.exists(parts()), "its frames and sound are deleted: " + parts());

        Mp4.encode(clip(), ff, false);
        assertFalse(args().contains("aac"), "without the sound, the track is left out: " + args());
        assertEquals(1, args().stream().filter("-i"::equals).count());
    }

    @Test
    void ffmpegFailingIsSaidInItsWordsAndItsPartsAreDeleted() throws Exception {
        String ff = ffmpeg("echo 'Unknown encoder libx264' >&2; exit 1");
        var e = assertThrows(IllegalStateException.class, () -> Mp4.encode(clip(), ff, true));
        assertEquals("ffmpeg failed to make the mp4 (Unknown encoder libx264)", e.getMessage());
        assertFalse(Files.exists(parts()), "its frames and sound are deleted: " + parts());

        var silent = assertThrows(IllegalStateException.class, () -> Mp4.encode(clip(), ffmpeg("exit 3"), true));
        assertEquals("ffmpeg failed to make the mp4 (exit 3)", silent.getMessage());
        assertFalse(Files.exists(parts()));
    }
}
