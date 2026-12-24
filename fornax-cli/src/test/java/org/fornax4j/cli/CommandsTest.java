package org.fornax4j.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.Audio;
import org.fornax4j.LocalRuntime;
import org.fornax4j.acestep.AceStepModel;
import org.fornax4j.acestep.AceStepProvider;
import org.fornax4j.api.ServerDiscovery;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.HubException;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.llama.LlamaModel.Options;
import org.fornax4j.server.FornaxServer;
import org.fornax4j.yue2.Yue2Model;
import org.fornax4j.yue2.Yue2Provider;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** image, song, speak, transcribe and see up to the point where a model would load: arguments, defaults, refusals. */
class CommandsTest {
    @TempDir Path tmp;
    ByteArrayOutputStream out = new ByteArrayOutputStream(), err = new ByteArrayOutputStream();

    int run(String... argv) {
        out.reset();
        err.reset();
        return Main.run(argv, new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
    }

    static Args args(Set<String> options, String... argv) { return Args.parse(List.of(argv), options, Set.of()); }

    @Test
    void eachCommandHasHelp() {
        for (var c : List.of(List.of("image", "--width"), List.of("video", "--size"), List.of("song", "--lyrics"), List.of("speak", "--list-voices"),
                List.of("transcribe", "--words"), List.of("see", "--mmproj"), List.of("server", "--api-key"))) {
            assertEquals(0, run(c.get(0), "--help"), c.get(0));
            assertTrue(out.toString().startsWith("usage: fornax " + c.get(0)), out.toString());
            assertTrue(out.toString().contains(c.get(1)), out.toString());
            assertEquals(0, run("help", c.get(0)));
            assertTrue(out.toString().startsWith("usage: fornax " + c.get(0)), out.toString());
        }
        assertEquals(0, run("--help"));
        for (String c : List.of("image <model>", "song <model>", "speak", "transcribe <audio.wav>", "see <model> <image>", "server [-m model]..."))
            assertTrue(out.toString().contains("  " + c), out.toString());
        assertEquals(0, run("image", "--help"));
        assertTrue(out.toString().contains("flux2-klein, flux3-klein, qwen-image, qwen-image-edit"), out.toString());
        assertEquals(0, run("song", "--help"));
        assertTrue(out.toString().contains("ace-step-turbo") && out.toString().contains("yue2"), out.toString());
    }

    @Test
    void mistakesAreUsageErrors() throws Exception {
        assertEquals(2, run("image"));
        assertTrue(err.toString().contains("which model? an image model: flux2-klein"), err.toString());
        assertEquals(2, run("image", "flux2-klein"));
        assertTrue(err.toString().contains("Give a prompt"), err.toString());
        assertEquals(2, run("image", "flux2-klein", "a fox", "--width", "1000"));
        assertTrue(err.toString().contains("--width must be a multiple of 16, not 1000"), err.toString());
        assertEquals(2, run("image", "flux2-klein", "a fox", "--steps", "0"));
        assertEquals(2, run("image", "flux2-klein", "a fox", "--cfg", "lots"));
        assertEquals(2, run("image", "flux2-klein", "a fox", "--out", tmp.resolve("a.jpg").toString()));
        assertTrue(err.toString().contains("this writes a .png file"), err.toString());
        assertEquals(2, run("image", "qwen-image-edit", "make it night"));
        assertTrue(err.toString().contains("give it with --ref FILE"), err.toString());
        var png = tmp.resolve("ref.png");
        javax.imageio.ImageIO.write(new BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB), "png", png.toFile());
        assertEquals(2, run("image", "z-image-turbo", "a fox", "--ref", png.toString()));
        assertTrue(err.toString().contains("z-image-turbo takes no reference image"), err.toString());
        assertEquals(2, run("image", "flux2-klein", "a fox", "--nope"));
        assertEquals(2, run("song"));
        assertEquals(2, run("song", "ace-step-turbo"));
        assertTrue(err.toString().contains("Describe it"), err.toString());
        assertEquals(2, run("song", "ace-step-turbo", "folk", "--seconds", "0"));
        assertEquals(2, run("song", "ace-step-turbo", "folk", "--out", tmp.resolve("a.mp3").toString()));
        assertEquals(2, run("speak", "--list-voices", "hello"));
        assertEquals(2, run("speak", "hello", "--out", tmp.resolve("a.mp3").toString()));
        for (String speed : List.of("0", "-1", "0.2", "4.5", "5", "NaN", "Infinity", "fast")) {   // before any model is fetched
            assertEquals(2, run("speak", "hello", "--speed", speed, "--out", tmp.toString()), speed);
            assertTrue(err.toString().contains("--speed must be"), speed + ": " + err);
        }
        assertEquals(2, run("transcribe"));
        assertEquals(2, run("transcribe", "a.wav", "b.wav"));
        assertEquals(2, run("see"));
        assertEquals(2, run("see", "qwen3-vl-4b"));
        assertTrue(err.toString().contains("which image?"), err.toString());
    }

    @Test
    void theWrongKindOfModelIsRefusedWithTheRightOnes() throws Exception {
        assertEquals(1, run("image", "qwen3-4b", "a fox", "--out", tmp.resolve("a.png").toString()));
        assertEquals("fornax image: qwen3-4b is a chat model; image takes an image model: flux2-klein, flux3-klein, qwen-image, qwen-image-edit, z-image-turbo, ernie-image-turbo\n",
                err.toString());
        assertEquals(1, run("song", "flux2-klein", "folk", "--out", tmp.toString()));
        assertTrue(err.toString().contains("flux2-klein is an image model; song takes a song model: ace-step-turbo"), err.toString());
        assertEquals(1, run("speak", "--model", "qwen3-4b", "hello", "--out", tmp.toString()));
        assertTrue(err.toString().contains("qwen3-4b is a chat model; speak takes a speech model: kokoro"), err.toString());
        Path wav = tmp.resolve("a.wav");
        Audio.ofMono(new float[1600], 16000).writeWav(wav.toFile());
        assertEquals(1, run("transcribe", wav.toString(), "--model", "kokoro"));
        assertTrue(err.toString().contains("kokoro is a speech model; transcribe takes a speech-to-text model: whisper-large-v3-turbo"), err.toString());
        Path png = tmp.resolve("a.png");
        ImageIO.write(new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB), "png", png.toFile());
        assertEquals(1, run("see", "qwen3-4b", png.toString()));
        assertTrue(err.toString().contains("qwen3-4b is a chat model; see takes a vision-language model: qwen3-vl-4b"), err.toString());
        assertEquals(1, run("chat", "flux2-klein", "hello"));
        assertTrue(err.toString().contains("flux2-klein is an image model; chat takes a chat model"), err.toString());
        assertEquals(1, run("test", "kokoro"));
        assertTrue(err.toString().contains("kokoro is a speech model; test takes a chat model"), err.toString());
        assertEquals(1, run("image", "nope", "a fox", "--out", tmp.toString()));
        assertTrue(err.toString().contains("No such model: nope"), err.toString());
        assertEquals(1, run("song", "acme/Song-GGUF", "folk", "--out", tmp.toString()));
        assertTrue(err.toString().contains("not a reference"), err.toString());
    }

    @Test
    void missingInputFilesFailBeforeAnyModel() {
        assertEquals(1, run("transcribe", tmp.resolve("none.wav").toString()));
        assertTrue(err.toString().contains("no such file"), err.toString());
        assertEquals(1, run("see", "qwen3-vl-4b", tmp.resolve("none.png").toString()));
        assertTrue(err.toString().contains("no such image"), err.toString());
        assertEquals(1, run("image", "qwen-image-edit", "night", "--ref", tmp.resolve("none.png").toString()));
        assertEquals(1, run("song", "ace-step", "folk", "--lyrics", tmp.resolve("none.txt").toString()));
        assertTrue(err.toString().contains("no such lyrics file"), err.toString());
    }

    @Test
    void aModelWithoutItsMmprojIsRefusedBeforeItDownloads() throws Exception {
        assertEquals(2, run("speak", "--model", "acme/No-Such-TTS-GGUF:Q8_0", "hello", "--out", tmp.toString()));
        assertTrue(err.toString().contains("needs its mmproj (its voices and audio decoder)"), err.toString());
        assertFalse(err.toString().contains("downloading"), err.toString());
        Path png = tmp.resolve("a.png");
        ImageIO.write(new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB), "png", png.toFile());
        assertEquals(2, run("see", "acme/No-Such-VL-GGUF:Q8_0", png.toString()));
        assertTrue(err.toString().contains("needs its mmproj (the vision encoder)"), err.toString());
        Path gguf = Files.writeString(tmp.resolve("local.gguf"), "x");
        assertEquals(2, run("see", gguf.toString(), png.toString()));
        assertTrue(err.toString().contains("needs its mmproj"), err.toString());
    }

    @Test
    void notAWavSaysHowToConvert() throws Exception {
        Path mp3 = Files.writeString(tmp.resolve("a.mp3"), "ID3 not really");
        assertEquals(1, run("transcribe", mp3.toString()));
        assertTrue(err.toString().contains("ffmpeg"), err.toString());
    }

    @Test
    void imageDefaultsAreTheModels() {
        var klein = Image.job(args(Image.OPTIONS), ModelCatalog.require("flux2-klein"), "a fox", null);
        assertEquals(List.of(1024, 1024, 20), List.of(klein.width(), klein.height(), klein.steps()));
        assertEquals(4.0, klein.cfg());
        assertTrue(klein.seed() >= 0);
        assertEquals(2.5, Image.job(args(Image.OPTIONS), ModelCatalog.require("qwen-image"), "a fox", null).cfg());
        var z = Image.job(args(Image.OPTIONS), ModelCatalog.require("z-image-turbo"), "a fox", null);   // distilled
        assertEquals(8, z.steps());
        assertEquals(1.0, z.cfg());
        assertEquals(20, klein.steps());
        var given = Image.job(args(Image.OPTIONS, "--width", "512", "--height=256", "--steps", "8", "--cfg", "1.5", "--seed", "42"),
                ModelCatalog.require("flux2-klein"), "a fox", null);
        assertEquals(new Image.Job("a fox", 512, 256, 8, 1.5, 42), given);
        var ref = Image.job(args(Image.OPTIONS), ModelCatalog.require("qwen-image-edit"), "night", new BufferedImage(1000, 600, BufferedImage.TYPE_INT_RGB));
        assertEquals(List.of(992, 592), List.of(ref.width(), ref.height()));   // the reference's size, to a multiple of 16
        assertEquals(4000, Image.job(args(Image.OPTIONS), null, "a".repeat(Requests.MAX_IMAGE_PROMPT), null).prompt().length());
        var tooLong = assertThrows(Args.UsageException.class,
                () -> Image.job(args(Image.OPTIONS), null, "a".repeat(Requests.MAX_IMAGE_PROMPT + 1), null));
        assertEquals("the prompt can be at most 4000 characters", tooLong.getMessage());
    }

    @Test
    void songRequestsAsTheEnginesTakeThem() {
        String turbo = Song.request(ModelCatalog.require("ace-step-turbo"), "folk \"live\"", null, 10, 7);
        assertTrue(turbo.contains("\"caption\":\"folk \\\"live\\\"\""), turbo);
        assertTrue(turbo.contains("\"lyrics\":\"[Instrumental]\""), turbo);   // no lyric LM to write any
        assertTrue(turbo.contains("\"duration\":10") && turbo.contains("\"seed\":7") && turbo.contains("\"inference_steps\":8"), turbo);
        assertEquals(AceStepModel.checked(turbo), turbo, "ACE-Step's request is the one its check returns");
        assertTrue(Song.request(ModelCatalog.require("ace-step"), "folk", null, 30, 1).contains("\"lyrics\":\"\""));   // the LM writes them
        assertTrue(Song.request(ModelCatalog.require("ace-step-turbo"), "folk", "[Verse]\nla", 30, 1).contains("\"lyrics\":\"[Verse]\\nla\""));
        String yue = Song.request(ModelCatalog.require("yue2"), "folk", null, 20, 3);
        assertTrue(yue.contains("\"style\":\"folk\"") && yue.contains("\"lyrics\":\"\"") && yue.contains("\"duration\":20"), yue);
        assertFalse(yue.contains("caption"), yue);
        assertEquals(Yue2Model.checked(yue), yue, "YuE2's request is the one its check returns");
        // ACE-Step's bounds, at them
        var turboSet = ModelCatalog.require("ace-step-turbo");
        assertDoesNotThrow(() -> Song.request(turboSet, "a".repeat(AceStepModel.MAX_CAPTION), "a".repeat(AceStepModel.MAX_LYRICS), 30, 1));
    }

    /**
     * An ACE-Step request that AceStepModel.checked refuses is refused with its message before the set downloads or
     * loads, whichever refusal it is: the CLI runs that one check first rather than knowing its rules (a description
     * too long it names first, as the user gave it, where checked would say caption). A description or
     * lyrics too long, half a surrogate pair in either (the CLI writes the request's keys itself, so a key escaped or
     * given twice can't come from it). A request it takes goes on to the download, which the offline hub here stops.
     */
    @Test
    void anAceStepRequestItsCheckRefusesIsRefusedBeforeTheDownload() throws Exception {
        var hub = FornaxHub.builder().cacheRoot(tmp.resolve("hub")).modelFolders(ModelFolders.none()).offline(true).token(null).build();
        String[][] refused = {{"a".repeat(AceStepModel.MAX_CAPTION + 1), null}, {"folk", "a".repeat(AceStepModel.MAX_LYRICS + 1)},
                {"folk\ud800", null}, {"folk \udd1e", null}, {"folk \udd1e\ud834", null}, {"folk", "[Verse]\nla\ud800"}, {"folk", "\udd1e"}};
        for (String set : List.of("ace-step-turbo", "ace-step")) {
            for (String[] r : refused) {
                String message = r[0].length() > AceStepModel.MAX_CAPTION   // named as the user gave it, not checked's caption
                        ? "the description can be at most 2048 characters, not 2049"
                        : assertThrows(IllegalArgumentException.class,
                                () -> AceStepModel.checked(AceStepProvider.request(ModelCatalog.require(set), r[0], r[1], 30, 7, null))).getMessage();
                var errs = new ByteArrayOutputStream();
                var argv = new java.util.ArrayList<>(List.of(set, r[0], "--seed", "7", "--out", tmp.toString()));
                if (r[1] != null) argv.addAll(List.of("--lyrics", "-"));
                var in = new BufferedReader(new StringReader(r[1] == null ? "" : r[1]));
                var e = assertThrows(IllegalArgumentException.class, () -> Song.run(args(Song.OPTIONS, argv.toArray(String[]::new)), hub, in,
                        new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8), new PrintStream(errs, true, StandardCharsets.UTF_8)));
                assertEquals(message, e.getMessage(), set + ": " + r[0]);
                assertFalse(errs.toString(StandardCharsets.UTF_8).contains("downloading") || errs.toString(StandardCharsets.UTF_8).contains("loading"), errs.toString());
            }
        }
        // a length the engine refuses once loaded (its bad_request) is checked's refusal too, so it comes first
        for (String set : List.of("ace-step-turbo", "ace-step")) {
            var errs = new ByteArrayOutputStream();
            var e = assertThrows(IllegalArgumentException.class, () -> Song.run(args(Song.OPTIONS, set, "folk", "--seconds", "601", "--out",
                    tmp.toString()), hub, new BufferedReader(new StringReader("")), new PrintStream(new ByteArrayOutputStream(), true,
                    StandardCharsets.UTF_8), new PrintStream(errs, true, StandardCharsets.UTF_8)));
            assertEquals("duration must be at most 600 seconds (0 leaves it to the engine)", e.getMessage(), set);
            assertFalse(errs.toString(StandardCharsets.UTF_8).contains("downloading"), errs.toString());
        }
        var errs = new ByteArrayOutputStream();
        var offline = assertThrows(HubException.class, () -> Song.run(args(Song.OPTIONS, "ace-step-turbo", "folk", "--out", tmp.toString()), hub,
                new BufferedReader(new StringReader("")), new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(errs, true, StandardCharsets.UTF_8)));
        assertEquals(HubException.Reason.OFFLINE, offline.reason());
        assertTrue(errs.toString(StandardCharsets.UTF_8).contains("[fornax] downloading ace-step-turbo"), errs.toString());
    }

    /**
     * A YuE2 request that Yue2Model.checked refuses is refused with its message before the set downloads or loads,
     * whichever refusal it is: the CLI runs that one check first rather than knowing its rules. A request it takes goes
     * on to the download, which the offline hub here stops.
     */
    @Test
    void aYue2RequestItsCheckRefusesIsRefusedBeforeTheDownload() throws Exception {
        var hub = FornaxHub.builder().cacheRoot(tmp.resolve("hub")).modelFolders(ModelFolders.none()).offline(true).token(null).build();
        String[][] refused = {{"folk\ud800", null}, {"folk \udd1e", null}, {"folk \udd1e\ud834", null}, {"folk", "[Verse]\nla\ud800"},
                {"folk", "\udd1e"}};
        for (String[] r : refused) {
            String message = assertThrows(IllegalArgumentException.class,
                    () -> Yue2Model.checked(Yue2Provider.request(r[0], r[1], 30, 7, null))).getMessage();
            var errs = new ByteArrayOutputStream();
            var argv = new java.util.ArrayList<>(List.of("yue2", r[0], "--seed", "7", "--out", tmp.toString()));
            if (r[1] != null) argv.addAll(List.of("--lyrics", "-"));
            var in = new BufferedReader(new StringReader(r[1] == null ? "" : r[1]));
            var e = assertThrows(IllegalArgumentException.class, () -> Song.run(args(Song.OPTIONS, argv.toArray(String[]::new)), hub, in,
                    new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8), new PrintStream(errs, true, StandardCharsets.UTF_8)));
            assertEquals(message, e.getMessage(), r[0]);
            assertFalse(errs.toString(StandardCharsets.UTF_8).contains("downloading") || errs.toString(StandardCharsets.UTF_8).contains("loading"), errs.toString());
        }
        // a length past the longest song Fornax4j makes (600 seconds, as ACE-Step's), refused before anything loads (#587)
        var lengthErrs = new ByteArrayOutputStream();
        var tooLong = assertThrows(IllegalArgumentException.class, () -> Song.run(args(Song.OPTIONS, "yue2", "folk", "--seconds", "601", "--out",
                tmp.toString()), hub, new BufferedReader(new StringReader("")), new PrintStream(new ByteArrayOutputStream(), true,
                StandardCharsets.UTF_8), new PrintStream(lengthErrs, true, StandardCharsets.UTF_8)));
        assertEquals("duration must be at most 600 seconds", tooLong.getMessage());
        assertFalse(lengthErrs.toString(StandardCharsets.UTF_8).contains("downloading") || lengthErrs.toString(StandardCharsets.UTF_8).contains("loading"), lengthErrs.toString());
        var errs = new ByteArrayOutputStream();
        var offline = assertThrows(HubException.class, () -> Song.run(args(Song.OPTIONS, "yue2", "folk", "--out", tmp.toString()), hub,
                new BufferedReader(new StringReader("")), new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(errs, true, StandardCharsets.UTF_8)));
        assertEquals(HubException.Reason.OFFLINE, offline.reason());
        assertTrue(errs.toString(StandardCharsets.UTF_8).contains("[fornax] downloading yue2"), errs.toString());
    }

    @Test
    void pullSaysWhichCommandRunsTheModel() {
        assertEquals("Try it: fornax see qwen3-vl-4b picture.png", Pull.tryIt(ModelCatalog.require("qwen3-vl-4b")));
        assertEquals("Try it: fornax see ocria-1 page.png", Pull.tryIt(ModelCatalog.require("ocria-1")));   // see turns its thinking off
        assertEquals("Try it: fornax speak --model kokoro \"Hello from Fornax\"", Pull.tryIt(ModelCatalog.require("kokoro")));
        assertEquals("Try it: fornax transcribe --model whisper-base.en speech.wav", Pull.tryIt(ModelCatalog.require("whisper-base.en")));
        assertEquals("Try it: fornax image flux2-klein \"a brick kiln at dusk\"", Pull.tryIt(ModelCatalog.require("flux2-klein")));
        assertTrue(Pull.tryIt(ModelCatalog.require("qwen-image-edit")).contains("--ref"));   // it refuses to run without one
        assertEquals("Try it: fornax song yue2 \"acoustic folk, warm male vocal\"", Pull.tryIt(ModelCatalog.require("yue2")));
        assertEquals("Try it: fornax video ltx-2.5-distilled \"a fox in the snow at dusk\"",
                Pull.tryIt(ModelCatalog.require("ltx-2.5-distilled")));   // #554, in this process since #947
        // the server detects (#751); segmentation still runs from Java alone
        assertEquals("Try it: fornax server -m grounding-dino-tiny, then POST /v1/detections",
                Pull.tryIt(ModelCatalog.require("grounding-dino-tiny")));
        assertEquals("Load it from Java with fornax-onnx (VisionWeights); the fornax command doesn't run it yet.",
                Pull.tryIt(ModelCatalog.require("sam2.1-tiny")));
        assertEquals("Try it: fornax transcribe --vad speech.wav", Pull.tryIt(ModelCatalog.require("silero-vad")));
        // no fornax command embeds: the server does (#671)
        assertEquals("Try it: fornax server -m bge-m3, then POST /v1/embeddings", Pull.tryIt(ModelCatalog.require("bge-m3")));
        // nor reranks: the server's /v1/rerank does, the catalogue's reranker by name (#745)
        assertEquals("Try it: fornax server -m qwen3-reranker-0.6b, then POST /v1/rerank",
                Pull.tryIt(ModelCatalog.require("qwen3-reranker-0.6b")));
    }

    /**
     * Each catalogue set's try-it command (#703) is one the fornax command takes for that set, whatever its kind: run
     * as {@code fornax} runs it, against an empty cache offline, it goes as far as downloading the set, which fails
     * there, with nothing refused before. Its placeholder files are real ones here, and a server's port and data
     * directory this machine's, not the hint's.
     */
    @Test
    void eachTryItCommandIsOneTheCliTakesForTheModel() throws Exception {
        Map<String, Path> files = Map.of("picture.png", tmp.resolve("picture.png"), "page.png", tmp.resolve("page.png"),
                "speech.wav", tmp.resolve("speech.wav"));
        for (String png : List.of("picture.png", "page.png"))
            ImageIO.write(new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB), "png", files.get(png).toFile());
        Audio.ofMono(new float[32000], 16000).writeWav(files.get("speech.wav").toFile());   // long enough to be heard
        var hub = FornaxHub.builder().cacheRoot(tmp.resolve("hub")).modelFolders(ModelFolders.none()).offline(true)
                .token(null).build();
        Map<Kind, String> runs = Map.ofEntries(Map.entry(Kind.CHAT, "chat"), Map.entry(Kind.VISION, "see"),
                Map.entry(Kind.EMBEDDING, "server"), Map.entry(Kind.RERANK, "server"), Map.entry(Kind.SPEECH, "speak"),
                Map.entry(Kind.TRANSCRIPTION, "transcribe"), Map.entry(Kind.IMAGE, "image"), Map.entry(Kind.SONG, "song"),
                Map.entry(Kind.VIDEO, "video"), Map.entry(Kind.VAD, "transcribe"), Map.entry(Kind.DETECTION, "server"));
        var kinds = java.util.EnumSet.noneOf(Kind.class);
        int asked = 0, ran = 0;   // the supplied hub is the one each command is run with
        for (ModelSet m : ModelCatalog.all()) {
            kinds.add(m.kind());
            var hint = Pull.command(m);
            if (m.kind() == Kind.SEGMENTATION) {
                assertTrue(hint.isEmpty(), m.id());
                continue;
            }
            assertTrue(hint.isPresent(), m.id());
            assertEquals(hint.get().line(), Pull.tryIt(m));
            assertEquals(runs.get(m.kind()), hint.get().argv().get(0), m.id());
            var argv = new java.util.ArrayList<>(hint.get().argv().stream()
                    .map(x -> files.containsKey(x) ? files.get(x).toString() : x).toList());
            if (argv.get(0).equals("server"))
                argv.addAll(List.of("--port", "0", "--data-dir", tmp.resolve("data").toString()));
            out.reset();
            err.reset();
            ran++;
            int[] count = {0};
            int code = Main.run(argv.toArray(String[]::new), () -> { count[0]++; return hub; },
                    new PrintStream(out, true, StandardCharsets.UTF_8), new PrintStream(err, true, StandardCharsets.UTF_8));
            String said = err.toString(StandardCharsets.UTF_8);
            assertEquals(1, code, m.id() + ": " + said);
            asked += count[0];
            // a detector, where ONNX Runtime's library isn't here (no natives jar in this build), is refused before
            // it is downloaded, saying why, as the server's route refuses a detection
            if (m.kind() == Kind.DETECTION && said.contains("this server can't detect objects: detection runs on ONNX Runtime"))
                continue;
            // video needs ffmpeg, looked for before its set (tens of GB) is downloaded
            if (m.kind() == Kind.VIDEO && said.contains("making a video needs ffmpeg")) continue;
            // --vad fetches the Whisper model it runs with first
            String fetched = m.kind() == Kind.VAD ? Transcribe.MODEL : m.id();
            assertTrue(said.contains("[fornax] downloading " + fetched + ": "), m.id() + ": " + said);
            assertTrue(said.contains("HF_HUB_OFFLINE is set"), m.id() + ": " + said);
        }
        assertEquals(java.util.EnumSet.allOf(Kind.class), kinds, "a set of every kind");
        assertEquals(ran, asked, "each command asked for the supplied hub, once");
        // the only voice activity detector --vad takes is the catalogue's
        assertEquals(Kind.VAD, ModelCatalog.require(Transcribe.VAD).kind());
    }

    @Test
    void aVoiceTheModelHas() {
        assertEquals("af_heart", Speak.voice(null, List.of("af_heart", "am_michael"), "kokoro"));
        assertEquals("am_michael", Speak.voice("am_michael", List.of("af_heart", "am_michael"), "kokoro"));
        assertNull(Speak.voice(null, List.of(), "soprano"));
        var e = assertThrows(Main.Failure.class, () -> Speak.voice("bob", List.of("af_heart", "am_michael"), "kokoro"));
        assertEquals("kokoro has no voice bob; its voices: af_heart am_michael", e.getMessage());
    }

    @Test
    void seeAsksWhatTheModelIsFor() {
        assertEquals("Describe this image.", See.question("qwen3-vl-4b"));
        assertEquals("Describe this image.", See.question(null));   // a reference or path
        assertEquals("OCR:", See.question("paddleocr-vl"));
        assertEquals("Text Recognition:", See.question("glm-ocr"));
        assertEquals("", See.question("lightonocr-2-1b"));   // it reads the page from the image alone
        assertEquals("Transcribe this page in markdown.", See.question("ocria-1"));
        assertTrue(See.isOcria("ocria-1"));
        assertFalse(See.isOcria(null));
    }

    @Test
    void effortIsLowMediumOrHigh() {
        assertNull(Chat.options(Args.parse(List.of(), Chat.OPTIONS, Chat.FLAGS)).reasoningEffort());
        assertEquals("low", Chat.options(Args.parse(List.of("--effort", "low"), Chat.OPTIONS, Chat.FLAGS)).reasoningEffort());
        var e = assertThrows(Args.UsageException.class, () -> Chat.options(Args.parse(List.of("--effort", "max"), Chat.OPTIONS, Chat.FLAGS)));
        assertTrue(e.getMessage().contains("low, medium or high"), e.getMessage());
        // refused before any download, and see takes it too (chat's options), so says so
        assertEquals(2, run("chat", "qwen3-4b", "hi", "--effort", "max"));
        assertTrue(err.toString().contains("--effort is low, medium or high, not max"), err.toString());
        assertTrue(See.OPTIONS.contains("effort"));
        assertTrue(See.USAGE.contains("--effort "), See.USAGE);
    }

    /**
     * MedGemma is asked with its catalogue frequency penalty where --frequency-penalty gives none, as in-process and on a
     * server (#835): an explicit value wins, 0 turning it off; a model with none, and a GGUF by path, are asked as given.
     */
    @Test
    void medgemmaIsAskedWithItsFrequencyPenaltyUnlessOneIsGiven() {
        assertNull(Chat.options(Args.parse(List.of(), Chat.OPTIONS, Chat.FLAGS)).frequencyPenalty());
        assertEquals(0.5, Chat.options(Args.parse(List.of("--frequency-penalty", "0.5"), See.OPTIONS, See.FLAGS)).frequencyPenalty());
        assertEquals(0.3, Chat.options(Args.parse(List.of("--frequency-penalty", "0.3"), Chat.OPTIONS, Chat.FLAGS)).frequencyPenalty(),
                "read as a double: 0.3, not a float's 0.30000001192092896");
        assertEquals(0.3, See.options(Options.DEFAULT, "medgemma-4b", false).frequencyPenalty());
        assertEquals(0.3, Chat.forModel(Options.DEFAULT, "medgemma-4b", false).frequencyPenalty(), "fornax chat too");
        // a default only where the engine takes one: jitllm, which refuses --frequency-penalty, is asked with none
        assertNull(Chat.forModel(Options.DEFAULT, "medgemma-4b", false, Chat.Engine.JITLLM).frequencyPenalty());
        assertEquals(0.3, Chat.forModel(Options.DEFAULT, "medgemma-4b", false, Chat.Engine.LLAMA_CPP).frequencyPenalty());
        assertEquals(0.0, See.options(Options.DEFAULT.withFrequencyPenalty(0.0), "medgemma-4b", false).frequencyPenalty(), "0 is off");
        assertEquals(0.5, See.options(Options.DEFAULT.withFrequencyPenalty(0.5), "medgemma-4b", false).frequencyPenalty());
        assertNull(See.options(Options.DEFAULT, "qwen3-vl-4b", false).frequencyPenalty());
        assertNull(See.options(Options.DEFAULT, null, false).frequencyPenalty(), "a GGUF by path or reference");
        assertTrue(See.options(Options.DEFAULT, "medgemma-4b", false).thinking(), "its thinking as given");
        assertFalse(See.options(Options.DEFAULT.withFrequencyPenalty(0.2), "ocria-1", false).thinking());
        assertEquals(0.2, See.options(Options.DEFAULT.withFrequencyPenalty(0.2), "ocria-1", false).frequencyPenalty(),
                "a penalty kept with thinking turned off");
        var e = assertThrows(Args.UsageException.class,
                () -> Chat.options(Args.parse(List.of("--frequency-penalty", "3"), Chat.OPTIONS, Chat.FLAGS)));
        assertTrue(e.getMessage().contains("from -2 to 2"), e.getMessage());
        for (String bad : List.of("NaN", "Infinity", "-2.01", "x")) {   // what parseDouble reads, and what it doesn't
            var refused = assertThrows(Args.UsageException.class,
                    () -> Chat.options(Args.parse(List.of("--frequency-penalty", bad), Chat.OPTIONS, Chat.FLAGS)), bad);
            assertTrue(refused.getMessage().contains("--frequency-penalty"), refused.getMessage());
        }
        assertEquals(-2.0, Chat.options(Args.parse(List.of("--frequency-penalty", "-2"), Chat.OPTIONS, Chat.FLAGS)).frequencyPenalty());
        assertTrue(See.USAGE.contains("--frequency-penalty F"), See.USAGE);
        assertTrue(Chat.USAGE.contains("--frequency-penalty F"), Chat.USAGE);
    }

    @Test
    void noThinkTurnsThinkingOffAndItIsOnOtherwise() {
        assertTrue(Chat.options(Args.parse(List.of(), Chat.OPTIONS, Chat.FLAGS)).thinking());
        assertFalse(Chat.options(Args.parse(List.of("--no-think"), Chat.OPTIONS, Chat.FLAGS)).thinking());
        assertFalse(Chat.options(Args.parse(List.of("--no-think", "--think"), See.OPTIONS, See.FLAGS)).thinking());
        assertFalse(See.options(Options.DEFAULT, "ocria-1", false).thinking());   // always off for it
        assertFalse(See.options(Options.DEFAULT, "ocria-1", true).thinking());    // --think too
        assertTrue(See.options(Options.DEFAULT, "qwen3-vl-4b", false).thinking());
        // Qwen3.5 can reason until it runs out of tokens: off unless --think asks for the reasoning
        assertFalse(Chat.forModel(Options.DEFAULT, "qwen3.5-4b", false).thinking());
        assertFalse(Chat.forModel(Options.DEFAULT, "vision:qwen3.5-9b", false).thinking());
        assertTrue(Chat.forModel(Options.DEFAULT, "qwen3.5-4b", true).thinking());
        assertTrue(Chat.forModel(Options.DEFAULT, null, false).thinking());   // a GGUF by path: as given
        assertTrue(Chat.forModel(Options.DEFAULT, "gpt-oss-120b", false).thinking());
    }

    @Test
    void qwen3AsrRefusesWhatOnlyWhisperGivesBeforeAnythingLoads() throws Exception {
        Path wav = tmp.resolve("a.wav");
        Audio.ofMono(new float[1600], 16000).writeWav(wav.toFile());
        assertEquals(2, run("transcribe", wav.toString(), "--model", "qwen3-asr-0.6b", "--words"));
        assertTrue(err.toString().contains("qwen3-asr-0.6b gives text only, with no word times: --words needs a Whisper model "
                + "(whisper-large-v3-turbo, whisper-base.en)"), err.toString());
        assertEquals(2, run("transcribe", wav.toString(), "--model", "qwen3-asr-1.7b", "--language", "de"));
        assertTrue(err.toString().contains("detects the language itself: --language is for whisper-large-v3-turbo, "
                + "whisper-base.en, lfm3-audio-asr"), err.toString());
        assertEquals(2, run("transcribe", wav.toString(), "--model", "qwen3-asr-0.6b", "--vad"));
        assertTrue(err.toString().contains("qwen3-asr-0.6b hears each piece of the audio whole: --vad is for a Whisper model"),
                err.toString());
        assertFalse(err.toString().contains("downloading"), err.toString());
        // the refusals come first: no file needed to be told
        assertEquals(2, run("transcribe", tmp.resolve("none.wav").toString(), "--model", "qwen3-asr-0.6b", "--words"));
        Path gguf = Files.writeString(tmp.resolve("Qwen3-ASR-0.6B-Q8_0.gguf"), "x");
        assertEquals(2, run("transcribe", wav.toString(), "--model", gguf.toString()));
        assertTrue(err.toString().contains("isn't a whisper.cpp model; Qwen3-ASR and LFM3-Audio load by their aliases "
                + "(qwen3-asr-0.6b, qwen3-asr-1.7b, lfm3-audio-asr)"),
                err.toString());
        assertEquals(0, run("transcribe", "--help"));
        assertTrue(out.toString().contains("qwen3-asr-0.6b") && out.toString().contains("Whisper only"), out.toString());
    }

    /** As Whisper hears an empty file, an empty transcript; without fetching or loading Qwen3-ASR, which refuses it. */
    @Test
    void qwen3AsrHearsNothingInAnEmptyFile() throws Exception {
        for (int samples : new int[] {0, 1, 1599}) {
            Path wav = tmp.resolve(samples + ".wav");
            Audio.ofMono(new float[samples], 16000).writeWav(wav.toFile());
            assertEquals(0, run("transcribe", wav.toString(), "--model", "qwen3-asr-0.6b"), err.toString());
            assertEquals("\n", out.toString());
            assertTrue(err.toString().contains("of audio: too short to hear anything in"), err.toString());
            assertFalse(err.toString().contains("downloading") || err.toString().contains("loading"), err.toString());
        }
        // LFM3-Audio takes --language: not refused, as Qwen3-ASR's is
        Path wav = tmp.resolve("0.wav");
        assertEquals(0, run("transcribe", wav.toString(), "--model", "lfm3-audio-asr", "--language", "de"), err.toString());
        assertEquals("\n", out.toString());
        // one it doesn't know is a usage error, before the model is fetched or loaded
        assertEquals(2, run("transcribe", wav.toString(), "--model", "lfm3-audio-asr", "--language", "Welsh"));
        assertTrue(err.toString().contains("lfm3-audio-asr: this model doesn't know the language Welsh"), err.toString());
    }

    @Test
    void onlyTheLlamaCppSetsAreTextOnly() {
        assertTrue(Transcribe.textOnly("qwen3-asr-0.6b"));
        assertTrue(Transcribe.textOnly("Qwen3-ASR-1.7B"));
        assertFalse(Transcribe.textOnly("whisper-base.en"));
        assertFalse(Transcribe.textOnly("ggerganov/whisper.cpp:ggml-small.bin"));
        assertFalse(Transcribe.textOnly("qwen3-4b"));   // a chat model: refused as one, later
        assertTrue(Transcribe.textOnly("lfm3-audio-asr"));
        assertFalse(Transcribe.textOnly("lfm3-audio"), "its speech set");
        // LFM3-Audio's prompt takes --language; Qwen3-ASR's doesn't
        assertTrue(Transcribe.recogniser("transcription:lfm3-audio").takesLanguage());
        assertFalse(Transcribe.recogniser("qwen3-asr-0.6b").takesLanguage());
        assertTrue(Transcribe.takesLanguage("transcription:lfm3-audio"), "as its LANGUAGE trait says (#691)");
        assertFalse(Transcribe.takesLanguage("qwen3-asr-0.6b"));
        assertEquals("Try it: fornax transcribe --model qwen3-asr-0.6b speech.wav", Pull.tryIt(ModelCatalog.require("qwen3-asr-0.6b")));
    }

    @Test
    void outputGoesWhereItIsToldAndNeverOverDefaults() throws Exception {
        assertEquals(tmp.resolve("image.png"), OutFile.choose(null, tmp, "image.png", ".png"));
        Files.writeString(tmp.resolve("image.png"), "earlier");
        assertEquals(tmp.resolve("image-2.png"), OutFile.choose(null, tmp, "image.png", ".png"));
        Files.writeString(tmp.resolve("image-2.png"), "earlier");
        assertEquals(tmp.resolve("image-3.png"), OutFile.choose(null, tmp, "image.png", ".png"));
        Path named = tmp.resolve("image.png");   // named: written over
        assertEquals(named, OutFile.choose(named.toString(), tmp, "image.png", ".png"));
        Path deep = tmp.resolve("a/b/song.WAV");   // its folders made; any case of the extension
        assertEquals(deep, OutFile.choose(deep.toString(), tmp, "song.wav", ".wav"));
        assertTrue(Files.isDirectory(deep.getParent()));
        assertEquals(tmp.resolve("image-3.png"), OutFile.choose(tmp.toString(), Path.of("elsewhere"), "image.png", ".png"));   // a folder
        assertEquals(tmp.resolve("new/speech.wav"), OutFile.choose(tmp.resolve("new") + "/", tmp, "speech.wav", ".wav"));   // a folder to make
        assertTrue(Files.isDirectory(tmp.resolve("new")));
        var e = assertThrows(Args.UsageException.class, () -> OutFile.choose("speech.mp3", tmp, "speech.wav", ".wav"));
        assertEquals("--out speech.mp3: this writes a .wav file", e.getMessage());
    }

    @Test
    void serverMistakes() {
        assertEquals(2, run("server", "qwen3-4b"));
        assertTrue(err.toString().contains("give models with -m"), err.toString());
        assertEquals(2, run("server", "--port", "70000"));
        assertTrue(err.toString().contains("--port must be from 0 to 65535"), err.toString());
        assertEquals(2, run("server", "--budget-gb", "0"));
        assertEquals(2, run("server", "--budget-gb", "8", "--pin-cap-gb", "9"));
        assertTrue(err.toString().contains("--pin-cap-gb can't be more than --budget-gb (8): pinned models are kept within the budget"),
                err.toString());
        // no --budget-gb: this machine's, said with where it came from
        assertEquals(2, run("server", "--pin-cap-gb", "100000"));
        assertTrue(err.toString().contains("--pin-cap-gb can't be more than --budget-gb (a "), err.toString());
        assertTrue(err.toString().contains(" model budget: "), err.toString());
        assertEquals(2, run("server", "--pin-cap-gb", "-1"));
        assertTrue(err.toString().contains("--pin-cap-gb must be 0 or more"), err.toString());
        assertEquals(2, run("server", "--load", "lazy"));
        assertTrue(err.toString().contains("--load must be on-request or explicit, not lazy"), err.toString());
        assertEquals(2, run("server", "--load"));
        assertTrue(err.toString().contains("--load needs a value"), err.toString());
        assertEquals(2, run("server", "--data-dir", " "));
        assertTrue(err.toString().contains("--data-dir needs a directory"), err.toString());
        assertEquals(2, run("server", "--parallel", "0"));
        assertTrue(err.toString().contains("--parallel must be from 1 to 256"), err.toString());
        assertEquals(2, run("server", "--parallel", "4", "--ctx", "0"));
        assertTrue(err.toString().contains("--parallel needs a context size"), err.toString());
        assertEquals(2, run("server", "--shutdown-seconds", "-1"));
        assertTrue(err.toString().contains("--shutdown-seconds must be 0 or more"), err.toString());
        assertEquals(2, run("server", "--allow-downloads", "--port", "70000"));   // a flag: --port is still read
        assertTrue(err.toString().contains("--port must be from 0 to 65535"), err.toString());
        assertEquals(2, run("server", "--allow-downloads=yes"));
        assertTrue(err.toString().contains("--allow-downloads doesn't take a value"), err.toString());
        assertEquals(2, run("server", "--exit-on-stdin-eof", "--port", "70000"));   // a flag too
        assertTrue(err.toString().contains("--port must be from 0 to 65535"), err.toString());
        assertEquals(2, run("server", "--exit-on-stdin-eof=yes"));
        assertTrue(err.toString().contains("--exit-on-stdin-eof doesn't take a value"), err.toString());
        assertEquals(2, run("server", "--no-download-route", "--port", "70000"));   // a flag too
        assertTrue(err.toString().contains("--port must be from 0 to 65535"), err.toString());
        assertEquals(2, run("server", "--no-download-route=yes"));
        assertTrue(err.toString().contains("--no-download-route doesn't take a value"), err.toString());
        assertEquals(2, run("server", "--warm-up", "--port", "70000"));   // a flag too
        assertTrue(err.toString().contains("--port must be from 0 to 65535"), err.toString());
        assertEquals(2, run("server", "--warm-up=yes"));
        assertTrue(err.toString().contains("--warm-up doesn't take a value"), err.toString());
        assertEquals(2, run("server", "--no-discovery", "--port", "70000"));   // a flag too
        assertTrue(err.toString().contains("--port must be from 0 to 65535"), err.toString());
        assertEquals(2, run("server", "--no-discovery=yes"));
        assertTrue(err.toString().contains("--no-discovery doesn't take a value"), err.toString());
        assertEquals(2, run("server", "--no-full-window-cache", "--port", "70000"));   // a flag too (#1043)
        assertTrue(err.toString().contains("--port must be from 0 to 65535"), err.toString());
        assertEquals(2, run("server", "--no-full-window-cache=yes"));
        assertTrue(err.toString().contains("--no-full-window-cache doesn't take a value"), err.toString());
        assertEquals(2, run("chat", "qwen3-4b", "hi", "--no-full-window-cache=yes"));   // chat's too, before any download
        assertTrue(err.toString().contains("--no-full-window-cache doesn't take a value"), err.toString());
        assertTrue(Chat.USAGE.contains("--no-full-window-cache\n"), Chat.USAGE);
        assertEquals(0, run("server", "--help"));
        assertTrue(out.toString().contains("--no-download-route  refuse POST /v1/models/ID/download"), out.toString());
        assertTrue(out.toString().contains("--allow-downloads"), out.toString());
        assertTrue(out.toString().contains("--warm-up            once the -m models"), out.toString());
        assertTrue(out.toString().contains("POST /v1/rerank              (documents scored against a query, best first: "
                + "qwen3-reranker-0.6b, or a reranker GGUF)"), out.toString());   // the catalogue's, by name (#745)
        assertTrue(out.toString().contains("--exit-on-stdin-eof  stop when stdin ends"), out.toString());
        assertTrue(out.toString().contains("--load WHEN          on-request (default)"), out.toString());
        assertTrue(out.toString().contains("--shutdown-seconds N how long stopping"), out.toString());
        assertTrue(out.toString().contains("--no-discovery       don't write server.json"), out.toString());
        assertTrue(out.toString().contains("--no-full-window-cache\n"), out.toString());
        assertEquals(2, run("server", "-m"));
        assertTrue(err.toString().contains("--model needs a value"), err.toString());
        assertEquals(1, run("server", "-m", "sam2.1-tiny", "--port", "0"));   // refused before anything is downloaded
        assertTrue(err.toString().contains("sam2.1-tiny is a segmentation model; fornax server serves"), err.toString());
        assertTrue(err.toString().contains("stem-separation, song and video models"), err.toString());
        assertTrue(err.toString().contains("stem-separation, song and video models, and object detectors"), err.toString());
        assertEquals(1, run("server", "--host", "no-such-host.invalid", "--port", "0"));
        assertTrue(err.toString().contains("no such address"), err.toString());
    }

    @Test
    void serverChecksItsAddressAndPortBeforeDownloading() throws Exception {
        // offline, with an empty cache: a model fetched first would fail as missing, not with the address's mistake
        var hub = org.fornax4j.hub.FornaxHub.builder().cacheRoot(tmp.resolve("hub")).offline(true).build();
        var e = assertThrows(Main.Failure.class, () -> Server.run(args(Set.of("model", "host", "port"), "--model", "qwen3-4b",
                "--host", "no-such-host.invalid", "--port", "0"), hub, System.out, System.err));
        assertTrue(e.getMessage().contains("no such address"), e.getMessage());
        try (var taken = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            e = assertThrows(Main.Failure.class, () -> Server.run(args(Set.of("model", "port"), "--model", "qwen3-4b",
                    "--port", String.valueOf(taken.getLocalPort())), hub, System.out, System.err));
            assertTrue(e.getMessage().startsWith("can't listen on 127.0.0.1:" + taken.getLocalPort()), e.getMessage());
        }
        e = assertThrows(Main.Failure.class, () -> Server.run(args(Set.of("model", "port"), "--model", "qwen3-4b", "--model",
                "sam2.1-tiny", "--port", "0"), hub, System.out, System.err));
        assertTrue(e.getMessage().contains("sam2.1-tiny is a segmentation model"), e.getMessage());
        // jitllm doesn't run vision models: one is refused before it is downloaded (here offline: a fetch would fail)
        Path sdk = Files.createDirectories(tmp.resolve("sdk"));
        Files.writeString(sdk.resolve("tornado-argfile"), "-server\n");
        String before = System.getProperty("fornax.tornadovm.home");
        System.setProperty("fornax.tornadovm.home", sdk.toString());
        try {
            e = assertThrows(Main.Failure.class, () -> Server.run(args(Set.of("model", "port", "engine"), "--model",
                    "qwen3-vl-4b", "--engine", "jitllm", "--port", "0"), hub, System.out, System.err));
            assertTrue(e.getMessage().contains("qwen3-vl-4b is a vision-language model"), e.getMessage());
        } finally {
            if (before == null) System.clearProperty("fornax.tornadovm.home"); else System.setProperty("fornax.tornadovm.home", before);
        }
    }

    @Test
    void jitllmChatMistakesAreSaidBeforeAnyDownload() {
        assertEquals(2, run("chat", "qwen3-4b", "hi", "--engine", "jitllm", "--gpu-layers", "5"));
        assertTrue(err.toString().contains("--gpu-layers is for llama.cpp"), err.toString());
        assertEquals(2, run("chat", "qwen3-4b", "hi", "--engine", "jitllm", "--effort", "low"));
        assertTrue(err.toString().contains("--effort is for llama.cpp"), err.toString());
        assertEquals(2, run("chat", "qwen3-4b", "hi", "--engine", "jitllm", "--frequency-penalty", "0.3"));
        assertTrue(err.toString().contains("--frequency-penalty is for llama.cpp"), err.toString());
        assertEquals(2, run("chat", "qwen3-4b", "hi", "--engine", "vllm"));
        assertTrue(err.toString().contains("--engine must be llama.cpp or jitllm, not vllm"), err.toString());
        assertEquals(1, run("chat", "qwen3-vl-4b", "hi", "--engine", "jitllm"));
        assertTrue(err.toString().contains("qwen3-vl-4b is a vision-language model"), err.toString());
        assertEquals(2, run("server", "--engine", "jitllm", "--parallel", "2", "--ctx", "2048"));
        assertTrue(err.toString().contains("--parallel is for llama.cpp"), err.toString());
        String before = System.getProperty("fornax.tornadovm.home");
        System.setProperty("fornax.tornadovm.home", tmp.resolve("no-sdk").toString());
        try {
            // a vision-language model is refused for what it is, not for the SDK, which it wouldn't need on llama.cpp either
            assertEquals(1, run("chat", "qwen3-vl-4b", "hi", "--engine", "jitllm"));
            assertTrue(err.toString().contains("qwen3-vl-4b is a vision-language model"), err.toString());
            // a model by reference would be downloaded first: the missing SDK is said before that
            assertEquals(1, run("chat", "someone/model-GGUF:Q4_K_M", "hi", "--engine", "jitllm"));
            assertTrue(err.toString().contains("has no tornado-argfile"), err.toString());
            assertEquals(1, run("server", "--engine", "jitllm", "-m", "someone/model-GGUF:Q4_K_M", "--port", "0"));
            assertTrue(err.toString().contains("has no tornado-argfile"), err.toString());
        } finally {
            if (before == null) System.clearProperty("fornax.tornadovm.home"); else System.setProperty("fornax.tornadovm.home", before);
        }
    }

    @Test
    void theModelBeingLoadedIsPrintedWithoutWhatATerminalActsOn() throws Exception {
        Path gguf = Files.writeString(tmp.resolve("a\u001b[2Jb\nc.gguf"), "x"), png = tmp.resolve("p.png");
        ImageIO.write(new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB), "png", png.toFile());
        Path bin = Files.copy(gguf, tmp.resolve("a\u001b[2Jb\nc.bin")), wav = tmp.resolve("a.wav");
        new Audio(new float[16000], new float[16000], 16000).writeWav(wav.toFile());
        // --force: no memory check, which would need the engine's library, before the line
        for (var argv : List.of(List.of("chat", gguf.toString(), "hello", "--force"), List.of("see", gguf.toString(), png.toString(), "--mmproj", gguf.toString(), "--force"),
                List.of("test", gguf.toString(), "--force"), List.of("speak", "hello", "--model", gguf.toString(), "--mmproj", gguf.toString(), "--out", tmp + "/o.wav", "--force"),
                List.of("transcribe", wav.toString(), "--model", bin.toString(), "--force"))) {
            var printed = new StringBuilder();
            var ps = new PrintStream(java.io.OutputStream.nullOutputStream()) {   // stops at the line, before the model would load
                @Override public void println(String s) { printed.append(s); throw new Main.Failure("stopped"); }
                @Override public PrintStream printf(String f, Object... a) { println(f.formatted(a)); return this; }
            };
            assertThrows(Main.Failure.class, () -> Main.run(argv.toArray(String[]::new), ps, ps), argv.get(0));
            assertTrue(printed.toString().contains("a?[2Jb?c."), argv.get(0) + ": " + printed);
            assertFalse(printed.toString().contains("\u001b"), argv.get(0));
        }
    }

    @Test
    void aModelsVoicesArePrintedWithoutWhatATerminalActsOn() {
        var e = assertThrows(Main.Failure.class, () -> Speak.voice("bob", List.of("a\u001b[2Jb", "c\nd"), "some.gguf"));
        assertEquals("some.gguf has no voice bob; its voices: a?[2Jb c?d", e.getMessage());
    }

    @Test
    void aServersLogIsALinePerRequestWhateverThePath() throws Exception {
        var hub = org.fornax4j.hub.FornaxHub.builder().cacheRoot(tmp.resolve("hub")).offline(true).build();
        var o = new java.io.PipedOutputStream();
        var lines = new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.PipedInputStream(o)));
        var ps = new PrintStream(err, true, StandardCharsets.UTF_8);
        var t = new Thread(() -> {
            // its own data directory: the server is left running, and would hold the shared one's lock (#939)
            try { Server.run(args(Set.of("port", "api-key", "data-dir"), "--port", "0", "--api-key", "", "--data-dir",
                    tmp.resolve("data").toString()), hub, new PrintStream(o, true), ps); }
            catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        });
        t.start();
        try (var s = new java.net.Socket("127.0.0.1", java.net.URI.create(lines.readLine()).getPort())) {
            s.setSoTimeout(10_000);
            s.getOutputStream().write("GET /a%0A%1B%5B2Jb HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            s.getInputStream().readAllBytes();
            for (int i = 0; i < 100 && !err.toString(StandardCharsets.UTF_8).contains("GET "); i++) Thread.sleep(50);   // logged after the reply
        } finally {
            t.interrupt();
            t.join();
        }
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("[fornax] GET /a??[2Jb "), err.toString());
    }

    @Test
    void loadIsOnRequestOrExplicit() {
        assertEquals(LocalRuntime.Loading.ON_REQUEST, Server.loading(args(Set.of("load"))), "the default");
        assertEquals(LocalRuntime.Loading.ON_REQUEST, Server.loading(args(Set.of("load"), "--load", "on-request")));
        assertEquals(LocalRuntime.Loading.EXPLICIT, Server.loading(args(Set.of("load"), "--load", "explicit")));
        assertEquals(LocalRuntime.Loading.EXPLICIT, Server.loading(args(Set.of("load"), "--load", " Explicit ")));
        for (String bad : List.of("on_request", "ondemand", ""))
            assertThrows(Args.UsageException.class, () -> Server.loading(args(Set.of("load"), "--load", bad)), bad);
    }

    /** {@code --require-plugin NAME[:POINT,...]}: repeatable, a name given again with both's points, checked as given. */
    @Test
    void requirePluginTakesANameAndItsPoints() {
        var opt = Set.of("require-plugin");
        assertEquals(Map.of(), Server.requirePlugins(args(opt), FornaxServer.builder()), "none by default");
        assertEquals(Map.of("rules", EnumSet.of(FornaxServer.Point.CALLER, FornaxServer.Point.DECISION,
                        FornaxServer.Point.RECORD), "models-list", EnumSet.noneOf(FornaxServer.Point.class)),
                Server.requirePlugins(args(opt, "--require-plugin", "rules:decision", "--require-plugin", "models-list",
                        "--require-plugin", "rules: Caller ,record"), FornaxServer.builder()));
        for (String bad : List.of("", ":decision", " :caller", "rules:", "rules:decision,", "rules:policy",
                "rules:caller;record", "Rules", "rules plugin:caller"))
            assertThrows(Args.UsageException.class, () -> Server.requirePlugins(args(opt, "--require-plugin", bad),
                    FornaxServer.builder()), bad);
        var e = assertThrows(Args.UsageException.class, () -> Server.requirePlugins(args(opt, "--require-plugin",
                "rules:policy"), FornaxServer.builder()));
        assertEquals("--require-plugin rules:policy: a point is caller, decision or record, not 'policy'", e.getMessage());
    }

    /** {@code --data-dir} wins over {@code FORNAX_DATA_DIR}; the platform's place is ServerDiscoveryTest's. */
    @Test
    void theDataDirOptionWinsOverFornaxDataDir() {
        assertEquals(tmp.resolve("d"), Server.dataDir(args(Set.of("data-dir"), "--data-dir", tmp.resolve("d").toString()),
                Map.of(Server.DATA_DIR_ENV, tmp.resolve("e").toString())::get));
    }

    /**
     * {@code --data-dir}'s default is {@code FORNAX_DATA_DIR}, unless blank, and else the shared server's (#1261), which
     * neither {@code XDG_DATA_HOME} nor {@code LOCALAPPDATA} moves.
     */
    @Test
    void theDataDirDefaultsToFornaxDataDir() {
        assertEquals(tmp.resolve("e"), Server.dataDir(args(Set.of("data-dir")), Map.of(Server.DATA_DIR_ENV, tmp.resolve("e").toString())::get));
        Map<String, String> env = Map.of(Server.DATA_DIR_ENV, " ", "XDG_DATA_HOME", tmp.resolve("x").toString(),
                "LOCALAPPDATA", tmp.resolve("x").toString());
        assertEquals(org.fornax4j.api.SharedLocations.resolve().dataDir(), Server.dataDir(args(Set.of("data-dir")), env::get),
                "blank: none; the shared server's, whatever the env given says");
    }

    /**
     * The plugins file: {@code --plugins}'s if given, else {@code plugins/plugins.properties} in the data directory when
     * it is there (a link that leads nowhere included, to be refused as unreadable rather than skipped), else none.
     */
    @Test
    void thePluginsFileIsInTheDataDirUnlessPluginsNamesOne() throws Exception {
        Path data = Files.createDirectories(tmp.resolve("data"));
        Path own = data.resolve("plugins").resolve("plugins.properties");
        assertNull(Server.pluginsFile(null, data), "none there: none loaded");
        assertNull(Server.pluginsFile(null, tmp.resolve("no-such-dir")));
        Path other = tmp.resolve("other.properties");
        assertEquals(other, Server.pluginsFile(other.toString(), data));
        Files.createDirectories(own.getParent());
        assertNull(Server.pluginsFile(null, data), "the folder alone: none loaded");
        Files.writeString(own, "# none yet\n");
        assertEquals(own, Server.pluginsFile(null, data));
        assertEquals(other, Server.pluginsFile(other.toString(), data), "--plugins wins over the data directory's");
        Files.delete(own);
        try { Files.createSymbolicLink(own, tmp.resolve("gone")); }
        catch (UnsupportedOperationException | java.io.IOException e) { return; }   // no links here (Windows without the right)
        assertEquals(own, Server.pluginsFile(null, data), "a link that leads nowhere is there, to be refused");
    }

    /**
     * A plugins folder the server's user can't search may hold a plugins file: it is taken as there, to be refused with
     * the reason, rather than skipped as if there were none.
     */
    @Test
    void aPluginsFileThatCantBeLookedForIsThere() throws Exception {
        assumeTrue(java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix"), "POSIX modes");
        assumeTrue(!"root".equals(System.getProperty("user.name")), "root searches any folder");
        Path data = Files.createDirectories(tmp.resolve("data"));
        Path folder = Files.createDirectories(data.resolve("plugins"));
        Files.writeString(folder.resolve("plugins.properties"), "# none yet\n");
        Files.setPosixFilePermissions(folder, java.nio.file.attribute.PosixFilePermissions.fromString("---------"));
        try {
            assertEquals(data.resolve(Server.DEFAULT_PLUGINS), Server.pluginsFile(null, data));
        } finally {
            Files.setPosixFilePermissions(folder, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        }
    }

    /**
     * {@code fornax server} reads the data directory's plugins file, and {@code --plugins FILE} in its place when given:
     * shown by a malformed one in each, which the server refuses before it starts, naming the file it read.
     */
    @Test
    void aServerReadsTheDataDirsPluginsFileUnlessPluginsNamesAnother() throws Exception {
        Path data = Files.createDirectories(tmp.resolve("data"));
        Path own = Files.createDirectories(data.resolve("plugins")).resolve("plugins.properties");
        Files.writeString(own, "nonsense = 1\n");
        Path other = Files.writeString(tmp.resolve("other.properties"), "more nonsense = 1\n");
        if (java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            // the server's user's alone, whatever the test's umask
            for (Path f : List.of(own, other))
                Files.setPosixFilePermissions(f, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            for (Path d : List.of(data, own.getParent()))
                Files.setPosixFilePermissions(d, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        }
        var hub = org.fornax4j.hub.FornaxHub.builder().cacheRoot(tmp.resolve("hub")).offline(true).build();
        var ps = new PrintStream(err, true, StandardCharsets.UTF_8);
        Set<String> options = Set.of("port", "api-key", "data-dir", "plugins");
        var e = assertThrows(IllegalArgumentException.class, () -> Server.run(args(options, "--port", "0", "--api-key", "",
                "--data-dir", data.toString()), hub, ps, ps));
        assertTrue(e.getMessage().startsWith("plugins file " + own + ": nonsense isn't a setting here"), e.getMessage());
        e = assertThrows(IllegalArgumentException.class, () -> Server.run(args(options, "--port", "0", "--api-key", "",
                "--data-dir", data.toString(), "--plugins", other.toString()), hub, ps, ps));
        assertTrue(e.getMessage().startsWith("plugins file " + other + ": more"), e.getMessage());
    }

    /**
     * {@code --voice-plugin NAME} reaches the server: its voice routes answer, under its key, that the plugin named
     * isn't running (none is loaded here); a blank name is refused before anything starts.
     */
    @Test
    void aServerStartedWithAVoicePluginServesTheVoiceRoutes() throws Exception {
        var hub = org.fornax4j.hub.FornaxHub.builder().cacheRoot(tmp.resolve("hub")).offline(true).build();
        var ps = new PrintStream(err, true, StandardCharsets.UTF_8);
        Set<String> options = Set.of("port", "api-key", "data-dir", "voice-plugin");
        var blank = assertThrows(Args.UsageException.class, () -> Server.run(args(options, "--port", "0", "--voice-plugin", " "),
                hub, ps, ps));
        assertEquals("--voice-plugin needs a plugin's name", blank.getMessage());
        Path data = Files.createDirectories(tmp.resolve("data"));
        var o = new java.io.PipedOutputStream();
        var lines = new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.PipedInputStream(o)));
        var t = new Thread(() -> {
            try { Server.run(args(options, "--port", "0", "--api-key", "sk-voice", "--data-dir", data.toString(),
                    "--voice-plugin", "voice"), hub, new PrintStream(o, true), ps); }
            catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        });
        t.start();
        try (var http = java.net.http.HttpClient.newHttpClient()) {
            var url = java.net.URI.create(lines.readLine()).resolve("/api/voice");
            var r = http.send(java.net.http.HttpRequest.newBuilder(url).header("Authorization", "Bearer sk-voice")
                    .timeout(java.time.Duration.ofSeconds(10)).build(), java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r.statusCode(), r.body());
            assertTrue(r.body().replace(" ", "").contains("\"available\":false") && r.body().contains("isn't running"), r.body());
        } finally {
            t.interrupt();
            t.join();
        }
    }

    /**
     * {@code --load explicit} reaches the server: its {@code /health} says so. And {@code --data-dir} does: a pin saved
     * there is tried at start, one for a model that isn't here logged and kept, and the server starts all the same.
     */
    @Test
    void aServerStartedWithLoadExplicitSaysSoInItsHealth() throws Exception {
        Path data = Files.createDirectories(tmp.resolve("data"));
        Files.writeString(data.resolve("pins.json"), "{\"pinned\": [\"no-such-model\"]}");
        var hub = org.fornax4j.hub.FornaxHub.builder().cacheRoot(tmp.resolve("hub")).offline(true).build();
        var o = new java.io.PipedOutputStream();
        var lines = new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.PipedInputStream(o)));
        var ps = new PrintStream(err, true, StandardCharsets.UTF_8);
        var t = new Thread(() -> {
            try { Server.run(args(Set.of("port", "api-key", "load", "data-dir"), "--port", "0", "--api-key", "", "--load",
                    "explicit", "--data-dir", data.toString()), hub, new PrintStream(o, true), ps); }
            catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        });
        t.start();
        try (var http = java.net.http.HttpClient.newHttpClient()) {
            var url = java.net.URI.create(lines.readLine()).resolve("/health");
            var r = http.send(java.net.http.HttpRequest.newBuilder(url).timeout(java.time.Duration.ofSeconds(10)).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, r.statusCode(), r.body());
            assertTrue(r.body().replace(" ", "").contains("\"load\":\"explicit\""), r.body());
            assertTrue(err.toString(StandardCharsets.UTF_8).contains("[fornax] not pinning no-such-model again"), err.toString());
            assertEquals("{\"pinned\": [\"no-such-model\"]}", Files.readString(data.resolve("pins.json")), "kept, as it was");
        } finally {
            t.interrupt();
            t.join();
        }
    }

    /**
     * A second {@code fornax server} for a data directory whose server is running exits with code 3, naming it, before
     * anything is downloaded or loaded (#939); the first one's server.json names it, and it takes the file's token as a
     * key beside its own.
     */
    @Test
    void aSecondServerForTheSameDataDirExitsWithCode3() throws Exception {
        Path data = Files.createDirectories(tmp.resolve("data"));
        var hub = org.fornax4j.hub.FornaxHub.builder().cacheRoot(tmp.resolve("hub")).offline(true).build();
        var o = new java.io.PipedOutputStream();
        var lines = new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.PipedInputStream(o)));
        var ps = new PrintStream(err, true, StandardCharsets.UTF_8);
        Set<String> options = Set.of("port", "api-key", "data-dir");
        var t = new Thread(() -> {
            try { Server.run(args(options, "--port", "0", "--api-key", "sk-first", "--data-dir", data.toString()), hub,
                    new PrintStream(o, true), ps); }
            catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
        });
        t.start();
        try (var http = java.net.http.HttpClient.newHttpClient()) {
            var url = java.net.URI.create(lines.readLine());
            var found = ServerDiscovery.read(ServerDiscovery.file(data)).orElseThrow();
            assertEquals(url.getPort(), found.port());
            assertEquals(ProcessHandle.current().pid(), found.pid());
            var health = http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(found.url() + "/health"))
                    .header("Authorization", "Bearer " + found.token().reveal()).timeout(java.time.Duration.ofSeconds(10)).build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(200, health.statusCode(), "the token is a key: " + health.body());
            assertFalse(err.toString(StandardCharsets.UTF_8).contains(found.token().reveal()), "the token isn't logged");

            var second = new ByteArrayOutputStream();
            var secondErr = new PrintStream(second, true, StandardCharsets.UTF_8);
            assertEquals(Server.ALREADY_RUNNING, Main.run(new String[]{"server", "--port", "0", "--data-dir", data.toString()},
                    () -> hub, secondErr, secondErr));
            assertEquals("fornax server: a Fornax4j server is already running at " + found.url() + " (pid "
                    + found.pid() + ")", second.toString(StandardCharsets.UTF_8).strip());
        } finally {
            t.interrupt();
            t.join();
        }
    }

    @Test
    void aListOfVoicesIsALineEach() {
        var ps = new PrintStream(err, true, StandardCharsets.UTF_8);
        var list = new ByteArrayOutputStream();
        Speak.list(List.of("a\u001b[2Jb", "c\nd"), "some.gguf", new PrintStream(list, true, StandardCharsets.UTF_8), ps);
        assertEquals(List.of("a?[2Jb", "c?d"), list.toString(StandardCharsets.UTF_8).lines().toList());
        Speak.list(List.of(), "x\u001b.gguf", ps, ps);
        assertEquals("[fornax] x?.gguf has no predefined voices", err.toString(StandardCharsets.UTF_8).strip());
    }

    /** The done line says how a speed was made, and nothing at the model's own pace. */
    @Test void speakNamesHowTheSpeedWasMade() {
        assertEquals("", Speak.speedNote(1, org.fornax4j.api.SpeedMethod.OWN));
        assertEquals(", speed 1.15 (the model's own pacing)", Speak.speedNote(1.15f, org.fornax4j.api.SpeedMethod.NATIVE));
        assertEquals(", speed 0.5 (stretched)", Speak.speedNote(0.5f, org.fornax4j.api.SpeedMethod.STRETCH));
    }
}
