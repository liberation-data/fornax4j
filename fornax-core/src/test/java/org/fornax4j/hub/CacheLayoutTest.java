package org.fornax4j.hub;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class CacheLayoutTest {
    static final String REPO = "test-org/Model-GGUF", COMMIT = "a".repeat(40), ETAG = "b".repeat(64);

    @TempDir Path dir;
    CacheLayout cache;
    byte[] content = "the blob's bytes".getBytes();

    @BeforeEach void blob() throws Exception {
        cache = new CacheLayout(dir.resolve("hub"));
        Files.createDirectories(cache.blob(REPO, ETAG).getParent());
        Files.write(cache.blob(REPO, ETAG), content);
        assumeTrue(cache.links(), "symbolic links work here");
    }

    @Test void anEntryAnotherProcessMakesMeanwhileIsReplacedByALinkAndLinksStillWork() throws Exception {
        AtomicInteger tries = new AtomicInteger();
        cache.beforeLinking = () -> {   // as huggingface_hub making the same entry between the delete and the link
            if (tries.getAndIncrement() == 0) make(cache.snapshotFile(REPO, COMMIT, "m.gguf"));
        };
        Path file = cache.link(REPO, COMMIT, "m.gguf", ETAG);
        assertTrue(Files.isSymbolicLink(file), "tried again as a link");
        assertArrayEquals(content, Files.readAllBytes(file));
        assertEquals(2, tries.get());
        assertTrue(cache.links(), "one race doesn't make every later file a copy");
    }

    @Test void anEntryThatKeepsAppearingIsCopiedThisOnceAndLinksStillWork() throws Exception {
        cache.beforeLinking = () -> make(cache.snapshotFile(REPO, COMMIT, "m.gguf"));
        Path file = cache.link(REPO, COMMIT, "m.gguf", ETAG);
        assertFalse(Files.isSymbolicLink(file), "copied");
        assertArrayEquals(content, Files.readAllBytes(file));
        assertFalse(Files.exists(CacheLayout.copying(file)));
        assertTrue(cache.links());

        cache.beforeLinking = () -> {};
        assertTrue(Files.isSymbolicLink(cache.link(REPO, COMMIT, "other.gguf", ETAG)), "the next file is a link again");
    }

    private static void make(Path entry) {
        try {
            Files.createDirectories(entry.getParent());
            Files.createFile(entry);
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }
}
