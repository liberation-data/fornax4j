package org.fornax4j.bench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.fornax4j.Audio;

import javax.imageio.ImageIO;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

import static org.fornax4j.bench.Benchmarks.JSON;

/**
 * {@link CrossBackend}'s runs as the Benchmarks page's data ({@code website/src/data/backends.json}): every backend's
 * results.json under {@code backends}, keyed by backend, with its outputs' agreement with the reference run's measured
 * as it is merged in, and the tables the page shows made from them, one per workload with a column per backend. The
 * figures are formatted here, as {@code benchmarks.json}'s are, so the page and results.md say the same thing.
 */
final class BackendTables {
    private BackendTables() {}

    /** The page's columns, in order. A backend with no run yet still gets its column, saying why. */
    static final List<String> COLUMNS = List.of("vulkan", "hip", "metal", "cuda");
    static final Map<String, String> NAMES = Map.of("vulkan", "Vulkan", "hip", "HIP (ROCm)", "metal", "Metal", "cuda", "CUDA");
    static final Map<String, String> NOT_YET = Map.of("cuda", "not run yet: needs an NVIDIA machine and CUDA natives (#115)");

    /** Each workload's title and what it runs, for the table's heading and the note under it. */
    record Workload(String id, String title, String note) {}

    static final List<Workload> WORKLOADS = List.of(
            new Workload("chat", "Chat: Qwen3 4B Instruct 2507, Q4_K_M",
                    "A ~512-token prompt, then 128 tokens, greedy, all layers on the GPU, a 4096-token context. Cold is the"
                            + " load and the first reply; warm is a reply, the mean of three. Prefill is the prompt over the"
                            + " time to the first token, which is sampled from the prompt's own pass."),
            new Workload("image", "Image: FLUX.2 [klein] base 4B",
                    "768×768, 12 steps, CFG 4, seed 7, the image benchmark's prompt. Cold is the load and the first image; warm is"
                            + " the same request again."),
            new Workload("song", "Song: ACE-Step 1.5 turbo with the 4B LM, Q8_0",
                    "A 30 s song from the ComfyUI comparison's request (caption, lyrics, 96 bpm), seed 11, 8 steps. Cold is the load and"
                            + " the first song; warm is the same request again."),
            new Workload("video", "Video: LTX-2.5 22B distilled, int8, two-stage",
                    "VideoClip's two-stage recipe without a first frame: a 384×256 draft, the ×2 latent upscaler, a refine"
                            + " at 768×512, 49 frames at 24 fps, seed 7, tiled decode. Cold is the load and the first clip;"
                            + " warm is the same request again."));

    // ---- merging runs into the page's data ----

    /**
     * Merges run folders into the data file: the first is the reference (its backend becomes the data's reference),
     * and every run's outputs are measured against its outputs. Backends merged before and not named now keep their
     * figures, agreement included, so a new backend needs only its own run and the reference's folder. Fails when
     * the first folder isn't the reference those kept figures were measured against (a CUDA run named alone, say),
     * rather than mix two references in one table.
     */
    static void merge(Path data, List<Path> runs) throws IOException {
        ObjectNode d = Files.exists(data) ? (ObjectNode) JSON.readTree(data.toFile()) : JSON.createObjectNode();
        Path ref = runs.get(0);
        JsonNode refResults = JSON.readTree(ref.resolve("results.json").toFile());
        String reference = refResults.path("backend").asText();
        String before = d.path("reference").asText(reference);
        if (!before.equals(reference)) {
            List<String> named = new ArrayList<>();
            for (Path run : runs) named.add(JSON.readTree(run.resolve("results.json").toFile()).path("backend").asText());
            for (var kept : d.path("backends").properties())
                if (!named.contains(kept.getKey()))
                    throw new IllegalArgumentException(kept.getKey() + " was measured against " + before + ", and " + ref
                            + " is " + reference + "'s run: name " + before + "'s run first, or every backend's");
        }
        d.put("date", LocalDate.now().toString());
        d.put("reference", reference);
        ObjectNode backends = d.has("backends") ? (ObjectNode) d.get("backends") : d.putObject("backends");
        for (Path run : runs) {
            ObjectNode results = (ObjectNode) JSON.readTree(run.resolve("results.json").toFile());
            ObjectNode ws = (ObjectNode) results.path("workloads");
            for (var e : ws.properties()) {
                ObjectNode w = (ObjectNode) e.getValue();
                if (!"ok".equals(w.path("status").asText())) continue;
                if (run.equals(ref)) w.putObject("agreement").put("reference", true);
                else w.set("agreement", agreement(e.getKey(), ref, refResults, run));
            }
            backends.set(results.path("backend").asText(), results);
        }
        d.set("tables", tables(backends, reference, COLUMNS));
        JSON.writeValue(data.toFile(), d);
    }

    /** One workload's outputs against the reference run's, or a note saying why there is nothing to compare. */
    static ObjectNode agreement(String workload, Path ref, JsonNode refResults, Path run) throws IOException {
        ObjectNode o = JSON.createObjectNode();
        if (!"ok".equals(refResults.path("workloads").path(workload).path("status").asText())) {
            o.put("note", "no " + NAMES.getOrDefault(refResults.path("backend").asText(), "reference") + " output to compare with");
            return o;
        }
        Path a = ref.resolve(workload), b = run.resolve(workload);
        switch (workload) {
            case "chat" -> o.setAll((ObjectNode) JSON.valueToTree(Agreement.tokens(pieces(a), pieces(b))));
            case "image" -> CrossBackend.putPsnr(o, Agreement.psnr(ImageIO.read(a.resolve("image.png").toFile()),
                    ImageIO.read(b.resolve("image.png").toFile())));
            case "song" -> {
                CrossBackend.putAudio(o, Audio.readWav(a.resolve("song.wav").toFile()), Audio.readWav(b.resolve("song.wav").toFile()));
                if (Files.exists(a.resolve("song-codes.wav")) && Files.exists(b.resolve("song-codes.wav")))
                    CrossBackend.putAudio(o.putObject("fixedCodes"), Audio.readWav(a.resolve("song-codes.wav").toFile()),
                            Audio.readWav(b.resolve("song-codes.wav").toFile()));
                if (Files.exists(a.resolve("song.json")) && Files.exists(b.resolve("song.json")))
                    o.set("lmCodes", JSON.valueToTree(Agreement.tokens(CrossBackend.lmCodes(Files.readString(a.resolve("song.json"))),
                            CrossBackend.lmCodes(Files.readString(b.resolve("song.json"))), ",")));
            }
            case "video" -> {
                CrossBackend.putFrames(o, Agreement.framePsnr(CrossBackend.frames(a.resolve("frames")),
                        CrossBackend.frames(b.resolve("frames"))));
                if (Files.exists(a.resolve("audio.wav")) && Files.exists(b.resolve("audio.wav")))
                    CrossBackend.putAudio(o.putObject("audio"), Audio.readWav(a.resolve("audio.wav").toFile()),
                            Audio.readWav(b.resolve("audio.wav").toFile()));
            }
            default -> throw new IllegalArgumentException(workload);
        }
        return o;
    }

    private static List<String> pieces(Path dir) throws IOException {
        List<String> out = new ArrayList<>();
        JSON.readTree(dir.resolve("reply.json").toFile()).path("pieces").forEach(p -> out.add(p.asText()));
        return out;
    }

    // ---- the tables ----

    /** A table row: its label and a cell per column. */
    record Line(String label, Function<JsonNode, String> cell) {}

    /** Every workload's table over these columns: rows of formatted cells, and the columns that didn't run, with why. */
    static ArrayNode tables(JsonNode backends, String reference, List<String> columns) {
        ArrayNode out = JSON.createArrayNode();
        String refName = NAMES.getOrDefault(reference, reference);
        for (Workload w : WORKLOADS) {
            ObjectNode t = out.addObject();
            t.put("id", w.id()).put("title", w.title()).put("note", w.note());
            ArrayNode cols = t.putArray("columns");
            for (String c : columns) cols.addObject().put("id", c).put("name", NAMES.getOrDefault(c, c));
            ObjectNode notRun = t.putObject("notRun");
            for (String c : columns) {
                JsonNode r = backends.path(c).path("workloads").path(w.id());
                if (r.isMissingNode()) notRun.put(c, NOT_YET.getOrDefault(c, "not run yet"));
                else if (!"ok".equals(r.path("status").asText())) notRun.put(c, r.path("reason").asText(r.path("status").asText()));
            }
            ArrayNode rows = t.putArray("rows");
            for (Line l : lines(w.id(), refName)) {
                ObjectNode row = rows.addObject().put("label", l.label());
                ObjectNode cells = row.putObject("cells");
                for (String c : columns)
                    if (!notRun.has(c)) cells.put(c, l.cell().apply(backends.path(c).path("workloads").path(w.id())));
            }
        }
        return out;
    }

    static List<Line> lines(String workload, String refName) {
        List<Line> l = new ArrayList<>();
        if (workload.equals("chat")) {
            l.add(new Line("Prefill", r -> num(r.path("metrics").path("promptTokensPerSecond"), "%.0f tok/s")));
            l.add(new Line("Decode", r -> num(r.path("metrics").path("genTokensPerSecond"), "%.1f tok/s")));
        }
        l.add(new Line("Cold, with the load", r -> num(r.path("coldSeconds"), "%.1f s")));
        l.add(new Line("Warm", r -> num(r.path("warmSeconds"), "%.1f s")));
        l.add(new Line("Peak memory", r -> r.path("peakMemoryBytes").isNumber()
                ? String.format(Locale.ROOT, "%.1f GB", r.path("peakMemoryBytes").asDouble() / 1e9) : "—"));
        l.add(new Line(switch (workload) {
            case "chat" -> "Reply against " + refName;
            case "image" -> "PSNR against " + refName;
            case "song" -> "Against " + refName + " (r: waveform, spectrum)";
            default -> "Per-frame PSNR against " + refName;
        }, r -> agreement(workload, r.path("agreement"))));
        l.add(new Line("Same backend, run again", r -> agreement(workload, r.path("repeat"))));
        return l;
    }

    /** An agreement object as a cell: "reference", "identical", or the measure's figure. */
    static String agreement(String workload, JsonNode a) {
        if (a.isMissingNode() || a.isEmpty()) return "—";
        if (a.path("reference").asBoolean()) return "reference";
        if (a.has("note")) return a.path("note").asText();
        if (workload.equals("chat")) return a.path("identical").asBoolean()
                ? "identical" + (a.has("tokens") ? " (" + a.path("tokens").asInt() + " tokens)" : "")
                : a.has("firstDivergence") ? "differs from token " + a.path("firstDivergence").asInt() : "differs";
        if (workload.equals("song")) return song(a);
        if (a.path("identical").asBoolean()) return "identical";
        return switch (workload) {
            case "image" -> num(a.path("psnr"), "%.1f dB");
            default -> "mean " + num(a.path("meanPsnr"), "%.1f dB") + ", lowest " + num(a.path("minPsnr"), "%.1f dB")
                    + (a.has("audio") ? "; sound " + correlations(a.path("audio")) : "");
        };
    }

    /**
     * A song's cell: whether the LM wrote the same codes, then how alike the songs rendered from the fixed codes are
     * (the whole songs' figures when there are none).
     */
    private static String song(JsonNode a) {
        String codes = !a.has("lmCodes") ? "" : a.at("/lmCodes/identical").asBoolean() ? "LM codes identical; "
                : "LM codes differ from " + a.at("/lmCodes/firstDivergence").asInt() + " of " + a.at("/lmCodes/tokens").asInt() + "; ";
        JsonNode audio = a.has("fixedCodes") ? a.path("fixedCodes") : a;
        return codes + (a.has("fixedCodes") ? "same codes: " : "") + correlations(audio);
    }

    /** "identical", or the waveform and spectrum correlations. */
    private static String correlations(JsonNode a) {
        return a.path("identical").asBoolean() ? "identical"
                : "r " + num(a.path("waveformCorrelation"), "%.2f") + ", " + num(a.path("spectralCorrelation"), "%.2f");
    }

    private static String num(JsonNode n, String format) {
        return n.isNumber() ? String.format(Locale.ROOT, format, n.asDouble()) : "—";
    }

    // ---- markdown ----

    /** The data file's tables as Markdown: what merge prints, for a pull request or a look before the site builds. */
    static String markdown(ObjectNode data) {
        return markdown(data.path("tables"));
    }

    /** One run's figures as Markdown, its own column only: a run folder's results.md. */
    static String markdownOfRun(ObjectNode results) {
        String b = results.path("backend").asText();
        ObjectNode one = JSON.createObjectNode();
        one.set(b, results);
        return markdown(tables(one, b, List.of(b)));
    }

    static String markdown(JsonNode tables) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode t : tables) {
            sb.append("### ").append(t.path("title").asText()).append("\n\n|");
            List<String> cols = new ArrayList<>();
            t.path("columns").forEach(c -> cols.add(c.path("id").asText()));
            for (JsonNode c : t.path("columns")) sb.append(" | ").append(c.path("name").asText());
            sb.append(" |\n|---").append("|---".repeat(cols.size())).append("|\n");
            Map<String, Boolean> reasonShown = new LinkedHashMap<>();
            for (JsonNode row : t.path("rows")) {
                sb.append("| ").append(row.path("label").asText());
                for (String c : cols) {
                    String cell;
                    if (t.path("notRun").has(c)) cell = reasonShown.put(c, true) == null ? t.path("notRun").path(c).asText() : "";
                    else cell = row.path("cells").path(c).asText("—");
                    sb.append(" | ").append(cell.replace("|", "\\|"));
                }
                sb.append(" |\n");
            }
            sb.append('\n');
        }
        return sb.toString();
    }
}
