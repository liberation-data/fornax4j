package org.fornax4j.studio;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Chat and Vision of one GGUF share one loaded model (#991, from fornax-studio#297): a vision load answers chat too, so
 * a chat request while it is loaded is lent it rather than loading the weights a second time, and a vision load after
 * a chat one lets the chat copy go. Stubbed engines, so nothing real loads; which object is lent tells the sharing.
 */
class StudioSharedVisionTest {
    static final String CHAT = "chat:unsloth/Qwen3.5-4B-GGUF/Qwen3.5-4B-Q4_K_M.gguf", VISION = "vision:qwen3.5-4b";

    @TempDir Path dir;
    private Studio studio;

    @BeforeEach void start() throws Exception {
        start(EnumSet.allOf(Catalog.Kind.class));
    }

    private void start(Set<Catalog.Kind> stubs) throws Exception {
        stop();
        Path cache = dir.resolve("hub");
        ModelFiles.put(cache, "unsloth/Qwen3.5-4B-GGUF", "Qwen3.5-4B-Q4_K_M.gguf", ModelFiles.chat());
        ModelFiles.put(cache, "unsloth/Qwen3.5-4B-GGUF", "mmproj-F16.gguf", new byte[100]);
        studio = new Studio(new Catalog(cache), 1L << 30, null, stubs, dir.resolve("outputs"), (gguf, tokens) -> 1024L * tokens);
    }

    @AfterEach void stop() {
        if (studio != null) studio.close();
        studio = null;
    }

    private Catalog.Model model(String id) {
        return studio.known(id, id.startsWith("vision:") ? Catalog.Kind.vision : Catalog.Kind.chat);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> listed(String id) {
        return ((List<Map<String, Object>>) studio.status().get("models")).stream()
                .filter(m -> m.get("id").equals(id)).findFirst().orElseThrow(() -> new AssertionError("no " + id));
    }

    private boolean pooled(String id) { return studio.isLoaded(id); }

    @Test void aChatRequestWhileTheVisionModelIsLoadedIsLentIt() throws Exception {
        Object seer;
        try (var vision = studio.lease(model(VISION), Engines.Seer.class)) { seer = vision.model(); }
        try (var chat = studio.lease(model(CHAT), Engines.Chat.class)) {
            assertSame(seer, chat.model());
            assertFalse(pooled(CHAT), "the chat model loads no copy of its own");
        }
        assertEquals(true, listed(CHAT).get("loaded"));
        assertEquals(0L, ((Number) listed(CHAT).get("residentBytes")).longValue());
        assertEquals(true, listed(VISION).get("loaded"));
    }

    @Test void aVisionLoadAfterAChatOneLetsTheChatCopyGo() throws Exception {
        Object own;
        try (var chat = studio.lease(model(CHAT), Engines.Chat.class)) { own = chat.model(); }
        assertTrue(pooled(CHAT));
        Object seer;
        try (var vision = studio.lease(model(VISION), Engines.Seer.class)) { seer = vision.model(); }
        assertFalse(pooled(CHAT), "the chat copy is unloaded once the vision model answers for it");
        try (var chat = studio.lease(model(CHAT), Engines.Chat.class)) {
            assertSame(seer, chat.model());
            assertNotSame(own, chat.model());
        }
        assertEquals(true, listed(CHAT).get("loaded"));
    }

    @Test void aChatCopyInUseIsKeptUntilItIsDone() throws Exception {
        try (var chat = studio.lease(model(CHAT), Engines.Chat.class)) {
            try (var vision = studio.lease(model(VISION), Engines.Seer.class)) {
                assertNotSame(chat.model(), vision.model());
            }
            assertTrue(pooled(CHAT), "a chat in progress keeps its model");
        }
    }

    @Test void aChatModelAloneLoadsWithoutTheProjector() throws Exception {
        try (var chat = studio.lease(model(CHAT), Engines.Chat.class)) {
            assertFalse(chat.model() instanceof Engines.Seer, "a chat load is the chat engine alone");
        }
        assertFalse(pooled(VISION));
        assertEquals(false, listed(VISION).get("loaded"));
    }

    @Test void aChatLoadOfAnotherContextThanTheVisionModelsLoadsItsOwn() throws Exception {
        try (var vision = studio.lease(model(VISION), Engines.Seer.class)) { vision.model(); }
        studio.load(CHAT, 4096);
        assertTrue(pooled(CHAT), "a size asked for that the vision model hasn't is the chat model's own load");
        assertEquals(4096, listed(CHAT).get("contextLength"));
    }

    @Test void aStubbedVisionModelIsntLentToARealChatModel() throws Exception {
        start(EnumSet.of(Catalog.Kind.vision));
        try (var vision = studio.lease(model(VISION), Engines.Seer.class)) { vision.model(); }
        assertEquals(false, listed(CHAT).get("loaded"), "a stub answers for no real model");
    }

    @Test void aChatLoadedWithAnotherContextIsUsedAndKept() throws Exception {
        try (var vision = studio.lease(model(VISION), Engines.Seer.class)) { vision.model(); }
        studio.load(CHAT, 4096);
        try (var chat = studio.lease(model(CHAT), Engines.Chat.class)) {
            assertFalse(chat.model() instanceof Engines.Seer, "the copy asked for with 4096 tokens answers, not the 8192 one");
        }
        assertTrue(pooled(CHAT), "and it stays loaded");
        try (var vision = studio.lease(model(VISION), Engines.Seer.class)) { vision.model(); }
        assertTrue(pooled(CHAT), "a vision request doesn't unload a chat copy of another context");
        assertEquals(4096, listed(CHAT).get("contextLength"));
    }

    @Test void unloadingAChatCopyOfAnotherContextKeepsTheVisionModel() throws Exception {
        try (var vision = studio.lease(model(VISION), Engines.Seer.class)) { vision.model(); }
        studio.load(CHAT, 4096);
        assertTrue(studio.unload(CHAT));
        assertFalse(pooled(CHAT));
        assertTrue(pooled(VISION), "the 8192-token vision model answered none of the 4096-token copy's requests");
    }

    @Test void theSharedChatRowSaysTheVisionModelsContext() throws Exception {
        studio.load(VISION, 4096);
        assertEquals(true, listed(CHAT).get("loaded"));
        assertEquals(4096, listed(CHAT).get("contextLength"), "a chat request runs in the vision model's 4096 tokens");
    }

    @Test void aChatLoadOfTheVisionModelsContextLoadsNoCopy() throws Exception {
        studio.load(VISION, 4096);
        studio.load(CHAT, 4096);
        assertFalse(pooled(CHAT), "the vision model of that context answers for it");
        assertEquals(4096, listed(CHAT).get("contextLength"));
    }

    @Test void unloadingTheVisionModelLeavesTheChatModelUnloaded() throws Exception {
        Object seer;
        try (var vision = studio.lease(model(VISION), Engines.Seer.class)) { seer = vision.model(); }
        assertTrue(studio.unload(VISION));
        assertEquals(false, listed(CHAT).get("loaded"), "nothing answers for it now");
        try (var chat = studio.lease(model(CHAT), Engines.Chat.class)) {
            assertNotSame(seer, chat.model());
            assertFalse(chat.model() instanceof Engines.Seer, "it loads its own, without the projector");
        }
        assertTrue(pooled(CHAT));
    }

    @Test void aVisionLoadOfTheChatCopysContextLetsItGo() throws Exception {
        studio.load(CHAT, 4096);
        studio.load(VISION, 4096);
        assertFalse(pooled(CHAT), "the same context: the vision model answers for it");
        studio.unloadAll(false);
        assertFalse(pooled(VISION));
        assertEquals(false, listed(CHAT).get("loaded"));
    }

    @Test void theRoutesTreatTheSharedChatModelAsLoaded() throws Exception {
        var server = new StudioServer(studio, 0);
        server.start();
        try {
            var client = HttpClient.newHttpClient();
            java.util.function.BiFunction<String, String, String> post = (path, body) -> {
                try {
                    return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + path))
                            .timeout(Duration.ofSeconds(20)).POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                            HttpResponse.BodyHandlers.ofString()).body();
                } catch (Exception e) { throw new AssertionError(e); }
            };
            post.apply("/api/models/load", "{\"id\": \"" + VISION + "\"}");
            String chat = post.apply("/api/chat", "{\"model\": \"" + CHAT + "\", \"messages\": [{\"role\": \"user\", \"content\": \"hi\"}]}");
            assertTrue(chat.contains("event: done"), chat);
            assertFalse(chat.contains("\"loading\""), "the vision model answers at once, with nothing to load:\n" + chat);
            assertFalse(pooled(CHAT));

            // Unload on the chat row, listed as loaded in the vision model's memory, gives that memory back
            assertEquals(true, Json.object(post.apply("/api/models/unload", "{\"id\": \"" + CHAT + "\"}")).get("unloaded"));
            assertEquals(false, listed(CHAT).get("loaded"));
            assertFalse(pooled(VISION));
        } finally {
            server.stop();
        }
    }
}
