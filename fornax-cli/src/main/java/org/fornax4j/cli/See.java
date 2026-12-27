package org.fornax4j.cli;

import org.fornax4j.cli.Args.UsageException;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.llama.LlamaModel;
import org.fornax4j.llama.LlamaModel.Message;

import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/** {@code fornax see}: asks a vision language model about an image, the reply streamed as in {@code fornax chat}. */
final class See {
    static final Set<String> OPTIONS = Set.copyOf(Stream.concat(Chat.OPTIONS.stream(), Stream.of("mmproj")).toList());
    static final Set<String> FLAGS = Chat.FLAGS;
    static final String QUESTION = "Describe this image.";
    /** OCRia-1's question when none is given: its model card's prompt's opening instruction. */
    static final String TRANSCRIBE = "Transcribe this page in markdown.";

    static final String USAGE = """
            usage: fornax see <model> <image> ["question"] [options]

            Asks a vision language model about an image (PNG, JPEG, BMP or GIF) and streams its answer.
            The question defaults to "%s" ("OCR:" for paddleocr-vl, "Text Recognition:" for glm-ocr, none
            for lightonocr-2-1b, which reads the page alone; for ocria-1, "%s", and thinking is always off
            for ocria-1, which needs it so).
            <model> is a vision alias (%s), or a GGUF by org/name:TAG or path
            with its --mmproj. A model that isn't downloaded yet is pulled first.

              --mmproj M           the model's vision encoder, by org/name:file.gguf or path (an alias brings its own)
              --system TEXT        system prompt
              --max-tokens N       default 1024; 0 = until the model stops or the context fills
              --temperature T      default 0.7; 0 is greedy
              --seed N             default random
              --ctx N              context size in tokens, the image's included (default 8192; 0 = the model's own)
              --gpu-layers N       layers to offload (default -1 = all)
              --think              show the model's reasoning, between <think> tags (and let Qwen3.5 reason, which
                                   it doesn't by default, as it can reason until --max-tokens runs out)
              --no-think           answer without reasoning (Qwen3.5, Qwen3's hybrids; others ignore it)
              --effort E           low, medium or high: how long the model reasons, where its chat template takes
                                   that (gpt-oss's does; others ignore it)
              --frequency-penalty F
                                   from -2 to 2: above 0 the model repeats itself less (default none, or the model's
                                   own: MedGemma's is 0.3, which ends its lists; 0 turns it off)
              --force              load it even if it looks too big for the memory there is""".formatted(QUESTION, TRANSCRIBE,
            Models.ids(Kind.VISION));

    static int run(Args a, FornaxHub hub, PrintStream out, PrintStream err) throws IOException {
        String spec = a.positional(0), image = a.positional(1);
        if (spec == null) throw new UsageException("which model? " + Models.kinds(Kind.VISION));
        if (image == null) throw new UsageException("which image?");
        String question = String.join(" ", a.rest(2)).strip();
        LlamaModel.Image picture = read(Path.of(image));
        var given = Chat.options(a);   // a bad option is refused before a download
        String mmprojSpec = a.option("mmproj", null);
        if (mmprojSpec == null && Models.withoutMmproj(spec))
            throw new UsageException(spec + " needs its mmproj (the vision encoder): --mmproj org/name:mmproj-file.gguf or a path");
        var m = Models.fetch(spec, Kind.VISION, "see", true, hub, err, Main.terminal());
        String alias = m.set() == null ? null : m.set().id();
        var o = options(given, alias, a.has("think"));
        Path mmproj = mmprojSpec != null ? Models.fetch(mmprojSpec, Kind.VISION, "see --mmproj", true, hub, err, Main.terminal()).file("gguf")
                : m.file("mmproj");

        Fit.llama(a, m.file("gguf"), mmproj, a.intOption("gpu-layers", -1), a.intOption("ctx", 8192), err);
        err.println("[fornax] loading " + Fmt.name(m.file("gguf").toString()));
        long t0 = System.nanoTime();
        try (var model = new LlamaModel(m.file("gguf").toString(), mmproj.toString(), a.intOption("gpu-layers", -1), a.intOption("ctx", 8192))) {
            err.printf(Locale.ROOT, "[fornax] loaded in %s%n", Fmt.seconds((System.nanoTime() - t0) / 1e9));
            List<Message> history = new ArrayList<>();
            if (a.option("system", null) != null) history.add(Message.system(a.option("system", null)));
            history.add(Message.user(question.isEmpty() ? question(alias) : question, picture));
            Chat.reply(Chat.Model.of(model), history, o, a.has("think"), out, err);
        }
        return 0;
    }

    /**
     * The question when none is given: PaddleOCR-VL is trained to read text out ("OCR:"), GLM-OCR the same with its
     * own task prompt ("Text Recognition:"), LightOnOCR-2 from the page alone (no text), OCRia-1 to transcribe the page,
     * the others to describe.
     */
    static String question(String alias) {
        if (alias != null && alias.startsWith("paddleocr")) return "OCR:";
        if ("glm-ocr".equals(alias)) return GLM_OCR_TEXT;
        if ("lightonocr-2-1b".equals(alias)) return "";
        return isOcria(alias) ? TRANSCRIBE : QUESTION;
    }

    /** GLM-OCR's task prompt for a page's text, as its model card gives it. */
    static final String GLM_OCR_TEXT = "Text Recognition:";

    static boolean isOcria(String alias) { return "ocria-1".equals(alias); }

    /** The options given, for this catalogue model: {@link Chat#forModel}. */
    static LlamaModel.Options options(LlamaModel.Options given, String alias, boolean think) {
        return Chat.forModel(given, alias, think);
    }

    private static LlamaModel.Image read(Path file) {
        if (!Files.isRegularFile(file)) throw new Main.Failure("no such image: " + file);
        try { return LlamaModel.Image.read(file); }
        catch (UncheckedIOException e) { throw new Main.Failure(file + ": " + e.getCause().getMessage()); }
        catch (IllegalArgumentException e) { throw new Main.Failure(file + " isn't an image Java can read (PNG, JPEG, BMP or GIF)"); }
    }
}
