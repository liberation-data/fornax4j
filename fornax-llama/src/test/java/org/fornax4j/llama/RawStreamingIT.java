package org.fornax4j.llama;

import org.fornax4j.HfCache;
import org.fornax4j.Models;
import org.junit.jupiter.api.Test;
import org.fornax4j.llama.LlamaModel.Image;
import org.fornax4j.llama.LlamaModel.Options;

import java.awt.image.BufferedImage;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Raw completions are handed on in whole characters. An emoji is several tokens, so a piece that is one token's bytes
 * splits it, and each half decodes to U+FFFD (#219). Runs Qwen3 0.6B (as LlamaIsolatedIT), and Qwen3-VL 4B for a prompt
 * with an image, when they're in the Hugging Face cache; skipped otherwise.
 */
@Models("qwen3-0.6b")
class RawStreamingIT {
    static final String PROMPT = "Emoji, one after another, nothing else: 🦙🔥🎉🏺🧱🪵🫖🦊🦙🔥🎉🏺🧱🪵🫖🦊🦙🔥🎉🏺🧱";
    static final Options GREEDY = Options.DEFAULT.withTemperature(0).withSeed(1);

    /** Whole, however many tokens it is cut off after: some of these cut a character. */
    private static void assertWhole(LlamaModel model, String path) {
        int emoji = 0, cut = 0;
        String longest = model.complete(PROMPT, GREEDY.withMaxTokens(24), null).text();
        for (int n = 1; n <= 24; n++) {
            var pieces = new StringBuilder();
            var r = model.complete(PROMPT, GREEDY.withMaxTokens(n), p -> {
                assertFalse(p.contains("�"), path + " piece " + p);
                pieces.append(p);
            });
            assertFalse(r.text().contains("�"), path + " after " + n + " tokens: " + r.text());
            assertEquals(r.text(), pieces.toString(), path + " after " + n + " tokens");
            assertTrue(longest.startsWith(r.text()), path + ": " + r.text() + " / " + longest);
            emoji += (int) r.text().codePoints().filter(c -> c > 0xFFFF).count();
            if (r.generatedTokens() > 0 && n > 1 && r.text().equals(model.complete(PROMPT, GREEDY.withMaxTokens(n - 1), null).text())) cut++;
        }
        System.out.println(path + ": " + longest + ", " + cut + " cut a character");
        assertTrue(emoji > 0 && cut > 0, path + " wrote no emoji of several tokens: " + longest);
    }

    private static String gguf() {
        assumeTrue(LlamaIsolatedIT.gguf().isPresent(), "model not downloaded: " + HfCache.downloadCommand(LlamaIsolatedIT.REPO, LlamaIsolatedIT.FILE));
        return LlamaIsolatedIT.gguf().get().toString();
    }

    @Test
    void complete() { try (var m = new LlamaModel(gguf(), -1, 2048)) { assertWhole(m, "complete"); } }

    @Test
    void isolated() { try (var m = LlamaModel.isolated(gguf(), null, -1, 2048)) { assertWhole(m, "isolated"); } }

    @Test
    void slots() { try (var m = new LlamaModel(gguf(), -1, 2048, 2)) { assertWhole(m, "slots"); } }

    @Test
    @Models("qwen3-vl-4b")
    void withAnImage() {
        var w = LlamaModel.Weights.QWEN3_VL_4B;
        assumeTrue(w.downloaded(), w.downloadCommand());
        try (var m = new LlamaModel(w)) {
            var image = Image.of(new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB));
            var pieces = new StringBuilder();
            var r = m.complete(LlamaModel.mediaMarker() + "\n" + PROMPT, List.of(image), GREEDY.withMaxTokens(24), p -> {
                assertFalse(p.contains("�"), p);
                pieces.append(p);
            });
            System.out.println("image: " + r.text());
            assertEquals(r.text(), pieces.toString());
            assertFalse(r.text().contains("�"), r.text());
        }
    }

    /** Chat is parsed before it's handed on, and was whole already. */
    @Test
    void chat() {
        try (var m = new LlamaModel(gguf(), -1, 2048)) {
            var pieces = new StringBuilder();
            var r = m.chat(List.of(LlamaModel.Message.user("Reply with these emoji and nothing else: 🦙🔥🎉🏺🧱🪵🫖🦊 /no_think")),
                    GREEDY.withMaxTokens(64), p -> { assertFalse(p.contains("�"), p); pieces.append(p); });
            assertFalse(r.text().contains("�"), r.text());
            System.out.println("chat: " + r.text());
        }
    }

    /** A number past 32 bits isn't wrapped round to another: 2^32 + 1 tokens is no limit of one token. */
    @Test
    void aNumberPast32BitsIsntAnother() {
        try (var m = new LlamaModel(gguf(), -1, 2048)) {
            String r = m.chatJson("{\"max_tokens\": 4294967297, \"temperature\": 0, \"messages\": [{\"role\": \"user\", \"content\": "
                    + "\"Say: one two three /no_think\"}]}", null);
            assertFalse(r.contains("\"completion_tokens\":1}") || r.contains("\"finish_reason\":\"length\""), r);
        }
    }
}
