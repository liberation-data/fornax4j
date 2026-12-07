package org.liberationdata.fornax.bench;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.liberationdata.fornax.Audio;
import org.liberationdata.fornax.HfCache;
import org.liberationdata.fornax.MemoryReader;
import org.liberationdata.fornax.acestep.AceStepModel;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.PullListener;
import org.liberationdata.fornax.llama.LlamaModel;
import org.liberationdata.fornax.sd.DiffusionModel;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.liberationdata.fornax.bench.Benchmarks.JSON;

/**
 * The backends against each other: the same four workloads, with the same model files, quantizations, seeds and
 * prompts, on Vulkan, HIP, Metal and (later) CUDA, for speed, peak memory and how close each one's output is to the
 * reference backend's (Vulkan on the Strix Halo box). #112 was a backend that was fast and wrong, so agreement is
 * measured beside speed.
 *
 * <pre>
 * ./gradlew :fornax-bench:xbench -Pfornax.backend=vulkan --args='run out/xbench/vulkan chat image song video'
 * ./gradlew :fornax-bench:xbench --args='not-run out/xbench/metal video "LTX-2.5 needs about 40 GB; this Mac has 32"'
 * ./gradlew :fornax-bench:xbench --args='merge website/src/data/backends.json out/xbench/vulkan out/xbench/hip'
 * </pre>
 *
 * {@code run} runs each workload in its own JVM, so a cold time is a cold process, a GPU reset loses one workload and
 * not the night, and peak memory is one workload's: on Linux from amdgpu's sysfs counters (VRAM and GTT above what was in
 * use before, GPU memory only), on macOS from {@code /usr/bin/time -l} (see {@link #peakFootprint}), the whole
 * process's, since the Mac's GPU memory is its RAM. Each workload's outputs stay in its folder (the reply's tokens, the
 * image, the song, the clip's frames and sound) for comparing later. {@code merge} puts runs into the Benchmarks page's
 * data, measuring each run's outputs against the first run named (the reference); a run merged once keeps its
 * figures there, so adding CUDA later is one run and one merge of it with the reference's folder.
 *
 * <p>Workloads: {@code chat} (qwen3-4b Q4_K_M, greedy: prefill of a ~512-token prompt and decode of 128 tokens),
 * {@code image} (FLUX.2 [klein], 768x768, 12 steps, seed 7), {@code song} (ACE-Step 1.5 turbo with the 4B LM, Q8_0, a
 * 30 s song, seed 11) and {@code video} (LTX-2.5 distilled, the two-stage recipe: a 384x256 draft refined at 768x512,
 * 49 frames, seed 7).
 */
public class CrossBackend {
    static final List<String> WORKLOADS = List.of("chat", "image", "song", "video");

    public static void main(String[] args) throws Exception {
        if (args.length < 2) usage();
        Path dir = Path.of(args[1]);
        switch (args[0]) {
            case "run" -> run(dir, workloads(List.of(args).subList(2, args.length)));
            case "child" -> child(dir, args[2]);
            case "not-run" -> {
                if (args.length != 4) usage();
                notRun(dir, workloads(List.of(args[2])).get(0), args[3]);
            }
            case "merge" -> {
                if (args.length < 3) usage();
                List<Path> runs = List.of(args).subList(2, args.length).stream().map(Path::of).toList();
                BackendTables.merge(dir, runs);
                System.out.println(BackendTables.markdown((ObjectNode) JSON.readTree(dir.toFile())));
            }
            default -> usage();
        }
    }

    private static void usage() {
        throw new IllegalArgumentException("usage: CrossBackend run <dir> [workload...] | not-run <dir> <workload> <reason>"
                + " | merge <data.json> <reference-run> [run...]   (workloads: " + String.join(", ", WORKLOADS) + ")");
    }

    /** The workloads named, or all of them; fails on an unknown one before anything runs. */
    static List<String> workloads(List<String> named) {
        for (String w : named)
            if (!WORKLOADS.contains(w)) throw new IllegalArgumentException("unknown workload " + w + " (" + String.join(", ", WORKLOADS) + ")");
        return named.isEmpty() ? WORKLOADS : named;
    }

    static String backend() { return System.getProperty("fornax.backend", "vulkan"); }

    static boolean macOS() { return System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("mac"); }

    // ---- the parent: one child JVM per workload ----

    static void run(Path dir, List<String> workloads) throws Exception {
        Files.createDirectories(dir);
        for (String w : workloads) {
            Path wd = Files.createDirectories(dir.resolve(w));
            Files.deleteIfExists(wd.resolve("result.json"));
            List<String> cmd = childCommand(dir, w);
            List<String> shown = new ArrayList<>(cmd);
            shown.set(shown.indexOf("-cp") + 1, "<classpath>");
            System.out.println("[xbench] " + backend() + " " + w + ": " + String.join(" ", Benchmarks.quoted(shown)));
            Path log = wd.resolve("log.txt");
            Benchmarks.Measured<Integer> m = macOS() ? new Benchmarks.Measured<>(child(cmd, log), null)
                    : Benchmarks.GpuMemory.peakDuring(() -> child(cmd, log));
            ObjectNode result;
            if (m.value() == 0 && Files.exists(wd.resolve("result.json"))) {
                result = (ObjectNode) JSON.readTree(wd.resolve("result.json").toFile());
                Long peak = macOS() ? peakFootprint(Files.readString(log)) : m.peakBytes();
                if (peak != null) result.put("peakMemoryBytes", peak);
            } else {
                result = JSON.createObjectNode().put("status", "failed").put("reason", failure(m.value(), Files.readAllLines(log)));
            }
            JSON.writeValue(wd.resolve("result.json").toFile(), result);
            System.out.println("[xbench] " + backend() + " " + w + ": " + result.path("status").asText());
        }
        writeResults(dir, true);
    }

    /**
     * The JVM for one workload: this one's java and classpath, the Fornax settings it was given, and on Vulkan, for the
     * clip only, 8 graph nodes a submission, which keeps each GPU submission under amdgpu's 2 s timeout on LTX (the
     * Studio server's default). On macOS it runs under /usr/bin/time -l for its peak memory footprint.
     */
    static List<String> childCommand(Path dir, String workload) {
        List<String> cmd = new ArrayList<>();
        if (macOS()) cmd.addAll(List.of("/usr/bin/time", "-l"));
        cmd.add(ProcessHandle.current().info().command().orElse("java"));
        cmd.add("--enable-native-access=ALL-UNNAMED");
        cmd.addAll(List.of("-cp", System.getProperty("java.class.path")));
        Map<String, String> props = new LinkedHashMap<>();
        System.getProperties().stringPropertyNames().stream().sorted()
                .filter(p -> p.startsWith("fornax.") || p.startsWith("xbench.") || p.equals("ltx.dir"))
                .forEach(p -> props.put(p, System.getProperty(p)));
        if (workload.equals("video") && backend().equals("vulkan")) props.putIfAbsent("fornax.vulkan.maxNodesPerSubmit", "8");
        props.forEach((k, v) -> cmd.add("-D" + k + "=" + v));
        cmd.addAll(List.of(CrossBackend.class.getName(), "child", dir.toString(), workload));
        return cmd;
    }

    /** Runs a child to the end, its output both shown and kept in log; its exit status. */
    static int child(List<String> cmd, Path log) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        try (InputStream in = p.getInputStream(); OutputStream file = Files.newOutputStream(log)) {
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) {
                file.write(buf, 0, n);
                System.out.write(buf, 0, n);
                System.out.flush();
            }
        }
        return p.waitFor();
    }

    private static final Pattern FOOTPRINT = Pattern.compile("(\\d+)\\s+peak memory footprint"),
            RSS = Pattern.compile("(\\d+)\\s+maximum resident set size");

    /**
     * The child's peak memory from macOS /usr/bin/time -l, in bytes: the larger of its peak memory footprint, which
     * counts Metal's own buffers, and its peak resident set, which counts the weights llama.cpp maps from the file and
     * Metal reads in place (clean file-backed pages, which the footprint leaves out: qwen3-4b's 2.5 GB file showed as
     * a 0.8 GB footprint). Null when it printed neither.
     */
    static Long peakFootprint(String timeOutput) {
        Long footprint = last(FOOTPRINT, timeOutput), rss = last(RSS, timeOutput);
        return footprint == null ? rss : rss == null ? footprint : Long.valueOf(Math.max(footprint, rss));
    }

    private static Long last(Pattern p, String s) {
        Matcher m = p.matcher(s);
        Long last = null;
        while (m.find()) last = Long.parseLong(m.group(1));
        return last;
    }

    /** Why a child failed, for the table: its exit status and its last lines that say anything. */
    static String failure(int status, List<String> log) {
        List<String> said = log.stream().map(String::strip).filter(l -> !l.isEmpty() && !l.matches("\\d+\\s+[a-z ]+")).toList();
        String tail = String.join(" / ", said.subList(Math.max(0, said.size() - 3), said.size()));
        return "failed (exit " + status + ")" + (tail.isEmpty() ? "" : ": " + tail);
    }

    /** Records that a workload wasn't run on this backend, and why, so its cell says so rather than stay blank. */
    static void notRun(Path dir, String workload, String reason) throws Exception {
        Path wd = Files.createDirectories(dir.resolve(workload));
        JSON.writeValue(wd.resolve("result.json").toFile(), JSON.createObjectNode().put("status", "not-run").put("reason", reason));
        writeResults(dir, false);
    }

    /**
     * results.json and results.md of a run folder, from each workload's result.json there. A run describes this
     * machine; a not-run note keeps the folder's description, or names the backend after the folder when it has none
     * (a note made on another machine than the run's).
     */
    static void writeResults(Path dir, boolean thisMachine) throws Exception {
        Path file = dir.resolve("results.json");
        ObjectNode results = JSON.createObjectNode();
        if (thisMachine) {
            results.put("backend", backend());
            results.set("machine", JSON.valueToTree(machine()));
            results.put("memoryMethod", memoryMethod(macOS(), Benchmarks.GpuMemory.used(MemoryReader.thisMachine()) != null));
            results.put("command", "./gradlew :fornax-bench:xbench -Pfornax.backend=" + backend() + " --args='run " + dir + "'");
        } else if (Files.exists(file)) {
            JsonNode old = JSON.readTree(file.toFile());
            for (String k : List.of("backend", "machine", "memoryMethod", "command")) if (old.has(k)) results.set(k, old.get(k));
        } else {
            results.put("backend", dir.getFileName().toString());
        }
        results.put("date", Instant.now().toString());
        ObjectNode ws = results.putObject("workloads");
        for (String w : WORKLOADS) {
            Path f = dir.resolve(w).resolve("result.json");
            if (Files.exists(f)) ws.set(w, JSON.readTree(f.toFile()));
        }
        JSON.writeValue(file.toFile(), results);
        Files.writeString(dir.resolve("results.md"), BackendTables.markdownOfRun(results));
    }

    /**
     * How this machine's peak memory was measured, for the page: the whole process on macOS, GPU memory alone from
     * amdgpu's counters on Linux, and on a machine with neither (an NVIDIA one) that it wasn't, rather than name a
     * method whose figures are all missing.
     */
    static String memoryMethod(boolean macOS, boolean amdgpuCounters) {
        if (macOS) return "the workload's JVM under /usr/bin/time -l: the larger of its peak memory footprint (Metal's buffers)"
                + " and its peak resident set (weights mapped from the file, which Metal reads in place); the whole process,"
                + " CPU side included";
        if (!amdgpuCounters) return "not measured: this machine has no amdgpu memory counters";
        return "amdgpu VRAM + GTT in use on the GPU above the level before the workload's JVM started (sysfs, every 50 ms);"
                + " GPU memory only, the JVM's own heap not included";
    }

    /** Benchmarks' machine description, with what it reads from /proc filled in on macOS, and ACE-Step's pin. */
    static Map<String, Object> machine() {
        Map<String, Object> m = Benchmarks.Machine.describe();
        if (macOS()) {
            m.put("cpu", Benchmarks.Machine.command(List.of("sysctl", "-n", "machdep.cpu.brand_string")));
            m.put("gpu", m.get("cpu") + " (Metal)");
            m.remove("vulkanDriver");
        } else if (!"vulkan".equals(m.get("backend"))) {
            m.remove("vulkanDriver");
        }
        if ("hip".equals(m.get("backend")))
            m.put("rocm", Benchmarks.Machine.command(List.of("sh", "-c", "rpm -q --qf '%{NAME} %{VERSION}\\n' rocm-hip"
                    + " hip-runtime-amd 2>/dev/null | grep -v 'not installed' | head -1")));
        m.put("acestep.cpp", Benchmarks.Machine.pin("acestep.cpp"));
        // the commit, marked when the tree had changes on top; a tree copied to another machine
        // (scripts/xbench-on-mac.sh) has no checkout to ask, so it is told
        m.put("fornaxCommit", System.getProperty("xbench.commit",
                Benchmarks.Machine.command(List.of("git", "describe", "--always", "--abbrev=7", "--dirty=+changes"))));
        return m;
    }

    // ---- the child: one workload ----

    static void child(Path dir, String workload) throws Exception {
        Path wd = Files.createDirectories(dir.resolve(workload));
        ObjectNode r = switch (workload) {
            case "chat" -> chat(wd);
            case "image" -> image(wd);
            case "song" -> song(wd);
            case "video" -> video(wd);
            default -> throw new IllegalArgumentException(workload);
        };
        r.put("status", "ok");
        JSON.writeValue(wd.resolve("result.json").toFile(), r);
    }

    static final int CHAT_REPS = 3;

    /**
     * qwen3-4b, greedy, on Benchmarks' ~512-token prompt: a cold reply (load included), then three warm ones, timed
     * as {@link Benchmarks.Reply} times them. Prefill is {@link #prefillTokensPerSecond}.
     */
    static ObjectNode chat(Path wd) throws Exception {
        Path gguf = FornaxHub.standard().fetch(Benchmarks.CHAT_MODEL, PullListener.logging()).get("gguf");
        String prompt = Benchmarks.promptOf(Benchmarks.PROMPT_TOKENS);
        var opts = new LlamaModel.Options(Benchmarks.GEN_TOKENS, 0f, 1f, 0f, 0);
        ObjectNode r = JSON.createObjectNode();
        r.putObject("settings").put("model", Benchmarks.CHAT_MODEL + " (" + gguf.getFileName() + ")")
                .put("genTokens", Benchmarks.GEN_TOKENS).put("sampling", "greedy").put("contextSize", 4096);
        long t0 = System.nanoTime();
        try (var llm = new LlamaModel(gguf.toString(), -1, 4096, LlamaModel.Mode.CHAT)) {
            List<String> cold = new ArrayList<>();
            var res = llm.complete(prompt, opts, cold::add);
            r.put("coldSeconds", (System.nanoTime() - t0) / 1e9);
            double wall = 0, ttft = 0, decode = 0;
            boolean repeatable = true;
            for (int i = 0; i < CHAT_REPS; i++) {
                List<String> pieces = new ArrayList<>();
                long start = System.nanoTime();
                long[] first = {0};
                res = llm.complete(prompt, opts, p -> { if (first[0] == 0) first[0] = System.nanoTime(); pieces.add(p); });
                long end = System.nanoTime();
                var reply = Benchmarks.Reply.of(start, first[0], end, res.generatedTokens());
                wall += (end - start) / 1e9;
                ttft += reply.ttftSeconds();
                decode += reply.tokensPerSecond();
                repeatable &= pieces.equals(cold);
            }
            double decodeRate = decode / CHAT_REPS;
            r.put("warmSeconds", wall / CHAT_REPS);
            r.putObject("metrics").put("promptTokens", res.promptTokens()).put("genTokens", res.generatedTokens())
                    .put("promptTokensPerSecond", prefillTokensPerSecond(res.promptTokens(), ttft / CHAT_REPS))
                    .put("genTokensPerSecond", decodeRate).put("timeToFirstTokenSeconds", ttft / CHAT_REPS);
            r.putObject("repeat").put("identical", repeatable);
            JSON.writeValue(wd.resolve("reply.json").toFile(), Map.of("pieces", cold, "text", String.join("", cold)));
            r.putArray("outputs").add("reply.json");
        }
        return r;
    }

    /**
     * The prompt over the time to the first token. fornax_llama_complete samples the first token from the prompt's
     * own pass and hands it over before any one-token decode, so that time is the prefill (and one sample) alone:
     * taking a decode step off it would overstate the rate.
     */
    static double prefillTokensPerSecond(int promptTokens, double ttftSeconds) { return promptTokens / ttftSeconds; }

    /** FLUX.2 [klein] at Benchmarks' settings: cold (load and image), then the same request warm. */
    static ObjectNode image(Path wd) throws Exception {
        ObjectNode r = JSON.createObjectNode();
        r.putObject("settings").put("model", Benchmarks.IMAGE_MODEL).put("width", Benchmarks.SIZE).put("height", Benchmarks.SIZE)
                .put("steps", Benchmarks.STEPS).put("cfg", Benchmarks.CFG).put("seed", Benchmarks.SEED).put("prompt", Benchmarks.PROMPT);
        long t0 = System.nanoTime();
        try (var model = new DiffusionModel(DiffusionModel.Config.builder().model(Benchmarks.IMAGE_MODEL).build())) {
            var req = new DiffusionModel.Request(Benchmarks.PROMPT, Benchmarks.SIZE, Benchmarks.SIZE, Benchmarks.STEPS,
                    Benchmarks.CFG, Benchmarks.SEED);
            BufferedImage cold = model.generate(req).get(0);
            r.put("coldSeconds", (System.nanoTime() - t0) / 1e9);
            ImageIO.write(cold, "png", wd.resolve("image.png").toFile());
            long w0 = System.nanoTime();
            BufferedImage warm = model.generate(req).get(0);
            r.put("warmSeconds", (System.nanoTime() - w0) / 1e9);
            putPsnr(r.putObject("repeat"), Agreement.psnr(cold, warm));
            r.putArray("outputs").add("image.png");
        }
        return r;
    }

    static final String ACE_REPO = "Serveurperso/ACE-Step-1.5-GGUF";
    static final int SONG_SECONDS = 30;

    /**
     * ACE-Step 1.5 turbo with the 4B LM, Q8_0, on Bench's request cut to 30 s: cold, then the same request warm. Then
     * the song rendered from fixed audio codes ({@code requests/acestep-xbench-codes.json}, the LM's plan from a Vulkan
     * run), twice: the LM samples its codes, so one backend's ranking two codes differently gives another song from
     * there on, and the whole song's figures say nothing more about that backend. Rendered from the same codes, the
     * DiT and the VAE can be compared as the image and the clip are.
     */
    static ObjectNode song(Path wd) throws Exception {
        ObjectNode req = (ObjectNode) JSON.readTree(Bench.resource("/requests/acestep-rusty.json"));
        req.put("duration", SONG_SECONDS);
        // both requests checked before the model loads, and sent as checked returns them
        String fixed = AceStepModel.checked(Bench.resource("/requests/acestep-xbench-codes.json"));
        String request = AceStepModel.checked(JSON.writeValueAsString(req));
        ObjectNode r = JSON.createObjectNode();
        r.putObject("settings").put("model", "ACE-Step 1.5 turbo + 4B LM, Q8_0").put("seconds", SONG_SECONDS)
                .put("seed", req.path("seed").asLong()).put("steps", req.path("inference_steps").asInt());
        long t0 = System.nanoTime();
        try (var m = new AceStepModel(Bench.hf(ACE_REPO, "acestep-5Hz-lm-4B-Q8_0.gguf"), Bench.hf(ACE_REPO, "Qwen3-Embedding-0.6B-Q8_0.gguf"),
                Bench.hf(ACE_REPO, "acestep-v15-turbo-Q8_0.gguf"), Bench.hf(ACE_REPO, "vae-BF16.gguf"), true)) {
            var cold = m.generate(request);
            r.put("coldSeconds", (System.nanoTime() - t0) / 1e9);
            cold.audio().writeWav(wd.resolve("song.wav").toFile());
            Files.writeString(wd.resolve("song.json"), cold.resolvedRequestJson());
            long w0 = System.nanoTime();
            var warm = m.generate(request);
            r.put("warmSeconds", (System.nanoTime() - w0) / 1e9);
            long f0 = System.nanoTime();
            var rendered = m.generate(fixed);
            r.putObject("metrics").put("fixedCodesSeconds", (System.nanoTime() - f0) / 1e9);
            rendered.audio().writeWav(wd.resolve("song-codes.wav").toFile());
            var again = m.generate(fixed);
            ObjectNode repeat = r.putObject("repeat");
            putAudio(repeat, cold.audio(), warm.audio());
            repeat.set("lmCodes", JSON.valueToTree(Agreement.tokens(lmCodes(cold.resolvedRequestJson()), lmCodes(warm.resolvedRequestJson()), ",")));
            putAudio(repeat.putObject("fixedCodes"), rendered.audio(), again.audio());
            r.putArray("outputs").add("song.wav").add("song.json").add("song-codes.wav");
        }
        return r;
    }

    /**
     * The 5 Hz audio codes the LM wrote into a resolved request, in order: the song's plan, which the DiT then renders.
     * Sampled, so a backend whose logits rank two codes differently writes another song from there on.
     */
    static List<String> lmCodes(String resolvedRequestJson) throws IOException {
        String codes = JSON.readTree(resolvedRequestJson).path("audio_codes").asText("");
        return codes.isBlank() ? List.of() : List.of(codes.split(","));
    }

    static final int VIDEO_W = 384, VIDEO_H = 256, VIDEO_FRAMES = 49, VIDEO_FPS = 24, VIDEO_STEPS = 8;
    static final long VIDEO_SEED = 7;
    static final String VIDEO_PROMPT = "a potter at a wheel in a brick workshop, warm afternoon light, the clay rising slowly";

    /**
     * LTX-2.5 distilled, VideoClip's two-stage recipe without a first frame (so no frame of one backend's feeds
     * another's clip): a 384x256 draft, the x2 latent upscaler, a refine at 768x512, 49 frames, tiled decode. Cold, then
     * warm unless -Dxbench.video.warm=false. Files from -Dltx.dir when there, else the Hugging Face cache.
     */
    static ObjectNode video(Path wd) throws Exception {
        String dir = System.getProperty("ltx.dir");
        var cfg = DiffusionModel.Config.builder()
                .diffusionModel(ltx(dir, "diffusion_models/ltx-2.5-22b-distilled-transformer-comfy-int8-convrot.safetensors"))
                .llm(ltx(dir, "text_encoders/gemma4-12b-with-proj-ltx-2.5-comfy-int8-convrot.safetensors"))
                .vae(ltx(dir, "vae/ltx-2.5-video-vae-conv-bf16.safetensors"))
                .set("audio_vae_path", ltx(dir, "vae/ltx-2.5-audio-vae-bf16.safetensors"))
                .build();
        Map<String, Object> extra = new HashMap<>();
        extra.put("sample.method", "euler_a");
        extra.put("sample.scheduler", "ltx2");
        extra.put("sample.sigmas", new float[] {1.0f, 0.99375f, 0.9875f, 0.98125f, 0.975f, 0.909375f, 0.725f, 0.421875f, 0.0f});
        extra.put("hires.enabled", true);
        extra.put("hires.upscaler", "model");
        extra.put("hires.model_path", ltx(dir, "latent_upscale_models/ltx-2.5-latent-spatial-upscaler-x2-bf16-1.0.safetensors"));
        extra.put("hires.sigmas", new float[] {0.85f, 0.725f, 0.4219f, 0.0f});
        extra.put("vae_tiling.enabled", true);
        var req = new DiffusionModel.VideoRequest(VIDEO_PROMPT, VIDEO_W, VIDEO_H, VIDEO_FRAMES, VIDEO_FPS, VIDEO_STEPS, 1.0, VIDEO_SEED)
                .withExtra(extra);
        ObjectNode r = JSON.createObjectNode();
        r.putObject("settings").put("model", "LTX-2.5 22B distilled, int8").put("recipe", "two-stage")
                .put("draft", VIDEO_W + "x" + VIDEO_H).put("output", 2 * VIDEO_W + "x" + 2 * VIDEO_H)
                .put("frames", VIDEO_FRAMES).put("steps", VIDEO_STEPS).put("seed", VIDEO_SEED).put("prompt", VIDEO_PROMPT);
        DiffusionModel.onProgress((s, n, t) -> System.out.printf(Locale.ROOT, "  step %d/%d (%.2fs/it)%n", s, n, t));
        long t0 = System.nanoTime();
        try (var model = new DiffusionModel(cfg)) {
            var cold = model.generateVideo(req);
            r.put("coldSeconds", (System.nanoTime() - t0) / 1e9);
            Path frames = Files.createDirectories(wd.resolve("frames"));
            for (int i = 0; i < cold.frames().size(); i++)
                ImageIO.write(cold.frames().get(i), "png", frames.resolve(String.format(Locale.ROOT, "%05d.png", i)).toFile());
            var outputs = r.putArray("outputs").add("frames/");
            if (cold.audio() != null) {
                cold.audio().writeWav(wd.resolve("audio.wav").toFile());
                outputs.add("audio.wav");
            }
            if (Boolean.parseBoolean(System.getProperty("xbench.video.warm", "true"))) {
                long w0 = System.nanoTime();
                var warm = model.generateVideo(req);
                r.put("warmSeconds", (System.nanoTime() - w0) / 1e9);
                putFrames(r.putObject("repeat"), Agreement.framePsnr(cold.frames(), warm.frames()));
            }
        }
        return r;
    }

    private static String ltx(String dir, String rel) {
        if (dir != null && Files.exists(Path.of(dir, rel))) return Path.of(dir, rel).toString();
        return HfCache.require("Lightricks/LTX-2.5", rel).toString();
    }

    // ---- agreement fields, shared with the merge ----

    /** A PSNR as JSON can hold it: identical pixels as identical: true and no figure (JSON has no infinity). */
    static void putPsnr(ObjectNode o, double psnr) {
        o.put("identical", Double.isInfinite(psnr));
        if (!Double.isInfinite(psnr)) o.put("psnr", psnr);
    }

    static void putAudio(ObjectNode o, Audio reference, Audio other) {
        float[] a = reference.mono(), b = other.mono();
        o.put("identical", java.util.Arrays.equals(a, b));
        putNumber(o, "waveformCorrelation", Agreement.correlation(a, b));
        putNumber(o, "spectralCorrelation", Agreement.spectralCorrelation(a, b));
    }

    /**
     * Per-frame PSNRs as figures: how many frames are pixel-identical, and the mean and the lowest over the rest (an
     * identical frame has no finite PSNR to average in), with every frame's figure for looking closer.
     */
    static void putFrames(ObjectNode o, double[] psnr) {
        double[] differ = java.util.Arrays.stream(psnr).filter(Double::isFinite).toArray();
        o.put("identical", differ.length == 0);
        o.put("frames", psnr.length);
        o.put("identicalFrames", psnr.length - differ.length);
        if (differ.length > 0) {
            o.put("meanPsnr", java.util.Arrays.stream(differ).average().getAsDouble());
            o.put("minPsnr", java.util.Arrays.stream(differ).min().getAsDouble());
            var per = o.putArray("perFramePsnr");
            for (double p : psnr) {
                if (Double.isInfinite(p)) per.addNull();
                else per.add(Math.round(p * 100) / 100.0);
            }
        }
    }

    private static void putNumber(ObjectNode o, String k, double v) {
        if (Double.isNaN(v)) o.putNull(k);
        else o.put(k, v);
    }

    /** Reads a clip's frames back from its folder, in order. */
    static List<BufferedImage> frames(Path dir) throws IOException {
        List<BufferedImage> out = new ArrayList<>();
        try (var s = Files.list(dir)) {
            for (Path p : s.filter(f -> f.toString().endsWith(".png")).sorted().toList()) out.add(ImageIO.read(p.toFile()));
        }
        return out;
    }
}
