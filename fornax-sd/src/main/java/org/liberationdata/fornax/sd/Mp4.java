package org.liberationdata.fornax.sd;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * A video's frames and soundtrack made into an .mp4 with ffmpeg, as VideoClip writes them (H.264, and AAC when there is
 * sound, in yuv420p with its index first, so a browser plays it), and a keyframe through one H.264 frame, as VideoClip
 * (and ComfyUI's LTXVPreprocess) prepares it. fornax-api's {@code VideoMaker} ({@link VideoProvider}) and Fornax
 * Studio's backend make their clips' files here, so the two write the same. ffmpeg is run as a process, so it must be
 * installed: {@link #find} looks for it.
 *
 * <p>Internal to Fornax's own modules (this one's provider, Studio's backend); it may change in any release.
 */
public final class Mp4 {
    private Mp4() {}

    /**
     * The ffmpeg to run: {@code configured} if it is set, else the first on the PATH or where Homebrew puts it (an app
     * started from the Dock on a Mac has no shell's PATH); null when there is none.
     */
    public static String find(String configured) {
        if (configured != null && !configured.isBlank()) return configured;
        List<Path> dirs = new ArrayList<>();
        for (String d : System.getenv().getOrDefault("PATH", "").split(java.io.File.pathSeparator)) if (!d.isBlank()) dirs.add(Path.of(d));
        dirs.addAll(List.of(Path.of("/opt/homebrew/bin"), Path.of("/usr/local/bin"), Path.of("/usr/bin")));
        return dirs.stream().map(d -> d.resolve("ffmpeg")).filter(Files::isExecutable).findFirst().map(Path::toString).orElse(null);
    }

    /** Whether there is an ffmpeg to make an .mp4 with ({@link #find}): fornax-api's video needs one. */
    public static boolean available() { return find(null) != null; }

    /**
     * Writes out.mp4 (H.264, with AAC audio when the video has a soundtrack). The frames are written to a folder beside it
     * first, removed once the .mp4 is made and kept when it can't be, which the failure says.
     */
    public static void write(DiffusionModel.Video video, Path out, String ffmpeg) throws IOException {
        write(video, out, ffmpeg, true);
    }

    /**
     * {@link #write(DiffusionModel.Video, Path, String)}, with the soundtrack only if {@code audio}: without, a video
     * that has one is written without it.
     */
    public static void write(DiffusionModel.Video video, Path out, String ffmpeg, boolean audio) throws IOException {
        String base = out.toString().replaceAll("\\.mp4$", "");
        Path frames = Files.createDirectories(Path.of(base + "-frames"));
        Path wav = audio && video.audio() != null ? Path.of(base + ".wav") : null;
        writeParts(video, frames, wav);
        if (ffmpeg == null) {
            throw new IllegalStateException("making the .mp4 needs ffmpeg (on the PATH, or FORNAX_STUDIO_FFMPEG); the frames are in "
                    + frames + (wav != null ? " and the audio in " + wav : ""));
        }
        String failed = run(command(video, frames, wav, out, ffmpeg));
        if (failed != null) throw new IllegalStateException("ffmpeg failed (" + failed + "); the frames are in " + frames);
        delete(frames);
        if (wav != null) Files.deleteIfExists(wav);
    }

    /**
     * The .mp4 of the video, as {@link #write(DiffusionModel.Video, Path, String, boolean)} writes it, as bytes: its frames
     * and sound written to a folder of their own first, which is deleted after, whether it was made or not.
     *
     * @throws IllegalStateException when ffmpeg fails, in its words
     */
    public static byte[] encode(DiffusionModel.Video video, String ffmpeg, boolean audio) throws IOException {
        Objects.requireNonNull(ffmpeg, "ffmpeg");
        Path tmp = Files.createTempDirectory("fornax-video");
        try {
            Path frames = Files.createDirectories(tmp.resolve("frames")), out = tmp.resolve("video.mp4");
            Path wav = audio && video.audio() != null ? tmp.resolve("audio.wav") : null;
            writeParts(video, frames, wav);
            String failed = run(command(video, frames, wav, out, ffmpeg));
            if (failed != null) throw new IllegalStateException("ffmpeg failed to make the mp4 (" + failed + ")");
            return Files.readAllBytes(out);
        } finally {
            delete(tmp);
        }
    }

    /** The frames, as numbered PNGs in {@code frames}, and the soundtrack to {@code wav} unless it is null. */
    private static void writeParts(DiffusionModel.Video video, Path frames, Path wav) throws IOException {
        for (int i = 0; i < video.frames().size(); i++) {
            ImageIO.write(video.frames().get(i), "png", frames.resolve(String.format("%05d.png", i)).toFile());
        }
        if (wav != null) video.audio().writeWav(wav.toFile());
    }

    /** ffmpeg's command to make {@code out} of the frames and, unless it is null, the soundtrack. */
    private static List<String> command(DiffusionModel.Video video, Path frames, Path wav, Path out, String ffmpeg) {
        List<String> cmd = new ArrayList<>(List.of(ffmpeg, "-y", "-loglevel", "error",
                "-framerate", String.valueOf(video.fps()), "-i", frames.resolve("%05d.png").toString()));
        if (wav != null) cmd.addAll(List.of("-i", wav.toString(), "-c:a", "aac", "-shortest"));
        // yuv420p wants even sizes; a browser plays nothing else.
        cmd.addAll(List.of("-vf", "crop=trunc(iw/2)*2:trunc(ih/2)*2", "-c:v", "libx264", "-pix_fmt", "yuv420p",
                "-movflags", "+faststart", out.toString()));
        return cmd;
    }

    /** The keyframe through one H.264 frame at the given CRF, or as it is without ffmpeg. */
    static BufferedImage preprocess(BufferedImage image, int crf, String ffmpeg) throws IOException {
        if (crf <= 0 || ffmpeg == null) return image;
        Path tmp = Files.createTempDirectory("fornax-ltx-preprocess");
        try {
            Path png = tmp.resolve("in.png"), mp4 = tmp.resolve("frame.mp4"), back = tmp.resolve("frame.png");
            ImageIO.write(image, "png", png.toFile());
            String failed = run(List.of(ffmpeg, "-y", "-loglevel", "error", "-i", png.toString(), "-vf", "crop=trunc(iw/2)*2:trunc(ih/2)*2",
                    "-c:v", "libx264", "-preset", "veryfast", "-crf", String.valueOf(crf), "-pix_fmt", "yuv420p", mp4.toString()));
            if (failed == null) failed = run(List.of(ffmpeg, "-y", "-loglevel", "error", "-i", mp4.toString(), "-frames:v", "1", back.toString()));
            return failed == null ? ImageIO.read(back.toFile()) : image;
        } finally {
            delete(tmp);
        }
    }

    /**
     * What a Fornax process's environment may hold that a process it starts isn't given: the key to a Fornax4j Server
     * and Fornax Studio's secret. ffmpeg needs neither, and a process that has no secret can't leak it (in a crash
     * report, or to a filter that reads its environment).
     */
    public static final List<String> NOT_FOR_CHILDREN = List.of("FORNAX_API_KEY", "FORNAX_STUDIO_SECRET");

    /** The command, to start with this process's environment but {@link #NOT_FOR_CHILDREN}. */
    public static ProcessBuilder process(List<String> cmd) {
        var b = new ProcessBuilder(cmd);
        b.environment().keySet().removeAll(NOT_FOR_CHILDREN);
        return b;
    }

    /** null when the command succeeded; else what it said. */
    private static String run(List<String> cmd) throws IOException {
        var p = process(cmd).redirectErrorStream(true).start();
        String said = new String(p.getInputStream().readAllBytes()).trim();
        try {
            int rc = p.waitFor();
            return rc == 0 ? null : said.isEmpty() ? "exit " + rc : said;
        } catch (InterruptedException e) {
            p.destroy();
            Thread.currentThread().interrupt();
            return "interrupted";
        }
    }

    private static void delete(Path dir) {
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException e) { throw new UncheckedIOException(e); }
            });
        } catch (IOException | UncheckedIOException ignored) {
            // Left behind: the outputs folder is the user's to tidy.
        }
    }
}
