package org.fornax4j.llama;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.LocalModels.Found;
import org.fornax4j.LocalRuntime;
import org.fornax4j.api.Capability;
import org.fornax4j.hub.ModelCatalog;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/** The one rule for a chat model's slots and their KV cache, which the server and the provider share: no engine. */
class ChatSlotsTest {
    final List<String> asked = new CopyOnWriteArrayList<>();
    final ChatSlots slots = new ChatSlots(3, (gguf, tokens) -> {
        asked.add(gguf + "@" + tokens);
        if (gguf.endsWith("bad.gguf")) throw new GgufHeaders.Unreadable("no KV cache in " + gguf);
        if (gguf.endsWith("flaky.gguf")) throw new IllegalStateException("the helper couldn't start");
        return 10L * tokens;
    });

    /** The server's default context, 4096 tokens here, as a load without a size gets it. */
    static final LocalRuntime.Context DEFAULT = new LocalRuntime.Context(4096);

    static Found found(String id, Capability use, Map<String, Path> files) {
        return new Found(use + ":" + id, id, use, files, ModelCatalog.byName(id).orElse(null));
    }

    @Test
    void aChatModelHasParallelSlotsAndTheRestOne() {
        assertEquals(3, slots.slots(found("qwen3-4b", Capability.CHAT, Map.of())));
        assertEquals(3, slots.slots(found("/m/chat.gguf", Capability.CHAT, Map.of())), "a file: no set, so not vision");
        assertEquals(1, slots.slots(found("qwen3-vl-4b", Capability.CHAT, Map.of())), "a model with slots takes no images");
        assertEquals(1, slots.slots(found("/m/e.gguf", Capability.EMBEDDING, Map.of())));
    }

    /** Each slot's context, from the GGUF's header once a file and size. */
    @Test
    void theKvCacheIsEachSlotsContextReadOnce(@TempDir Path dir) throws Exception {
        Path gguf = Files.write(dir.resolve("chat.gguf"), new byte[16]);
        var f = found(gguf.toString(), Capability.CHAT, Map.of("gguf", gguf));
        assertEquals(10L * 4096 * 3, slots.kvBytes(f, 3, DEFAULT));
        assertEquals(10L * 4096 * 3, slots.kvBytes(f, 3, DEFAULT));
        assertEquals(List.of(gguf + "@" + 4096 * 3), asked);
    }

    /**
     * Without a full window cache, the engine is asked for a model's KV cache with each slot's window: the slots and the
     * setting go with the context (#1043).
     */
    @Test
    void theWindowCacheSettingGoesToTheEngine(@TempDir Path dir) throws Exception {
        Path gguf = Files.write(dir.resolve("chat.gguf"), new byte[16]);
        var f = found(gguf.toString(), Capability.CHAT, Map.of("gguf", gguf));
        List<String> said = new CopyOnWriteArrayList<>();
        for (boolean full : new boolean[] {true, false}) {
            var s = new ChatSlots(3, full, (g, tokens, sequences, fullWindow) -> {
                said.add(tokens + "/" + sequences + (fullWindow ? " full" : " window"));
                return fullWindow ? 10L * tokens : tokens;
            });
            assertEquals(full, s.fullWindowCache());
            assertEquals(full ? 10L * 4096 * 3 : 4096 * 3, s.kvBytes(f, 3, DEFAULT));
            assertEquals(full ? 10L * 4096 : 4096, s.kvBytes(f, 1, DEFAULT));
        }
        assertEquals(List.of(4096 * 3 + "/3 full", "4096/1 full", 4096 * 3 + "/3 window", "4096/1 window"), said);
    }

    /**
     * Two slots of 4096 tokens and one of 8192 are the same context, but without a full window cache not the same KV
     * cache (a window each): each is read and kept apart, so neither is held to the other's figure.
     */
    @Test
    void theSlotsAreKeptApartWithTheSameContext(@TempDir Path dir) throws Exception {
        Path gguf = Files.write(dir.resolve("chat.gguf"), new byte[16]);
        var f = found(gguf.toString(), Capability.CHAT, Map.of("gguf", gguf));
        var s = new ChatSlots(2, false, (g, tokens, sequences, full) -> (long) tokens + 1000L * sequences);
        assertEquals(8192 + 1000L, s.kvBytes(f, 1, new LocalRuntime.Context(8192)));
        assertEquals(8192 + 2000L, s.kvBytes(f, 2, DEFAULT), "two windows");
    }

    /**
     * The KV cache depends on the size alone: it is counted on one slot too, the default as much as a size asked for,
     * each size read once; a context of no known size (the model's own, its header not saying) is counted as none.
     */
    @Test
    void theKvCacheIsCountedOnOneSlotForAnySize(@TempDir Path dir) throws Exception {
        Path gguf = Files.write(dir.resolve("chat.gguf"), new byte[16]);
        var f = found(gguf.toString(), Capability.CHAT, Map.of("gguf", gguf));
        assertEquals(10L * 4096, slots.kvBytes(f, 1, DEFAULT), "the default on one slot");
        var large = new LocalRuntime.Context(32768);
        assertEquals(10L * 32768, slots.kvBytes(f, 1, large));
        assertEquals(10L * 32768, slots.kvBytes(f, 1, large));
        assertEquals(10L * 32768 * 3, slots.kvBytes(f, 3, large), "each slot that size");
        assertEquals(List.of(gguf + "@" + 4096, gguf + "@" + 32768, gguf + "@" + 32768 * 3), asked);
        assertEquals(0, slots.kvBytes(f, 3, new LocalRuntime.Context(0)), "no size known");
        assertEquals(0, slots.kvBytes(f, 1, new LocalRuntime.Context(0)), "no size known");
        assertThrows(IllegalArgumentException.class, () -> slots.kvBytes(f, 3, new LocalRuntime.Context(Integer.MAX_VALUE)),
                "more tokens in all than an engine takes");
    }

    /**
     * A size that isn't a multiple of 256 is counted as llama.cpp loads it, each slot's context rounded up to one: a
     * client asking for 1000 tokens gets 1024, and the KV cache for those 1024 is what the load is held to.
     */
    @Test
    void eachSlotsContextIsCountedRoundedUpTo256(@TempDir Path dir) throws Exception {
        Path gguf = Files.write(dir.resolve("chat.gguf"), new byte[16]);
        var f = found(gguf.toString(), Capability.CHAT, Map.of("gguf", gguf));
        assertEquals(10L * 1024, slots.kvBytes(f, 1, new LocalRuntime.Context(1000)));
        assertEquals(10L * 256 * 3, slots.kvBytes(f, 3, new LocalRuntime.Context(1)));
        assertEquals(10L * 1024 * 3, slots.kvBytes(f, 3, new LocalRuntime.Context(1000)));
        assertEquals(List.of(gguf + "@1024", gguf + "@768", gguf + "@3072"), asked);
    }

    /**
     * A file replaced (pulled again: another size or time) is read again, as its header may say another cache; one that
     * can't be stat'ed (gone) is read each time, as there is nothing to keep it by.
     */
    @Test
    void aReplacedFileIsReadAgain(@TempDir Path dir) throws Exception {
        Path gguf = Files.write(dir.resolve("chat.gguf"), new byte[16]);
        var f = found(gguf.toString(), Capability.CHAT, Map.of("gguf", gguf));
        slots.kvBytes(f, 3, DEFAULT);
        Files.write(gguf, new byte[32]);
        slots.kvBytes(f, 3, DEFAULT);
        assertEquals(2, asked.size(), "read again once replaced");
        slots.kvBytes(f, 3, DEFAULT);
        assertEquals(2, asked.size(), "kept again");
        Files.delete(gguf);
        slots.kvBytes(f, 3, DEFAULT);
        slots.kvBytes(f, 3, DEFAULT);
        assertEquals(4, asked.size(), "gone: nothing kept");
    }

    /**
     * A header that can't be sized is read once a file, as one that can: every listing sizes every chat model, and a
     * helper hung on it would hold each one for its time limit. A failure of the reader isn't kept: the next asking
     * reads it again.
     */
    @Test
    void anUnreadableHeaderIsReadOnceAndAFailedReaderAgain(@TempDir Path dir) throws Exception {
        Path bad = Files.write(dir.resolve("bad.gguf"), new byte[16]);
        var f = found(bad.toString(), Capability.CHAT, Map.of("gguf", bad));
        var x = assertThrows(GgufHeaders.Unreadable.class, () -> slots.kvBytes(f, 3, DEFAULT));
        var again = assertThrows(GgufHeaders.Unreadable.class, () -> slots.kvBytes(f, 3, DEFAULT));
        assertEquals(x.getMessage(), again.getMessage(), "why, said again");
        assertEquals(1, asked.size(), "read once");
        Files.write(bad, new byte[32]);
        assertThrows(GgufHeaders.Unreadable.class, () -> slots.kvBytes(f, 3, DEFAULT));
        assertEquals(2, asked.size(), "read again once replaced");

        Path flaky = Files.write(dir.resolve("flaky.gguf"), new byte[16]);
        var g = found(flaky.toString(), Capability.CHAT, Map.of("gguf", flaky));
        assertThrows(IllegalStateException.class, () -> slots.kvBytes(g, 3, DEFAULT));
        assertThrows(IllegalStateException.class, () -> slots.kvBytes(g, 3, DEFAULT));
        assertEquals(4, asked.size(), "the reader's failure, not the file's: asked again");
    }
}
