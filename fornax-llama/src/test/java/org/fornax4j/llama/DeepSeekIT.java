package org.fornax4j.llama;

import org.fornax4j.Models;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.fornax4j.HfCache;
import org.fornax4j.api.Capability;
import org.fornax4j.hub.ModelSet.Source;
import org.fornax4j.llama.LlamaModel.Message;
import org.fornax4j.llama.LlamaModel.Options;
import org.fornax4j.llama.LlamaModel.Weights;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * DeepSeek's models (#470): the catalogue's three DeepSeek-R1 distills, and DeepSeek-V2-Lite-Chat, a 16B mixture of
 * experts on llama.cpp's {@code deepseek2} architecture, the one DeepSeek-V3 and R1 run on, at a size that fits. Each
 * answers as llama.cpp's own llama-server does ({@link ChatReference}), lists the traits its template has, and does
 * what those traits say. Each model is skipped unless it is in the Hugging Face cache and the native library is built.
 */
class DeepSeekIT {
    static final Options GREEDY = Options.DEFAULT.withTemperature(0);
    static final List<Message> SUM = List.of(Message.user("What is 17 + 25? Reply with just the number."));
    static final int LONG_CONTEXT = 16384;

    /** A note of a pass code, then about 12,000 tokens of a log that doesn't mention it, then the question. */
    static String longPrompt() {
        var s = new StringBuilder("Note: the pass code for the north gate is 7319.\n\n");
        for (int i = 1; i <= 400; i++)
            s.append("Entry ").append(i).append(": the kiln was loaded with ").append(i % 17 + 3)
                    .append(" pots, fired for ").append(i % 5 + 8).append(" hours and unloaded after cooling overnight.\n");
        return s.append("\nWhat is the pass code for the north gate? Reply with just the code.").toString();
    }

    /** One model, loaded once for its tests. */
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    abstract static class OneModel {
        LlamaModel model;
        Path gguf;

        /** Its reference's name, {@code chat/<name>.txt}. */
        abstract String name();

        /** Its GGUF in the cache; skips the tests when it isn't there. */
        abstract Path gguf();

        /** The traits its template gives it, as {@code /v1/models} lists them. */
        abstract Set<Capability> traits();

        /** The context it is loaded with. */
        int context() { return 4096; }

        @BeforeAll
        void load() {
            gguf = gguf();
            model = new LlamaModel(gguf.toString(), -1, context());
        }

        @AfterAll
        void close() { if (model != null) model.close(); }

        @Test void answersAsLlamaServerDoes() { ChatReference.check(name(), model); }

        @Test void listsTheTraitsItsTemplateHas() { assertEquals(traits(), ChatTemplates.SHARED.traits(gguf)); }
    }

    /** A distill of DeepSeek-R1: it reasons before it answers, and the reasoning comes apart from the answer. */
    abstract static class Distill extends OneModel {
        abstract Weights weights();

        @Override String name() { return weights().name().toLowerCase(Locale.ROOT).replace('_', '-'); }

        @Override Path gguf() {
            return ChatTemplatesIT.cached(weights().repo, weights().modelFile);   // the native library and the file, or skip
        }

        @Test void reasonsApartFromItsAnswer() {
            var answer = new StringBuilder();
            var reasoning = new StringBuilder();
            var r = model.chat(SUM, GREEDY.withMaxTokens(2048), answer::append, reasoning::append);
            System.out.printf("%s: %d tokens%n  reasoning: %s%n  answer: %s%n", name(), r.generatedTokens(), r.reasoning(), r.text());
            assertFalse(r.reasoning().isBlank(), "no reasoning: " + r);
            assertFalse(r.text().contains("<think>") || r.text().contains("</think>"), r.text());
            assertTrue(r.text().contains("42"), r.text());
            assertFalse(answer.isEmpty() || reasoning.isEmpty(), r.toString());
            // streamed apart as they came; the parser holds back a partial tag at the very end, which only the result has
            assertTrue(r.reasoning().strip().startsWith(reasoning.toString().strip()), reasoning + " / " + r.reasoning());
            assertTrue(r.text().strip().startsWith(answer.toString().strip()), answer + " / " + r.text());
        }

        /**
         * Its template has no switch for reasoning and takes no effort, so neither {@code withThinking(false)} nor a
         * reasoning effort stops it reasoning first: it is what these models are for.
         */
        @Test void reasonsWhateverThinkingAndEffortSay() {
            var r = model.chat(SUM, GREEDY.withMaxTokens(2048).withThinking(false).withReasoningEffort("low"));
            System.out.printf("%s, thinking off and effort low: %d tokens, %s%n", name(), r.generatedTokens(), r.text());
            assertFalse(r.reasoning().isBlank(), "no reasoning: " + r);
            assertTrue(r.text().contains("42"), r.text());
        }

        /** It reasons, then calls get_weather for Paris: in its template's own format, or the generic one where it has none. */
        @Test void callsTheToolAQuestionNeeds() {
            Object r = Json.parse(model.chatJson(GenericToolsIT.WEATHER.formatted(2048), null));
            System.out.println(name() + " tools: " + r);
            assertEquals("tool_calls", Json.get(r, "finish_reason"), String.valueOf(r));
            assertEquals("get_weather", Json.get(r, "message", "tool_calls", 0, "function", "name"));
            String city = (String) Json.get(Json.parse((String) Json.get(r, "message", "tool_calls", 0, "function", "arguments")),
                    "city");
            // on the CPU alone the 8B model writes it "paris": the city is checked there, not its case (#646)
            if (ChatReference.cpuOnly()) assertTrue(city.equalsIgnoreCase("Paris"), city);
            else assertEquals("Paris", city);
        }
    }

    @Models("deepseek-r1-8b")
    @Nested class R1Qwen3_8B extends Distill {
        @Override Weights weights() { return Weights.DEEPSEEK_R1_8B; }
        @Override Set<Capability> traits() { return Set.of(Capability.TOOLS, Capability.THINKING); }
    }

    @Models("deepseek-r1-14b")
    @Nested class R1DistillQwen14B extends Distill {
        @Override Weights weights() { return Weights.DEEPSEEK_R1_14B; }
        /** Its template takes tools but has no format for a call, so they go through the generic one. */
        @Override Set<Capability> traits() { return Set.of(Capability.TOOLS, Capability.GENERIC_TOOLS, Capability.THINKING); }
    }

    @Models("deepseek-r1-32b")
    @Nested class R1DistillQwen32B extends Distill {
        @Override Weights weights() { return Weights.DEEPSEEK_R1_32B; }
        /** Its template takes tools but has no format for a call, so they go through the generic one. */
        @Override Set<Capability> traits() { return Set.of(Capability.TOOLS, Capability.GENERIC_TOOLS, Capability.THINKING); }
    }

    /**
     * DeepSeek-V2-Lite-Chat, a test model rather than a catalogue one: second-state's Q4_K_M GGUF, pinned at a commit
     * with its hash, as {@code scripts/test-models.sh} downloads it.
     */
    @Models("second-state/DeepSeek-V2-Lite-Chat-GGUF/DeepSeek-V2-Lite-Chat-Q4_K_M.gguf@fbba16c9ee1ba016b0ab083938acb7be061f970f")
    @Nested class V2LiteChat extends OneModel {
        static final Source PINNED = new Source("second-state/DeepSeek-V2-Lite-Chat-GGUF", "DeepSeek-V2-Lite-Chat-Q4_K_M.gguf",
                "fbba16c9ee1ba016b0ab083938acb7be061f970f", "30b4fb4ab1fbe1c6a827303ea898296c9faf8f54d6cdf8b9fbdda7a7ebfb292a");

        @Override String name() { return "deepseek-v2-lite-chat"; }

        @Override Path gguf() {
            ChatTemplatesIT.cached(PINNED.repo(), PINNED.file());   // the native library and the file, or skip
            var p = HfCache.find(PINNED);
            assumeTrue(p.isPresent(), "not at its pinned commit: " + HfCache.downloadCommand(PINNED));
            return p.get();
        }
        @Override Set<Capability> traits() { return Set.of(Capability.TOOLS, Capability.GENERIC_TOOLS); }
        @Override int context() { return LONG_CONTEXT; }

        @Test void callsToolsThroughTheGenericFormat() { GenericToolsIT.assertCallsTheToolAndCutOffFails(model); }

        /** A fact near the start of a ~12,000-token prompt, read back from its 16,384-token context. */
        @Test void findsAFactFarBackInALongContext() {
            var r = model.chat(List.of(Message.user(longPrompt())), GREEDY.withMaxTokens(32));
            System.out.printf("deepseek-v2-lite-chat, %d prompt tokens: %s%n", r.promptTokens(), r.text());
            assertTrue(r.promptTokens() > 11_000, "prompt tokens: " + r.promptTokens());
            assertTrue(r.text().contains("7319"), r.text());
        }

        /**
         * This GGUF predates llama.cpp's split of DeepSeek's attention into MLA's compressed cache, so llama.cpp caches
         * full keys and values, as for any other attention: 27 layers, 16 heads, keys of 192 and values of 128, F16.
         * The memory check counts that much.
         */
        @Test void countsFullKeysAndValuesInItsKvCache() {
            assertEquals(27L * 16 * (192 + 128) * 2 * LONG_CONTEXT, LlamaModel.kvCacheBytes(gguf.toString(), LONG_CONTEXT));
        }
    }
}
