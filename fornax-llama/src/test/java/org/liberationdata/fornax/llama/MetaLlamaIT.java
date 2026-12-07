package org.liberationdata.fornax.llama;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.llama.LlamaModel.Image;
import org.liberationdata.fornax.llama.LlamaModel.Message;
import org.liberationdata.fornax.llama.LlamaModel.Options;
import org.liberationdata.fornax.llama.LlamaModel.Weights;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Meta's Llama models in the catalogue (#469): Llama 3.2 3B, Llama 3.1 8B and Llama 4 Scout. Each answers as
 * llama.cpp's own llama-server does ({@link ChatReference}), lists the traits its template has, and calls a tool in
 * its template's own format, except Scout, whose call fails as it does in llama-server; Scout also names what is in a
 * picture. Each is skipped unless all its files are in the
 * Hugging Face cache and the native library is built.
 */
class MetaLlamaIT {

    /** One model, loaded once for its tests. */
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    abstract static class OneModel {
        LlamaModel model;

        abstract Weights weights();

        @BeforeAll
        void load() {
            Weights w = weights();
            ChatTemplatesIT.cached(w.repo, w.modelFile);   // the native library and the file, or skip
            assumeTrue(w.downloaded(), "not all its files downloaded: " + w.downloadCommand());
            model = new LlamaModel(w, -1, 4096);
        }

        @AfterAll
        void close() { if (model != null) model.close(); }

        String name() { return weights().name().toLowerCase(Locale.ROOT).replace('_', '-'); }

        @Test void answersAsLlamaServerDoes() { ChatReference.check(name(), model); }

        @Test void listsTheTraitsItsTemplateHas() {
            assertEquals(Set.of(Capability.TOOLS), ChatTemplates.SHARED.traits(Path.of(weights().model())));
        }

        /** Its template's own tool format: the call comes back parsed, as llama-server parses it. */
        @Test void callsAToolInItsTemplatesFormat() {
            Object r = Json.parse(model.chatJson(GenericToolsIT.WEATHER.formatted(256), null));
            System.out.println(name() + " tools: " + r);
            assertEquals("tool_calls", Json.get(r, "finish_reason"), String.valueOf(r));
            assertEquals("get_weather", Json.get(r, "message", "tool_calls", 0, "function", "name"));
            assertEquals("Paris", Json.get(Json.parse((String) Json.get(r, "message", "tool_calls", 0, "function", "arguments")),
                    "city"));
        }
    }

    @Nested class Llama3_2_3B extends OneModel {
        @Override Weights weights() { return Weights.LLAMA3_2_3B; }
    }

    @Nested class Llama3_1_8B extends OneModel {
        @Override Weights weights() { return Weights.LLAMA3_1_8B; }
    }

    @Nested class Llama4Scout extends OneModel {
        @Override Weights weights() { return Weights.LLAMA4_SCOUT; }

        /** Not with the pinned llama.cpp: {@link #failsAToolCallAsLlamaServerDoes}. */
        @Disabled("the pinned llama.cpp doesn't parse Scout's tool calls")
        @Override @Test void callsAToolInItsTemplatesFormat() {}

        /**
         * Scout writes its call in Python's form, {@code [get_weather(city="Paris")]}, which the pinned llama.cpp's
         * parser for its template doesn't read; llama-server answers the same request with a 500 and this message. So
         * the catalogue takes {@code TOOLS} away from it ({@code ModelCatalog.withoutTraits}). When this fails, llama.cpp
         * reads the call: test it as the other models are, and give it its {@code TOOLS} back.
         */
        @Test void failsAToolCallAsLlamaServerDoes() {
            var e = assertThrows(IllegalStateException.class, () -> model.chatJson(GenericToolsIT.WEATHER.formatted(256), null));
            assertTrue(e.getMessage().contains("does not match the expected peg-native format"), e.getMessage());
        }

        @Test void namesTheColourOfASquare() {
            assertTrue(model.supportsVision());
            var r = model.chat(List.of(Message.user("What colour is the square? Answer in one word.",
                    Image.of(VisionIT.redSquare()))), Options.DEFAULT.withTemperature(0).withMaxTokens(16));
            System.out.println("llama4-scout, the square: " + r);
            assertTrue(r.text().toLowerCase(Locale.ROOT).contains("red"), r.text());
        }
    }
}
