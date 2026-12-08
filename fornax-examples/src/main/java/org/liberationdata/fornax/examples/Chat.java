package org.liberationdata.fornax.examples;

import org.liberationdata.fornax.HfCache;
import org.liberationdata.fornax.llama.LlamaModel;
import org.liberationdata.fornax.llama.LlamaModel.Message;
import org.liberationdata.fornax.llama.LlamaModel.Options;

import java.util.List;

/**
 * Streams a chat reply from a GGUF model. Usage: Chat ["prompt"] [-Dmodel=/path/to/model.gguf]
 * Default model: {@code fornax pull qwen3-4b} (when it's missing, {@link org.liberationdata.fornax.HfCache#require}'s error names the command that fetches it)
 */
public class Chat {
    public static void main(String[] args) {
        String prompt = args.length > 0 ? String.join(" ", args)
                : "Give me five country song titles about a robot with a honky-tonk heart. Just the list.";
        String model = System.getProperty("model", HfCache.require("unsloth/Qwen3-4B-Instruct-2507-GGUF",
                "Qwen3-4B-Instruct-2507-Q4_K_M.gguf").toString());
        long t0 = System.nanoTime();
        try (var llm = new LlamaModel(model)) {
            System.out.printf("[fornax] loaded %s in %.1fs%n", model, (System.nanoTime() - t0) / 1e9);
            long g0 = System.nanoTime();
            var r = llm.chat(List.of(Message.user(prompt)), Options.DEFAULT, System.out::print);
            double s = (System.nanoTime() - g0) / 1e9;
            System.out.printf("%n[fornax] %d prompt + %d generated tokens in %.1fs (%.1f tok/s)%n",
                    r.promptTokens(), r.generatedTokens(), s, r.generatedTokens() / s);
        }
    }
}
