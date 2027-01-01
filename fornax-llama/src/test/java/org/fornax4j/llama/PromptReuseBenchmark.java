package org.fornax4j.llama;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Time to the first token for #1043's table, each a chat with {@code max_tokens} 1: a long prompt (a system prompt of
 * facts, and tools), the same again, the same plus two short messages (as a tool round adds), the same system prompt
 * and tools with another question (a separate request, as a voice app's next turn), and a short, unrelated prompt:
 * {@code ./gradlew :fornax-llama:promptReuseBench --args='model.gguf [rounds] [library] [facts] [context]'}. The table
 * gives each request's median over the rounds; a round starts with the short prompt, so its long one is read whole.
 * A library file given (not "-") is loaded instead of the built one, to time another build; facts (140: about 2,500
 * tokens on Qwen3) sizes the system prompt, and context (8192) the model's.
 */
public final class PromptReuseBenchmark {
    public static void main(String[] args) {
        int rounds = args.length > 1 ? Integer.parseInt(args[1]) : 5;
        if (args.length > 2 && !args[2].equals("-")) System.setProperty("fornax.fornax_llama.lib", args[2]);
        int facts = args.length > 3 ? Integer.parseInt(args[3]) : 140, context = args.length > 4 ? Integer.parseInt(args[4]) : 8192;
        String system = PromptReuseIT.facts(facts, -1), q = "Where does the blue lynx number 7 live?";
        String[] names = {"the long prompt", "the same prompt again", "the same plus two short messages",
                "the same system prompt and tools, another question", "a short, unrelated prompt"};
        String[] requests = {
                request(PromptReuseIT.messages(system, q), true),
                request(PromptReuseIT.messages(system, q), true),
                request(PromptReuseIT.messages(system, q, "It lives in Hobart.", "And the red otter number 0?"), true),
                request(PromptReuseIT.messages(system, "Book me a visit to the amber otter number 15."), true),
                request(PromptReuseIT.messages("You are terse.", "Name a prime number."), false)};
        double[][] ms = new double[names.length][rounds];
        int[] prompt = new int[names.length], cached = new int[names.length];
        try (LlamaModel m = new LlamaModel(args[0], null, -1, context)) {
            m.chatJson(requests[4], null);   // warm-up
            for (int r = 0; r < rounds; r++) {
                m.chatJson(requests[4], null);   // so that the long prompt is read whole
                for (int i = 0; i < names.length; i++) {
                    long t0 = System.nanoTime();
                    Object reply = Json.parse(m.chatJson(requests[i], null));
                    ms[i][r] = (System.nanoTime() - t0) / 1e6;
                    prompt[i] = ((Number) Json.get(reply, "usage", "prompt_tokens")).intValue();
                    Object c = Json.get(reply, "usage", "prompt_tokens_details", "cached_tokens");
                    cached[i] = c instanceof Number n ? n.intValue() : -1;   // -1: a build before #1043
                }
            }
        }
        System.out.printf("| Request | Prompt tokens | Kept | Time to the first token (median of %d) | Prompt tokens read a second |%n"
                + "|---|---|---|---|---|%n", rounds);
        for (int i = 0; i < names.length; i++) {
            double[] s = ms[i].clone();
            Arrays.sort(s);
            double median = s[rounds / 2];
            int read = prompt[i] - Math.max(cached[i], 0);
            System.out.printf("| %s | %d | %s | %.0f ms %s | %.0f |%n", names[i], prompt[i], cached[i] < 0 ? "n/a" : cached[i],
                    median, Arrays.toString(Arrays.stream(ms[i]).mapToLong(Math::round).toArray()), read / (median / 1000));
        }
    }

    static String request(List<Map<String, Object>> messages, boolean tools) {
        return tools
                ? org.fornax4j.api.internal.Json.write(Map.of("messages", messages, "tools", PromptReuseIT.tools(),
                        "temperature", 0, "max_tokens", 1, "enable_thinking", false))
                : org.fornax4j.api.internal.Json.write(Map.of("messages", messages, "temperature", 0, "max_tokens", 1,
                        "enable_thinking", false));
    }
}
