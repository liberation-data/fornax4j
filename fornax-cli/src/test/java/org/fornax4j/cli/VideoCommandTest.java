package org.fornax4j.cli;

import org.fornax4j.sd.Mp4;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** {@code fornax video} up to the point where a model would load: arguments, defaults, refusals, its progress line (#947). */
class VideoCommandTest {
    @TempDir Path tmp;
    ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();

    int run(String... argv) {
        out.reset();
        err.reset();
        return Main.run(argv, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    String err() { return err.toString(StandardCharsets.UTF_8); }

    @Test void itHasHelpAndIsInTheCommandList() {
        assertEquals(0, run("video", "--help"));
        String help = out.toString(StandardCharsets.UTF_8);
        assertTrue(help.contains("usage: fornax video <model> \"prompt\""), help);
        assertTrue(help.contains("ltx-2.5-distilled"), help);
        assertTrue(help.contains("default 672x448") && help.contains("the default clip is 1344x896"), help);
        assertEquals(0, run("--help"));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("video <model> \"prompt\""), out.toString(StandardCharsets.UTF_8));
    }

    @Test void mistakesAreUsageErrorsBeforeAnythingDownloads() {
        assertEquals(2, run("video"));
        assertTrue(err().contains("which model? a video model: ltx-2.5-distilled"), err());
        assertEquals(2, run("video", "ltx-2.5-distilled"));
        assertTrue(err().contains("what should it film?"), err());
        for (List<String> bad : List.of(List.of("--size", "big"), List.of("--size", "500x320"), List.of("--size", "4096x4096"),
                List.of("--frames", "10"), List.of("--fps", "0"), List.of("--steps", "0"), List.of("--cfg", "lots"),
                List.of("--nope", "1"))) {
            var argv = new java.util.ArrayList<>(List.of("video", "ltx-2.5-distilled", "a fox"));
            argv.addAll(bad);
            assertEquals(2, run(argv.toArray(String[]::new)), bad + ": " + err());
            assertFalse(err().contains("downloading"), err());
        }
        assertEquals(2, run("video", "ltx-2.5-distilled", "a fox", "--size", "500x320"));
        assertTrue(err().contains("--size: width and height are multiples of 16"), err());
        assertEquals(2, run("video", "ltx-2.5-distilled", "a fox", "--frames", "10"));
        assertTrue(err().contains("--frames: frames are 8n + 1"), err());
        // the distilled set takes a guidance of 1 alone; dev takes another
        assertEquals(2, run("video", "ltx-2.5-distilled", "a fox", "--cfg", "3"));
        assertTrue(err().contains("--cfg: ltx-2.5-distilled is made for a guidance (cfg) of 1"), err());
        assertEquals(2, run("video", "ltx-2.5-distilled", "a fox", "-o", tmp.resolve("a.mov").toString()));
        assertTrue(err().contains("this writes a .mp4 file"), err());
    }

    @Test void aModelOfAnotherKindIsRefusedFirstWithTheVideoModels() {
        assertEquals(1, run("video", "flux2-klein", "a fox", "-o", tmp.resolve("a.mp4").toString()));
        assertEquals("fornax video: flux2-klein is an image model; video takes a video model: ltx-2.5-distilled, ltx-2.5-dev\n", err());
        assertEquals(1, run("video", "no-such-model", "a fox", "-o", tmp.resolve("a.mp4").toString()));
        assertTrue(err().contains("No such model: no-such-model"), err());
        // a reference to a repo is said as fetch says it, not as an unknown name
        assertEquals(1, run("video", "acme/tune:q8_0", "a fox", "-o", tmp.resolve("a.mp4").toString()));
        assertTrue(err().contains("acme/tune:q8_0: video loads a model set from the catalogue"), err());
    }

    @Test void aFirstFrameIsReadAndItsShapeCheckedFirst() throws Exception {
        assertEquals(1, run("video", "ltx-2.5-distilled", "a fox", "--first", tmp.resolve("none.png").toString()));
        assertTrue(err().contains("no such picture"), err());
        Path text = Files.writeString(tmp.resolve("not.png"), "hello");
        assertEquals(1, run("video", "ltx-2.5-distilled", "a fox", "--first", text.toString()));
        assertTrue(err().contains("isn't a picture Java can read"), err());
        Path sliver = tmp.resolve("sliver.png");
        ImageIO.write(new BufferedImage(400, 40, BufferedImage.TYPE_INT_RGB), "png", sliver.toFile());
        assertEquals(2, run("video", "ltx-2.5-distilled", "a fox", "--first", sliver.toString()));
        assertTrue(err().contains("the first frame is too small"), err());
    }

    /** --last is read and checked as --first is, before anything downloads, its refusal naming the end frame. */
    @Test void anEndFrameIsReadAndItsShapeCheckedFirst() throws Exception {
        assertEquals(1, run("video", "ltx-2.5-distilled", "a fox", "--last", tmp.resolve("none.png").toString()));
        assertTrue(err().contains("no such picture"), err());
        Path text = Files.writeString(tmp.resolve("not.png"), "hello");
        assertEquals(1, run("video", "ltx-2.5-distilled", "a fox", "--last", text.toString()));
        assertTrue(err().contains("isn't a picture Java can read"), err());
        Path sliver = tmp.resolve("sliver.png"), fine = tmp.resolve("fine.png");
        ImageIO.write(new BufferedImage(400, 40, BufferedImage.TYPE_INT_RGB), "png", sliver.toFile());
        ImageIO.write(new BufferedImage(96, 64, BufferedImage.TYPE_INT_RGB), "png", fine.toFile());
        assertEquals(2, run("video", "ltx-2.5-distilled", "a fox", "--last", sliver.toString()));
        assertTrue(err().contains("the end frame is too small"), err());
        assertFalse(err().contains("downloading"), err());
        assertEquals(2, run("video", "ltx-2.5-distilled", "a fox", "--first", fine.toString(), "--last", sliver.toString()));
        assertTrue(err().contains("the end frame is too small"), "a good first frame, a bad end one: " + err());
        assertEquals(0, run("video", "--help"));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("--last FILE"), out.toString(StandardCharsets.UTF_8));
    }

    @Test void withFfmpegAMissingSetIsDownloadedFirst() throws Exception {
        assumeTrue(Mp4.available(), "no ffmpeg here");
        var hub = org.fornax4j.hub.FornaxHub.builder().cacheRoot(tmp.resolve("hub"))
                .modelFolders(org.fornax4j.hub.ModelFolders.none()).offline(true).token(null).build();
        int code = Main.run(new String[] {"video", "ltx-2.5-distilled", "a fox", "-o", tmp.resolve("a.mp4").toString()},
                () -> hub, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
        assertEquals(1, code, err());
        assertTrue(err().contains("[fornax] downloading ltx-2.5-distilled: ") && err().contains("HF_HUB_OFFLINE is set"), err());
        assertFalse(Files.exists(tmp.resolve("a.mp4")));
    }

    @Test void theDefaultsAreAServersAndARequestIsCheckedAsOne() {
        var job = Video.job(Args.parse(List.of(), Video.OPTIONS, Set.of()), "a fox");
        assertEquals(672, job.width());
        assertEquals(448, job.height());
        assertEquals(49, job.frames());
        assertEquals(24, job.fps());
        assertNull(job.steps());
        assertNull(job.cfg());
        var sized = Video.job(Args.parse(List.of("--size", "512X320", "--seed", "7"), Video.OPTIONS, Set.of()), "a fox");
        assertEquals(512, sized.width());
        assertEquals(320, sized.height());
        assertEquals(7, sized.seed());
        var distilled = Video.recipe(org.fornax4j.hub.ModelCatalog.require("ltx-2.5-distilled"), job);
        assertEquals(new Video.Recipe(8, 1.0, true, 0.7), distilled);
        var dev = Video.recipe(org.fornax4j.hub.ModelCatalog.require("ltx-2.5-dev"), job);
        assertEquals(new Video.Recipe(20, 3.0, false, 0.7), dev);
    }

    @Test void theProgressLineSaysTheStageTheStepAndWhatIsLeft() {
        assertEquals("draft, step 5 of 8, about 30.0s left", Video.Progress.line(2, 1, 5, 8, 30));
        assertEquals("refine, step 1 of 3", Video.Progress.line(2, 2, 1, 3, -1));
        assertEquals("step 12 of 20, about 2:05 left", Video.Progress.line(1, 1, 12, 20, 125.4));
        assertEquals("step 1 of 20, about 1.0s left", Video.Progress.line(1, 1, 1, 20, 0.2));
    }

    @Test void everyOptionsRefusalNamesTheOption() {
        for (var bad : List.of(List.of("--steps", "100000", "--steps: steps can be at most"), List.of("--steps", "-3", "--steps: steps must be"),
                List.of("--steps", "9999999999", "--steps must be a whole number"), List.of("--cfg", "NaN", "--cfg: guidance must be 0 or more"),
                List.of("--cfg", "-1", "--cfg: guidance must be 0 or more"), List.of("--cfg", "Infinity", "--cfg: guidance must be finite"),
                List.of("--seed", "-1", "--seed: seed must be"), List.of("--seed", "3000000000", "--seed must be a whole number"),
                List.of("--size", "0x0", "--size: width and height are multiples of 16"),
                List.of("--size", "99999999999x448", "--size is width x height"), List.of("--frames", "99999999999", "--frames must be a whole number"))) {
            assertEquals(2, run("video", "ltx-2.5-dev", "a fox", bad.get(0), bad.get(1)), bad + ": " + err());
            assertTrue(err().contains(bad.get(2)), bad + ": " + err());
        }
    }

    @Test void aFineTuneIsRecipedByItsBase() {
        var job = Video.job(Args.parse(List.of(), Video.OPTIONS, Set.of()), "a fox");
        for (var base : List.of("ltx-2.5-distilled", "ltx-2.5-dev")) {
            var b = org.fornax4j.hub.ModelCatalog.require(base);
            var tuned = new org.fornax4j.hub.ModelSet("%s+acme/tune:q8_0".formatted(base), b.kind(), "tune", b.engine(), b.parts(), null,
                    false, List.of(), b.capabilities(), List.of(), new org.fornax4j.hub.ModelSet.FineTune(base, "acme/tune", null,
                    "0123456789abcdef0123456789abcdef01234567", "q8_0", List.of()));
            assertEquals(Video.recipe(b, job), Video.recipe(tuned, job), base);
        }
        var tuned = new org.fornax4j.hub.ModelSet("ltx-2.5-distilled+acme/tune:q8_0", org.fornax4j.hub.ModelSet.Kind.VIDEO, "tune", "stable-diffusion",
                org.fornax4j.hub.ModelCatalog.require("ltx-2.5-distilled").parts(), null, false, List.of(), Set.of(), List.of(),
                new org.fornax4j.hub.ModelSet.FineTune("ltx-2.5-distilled", "acme/tune", null, "0123456789abcdef0123456789abcdef01234567",
                        "q8_0", List.of()));
        var cfg3 = Video.job(Args.parse(List.of("--cfg", "3", "--steps", "4"), Video.OPTIONS, Set.of()), "a fox");
        var e = assertThrows(Args.UsageException.class, () -> Video.recipe(tuned, cfg3));
        assertTrue(e.getMessage().startsWith("--cfg: ltx-2.5-distilled+acme/tune:q8_0 is made for a guidance (cfg) of 1"), e.getMessage());
        var dev = Video.recipe(org.fornax4j.hub.ModelCatalog.require("ltx-2.5-dev"), cfg3);
        assertEquals(new Video.Recipe(4, 3.0, false, 0.7), dev);
    }

    @Test void withoutFfmpegItIsSaidBeforeAnythingDownloads() {
        assumeFalse(Mp4.available(), "there is an ffmpeg here");
        assertEquals(1, run("video", "ltx-2.5-distilled", "a fox", "-o", tmp.resolve("a.mp4").toString()));
        assertEquals("fornax video: " + Mp4.NO_FFMPEG + "\n", err());
    }

    @Test void theProgressLineIsForATerminalAlone() throws Exception {
        var request = org.fornax4j.sd.VideoGeneration.request("a fox", 512, 320, 25, 24, 8, 1.0, 1, true, 0.7, tmp.resolve("up.gguf"));
        var quiet = new ByteArrayOutputStream();
        var plain = new Video.Progress(new org.fornax4j.sd.VideoGeneration.Stages(request), new PrintStream(quiet, true), false);
        plain.step(1, 8, 1f);
        plain.end();
        assertEquals(0, quiet.size(), "nothing, not even an escape code, when it isn't a terminal");
        var tty = new ByteArrayOutputStream();
        var p = new Video.Progress(new org.fornax4j.sd.VideoGeneration.Stages(request), new PrintStream(tty, true, StandardCharsets.UTF_8), true);
        p.step(1, 8, 1f);
        assertEquals("\r\033[K[fornax] draft, step 1 of 8", tty.toString(StandardCharsets.UTF_8));   // no pace to go by yet
        Thread.sleep(20);
        p.step(2, 8, 1f);
        assertTrue(tty.toString(StandardCharsets.UTF_8).contains("draft, step 2 of 8, about "), tty.toString(StandardCharsets.UTF_8));
        p.end();
        assertTrue(tty.toString(StandardCharsets.UTF_8).endsWith("\r\033[K"));
    }
}
