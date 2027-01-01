package org.fornax4j.sd;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.Json;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link PromptUpsampler} (#773) with a stand-in for the model: each request it would send is recorded and answered
 * with a set caption, so what the class asks (the system prompt, the user turn, the decoding settings) is checked
 * without the model, which nothing here downloads. The system prompts are small stand-ins, not the model's own.
 */
class PromptUpsamplerTest {
    static final Map<String, String> PROMPTS = Map.of("t2i", "DRAW-SYSTEM", "i2i", "EDIT-SYSTEM", "t2i_bbox", "BOXES");

    /** A stand-in model: records each request and its images, and answers with {@code reply} as the content. */
    static final class StandIn implements PromptUpsampler.Engine {
        final List<String> requests = new ArrayList<>();
        final List<List<BufferedImage>> images = new ArrayList<>();
        String reply = "  A detailed caption.\n";

        @Override public String chatJson(String requestJson, List<BufferedImage> imgs) {
            requests.add(requestJson);
            images.add(imgs);
            return "{\"message\": {\"role\": \"assistant\", \"content\": " + Json.quote(reply) + "}, \"usage\": {}}";
        }

        Object get(Object... path) { return Json.get(Json.parse(requests.getLast()), path); }
    }

    @Test void drawingAsksWithTheDrawPromptAndTheCardsSettings() {
        var model = new StandIn();
        assertEquals("A detailed caption.", new PromptUpsampler(PROMPTS, model).upsample(" a fox at dusk ", List.of()),
                "the answer, trimmed");
        assertEquals("system", model.get("messages", 0, "role"));
        assertEquals("DRAW-SYSTEM", model.get("messages", 0, "content"));
        assertEquals("user", model.get("messages", 1, "role"));
        assertEquals("a fox at dusk", model.get("messages", 1, "content"), "the request alone, as text");
        assertEquals(0L, ((Number) model.get("temperature")).longValue(), "greedy");
        assertEquals(0.95, ((Number) model.get("top_p")).doubleValue());
        assertEquals(20L, ((Number) model.get("top_k")).longValue());
        assertEquals(0L, ((Number) model.get("min_p")).longValue());
        assertEquals(1.5, ((Number) model.get("presence_penalty")).doubleValue(), "1.5 to draw");
        assertEquals((long) PromptUpsampler.MAX_NEW_TOKENS, ((Number) model.get("max_tokens")).longValue());
        assertEquals(3584, PromptUpsampler.MAX_NEW_TOKENS);
        assertEquals(Boolean.FALSE, model.get("enable_thinking"));
        assertEquals(List.of(), model.images.getLast());
    }

    @Test void aRequestWithQuotesNewlinesBackslashesAndUnicodeReachesTheModelUnchanged() {
        var model = new StandIn();
        String request = "a \"fox\" \\ on\ta\nhill, 100% \u72d0\u72f8 \ud83e\udd8a %s";
        new PromptUpsampler(PROMPTS, model).upsample(request, List.of());
        assertEquals(request, model.get("messages", 1, "content"), "drawing: the request as text");
        model.requests.clear();
        new PromptUpsampler(PROMPTS, model).upsample(request, List.of(new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB)));
        assertEquals(PromptUpsampler.EDIT_SCAFFOLD.formatted(request), model.get("messages", 1, "content", 1, "text"),
                "editing: inside the scaffold, with a % or %s in it left alone");
    }

    @Test void editingPutsTheReferencesFirstThenTheScaffold() {
        var model = new StandIn();
        var a = new BufferedImage(2000, 1000, BufferedImage.TYPE_INT_RGB);
        var b = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);   // transparent: drawn over white
        new PromptUpsampler(PROMPTS, model).upsample("put a red bandana on the dog", List.of(a, b));
        assertEquals("EDIT-SYSTEM", model.get("messages", 0, "content"));
        assertEquals("image", model.get("messages", 1, "content", 0, "type"));
        assertEquals(0L, ((Number) model.get("messages", 1, "content", 0, "index")).longValue());
        assertEquals("image", model.get("messages", 1, "content", 1, "type"));
        assertEquals(1L, ((Number) model.get("messages", 1, "content", 1, "index")).longValue());
        assertEquals("text", model.get("messages", 1, "content", 2, "type"));
        assertEquals("""
                Reference images follow in order (the first image, the second image, ...).
                User request: put a red bandana on the dog
                Output the caption.""", model.get("messages", 1, "content", 2, "text"));
        assertNull(model.get("messages", 1, "content", 3));
        assertEquals(0L, ((Number) model.get("presence_penalty")).longValue(), "0 to edit");

        var sent = model.images.getLast();
        assertEquals(2, sent.size());
        // two references: each within 724 x 724 pixels, sides a multiple of 32, the aspect kept
        assertEquals(List.of(992, 480), List.of(sent.get(0).getWidth(), sent.get(0).getHeight()));
        assertEquals(List.of(64, 64), List.of(sent.get(1).getWidth(), sent.get(1).getHeight()));
        assertEquals(0xFFFFFF, sent.get(1).getRGB(10, 10) & 0xFFFFFF, "transparency is white");
    }

    /** Black Forest Labs' budget: about 1 MP for one reference, 724 x 724 for two, 512 x 512 from three; sides of 32. */
    @Test void referencesAreSizedAsTheModelWasTrained() {
        assertArrayEquals(new int[] {1024, 1024}, PromptUpsampler.referenceSize(1024, 1024, 1));
        assertArrayEquals(new int[] {1248, 832}, PromptUpsampler.referenceSize(1254, 836, 1), "under budget: rounded");
        assertArrayEquals(new int[] {1248, 832}, PromptUpsampler.referenceSize(3000, 2000, 1));
        assertArrayEquals(new int[] {704, 704}, PromptUpsampler.referenceSize(3000, 3000, 2));
        assertArrayEquals(new int[] {512, 512}, PromptUpsampler.referenceSize(4000, 4000, 7));
        assertArrayEquals(new int[] {32, 32}, PromptUpsampler.referenceSize(5, 5, 1), "never below one block");
        assertArrayEquals(new int[] {1024, 992}, PromptUpsampler.referenceSize(1040, 1000, 1), "a half rounds to even, as in Python");
    }

    @Test void anEmptyAnswerIsNoPrompt() {
        var model = new StandIn();
        var up = new PromptUpsampler(PROMPTS, model);
        for (String reply : List.of("", "   \n", "<think>\n\n</think>\n\n")) {
            model.reply = reply;
            var e = assertThrows(IllegalStateException.class, () -> up.upsample("a fox", List.of()), reply);
            assertEquals("the prompt upsampler gave no prompt", e.getMessage());
        }
        model.reply = "<think>\n\n</think>\n\nA fox.";
        assertEquals("A fox.", up.upsample("a fox", List.of()), "thinking off may leave an empty block: it isn't the caption");
    }

    @Test void aBlankRequestOrTooManyReferencesAreRefusedBeforeTheModelIsAsked() {
        var model = new StandIn();
        var up = new PromptUpsampler(PROMPTS, model);
        assertThrows(IllegalArgumentException.class, () -> up.upsample("  ", List.of()));
        var eleven = Collections.nCopies(11, new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB));
        assertThrows(IllegalArgumentException.class, () -> up.upsample("a fox", eleven));
        assertEquals(List.of(), model.requests);
    }

    @Test void theSystemPromptsAreReadFromTheModelsJson(@TempDir Path dir) throws Exception {
        Path json = Files.writeString(dir.resolve("system_prompts.json"),
                "{\"t2i\": \"draw \\\"well\\\"\", \"i2i\": \"edit\", \"t2i_bbox\": \"boxes\", \"n\": 3}");
        assertEquals(Map.of("t2i", "draw \"well\"", "i2i", "edit", "t2i_bbox", "boxes"), PromptUpsampler.systemPrompts(json));

        Files.writeString(json, "{\"t2i\": \"draw\"}");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> PromptUpsampler.systemPrompts(json)).getMessage()
                .endsWith("has no i2i system prompt"));
        Files.writeString(json, "[\"t2i\"]");
        assertThrows(IllegalArgumentException.class, () -> PromptUpsampler.systemPrompts(json));
        Files.writeString(json, "{not json");
        assertThrows(IllegalArgumentException.class, () -> PromptUpsampler.systemPrompts(json));
        assertThrows(IllegalArgumentException.class, () -> new PromptUpsampler(Map.of("t2i", "x"), new StandIn()));
    }

    /**
     * What fornax image --upsample, a server's upsample and fornax-api's withUpsample share (#825): the model loaded,
     * asked and freed, whatever it answered; system prompts that aren't the model's as an IllegalStateException (the
     * files', not the request's, fault); and a caption held to the length an image prompt may be.
     */
    @Test void upsamplingFromItsFilesLoadsAsksAndFreesTheModel(@TempDir Path dir) throws Exception {
        Path prompts = Files.writeString(dir.resolve("system_prompts.json"), "{\"t2i\": \"DRAW\", \"i2i\": \"EDIT\"}");
        var files = Map.of("pup", dir.resolve("pup.gguf"), "pup-mmproj", dir.resolve("mmproj.gguf"), "pup-prompts", prompts);
        var model = new StandIn();
        boolean[] closed = {false};
        List<Path> loaded = new ArrayList<>();
        PromptUpsampler.Loader loader = (gguf, mmproj) -> {
            loaded.add(gguf);
            loaded.add(mmproj);
            closed[0] = false;
            return new PromptUpsampler.Model() {
                @Override public String chatJson(String requestJson, List<BufferedImage> images) {
                    return model.chatJson(requestJson, images);
                }

                @Override public void close() { closed[0] = true; }
            };
        };
        assertEquals("A detailed caption.", PromptUpsampler.upsample(files, "a fox", List.of(), loader));
        assertEquals(List.of(dir.resolve("pup.gguf"), dir.resolve("mmproj.gguf")), loaded);
        assertTrue(closed[0], "freed");
        assertEquals("DRAW", model.get("messages", 0, "content"));

        model.reply = " ";
        assertEquals("the prompt upsampler gave no prompt", assertThrows(IllegalStateException.class,
                () -> PromptUpsampler.upsample(files, "a fox", List.of(), loader)).getMessage());
        assertTrue(closed[0], "freed even so");

        Files.writeString(prompts, "{\"t2i\": \"only one\"}");
        var e = assertThrows(IllegalStateException.class, () -> PromptUpsampler.upsample(files, "a fox", List.of(), loader));
        assertTrue(e.getMessage().endsWith("has no i2i system prompt"), e.getMessage());
        assertEquals(4, loaded.size(), "not loaded for prompts that aren't the model's");

        String longest = "a".repeat(org.fornax4j.api.internal.Requests.MAX_IMAGE_PROMPT);
        assertSame(longest, PromptUpsampler.drawable(longest));
        var tooLong = assertThrows(PromptUpsampler.TooLongException.class, () -> PromptUpsampler.drawable(longest + "a"));
        assertEquals(4001, tooLong.length());
        assertEquals("the upsampled prompt is 4001 characters, more than the 4000 the image model takes", tooLong.getMessage());
        assertEquals("flux3-klein", PromptUpsampler.sets());
        assertEquals(5L + 6L, PromptUpsampler.bytes(Map.of("pup", Files.writeString(dir.resolve("pup.gguf"), "12345"),
                "pup-mmproj", Files.writeString(dir.resolve("mmproj.gguf"), "123456")), loader), "its files' bytes, by default");
    }

    /**
     * A loader {@link PromptUpsampler.Loader#allocating} a hold tells it the memory is taken once the model has loaded,
     * and not before, nor when the load fails (#1428): the hold counts against the pool's floor until then. Its size is
     * the loader's.
     */
    @Test void allocatingTellsTheHoldOnceTheModelHasLoaded() {
        List<String> said = new ArrayList<>();
        boolean[] fail = {false};
        PromptUpsampler.Loader loader = new PromptUpsampler.Loader() {
            @Override public PromptUpsampler.Model load(Path gguf, Path mmproj) {
                said.add("load");
                if (fail[0]) throw new IllegalStateException("no memory");
                return new PromptUpsampler.Model() {
                    @Override public String chatJson(String requestJson, List<BufferedImage> images) { return "{}"; }

                    @Override public void close() {}
                };
            }

            @Override public long bytes(Path gguf, Path mmproj) { return 42; }
        };
        org.fornax4j.ModelPool.Hold held = new org.fornax4j.ModelPool.Hold() {
            @Override public void allocated() { said.add("allocated"); }

            @Override public void close() {}
        };
        var allocating = loader.allocating(held);
        allocating.load(Path.of("a.gguf"), Path.of("b.gguf"), org.fornax4j.Worker.Options.DEFAULT).close();
        assertEquals(List.of("load", "allocated"), said);
        assertEquals(42, allocating.bytes(Path.of("a.gguf"), Path.of("b.gguf")));
        fail[0] = true;
        assertThrows(IllegalStateException.class, () -> allocating.load(Path.of("a.gguf"), Path.of("b.gguf")));
        assertEquals(List.of("load", "allocated", "load"), said);
    }

    /** The set an upsampler is found by, by name: flux3-klein's id or alias, and no other set; and how to pull it. */
    @Test void theSetWithAnUpsamplerIsFoundByName() {
        var klein = PromptUpsampler.set("image:flux3-klein").orElseThrow();
        assertEquals("flux3-klein", klein.id());
        assertEquals(klein, PromptUpsampler.set("FLUX3-KLEIN").orElseThrow());
        assertTrue(PromptUpsampler.set("flux2-klein").isEmpty(), "a set without one");
        assertTrue(PromptUpsampler.set("flux3-klein+owner/repo:q8_0").isEmpty(), "a fine-tune of it, which has none");
        assertEquals("fornax pull flux3-klein --with pup", PromptUpsampler.pullCommand(klein));
    }
}
