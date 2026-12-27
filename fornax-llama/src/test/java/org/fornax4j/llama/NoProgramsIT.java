package org.fornax4j.llama;

import org.fornax4j.Models;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.imageio.ImageIO;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A media file in a request runs no program, whatever is in it. In a child JVM whose PATH starts with an ffprobe and an
 * ffmpeg that only leave a mark, so it doesn't matter whether the machine has them.
 */
@DisabledOnOs(OS.WINDOWS)   // the marks are shell scripts
@Models("qwen3-vl-4b")
class NoProgramsIT {
    @TempDir Path dir;

    @BeforeAll
    static void downloaded() { assumeTrue(LlamaModel.Weights.QWEN3_VL_4B.downloaded(), LlamaModel.Weights.QWEN3_VL_4B.downloadCommand()); }

    @Test
    void anImageThatCantBeDecodedIsHandedToNoProgram() throws Exception {
        var said = Files.readAllLines(run("image"));
        assertEquals(List.of("manifest refused", "playlist refused", "webp refused", "png answered", "cut png refused"), sorted(said));
        assertFalse(Files.exists(dir.resolve("ran")), () -> "ran: " + read(dir.resolve("ran")));
    }

    @Test
    @Models("qwen3-asr-0.6b")
    void anAudioFileThatCantBeDecodedIsHandedToNoProgram() throws Exception {
        assumeTrue(LlamaModel.Weights.QWEN3_ASR_0_6B.downloaded(), LlamaModel.Weights.QWEN3_ASR_0_6B.downloadCommand());
        assertEquals(List.of("manifest refused", "playlist refused"), sorted(Files.readAllLines(run("audio"))));
        assertFalse(Files.exists(dir.resolve("ran")), () -> "ran: " + read(dir.resolve("ran")));
    }

    /** In the order of the cases below. */
    private static List<String> sorted(List<String> said) {
        var order = List.of("manifest", "playlist", "webp", "png", "cut png");
        return said.stream().sorted(java.util.Comparator.comparingInt(s -> order.indexOf(s.substring(0, s.lastIndexOf(' '))))).toList();
    }

    private static String read(Path p) {
        try { return Files.readString(p); } catch (java.io.IOException e) { return e.toString(); }
    }

    private Path run(String kind) throws Exception {
        for (String name : List.of("ffprobe", "ffmpeg")) {
            Path p = Files.writeString(dir.resolve(name), "#!/bin/sh\necho " + name + " >> '" + dir.resolve("ran") + "'\nexit 1\n");
            assertTrue(p.toFile().setExecutable(true));
        }
        Path out = dir.resolve("out"), err = dir.resolve("err");
        var b = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-Dfornax.library.path=" + System.getProperty("fornax.library.path"),
                "-cp", System.getProperty("java.class.path"), NoProgramsIT.class.getName(), kind)
                .redirectOutput(out.toFile()).redirectError(err.toFile());
        b.environment().merge("PATH", dir.toString(), (old, d) -> d + File.pathSeparator + old);
        Process p = b.start();
        if (!p.waitFor(3, TimeUnit.MINUTES)) {
            p.destroyForcibly();
            fail("no answer in 3 minutes: " + read(err));
        }
        assertEquals(0, p.exitValue(), () -> read(err));
        return out;
    }

    /** In the child JVM: each case's name, and what became of it. */
    public static void main(String[] args) throws Exception {
        boolean audio = args[0].equals("audio");
        var png = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB), "png", png);
        try (var m = new LlamaModel(audio ? LlamaModel.Weights.QWEN3_ASR_0_6B : LlamaModel.Weights.QWEN3_VL_4B)) {
            Cases c = (name, bytes) -> {
                String data = Base64.getEncoder().encodeToString(bytes);
                String part = audio ? "{\"type\": \"input_audio\", \"input_audio\": {\"data\": \"" + data + "\", \"format\": \"wav\"}}"
                        : "{\"type\": \"image_url\", \"image_url\": {\"url\": \"data:image/png;base64," + data + "\"}}";
                String said;
                try {
                    m.chatJson("{\"max_tokens\": 2, \"messages\": [{\"role\": \"user\", \"content\": [" + part
                            + ", {\"type\": \"text\", \"text\": \"hi\"}]}]}", (Consumer<String>) null);
                    said = "answered";
                } catch (IllegalStateException e) {
                    // the message says what to do about it
                    said = e.getMessage().contains(audio ? "WAV, MP3 or FLAC" : "PNG, JPEG, GIF or BMP") ? "refused" : e.getMessage();
                }
                System.out.println(name + " " + said);
            };
            c.run("manifest", ("<?xml version=\"1.0\"?><MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\" profiles=\"urn:mpeg:dash:profile:isoff-on-demand:2011\" "
                    + "type=\"static\"><Period/></MPD>").getBytes(StandardCharsets.UTF_8));
            c.run("playlist", "#EXTM3U\n#EXTINF:1,\na.ts\n#EXT-X-ENDLIST\n".getBytes(StandardCharsets.UTF_8));
            if (audio) return;
            c.run("webp", "RIFF\u0004\0\0\0WEBPVP8 ".getBytes(StandardCharsets.ISO_8859_1));
            c.run("png", png.toByteArray());
            c.run("cut png", Arrays.copyOf(png.toByteArray(), 40));
        }
    }

    private interface Cases { void run(String name, byte[] bytes); }
}
