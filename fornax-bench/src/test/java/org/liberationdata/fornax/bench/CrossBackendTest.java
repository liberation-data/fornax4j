package org.liberationdata.fornax.bench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.Audio;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;
import static org.liberationdata.fornax.bench.Benchmarks.JSON;

/** The cross-backend harness without a GPU: its agreement measures, the merge into the page's data, and the tables. */
class CrossBackendTest {
    @TempDir Path dir;

    // ---- agreement ----

    @Test
    void correlationIsOneForAScaledCopyAndNearZeroForNoise() {
        float[] a = noise(48_000, 1), b = new float[a.length];
        for (int i = 0; i < a.length; i++) b[i] = 0.5f * a[i];
        assertEquals(1.0, Agreement.correlation(a, b), 1e-6);
        assertEquals(0.0, Agreement.correlation(a, noise(48_000, 2)), 0.05);
        assertTrue(Double.isNaN(Agreement.correlation(a, new float[a.length])), "silence has no correlation");
    }

    @Test
    void spectralCorrelationIgnoresAShiftThatTheWaveformDoesNot() {
        // a chord, and the same chord 1 ms (48 samples) later: the waveforms disagree, the spectra don't
        float[] a = chord(48_000 * 2, 0), b = chord(48_000 * 2, 48);
        assertTrue(Agreement.correlation(a, b) < 0.5, "waveform r " + Agreement.correlation(a, b));
        assertTrue(Agreement.spectralCorrelation(a, b) > 0.95, "spectrum r " + Agreement.spectralCorrelation(a, b));
        assertTrue(Agreement.spectralCorrelation(a, noise(a.length, 3)) < 0.3);
    }

    @Test
    void fftMatchesTheDefinition() {
        double[] re = new double[16], im = new double[16];
        Random r = new Random(5);
        for (int i = 0; i < 16; i++) re[i] = r.nextGaussian();
        double[] x = re.clone();
        Agreement.fft(re, im);
        for (int k = 0; k < 16; k++) {
            double sr = 0, si = 0;
            for (int n = 0; n < 16; n++) {
                sr += x[n] * Math.cos(-2 * Math.PI * k * n / 16);
                si += x[n] * Math.sin(-2 * Math.PI * k * n / 16);
            }
            assertEquals(sr, re[k], 1e-9);
            assertEquals(si, im[k], 1e-9);
        }
    }

    @Test
    void tokensAreIdenticalOrNameTheFirstDivergence() {
        assertEquals(Map.of("identical", true, "tokens", 3), Agreement.tokens(List.of("a", "b", "c"), List.of("a", "b", "c")));
        Map<String, Object> m = Agreement.tokens(List.of("The", " kiln", " cooled"), List.of("The", " kiln", " cracked", "."));
        assertEquals(false, m.get("identical"));
        assertEquals(2, m.get("firstDivergence"));
        assertEquals(" cooled", m.get("reference"));
        assertEquals(" cracked.", m.get("this"));
        // a reply that stops early differs where it stops
        assertEquals(1, Agreement.tokens(List.of("a", "b"), List.of("a")).get("firstDivergence"));
    }

    @Test
    void framesCountIdenticalOnesAndAverageTheRest() {
        ObjectNode o = JSON.createObjectNode();
        CrossBackend.putFrames(o, new double[] {Double.POSITIVE_INFINITY, 30, 40});
        assertFalse(o.path("identical").asBoolean());
        assertEquals(1, o.path("identicalFrames").asInt());
        assertEquals(35, o.path("meanPsnr").asDouble(), 1e-9);
        assertEquals(30, o.path("minPsnr").asDouble(), 1e-9);
        assertTrue(o.path("perFramePsnr").get(0).isNull());
        ObjectNode same = JSON.createObjectNode();
        CrossBackend.putFrames(same, new double[] {Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY});
        assertTrue(same.path("identical").asBoolean());
        assertFalse(same.has("meanPsnr"));
    }

    // ---- the child's command and its failures ----

    @Test
    void peakFootprintIsReadFromTimeDashL() {
        String out = """
                [fornax] done
                       2.31 real         1.02 user         0.40 sys
                          17180917760  maximum resident set size
                          21474836480  peak memory footprint
                """;
        assertEquals(21_474_836_480L, CrossBackend.peakFootprint(out));
        // a model mapped from its file counts in the resident set and not in the footprint: the larger is the peak
        assertEquals(3_336_847_360L, CrossBackend.peakFootprint("3336847360  maximum resident set size\n820120984  peak memory footprint"));
        assertNull(CrossBackend.peakFootprint("no time output"));
    }

    @Test
    void prefillIsThePromptOverTheTimeToTheFirstToken() {
        // the first token comes from the prompt's own pass, so no decode step is taken off: 553 tokens in 0.311 s
        assertEquals(1778.1, CrossBackend.prefillTokensPerSecond(553, 0.311), 0.1);
    }

    @Test
    void theMemoryMethodSaysWhatWasMeasuredOrThatNothingWas() {
        assertTrue(CrossBackend.memoryMethod(true, false).contains("the whole process"));
        assertTrue(CrossBackend.memoryMethod(false, true).contains("GPU memory only"));
        assertTrue(CrossBackend.memoryMethod(false, false).startsWith("not measured"));
    }

    @Test
    void aNotRunNoteKeepsTheRunsDescription() throws Exception {
        Path metal = Files.createDirectories(dir.resolve("metal"));
        JSON.writeValue(metal.resolve("results.json").toFile(), JSON.createObjectNode().put("backend", "metal")
                .put("memoryMethod", "time -l").put("command", "run it"));
        CrossBackend.notRun(metal, "video", "too big");
        JsonNode r = JSON.readTree(metal.resolve("results.json").toFile());
        assertEquals("metal", r.path("backend").asText());
        assertEquals("time -l", r.path("memoryMethod").asText());
        assertEquals("too big", r.at("/workloads/video/reason").asText());
        // a note on a folder with no run yet names the backend after the folder
        CrossBackend.notRun(dir.resolve("cuda"), "video", "no tower");
        assertEquals("cuda", JSON.readTree(dir.resolve("cuda/results.json").toFile()).path("backend").asText());
    }

    @Test
    void aFailureSaysItsExitAndLastLines() {
        String r = CrossBackend.failure(134, List.of("loading", "ggml_vulkan: Device lost", "", "   123  page reclaims"));
        assertEquals("failed (exit 134): loading / ggml_vulkan: Device lost", r);
    }

    @Test
    void unknownWorkloadFailsBeforeAnythingRuns() {
        assertEquals(CrossBackend.WORKLOADS, CrossBackend.workloads(List.of()));
        assertThrows(IllegalArgumentException.class, () -> CrossBackend.workloads(List.of("chat", "imgae")));
    }

    @Test
    void theClipAloneGetsShortVulkanSubmissions() {
        String before = System.getProperty("fornax.backend");
        System.setProperty("fornax.backend", "vulkan");
        try {
            assertTrue(CrossBackend.childCommand(dir, "video").contains("-Dfornax.vulkan.maxNodesPerSubmit=8"));
            assertFalse(CrossBackend.childCommand(dir, "chat").stream().anyMatch(a -> a.contains("maxNodesPerSubmit")));
            assertEquals(List.of(CrossBackend.class.getName(), "child", dir.toString(), "chat"),
                    CrossBackend.childCommand(dir, "chat").subList(CrossBackend.childCommand(dir, "chat").size() - 4,
                            CrossBackend.childCommand(dir, "chat").size()));
        } finally {
            if (before == null) System.clearProperty("fornax.backend");
            else System.setProperty("fornax.backend", before);
        }
    }

    // ---- merging runs and the tables ----

    @Test
    void mergeMeasuresEachRunAgainstTheReferenceAndKeepsEarlierBackends() throws Exception {
        Path vulkan = run("vulkan", List.of("The", " kiln", " cooled"), image(32, 32, 0), chord(48_000, 0));
        Path hip = run("hip", List.of("The", " kiln", " cracked"), image(32, 32, 0), chord(48_000, 0));
        Path metal = dir.resolve("metal");
        CrossBackend.notRun(metal, "chat", "not on this Mac");
        Path data = dir.resolve("backends.json");

        BackendTables.merge(data, List.of(vulkan, hip, metal));
        JsonNode d = JSON.readTree(data.toFile());
        assertEquals("vulkan", d.path("reference").asText());
        assertTrue(d.at("/backends/vulkan/workloads/chat/agreement/reference").asBoolean());
        assertEquals(2, d.at("/backends/hip/workloads/chat/agreement/firstDivergence").asInt());
        assertTrue(d.at("/backends/hip/workloads/image/agreement/identical").asBoolean());
        assertEquals(1.0, d.at("/backends/hip/workloads/song/agreement/waveformCorrelation").asDouble(), 1e-9);
        assertEquals(2, d.at("/backends/hip/workloads/song/agreement/lmCodes/firstDivergence").asInt());
        assertTrue(d.at("/backends/hip/workloads/song/agreement/fixedCodes/identical").asBoolean());
        assertEquals("not on this Mac", d.at("/backends/metal/workloads/chat/reason").asText());

        // A later backend merged with the reference alone leaves the others as they were.
        Path cuda = run("cuda", List.of("The", " kiln", " cooled"), image(32, 32, 0), chord(48_000, 0));
        BackendTables.merge(data, List.of(vulkan, cuda));
        d = JSON.readTree(data.toFile());
        assertEquals(2, d.at("/backends/hip/workloads/chat/agreement/firstDivergence").asInt());
        assertTrue(d.at("/backends/cuda/workloads/chat/agreement/identical").asBoolean());
    }

    @Test
    void aMergeWhoseFirstRunIsntTheKeptFiguresReferenceFails() throws Exception {
        Path vulkan = run("vulkan", List.of("a"), image(8, 8, 0), chord(4_096, 0));
        Path hip = run("hip", List.of("a"), image(8, 8, 0), chord(4_096, 0));
        Path cuda = run("cuda", List.of("a"), image(8, 8, 0), chord(4_096, 0));
        Path data = dir.resolve("backends.json");
        BackendTables.merge(data, List.of(vulkan, hip));
        var e = assertThrows(IllegalArgumentException.class, () -> BackendTables.merge(data, List.of(cuda)));
        assertTrue(e.getMessage().startsWith("vulkan was measured against vulkan"), e.getMessage());
        assertEquals("vulkan", JSON.readTree(data.toFile()).path("reference").asText());
        // naming every backend's run moves the reference
        BackendTables.merge(data, List.of(hip, vulkan, cuda));
        assertEquals("hip", JSON.readTree(data.toFile()).path("reference").asText());
    }

    @Test
    void aClipIsMeasuredFrameByFrameAndByItsSound() throws Exception {
        Path vulkan = run("vulkan", List.of("a"), image(8, 8, 0), chord(4_096, 0));
        Path hip = run("hip", List.of("a"), image(8, 8, 0), chord(4_096, 0));
        for (Path r : List.of(vulkan, hip)) {
            Path frames = Files.createDirectories(r.resolve("video/frames"));
            ImageIO.write(image(8, 8, 1), "png", frames.resolve("00000.png").toFile());
            ImageIO.write(image(8, 8, r == vulkan ? 2 : 3), "png", frames.resolve("00001.png").toFile());
            Audio.ofMono(chord(8_192, 0), 48_000).writeWav(r.resolve("video/audio.wav").toFile());
            JSON.writeValue(r.resolve("video/result.json").toFile(), JSON.createObjectNode().put("status", "ok"));
            CrossBackend.writeResults(r, false);
        }
        Path data = dir.resolve("backends.json");
        BackendTables.merge(data, List.of(vulkan, hip));
        JsonNode a = JSON.readTree(data.toFile()).at("/backends/hip/workloads/video/agreement");
        assertEquals(1, a.path("identicalFrames").asInt());
        assertTrue(a.path("perFramePsnr").get(0).isNull());
        assertEquals(a.path("meanPsnr").asDouble(), a.path("minPsnr").asDouble(), 1e-9);
        assertTrue(a.at("/audio/identical").asBoolean());
    }

    @Test
    void aWorkloadTheReferenceDidntRunSaysSo() throws Exception {
        Path vulkan = run("vulkan", List.of("a"), image(8, 8, 0), chord(4_096, 0));
        Path hip = run("hip", List.of("a"), image(8, 8, 0), chord(4_096, 0));
        CrossBackend.notRun(vulkan, "image", "dispatch over 2 s");
        Path data = dir.resolve("backends.json");
        BackendTables.merge(data, List.of(vulkan, hip));
        JsonNode t = table(JSON.readTree(data.toFile()), "image");
        assertEquals("dispatch over 2 s", t.at("/notRun/vulkan").asText());
        assertEquals("no Vulkan output to compare with", cell(t, "PSNR against Vulkan", "hip"));
    }

    @Test
    void tablesFormatEachBackendsFiguresAndGiveMissingOnesTheirReason() throws Exception {
        Path vulkan = run("vulkan", List.of("a", "b"), image(16, 16, 0), chord(8_192, 0));
        Path hip = run("hip", List.of("a", "c"), image(16, 16, 0), chord(8_192, 0));
        Path data = dir.resolve("backends.json");
        BackendTables.merge(data, List.of(vulkan, hip));
        JsonNode d = JSON.readTree(data.toFile());
        JsonNode chat = table(d, "chat");
        assertEquals(List.of("Vulkan", "HIP (ROCm)", "Metal", "CUDA"), chat.path("columns").findValues("name").stream().map(JsonNode::asText).toList());
        assertEquals("1000 tok/s", cell(chat, "Prefill", "vulkan"));
        assertEquals("50.0 tok/s", cell(chat, "Decode", "hip"));
        assertEquals("12.3 s", cell(chat, "Cold, with the load", "vulkan"));
        assertEquals("4.2 GB", cell(chat, "Peak memory", "vulkan"));
        assertEquals("reference", cell(chat, "Reply against Vulkan", "vulkan"));
        assertEquals("differs from token 1", cell(chat, "Reply against Vulkan", "hip"));
        assertEquals("identical", cell(chat, "Same backend, run again", "hip"));
        assertEquals("not run yet: needs an NVIDIA machine and CUDA natives (#115)", chat.at("/notRun/cuda").asText());
        assertEquals("not run yet", chat.at("/notRun/metal").asText());
        assertFalse(chat.path("rows").get(0).path("cells").has("cuda"));
        assertEquals("identical", cell(table(d, "image"), "PSNR against Vulkan", "hip"));

        String md = BackendTables.markdown((ObjectNode) d);
        assertTrue(md.contains("| | Vulkan | HIP (ROCm) | Metal | CUDA |"), md);
        assertTrue(md.contains("| Prefill | 1000 tok/s | 1000 tok/s | not run yet | not run yet: needs an NVIDIA machine and CUDA natives (#115) |"), md);
        assertTrue(md.contains("| Decode | 50.0 tok/s | 50.0 tok/s |  |  |"), md);
    }

    @Test
    void agreementCellsSayWhatTheFiguresMean() {
        assertEquals("33.3 dB", BackendTables.agreement("image", JSON.createObjectNode().put("identical", false).put("psnr", 33.33)));
        assertEquals("r 0.12, 0.97", BackendTables.agreement("song", JSON.createObjectNode().put("identical", false)
                .put("waveformCorrelation", 0.123).put("spectralCorrelation", 0.97)));
        ObjectNode v = JSON.createObjectNode().put("identical", false).put("meanPsnr", 28.04).put("minPsnr", 25.0);
        v.putObject("audio").put("identical", false).put("waveformCorrelation", 0.5).put("spectralCorrelation", 0.9);
        assertEquals("mean 28.0 dB, lowest 25.0 dB; sound r 0.50, 0.90", BackendTables.agreement("video", v));
        assertEquals("identical (128 tokens)", BackendTables.agreement("chat", JSON.createObjectNode().put("identical", true).put("tokens", 128)));
        assertEquals("—", BackendTables.agreement("image", JSON.createObjectNode()));
        ObjectNode song = JSON.createObjectNode().put("identical", false).put("waveformCorrelation", 0.1).put("spectralCorrelation", 0.6);
        song.putObject("lmCodes").put("identical", false).put("tokens", 148).put("firstDivergence", 0);
        song.putObject("fixedCodes").put("identical", false).put("waveformCorrelation", 0.991).put("spectralCorrelation", 0.998);
        assertEquals("LM codes differ from 0 of 148; same codes: r 0.99, 1.00", BackendTables.agreement("song", song));
        song.putObject("fixedCodes").put("identical", true);
        song.putObject("lmCodes").put("identical", true).put("tokens", 148);
        assertEquals("LM codes identical; same codes: identical", BackendTables.agreement("song", song));
    }

    // ---- fixtures ----

    /** A run folder as CrossBackend leaves it: chat, image and song done with these outputs, video not run. */
    private Path run(String backend, List<String> pieces, BufferedImage img, float[] song) throws Exception {
        Path r = Files.createDirectories(dir.resolve(backend));
        Files.createDirectories(r.resolve("chat"));
        JSON.writeValue(r.resolve("chat/reply.json").toFile(), Map.of("pieces", pieces));
        ObjectNode chat = JSON.createObjectNode().put("status", "ok").put("coldSeconds", 12.34).put("warmSeconds", 2.5)
                .put("peakMemoryBytes", 4_200_000_000L);
        chat.putObject("metrics").put("promptTokensPerSecond", 1000.4).put("genTokensPerSecond", 50.0);
        chat.putObject("repeat").put("identical", true);
        JSON.writeValue(r.resolve("chat/result.json").toFile(), chat);
        Files.createDirectories(r.resolve("image"));
        ImageIO.write(img, "png", r.resolve("image/image.png").toFile());
        JSON.writeValue(r.resolve("image/result.json").toFile(), JSON.createObjectNode().put("status", "ok").put("coldSeconds", 30.0));
        Files.createDirectories(r.resolve("song"));
        Audio.ofMono(song, 48_000).writeWav(r.resolve("song/song.wav").toFile());
        Audio.ofMono(chord(8_192, 0), 48_000).writeWav(r.resolve("song/song-codes.wav").toFile());
        Files.writeString(r.resolve("song/song.json"), "{\"audio_codes\": \"" + String.join(",", pieces) + "\"}");
        JSON.writeValue(r.resolve("song/result.json").toFile(), JSON.createObjectNode().put("status", "ok").put("coldSeconds", 60.0));
        CrossBackend.notRun(r, "video", "too big for this test");
        ObjectNode results = (ObjectNode) JSON.readTree(r.resolve("results.json").toFile());
        results.put("backend", backend);
        JSON.writeValue(r.resolve("results.json").toFile(), results);
        return r;
    }

    private static JsonNode table(JsonNode data, String id) {
        for (JsonNode t : data.path("tables")) if (t.path("id").asText().equals(id)) return t;
        throw new AssertionError("no table " + id);
    }

    private static String cell(JsonNode table, String label, String backend) {
        for (JsonNode row : table.path("rows")) if (row.path("label").asText().equals(label)) return row.path("cells").path(backend).asText();
        throw new AssertionError("no row " + label);
    }

    private static BufferedImage image(int w, int h, long seed) {
        BufferedImage b = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Random r = new Random(seed);
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) b.setRGB(x, y, r.nextInt(0x1000000) & 0xfefefe);
        return b;
    }

    private static float[] noise(int n, long seed) {
        Random r = new Random(seed);
        float[] x = new float[n];
        for (int i = 0; i < n; i++) x[i] = (float) (0.1 * r.nextGaussian());
        return x;
    }

    /** A C major chord at 48 kHz, starting {@code delay} samples late. */
    private static float[] chord(int n, int delay) {
        float[] x = new float[n];
        for (int i = delay; i < n; i++) {
            double t = (i - delay) / 48_000.0;
            x[i] = (float) (0.2 * (Math.sin(2 * Math.PI * 261.63 * t) + Math.sin(2 * Math.PI * 329.63 * t) + Math.sin(2 * Math.PI * 392.0 * t)));
        }
        return x;
    }
}
