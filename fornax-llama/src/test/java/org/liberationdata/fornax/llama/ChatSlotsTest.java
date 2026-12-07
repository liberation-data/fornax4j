package org.liberationdata.fornax.llama;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.LocalModels.Found;
import org.liberationdata.fornax.LocalRuntime;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.hub.ModelCatalog;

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
    static final LocalRuntime.Context DEFAULT = new LocalRuntime.Context(4096, false);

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

    /** Each slot's context, from the GGUF's header once a file; nothing for one slot, without asking the engine. */
    @Test
    void theKvCacheIsEachSlotsContextReadOnce(@TempDir Path dir) throws Exception {
        Path gguf = Files.write(dir.resolve("chat.gguf"), new byte[16]);
        var f = found(gguf.toString(), Capability.CHAT, Map.of("gguf", gguf));
        assertEquals(10L * 4096 * 3, slots.kvBytes(f, 3, DEFAULT));
        assertEquals(10L * 4096 * 3, slots.kvBytes(f, 3, DEFAULT));
        assertEquals(List.of(gguf + "@" + 4096 * 3), asked);
        assertEquals(0, slots.kvBytes(f, 1, DEFAULT));
        assertEquals(0, slots.kvBytes(found("qwen3-vl-4b", Capability.CHAT, Map.of()), 1, DEFAULT), "no file needed for one slot");
        assertEquals(1, asked.size());
    }

    /**
     * A context chosen for the load (a size asked for, or a pin's) is counted on one slot too, each size read once; a
     * context of no known size (the model's own, its header not saying) is counted as none.
     */
    @Test
    void aChosenContextIsCountedOnOneSlotToo(@TempDir Path dir) throws Exception {
        Path gguf = Files.write(dir.resolve("chat.gguf"), new byte[16]);
        var f = found(gguf.toString(), Capability.CHAT, Map.of("gguf", gguf));
        var chosen = new LocalRuntime.Context(32768, true);
        assertEquals(10L * 32768, slots.kvBytes(f, 1, chosen));
        assertEquals(10L * 32768, slots.kvBytes(f, 1, chosen));
        assertEquals(10L * 32768 * 3, slots.kvBytes(f, 3, chosen), "each slot that size");
        assertEquals(List.of(gguf + "@" + 32768, gguf + "@" + 32768 * 3), asked);
        assertEquals(0, slots.kvBytes(f, 3, new LocalRuntime.Context(0, false)), "no size known");
        assertEquals(0, slots.kvBytes(f, 1, new LocalRuntime.Context(0, true)), "no size known");
        assertThrows(IllegalArgumentException.class, () -> slots.kvBytes(f, 3, new LocalRuntime.Context(Integer.MAX_VALUE, true)),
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
        assertEquals(10L * 1024, slots.kvBytes(f, 1, new LocalRuntime.Context(1000, true)));
        assertEquals(10L * 256 * 3, slots.kvBytes(f, 3, new LocalRuntime.Context(1, true)));
        assertEquals(10L * 1024 * 3, slots.kvBytes(f, 3, new LocalRuntime.Context(1000, false)), "the default too");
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
