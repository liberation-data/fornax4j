package org.fornax4j.cli;

import org.fornax4j.hub.ModelSet.Kind;

import org.fornax4j.cli.Args.UsageException;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.jitllm.JitLlmModel;
import org.fornax4j.llama.LlamaModel;
import org.fornax4j.llama.LlamaModel.Message;
import org.fornax4j.llama.LlamaModel.Options;
import org.fornax4j.llama.LlamaModel.Result;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.util.ArrayList;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

/** {@code fornax chat}: one-shot or interactive streaming chat with a GGUF model. */
final class Chat {
    static final Set<String> OPTIONS = Set.of("system", "max-tokens", "temperature", "seed", "ctx", "gpu-layers", "engine", "effort",
            "frequency-penalty");
    static final Set<String> FLAGS = Set.of("think", "no-think", Fit.FLAG, Fit.NO_FULL_WINDOW_CACHE);

    static final String USAGE = """
            usage: fornax chat <model> ["prompt"] [options]

            With a prompt, prints one reply. Without one, chats interactively (/reset clears the history,
            /exit or Ctrl-D quits); with stdin redirected, the whole of stdin is the prompt.

            <model> is a .gguf path, an alias (qwen3-4b, or a vision model's), org/name[@REV]:TAG (a quant such as
            Q4_K_M), org/name:file.gguf or org/name. One that isn't in the Hugging Face cache yet is downloaded first,
            with fornax pull's progress line.

            A reasoning model's reasoning (Qwen3's <think> blocks, gpt-oss's analysis) is hidden; --think shows it, and
            --no-think asks the model not to reason at all, where its chat template can turn that off.

              --system TEXT        system prompt
              --max-tokens N       per reply (default 1024; 0 = until the model stops or the context fills)
              --temperature T      default 0.7; 0 is greedy
              --seed N             default random
              --ctx N              context size in tokens (default 8192; 0 = the model's own)
              --gpu-layers N       layers to offload (default -1 = all; llama.cpp only, refused with jitllm)
              --engine E           llama.cpp (default) or jitllm, a Java engine on the GPU through TornadoVM
                                   (needs TORNADOVM_HOME; language models only, no images)
              --think              show the model's reasoning, between <think> tags (and let Qwen3.5 reason, which
                                   it doesn't by default, as it can reason until --max-tokens runs out)
              --no-think           answer without reasoning (Qwen3.5, Qwen3's hybrids; others ignore it)
              --effort E           low, medium or high: how long gpt-oss reasons (default its own, medium; llama.cpp
                                   only, refused with jitllm)
              --frequency-penalty F
                                   from -2 to 2: above 0 the model repeats itself less (default none, or the model's
                                   own: MedGemma's is 0.3; 0 turns it off; llama.cpp only, refused with jitllm)
              --no-full-window-cache
                                   give a sliding-window model (gpt-oss, Gemma 2 to 4) a window cache of the window's
                                   size, not its context's: less memory, but each turn reads the whole conversation
                                   again, where with the full cache (the default) it reads only what is new
              --force              load it even if it looks too big for the memory there is""";

    static Options options(Args a) {
        Double penalty = a.option("frequency-penalty", null) == null ? null : a.doubleOption("frequency-penalty", 0);
        if (penalty != null && !(Math.abs(penalty) <= org.fornax4j.api.internal.Requests.MAX_PENALTY))
            throw new UsageException("--frequency-penalty is from -2 to 2, not " + a.option("frequency-penalty", null));
        try {
            return new Options(a.intOption("max-tokens", 1024), a.floatOption("temperature", 0.7f),
                    Options.DEFAULT.topP(), Options.DEFAULT.minP(), a.intOption("seed", -1), !a.has("no-think"),
                    a.option("effort", null), penalty);
        } catch (IllegalArgumentException e) {
            throw new UsageException("--effort is low, medium or high, not " + a.option("effort", null));
        }
    }

    /**
     * The options for a catalogue model: thinking off where it is better off by default ({@link
     * ModelCatalog#thinksTooLong}) unless --think asks for the reasoning, and always for OCRia-1, which writes the page
     * twice with it on (in its think block, then again); and the model's own frequency penalty (MedGemma's) where
     * --frequency-penalty gives none ({@link ModelCatalog#chatDefaults}), as the runtime gives it a chat in-process or
     * on a server: a reply here is free text, never constrained. alias is the set's id, or null for a GGUF by path or
     * reference. On llama.cpp: {@link #forModel(Options, String, boolean, Engine)}.
     */
    static Options forModel(Options given, String alias, boolean think) { return forModel(given, alias, think, Engine.LLAMA_CPP); }

    /**
     * {@link #forModel(Options, String, boolean)} for a model run on {@code engine}: a model's own frequency penalty
     * only where the engine takes one (llama.cpp), as a catalogue default is never a reason to refuse a chat; jitllm,
     * which samples with temperature and top-p alone, gets none, and refuses --frequency-penalty itself.
     */
    static Options forModel(Options given, String alias, boolean think, Engine engine) {
        Options o = "ocria-1".equals(alias) || ModelCatalog.thinksTooLong(alias) && !think ? given.withThinking(false) : given;
        var defaults = engine == Engine.JITLLM ? ModelSet.ChatDefaults.NONE : ModelCatalog.chatDefaults(alias);
        Double penalty = defaults.frequencyPenalty(o.frequencyPenalty(), false);
        return penalty == null ? o : o.withFrequencyPenalty(penalty);
    }

    static int run(Args a, FornaxHub hub, BufferedReader in, PrintStream out, PrintStream err) throws IOException {
        String spec = a.positional(0);
        if (spec == null) throw new UsageException("which model? (see fornax list)");
        Engine engine = engine(a);
        if (engine == Engine.JITLLM && a.option("gpu-layers", null) != null)
            throw new UsageException("--gpu-layers is for llama.cpp; jitllm runs every layer on the GPU");
        if (engine == Engine.JITLLM && a.option("effort", null) != null)
            throw new UsageException("--effort is for llama.cpp; jitllm doesn't pass a reasoning effort on");
        if (engine == Engine.JITLLM && a.option("frequency-penalty", null) != null)
            throw new UsageException("--frequency-penalty is for llama.cpp; jitllm samples with temperature and top-p alone");
        // jitllm runs language models only: a vision model is refused first, then a missing SDK, both before any
        // download
        var kinds = engine == Engine.JITLLM ? java.util.EnumSet.of(Kind.CHAT)
                : java.util.EnumSet.of(Kind.CHAT, Kind.VISION);
        if (engine == Engine.JITLLM) {
            Models.checkKind(spec, kinds, "chat", true);
            try { JitLlmModel.checkRuntime(); }
            catch (IllegalStateException e) { throw new Main.Failure(e.getMessage()); }
        }
        // downloaded first when it isn't in the cache; a model of another kind is refused before that
        Options given = options(a);   // a bad option is refused before a download
        var fetched = Models.fetch(spec, kinds, "chat", true, hub, err, Main.terminal());
        Path gguf = fetched.file("gguf");
        String prompt = String.join(" ", a.rest(1));
        boolean interactive = prompt.isBlank() && Main.terminal();
        if (prompt.isBlank() && !interactive) {
            prompt = readAll(in);
            if (prompt.isBlank()) throw new UsageException("no prompt (give one, or pipe it on stdin)");
        }
        String system = a.option("system", null);
        boolean think = a.has("think");
        Options o = forModel(given, fetched.set() == null ? null : fetched.set().id(), think, engine);

        boolean fullWindowCache = !a.has(Fit.NO_FULL_WINDOW_CACHE);
        if (engine != Engine.JITLLM)
            Fit.llama(a, gguf, null, a.intOption("gpu-layers", -1), a.intOption("ctx", 8192), fullWindowCache, err);
        err.println("[fornax] loading " + Fmt.name(gguf.toString()));
        long t0 = System.nanoTime();
        try (var model = engine.load(gguf.toString(), a.intOption("gpu-layers", -1), a.intOption("ctx", 8192), fullWindowCache)) {
            err.printf(Locale.ROOT, "[fornax] loaded in %s%n", Fmt.seconds((System.nanoTime() - t0) / 1e9));
            List<Message> history = new ArrayList<>();
            if (system != null) history.add(Message.system(system));
            if (!interactive) {
                history.add(Message.user(prompt));
                reply(model, history, o, think, out, err);
                return 0;
            }
            err.println("[fornax] chatting with " + Fmt.name(spec) + ". /reset clears the history, /exit quits.");
            while (true) {
                out.print("> ");
                out.flush();
                String line = in.readLine();
                if (line == null) { out.println(); return 0; }
                line = line.strip();
                if (line.isEmpty()) continue;
                if (line.equals("/exit") || line.equals("/quit")) return 0;
                if (line.equals("/reset")) {
                    history.subList(system != null ? 1 : 0, history.size()).clear();
                    err.println("[fornax] history cleared");
                    continue;
                }
                history.add(Message.user(line));
                history.add(Message.assistant(reply(model, history, o, think, out, err)));
            }
        }
    }

    /**
     * Streams one reply to {@code out}: the answer, and with {@code think} the model's reasoning before it, between
     * {@code <think>} tags; its token rate to {@code err}. Returns the answer, for the history. The engine keeps the
     * reasoning out of the answer (LlamaModel's chat), so there is nothing to filter.
     */
    static String reply(Model model, List<Message> history, Options o, boolean think, PrintStream out, PrintStream err) {
        long g0 = System.nanoTime();
        boolean[] inThink = {false};
        Consumer<String> answer = piece -> {
            if (inThink[0]) { out.print("\n</think>\n\n"); inThink[0] = false; }
            out.print(piece);
            out.flush();
        };
        Consumer<String> reasoning = !think ? null : piece -> {
            if (!inThink[0]) { out.print("<think>\n"); inThink[0] = true; }
            out.print(piece);
            out.flush();
        };
        var r = model.chat(history, o, answer, reasoning);
        if (inThink[0]) out.print("\n</think>");
        double s = (System.nanoTime() - g0) / 1e9;
        out.println();
        err.printf(Locale.ROOT, "[fornax] %d prompt + %d generated tokens in %s (%.1f tok/s)%n",
                r.promptTokens(), r.generatedTokens(), Fmt.seconds(s), r.generatedTokens() / s);
        if (!think && r.text().isBlank() && !r.reasoning().isBlank())
            err.println("[fornax] the reply was all reasoning, which is hidden: raise --max-tokens, or pass --think to see it");
        return r.text().strip();
    }

    /** A loaded language model, whichever engine runs it. */
    interface Model extends AutoCloseable {
        /** The answer to {@code onPiece}, the reasoning apart to {@code onReasoning} (if any), as LlamaModel's chat. */
        Result chat(List<Message> messages, Options o, Consumer<String> onPiece, Consumer<String> onReasoning);
        @Override void close();

        static Model of(LlamaModel m) {
            return new Model() {
                public Result chat(List<Message> messages, Options o, Consumer<String> p, Consumer<String> r) {
                    return m.chat(messages, o, p, r);
                }
                public void close() { m.close(); }
            };
        }

        static Model of(JitLlmModel m) {
            return new Model() {
                public Result chat(List<Message> messages, Options o, Consumer<String> p, Consumer<String> r) {
                    return m.chat(messages, o, p, r);
                }
                public void close() { m.close(); }
            };
        }
    }

    /** What runs the model: --engine. */
    enum Engine {
        LLAMA_CPP, JITLLM;

        Model load(String gguf, int gpuLayers, int ctx, boolean fullWindowCache) {
            return this == JITLLM ? Model.of(new JitLlmModel(gguf, ctx))
                    : Model.of(new LlamaModel(gguf, null, gpuLayers, ctx, 1, fullWindowCache));
        }
    }

    static Engine engine(Args a) {
        String e = a.option("engine", "llama.cpp").strip().toLowerCase(Locale.ROOT);
        return switch (e) {
            case "llama.cpp", "llamacpp", "llama" -> Engine.LLAMA_CPP;
            case "jitllm" -> Engine.JITLLM;
            default -> throw new UsageException("--engine must be llama.cpp or jitllm, not " + e);
        };
    }

    static String readAll(BufferedReader in) throws IOException {
        StringBuilder b = new StringBuilder();
        for (String line; (line = in.readLine()) != null; ) b.append(line).append('\n');
        return b.toString().strip();
    }
}
