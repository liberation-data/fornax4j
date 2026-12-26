package org.fornax4j.cli;

import org.fornax4j.Models;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.ModelStatus;
import org.fornax4j.sd.PromptUpsampler;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * FLUX 3 Image Klein's prompt upsampler with the real model (#773): {@link PromptUpsampler} through llama.cpp as
 * {@link Image#llama} loads it, to draw and to edit, and {@code fornax image flux3-klein --upsample} end to end, the
 * upsampler freed before the image model loads. Skipped unless flux3-klein's pup group is in the Hugging Face cache
 * ({@code fornax pull flux3-klein --with pup}); the end-to-end test needs flux3-klein itself too.
 */
@Models({"unsloth/flux-3-image-klein-pup-GGUF/flux-3-image-klein-pup-Q8_0.gguf",
        "unsloth/flux-3-image-klein-pup-GGUF/mmproj-F16.gguf",
        "black-forest-labs/flux-3-image-klein-pup/system_prompts.json"})
class UpsampleIT {
    static final ModelSet KLEIN = ModelCatalog.require("flux3-klein");
    static Map<String, Path> pup;

    @BeforeAll
    static void pulled() {
        ModelStatus s = FornaxHub.standard().status(KLEIN.group(ModelCatalog.UPSAMPLER));
        assumeTrue(s.available(), "flux3-klein's prompt upsampler not downloaded: fornax pull flux3-klein --with pup");
        pup = s.paths();
    }

    /** The caption for a request and references, from the real model, loaded and freed here. */
    static String upsample(String request, List<BufferedImage> refs) throws IOException {
        long t0 = System.nanoTime();
        String caption = PromptUpsampler.upsample(pup, request, refs, PromptUpsampler.LLAMA);
        System.out.printf(Locale.ROOT, "upsampled in %.1f s, %d words:%n%s%n", (System.nanoTime() - t0) / 1e9,
                caption.split("\\s+").length, caption);
        return caption;
    }

    /** What a caption to draw with is: English prose, no reasoning, short enough for the image model. */
    static void assertCaption(String caption) {
        assertFalse(caption.isBlank());
        assertTrue(caption.length() <= Requests.MAX_IMAGE_PROMPT, caption.length() + " characters");
        long ascii = caption.chars().filter(c -> c < 128).count();
        assertTrue(ascii >= 0.98 * caption.length(), "not mostly ASCII: " + caption);
        assertTrue(Pattern.compile("(?i)\\b(the|a|an|with|and|of)\\b").matcher(caption).results().count() >= 5,
                "not English prose: " + caption);
        for (String leak : List.of("<think", "</think>", "Thinking Process", "<|im_"))
            assertFalse(caption.contains(leak), "leaked " + leak + ": " + caption);
        assertFalse(Pattern.compile("(?i)^(okay|ok,|let me|let's|we need|the user|i need|i will|first,)").matcher(caption.strip()).find(),
                "reads as reasoning, not a caption: " + caption);
    }

    @Test
    void drawsFromARequest() throws Exception {
        String caption = upsample("A man walking with his dog, afternoon sun", List.of());
        assertCaption(caption);
        assertTrue(Pattern.compile("(?i)\\bdog").matcher(caption).find(), caption);
        assertTrue(caption.split("\\s+").length > 30, "hardly more than the request: " + caption);
    }

    /** A red ball on a grey floor against a pale blue wall: small enough to draw here. */
    static BufferedImage redBall() {
        BufferedImage img = new BufferedImage(512, 512, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setColor(new Color(170, 200, 230));
            g.fillRect(0, 0, 512, 340);
            g.setColor(new Color(120, 120, 120));
            g.fillRect(0, 340, 512, 172);
            g.setColor(new Color(60, 60, 60, 120));
            g.fillOval(170, 380, 180, 40);
            g.setColor(new Color(210, 30, 30));
            g.fillOval(176, 216, 160, 160);
        } finally {
            g.dispose();
        }
        return img;
    }

    @Test
    void editsAReference() throws Exception {
        String caption = upsample("make the ball green", List.of(redBall()));
        assertCaption(caption);
        assertTrue(Pattern.compile("(?i)\\bgreen\\b").matcher(caption).find(), "the edit isn't in it: " + caption);
        assertTrue(Pattern.compile("(?i)\\b(keep|keeping|preserv\\w*|retain\\w*|unchanged|same|identical|maintain\\w*)\\b")
                .matcher(caption).find(), "says nothing of what stays: " + caption);
    }

    /**
     * The command line: the caption is printed, the image drawn with it, and the upsampler freed before the image model
     * loads. Where the process's GPU memory can be read (Linux DRM fdinfo), it is measured as the image model starts to
     * load: back near where it began, not the upsampler's on top.
     */
    @Test
    @Models("flux3-klein")
    void imageUpsampleDrawsWithTheCaption(@TempDir Path dir) throws Exception {
        assumeTrue(FornaxHub.standard().status(KLEIN).available(), "flux3-klein not downloaded: fornax pull flux3-klein");
        Path png = dir.resolve("upsampled.png");
        long before = GpuMemory.bytes();
        GpuMemory peak = new GpuMemory();
        AtomicLong atLoad = new AtomicLong(-1), peakByThen = new AtomicLong(-1);
        ByteArrayOutputStream out = new ByteArrayOutputStream(), errBytes = new ByteArrayOutputStream();
        // the moment the CLI says it loads the image model, the memory the process holds
        OutputStream watched = new OutputStream() {
            @Override public void write(int b) { errBytes.write(b); check(); }
            @Override public void write(byte[] b, int off, int len) { errBytes.write(b, off, len); check(); }
            void check() {
                if (peakByThen.get() < 0 && errBytes.toString(StandardCharsets.UTF_8).contains("[fornax] loading flux3-klein")) {
                    atLoad.set(GpuMemory.bytes());
                    peakByThen.set(Math.max(peak.max(), 0));   // the upsampler's own peak, before the image model adds to it
                }
            }
        };
        int code;
        long t0 = System.nanoTime();
        try (peak) {
            // the hub the skip checks read: in this JVM the command's own cache would be the tests' stand-in account's
            // (org.fornax4j.hub.TestAccountHome), which has no models (#1281)
            code = Main.run(new String[] {"image", "flux3-klein", "a lighthouse on a cliff at dusk", "--upsample",
                    "--width", "512", "--height", "512", "--steps", "4", "--seed", "1", "--out", png.toString()},
                    FornaxHub::standard, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(watched, true, StandardCharsets.UTF_8));
        }
        String err = errBytes.toString(StandardCharsets.UTF_8);
        System.out.print(err);
        System.out.printf(Locale.ROOT, "end to end in %.1f s%n", (System.nanoTime() - t0) / 1e9);
        assertEquals(0, code, err);

        BufferedImage img = ImageIO.read(png.toFile());
        assertNotNull(img, "no PNG at " + png);
        assertEquals(512, img.getWidth());
        assertEquals(512, img.getHeight());
        assertTrue(out.toString(StandardCharsets.UTF_8).contains(png.toString()), out.toString(StandardCharsets.UTF_8));

        int upsampled = err.indexOf("[fornax] upsampled in "), loading = err.indexOf("[fornax] loading flux3-klein");
        assertTrue(upsampled >= 0 && loading > upsampled, "the caption isn't printed before the image model loads:\n" + err);
        String caption = err.substring(err.indexOf('\n', upsampled) + 1, loading).strip();
        assertCaption(caption);
        assertTrue(caption.toLowerCase(Locale.ROOT).contains("lighthouse"), caption);

        // readable if anything was seen held; once the upsampler is freed no DRM file may be open, which reads as none held
        if (peak.max() > 0) {
            before = Math.max(before, 0);
            long atLoadBytes = Math.max(atLoad.get(), 0);
            System.out.printf(Locale.ROOT, "GPU memory: %.2f GB before, %.2f GB upsampler peak, %.2f GB as the image model loads%n",
                    before / 1e9, peakByThen.get() / 1e9, atLoadBytes / 1e9);
            long q8 = Files.size(pup.get(ModelCatalog.UPSAMPLER_MODEL));
            assertTrue(peakByThen.get() - before > q8 / 2, "the upsampler never showed in GPU memory: is it on the GPU?");
            assertTrue(atLoadBytes - before < q8 / 4, "the upsampler is still in memory as the image model loads");
        } else {
            System.out.println("GPU memory not readable here (no DRM fdinfo): the freed-before-load check is skipped");
        }
    }

    /**
     * The GPU memory this process holds, from its DRM render nodes' fdinfo ({@code drm-memory-vram} and
     * {@code drm-memory-gtt}, KiB), and while open, the most it held, sampled every 50 ms.
     */
    static final class GpuMemory implements AutoCloseable {
        private final AtomicLong max = new AtomicLong(bytes());
        private volatile boolean running = true;
        private final Thread sampler = Thread.ofPlatform().daemon().start(() -> {
            while (running) {
                max.accumulateAndGet(bytes(), Math::max);
                try { Thread.sleep(50); } catch (InterruptedException e) { return; }
            }
        });

        long max() { return max.get(); }

        @Override public void close() {
            running = false;
            try { sampler.join(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }

        /** Bytes held now, or -1 where it can't be read (not Linux, or a driver without the keys). */
        static long bytes() {
            Path fds = Path.of("/proc/self/fd");
            if (!Files.isDirectory(fds)) return -1;
            long kib = 0;
            boolean any = false;
            try (Stream<Path> s = Files.list(fds)) {
                for (Path fd : s.toList()) {
                    try {
                        if (!Files.readSymbolicLink(fd).toString().startsWith("/dev/dri/")) continue;
                        for (String line : Files.readAllLines(Path.of("/proc/self/fdinfo", fd.getFileName().toString())))
                            if (line.startsWith("drm-memory-vram:") || line.startsWith("drm-memory-gtt:")) {
                                kib += Long.parseLong(line.replaceAll("\\D+", ""));
                                any = true;
                            }
                    } catch (IOException | RuntimeException e) { /* closed meanwhile */ }
                }
            } catch (IOException e) {
                return -1;
            }
            return any ? kib * 1024 : -1;
        }
    }
}
