package org.fornax4j.hub;

import org.fornax4j.hub.ModelSet.Kind;
import org.fornax4j.hub.ModelSet.Part;
import org.fornax4j.hub.ModelSet.Source;
import org.fornax4j.internal.CatalogueFigures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.OptionalLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What a download of a catalogue set still takes of the disk, from the disk alone and the catalogue's sizes
 * ({@link FornaxHub#toDownload}), the bytes free where the cache is ({@link FornaxHub#freeBytes}, a made-up disk's
 * here), and whether a pull would find room ({@link FornaxHub#hasRoom}), by the pull's own rule (#1408).
 */
class DiskRoomTest {
    /** A vision set: two files, its model and its mmproj. */
    static final ModelSet VISION = ModelCatalog.require("qwen3-vl-4b");

    @TempDir Path dir;

    FornaxHub hub(long free, long reserve) {
        return FreeSpace.of(FornaxHub.builder().cacheRoot(dir.resolve("hf")).modelFolders(new ModelFolders(List.of(dir.resolve("models"))))
                .offline(true).reserveBytes(reserve), free).build();
    }

    static long size(Part p) {
        Source s = p.primary();
        return CatalogueFigures.bytes(s.repo(), s.revision(), s.file()).orElseThrow();
    }

    /** The part's file, whole, in the model folder: on disk. */
    void inFolder(Part p) throws Exception {
        Path f = dir.resolve("models").resolve(p.primary().file());
        Files.createDirectories(f.getParent());
        Files.write(f, new byte[16]);
    }

    @Test void nothingOnDiskNeedsEveryFileByTheCataloguesSizes() {
        Part model = VISION.parts().get(0), mmproj = VISION.parts().get(1);
        assertEquals(OptionalLong.of(size(model) + size(mmproj)), hub(1L << 40, 0).toDownload(VISION));
        assertEquals(2_497_281_664L + 453_974_304L, size(model) + size(mmproj), "as catalog.json says them");
    }

    @Test void aFileOnDiskIsNotCountedAndAWholeSetNeedsNothing() throws Exception {
        Part model = VISION.parts().get(0), mmproj = VISION.parts().get(1);
        inFolder(model);
        assertEquals(OptionalLong.of(size(mmproj)), hub(1L << 40, 0).toDownload(VISION), "only the mmproj");
        inFolder(mmproj);
        assertEquals(OptionalLong.of(0), hub(1L << 40, 0).toDownload(VISION));
    }

    /** What an interrupted download left of a file is not downloaded again: a pull resumes it. */
    @Test void aPartialDownloadCountsOnlyWhatIsMissing() throws Exception {
        Part model = VISION.parts().get(0), mmproj = VISION.parts().get(1);
        inFolder(model);
        FornaxHub h = hub(1L << 40, 0);
        Source s = mmproj.primary();
        h.cacheLayout().writePending(s.repo(), s.sha256(), s.file(), size(mmproj));
        Path incomplete = h.cacheLayout().incomplete(s.repo(), s.sha256());
        Files.createDirectories(incomplete.getParent());
        Files.write(incomplete, new byte[1000]);
        assertEquals(ModelStatus.State.PARTIAL, h.status(VISION).parts().get(1).state(), "as a pull sees it");
        assertEquals(OptionalLong.of(size(mmproj) - 1000), h.toDownload(VISION));
    }

    /**
     * A pinned file whose blob is in the cache, with no snapshot linking it (a pull stopped before it linked the blob),
     * is downloaded no more: a pull links it, as its plan says.
     */
    @Test void aPinnedBlobInTheCacheIsNotDownloadedAgain() throws Exception {
        Part model = VISION.parts().get(0), mmproj = VISION.parts().get(1);
        inFolder(model);
        FornaxHub h = hub(1L << 40, 0);
        Source s = mmproj.primary();
        Path blob = h.cacheLayout().blob(s.repo(), s.sha256());
        Files.createDirectories(blob.getParent());
        Files.write(blob, new byte[16]);
        assertEquals(0, h.plan(VISION).bytesToDownload(), "as a pull plans it");
        assertEquals(OptionalLong.of(0), h.toDownload(VISION));
    }

    /**
     * What an interrupted download left of another source of a part (a mirror) isn't counted: a pull downloads the
     * primary source's file, and resumes only that ({@link FornaxHub#plan}).
     */
    @Test void aPartialDownloadOfAnotherSourceIsNotResumed() throws Exception {
        Part mmproj = VISION.parts().get(1);
        Source s = mmproj.primary();
        Source mirror = new Source("someone/mirror-GGUF", s.file(), "main");
        ModelSet set = ModelSet.of("mirrored", Kind.CHAT, "mirrored", "llama.cpp", new Part(mmproj.role(), List.of(s, mirror)));
        FornaxHub h = hub(1L << 40, 0);
        String etag = "0".repeat(64);
        h.cacheLayout().writePending(mirror.repo(), etag, mirror.file(), size(mmproj));
        Path incomplete = h.cacheLayout().incomplete(mirror.repo(), etag);
        Files.createDirectories(incomplete.getParent());
        Files.write(incomplete, new byte[1000]);
        assertEquals(ModelStatus.State.PARTIAL, h.status(set).parts().get(0).state(), "the mirror's partial, by status");
        assertEquals(OptionalLong.of(size(mmproj)), h.toDownload(set), "the primary's file, whole");
    }

    /** Every catalogue model the catalogue has a memory figure for can be weighed before its download: all pinned, all sized. */
    @Test void everyCatalogueModelWithFiguresIsSizedForDownload() {
        FornaxHub h = hub(1L << 40, 0);
        for (ModelSet m : ModelCatalog.all())
            if (CatalogueFigures.memory(m.id()).isPresent())
                assertTrue(h.toDownload(m).orElse(0) > 0, m.id() + " has no download size");
    }

    /** A set the catalogue has no sizes for isn't guessed at. */
    @Test void aSetWithoutTheCataloguesSizesIsNotKnown() {
        ModelSet other = ModelSet.of("other", Kind.CHAT, "other", "llama.cpp", Part.of("gguf", "someone/x-GGUF", "x.gguf"));
        assertEquals(OptionalLong.empty(), hub(1L << 40, 0).toDownload(other));
    }

    /** The free bytes are the disk's where the cache is, read above it while the cache's folder isn't made yet. */
    @Test void theFreeBytesAreReadWhereTheCacheIsOrAboveIt() {
        FornaxHub h = hub(123_456_789L, 0);
        assertFalse(Files.exists(dir.resolve("hf")), "no cache folder yet");
        assertEquals(123_456_789L, h.freeBytes());
        assertTrue(FornaxHub.builder().cacheRoot(dir.resolve("hf")).build().freeBytes() > 0, "the real disk's");
    }

    /** A pull finds room when what it downloads leaves the reserve free; one with nothing to download always does. */
    @Test void roomIsThePullsOwnRuleReserveKept() {
        FornaxHub h = hub(10_000, 1_000);
        assertTrue(h.hasRoom(9_000), "leaves the reserve");
        assertFalse(h.hasRoom(9_001), "eats into it");
        assertTrue(hub(0, 1_000).hasRoom(0), "nothing to download");
    }
}
