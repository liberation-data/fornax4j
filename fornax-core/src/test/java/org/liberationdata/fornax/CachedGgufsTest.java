package org.liberationdata.fornax;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.hub.GgufHeaderTest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The cache's GGUF models as a listing reads them: each header once, until its file changes (#747). */
class CachedGgufsTest {
    @TempDir Path dir;

    private Path put(String repo, String file, Object... header) throws Exception {
        return LocalModelsTest.cached(dir, repo, file, GgufHeaderTest.gguf(header));
    }

    private List<String> references(CachedGgufs cache) {
        return cache.scan().stream().map(CachedGgufs.Listed::reference).toList();
    }

    /**
     * A file new since the last scan is read and listed; one that is unchanged isn't read again, as a file overwritten
     * with what is no GGUF but left at the same size and time is still listed as it was; once its time changes, it is
     * read again, and left out.
     */
    @Test void onlyFilesNewOrChangedSinceTheLastScanAreRead() throws Exception {
        Path chat = put("someone/chat-GGUF", "chat-Q4_K_M.gguf", LocalModelsTest.CHAT_HEADER);
        var cache = new CachedGgufs(dir);
        assertEquals(List.of("someone/chat-GGUF:chat-Q4_K_M.gguf"), references(cache));

        put("someone/new-GGUF", "new-Q8_0.gguf", "general.architecture", "bert", "bert.pooling_type", 2L);
        var listed = cache.scan();
        assertEquals(List.of("someone/chat-GGUF:chat-Q4_K_M.gguf", "someone/new-GGUF:new-Q8_0.gguf"),
                listed.stream().map(CachedGgufs.Listed::reference).toList(), "the new file, read");
        assertEquals(Capability.EMBEDDING, listed.get(1).use());

        FileTime was = Files.getLastModifiedTime(chat);
        Files.write(chat, new byte[(int) Files.size(chat)]);   // no GGUF now, at the same size
        Files.setLastModifiedTime(chat, was);
        assertTrue(references(cache).contains("someone/chat-GGUF:chat-Q4_K_M.gguf"), "unchanged: not read again");
        Files.setLastModifiedTime(chat, FileTime.fromMillis(was.toMillis() + 60_000));
        assertFalse(references(cache).contains("someone/chat-GGUF:chat-Q4_K_M.gguf"), "changed: read again, and no GGUF");
    }

    /** A file rewritten as another kind of model is listed as what it is now. */
    @Test void aFileRewrittenIsReadAgain() throws Exception {
        Path f = put("someone/m-GGUF", "m-Q8_0.gguf", LocalModelsTest.CHAT_HEADER);
        var cache = new CachedGgufs(dir);
        assertEquals(Capability.CHAT, cache.scan().getFirst().use());
        Files.write(f, GgufHeaderTest.gguf("general.architecture", "qwen3", "qwen3.pooling_type", 4L, "tokenizer.ggml.model", "gpt2"));
        Files.setLastModifiedTime(f, FileTime.fromMillis(Files.getLastModifiedTime(f).toMillis() + 60_000));
        assertEquals(Capability.RERANK, cache.scan().getFirst().use());
    }

    /**
     * A reference that names more than its model (a root file whose name a folder's file shares), a name with a
     * character no reference takes (a space) or one that would turn what is shown after it, isn't listed; nor is anything
     * from a cache that isn't there.
     */
    @Test void whatNoReferenceNamesIsntListed() throws Exception {
        put("someone/twice-GGUF", "twice.gguf", LocalModelsTest.CHAT_HEADER);
        put("someone/twice-GGUF", "sub/twice.gguf", LocalModelsTest.CHAT_HEADER);
        put("someone/space-GGUF", "a space.gguf", LocalModelsTest.CHAT_HEADER);
        put("someone/bidi-GGUF", "evil‮gguf.gguf", LocalModelsTest.CHAT_HEADER);
        assertEquals(List.of("someone/twice-GGUF:sub/twice.gguf"), references(new CachedGgufs(dir)));
        assertEquals(List.of(), new CachedGgufs(dir.resolve("none")).scan());
    }

    /** A repo that can't be read (its permissions, or removed mid-walk) is passed over: the others are still listed. */
    @Test void aRepoThatCantBeReadDoesntHideTheOthers() throws Exception {
        put("someone/a-GGUF", "a-Q8_0.gguf", LocalModelsTest.CHAT_HEADER);
        Path locked = put("someone/locked-GGUF", "locked-Q8_0.gguf", LocalModelsTest.CHAT_HEADER).getParent().getParent();
        put("someone/z-GGUF", "z-Q8_0.gguf", LocalModelsTest.CHAT_HEADER);
        assumeTrue(locked.toFile().setReadable(false) && !Files.isReadable(locked), "a filesystem that honours permissions");
        try {
            assertEquals(List.of("someone/a-GGUF:a-Q8_0.gguf", "someone/z-GGUF:z-Q8_0.gguf"), references(new CachedGgufs(dir)));
        } finally {
            locked.toFile().setReadable(true);
        }
    }
}
