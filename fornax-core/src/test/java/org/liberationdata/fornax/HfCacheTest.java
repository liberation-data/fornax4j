package org.liberationdata.fornax;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelFolders;
import org.liberationdata.fornax.hub.ModelSet.Source;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class HfCacheTest {
    @TempDir Path root;

    Path link(String repo, String commit, String file, String blob) throws Exception {
        Path dir = root.resolve("models--" + repo.replace("/", "--"));
        Path b = dir.resolve("blobs").resolve(blob);
        Files.createDirectories(b.getParent());
        if (!Files.exists(b)) Files.writeString(b, blob);
        Path snap = dir.resolve("snapshots").resolve(commit).resolve(file);
        Files.createDirectories(snap.getParent());
        Files.createSymbolicLink(snap, snap.getParent().relativize(b));
        return snap;
    }

    @Test
    void listsReposAndTheirFiles() throws Exception {
        Path old = link("org/Model-GGUF", "c1", "a.gguf", "old");
        Path main = link("org/Model-GGUF", "c2", "a.gguf", "new");
        link("org/Model-GGUF", "c1", "sub/b.json", "b");
        Path dangling = root.resolve("models--org--Model-GGUF/snapshots/c2/partial.gguf");
        Files.createSymbolicLink(dangling, Path.of("../../blobs/not-there"));
        Files.writeString(root.resolve("models--org--Model-GGUF/snapshots/c2/c.gguf.copying"), "half");   // a copy not yet whole
        Files.createDirectories(root.resolve("models--org--Model-GGUF/refs"));
        Files.writeString(root.resolve("models--org--Model-GGUF/refs/main"), "c2");
        link("another/one", "c", "x.bin", "x");
        Files.createDirectories(root.resolve("datasets--org--data"));
        Files.createDirectories(root.resolve(".locks/models--org--Model-GGUF"));

        assertEquals(List.of("another/one", "org/Model-GGUF"), HfCache.repos(root));
        var files = HfCache.files(root, "org/Model-GGUF");
        assertEquals(List.of("a.gguf", "sub/b.json"), List.copyOf(files.keySet()));
        assertEquals(main, files.get("a.gguf"), "refs/main's snapshot first");
        assertNotEquals(old, files.get("a.gguf"));
        assertEquals(Map.of("a.gguf", main), HfCache.snapshotFiles(root.resolve("models--org--Model-GGUF/snapshots/c2")),
                "one snapshot's: not the dangling link, nor the copy not yet whole");
        assertTrue(HfCache.files(root, "no/such").isEmpty());
        assertTrue(HfCache.repos(root.resolve("missing")).isEmpty());
    }

    /** A catalogue file is the one it is pinned to (as FornaxHub's status has it), so an engine loads that and no other. */
    @Test
    void aCatalogueFileIsThePinnedOneNotAnotherVersionAtItsPath() throws Exception {
        Source pinned = ModelCatalog.require("qwen3-0.6b").parts().get(0).primary();
        String repo = pinned.repo(), file = pinned.file();
        link(repo, "0".repeat(40), file, "another-version");   // the repo's file at that path, at another commit
        assertEquals(Optional.empty(), HfCache.find(root, repo, file), "another version of the file isn't it");

        Path earlier = link(repo, "1".repeat(40), file, pinned.sha256());   // the repo moved on, the file didn't
        assertEquals(Optional.of(earlier), HfCache.find(root, repo, file));
        Path atPin = link(repo, pinned.revision(), file, pinned.sha256());
        assertEquals(Optional.of(atPin), HfCache.find(root, repo, file), "the pinned commit's own snapshot first");
    }

    @Test
    void theDownloadCommandForACatalogueFileFetchesItsPinnedCommit() {
        Source pinned = ModelCatalog.require("qwen3-0.6b").parts().get(0).primary();
        assertEquals("hf download " + pinned.repo() + " " + pinned.file() + " --revision " + pinned.revision(),
                HfCache.downloadCommand(pinned.repo(), pinned.file()), "main may have another version at that path");
        assertEquals("hf download org/Model-GGUF a.gguf", HfCache.downloadCommand("org/Model-GGUF", "a.gguf"));
    }

    /** A catalogue model's files are fetched by its name; any other file, or a catalogue file at another commit, by hf. */
    @Test
    void theFetchCommandNamesFornaxPullForACatalogueModel() {
        var vl = ModelCatalog.require("qwen3-vl-4b");
        Source gguf = vl.part("gguf").orElseThrow().primary(), mmproj = vl.part("mmproj").orElseThrow().primary();
        assertEquals("fornax pull qwen3-vl-4b", HfCache.fetchCommand(gguf.repo(), gguf.file()));
        assertEquals("fornax pull qwen3-vl-4b", HfCache.fetchCommand(gguf.repo(), gguf.file(), mmproj.file()));
        assertEquals("fornax pull qwen3-vl-4b", HfCache.fetchCommand(gguf, mmproj));
        assertEquals("hf download org/Model-GGUF a.gguf", HfCache.fetchCommand("org/Model-GGUF", "a.gguf"));
        assertEquals("hf download " + gguf.repo() + " " + gguf.file() + " other.gguf --revision " + gguf.revision(),
                HfCache.fetchCommand(gguf.repo(), gguf.file(), "other.gguf"), "no set pulls both: hf, at the pin");
        String commit = "a".repeat(40);
        assertEquals("hf download " + gguf.repo() + " " + gguf.file() + " --revision " + commit,
                HfCache.fetchCommand(new Source(gguf.repo(), gguf.file(), commit)), "another commit is another file");
        assertEquals("hf download org/Model-GGUF a.gguf --revision " + commit,
                HfCache.fetchCommand(new Source("org/Model-GGUF", "a.gguf", commit)));
    }

    /** require's failure, in an empty cache, names the command that fetches the file: fornax pull for a catalogue model's. */
    @Test
    void requireFailsWithFornaxPullForACatalogueFile() {
        Source file = ModelCatalog.require("qwen3-4b").part("gguf").orElseThrow().primary();
        String pull = "fetch it with: fornax pull qwen3-4b";
        var e = assertThrows(IllegalStateException.class, () -> HfCache.require(root, ModelFolders.none(), file.repo(), file.file()));
        assertTrue(e.getMessage().endsWith(root + "): " + file.repo() + " " + file.file() + "\n  " + pull), e.getMessage());
        e = assertThrows(IllegalStateException.class, () -> HfCache.require(root, ModelFolders.none(), file));
        assertTrue(e.getMessage().endsWith(pull), e.getMessage());
        e = assertThrows(IllegalStateException.class, () -> HfCache.require(root, ModelFolders.none(), "org/No-Such-GGUF", "a.gguf"));
        assertTrue(e.getMessage().endsWith("fetch it with: hf download org/No-Such-GGUF a.gguf"), e.getMessage());
    }

    /**
     * A pull takes a part's copy already on disk, another repo's or one in a model folder, and downloads nothing; so for
     * a file find can't see that way, the command is hf download, which fetches the file itself.
     */
    @Test
    void aPartOnDiskAsAnotherCopyIsFetchedWithHf(@TempDir Path folder) throws Exception {
        var llm = ModelCatalog.require("qwen-image").part("llm").orElseThrow();
        Source primary = llm.primary(), copy = llm.sources().get(1);
        String hf = "hf download " + primary.repo() + " " + primary.file() + " --revision " + primary.revision();
        assertTrue(HfCache.fetchCommand(root, ModelFolders.none(), primary.repo(), primary.file()).startsWith("fornax pull "));
        link(copy.repo(), copy.revision(), copy.file(), copy.sha256());   // the HunyuanVideo repo's copy
        assertEquals(hf, HfCache.fetchCommand(root, ModelFolders.none(), primary.repo(), primary.file()));
        var e = assertThrows(IllegalStateException.class, () -> HfCache.require(root, ModelFolders.none(), primary));
        assertTrue(e.getMessage().endsWith("fetch it with: " + hf), e.getMessage());

        Source gguf = ModelCatalog.require("qwen3-4b").part("gguf").orElseThrow().primary();
        Files.writeString(folder.resolve(gguf.file()), "a ComfyUI folder's copy");
        assertEquals("hf download " + gguf.repo() + " " + gguf.file() + " --revision " + gguf.revision(),
                HfCache.fetchCommand(root, new ModelFolders(List.of(folder)), gguf.repo(), gguf.file()));
        link(gguf.repo(), gguf.revision(), gguf.file(), gguf.sha256());
        assertEquals("fornax pull qwen3-4b", HfCache.fetchCommand(root, new ModelFolders(List.of(folder)), gguf.repo(), gguf.file()),
                "downloaded where find looks: the pull and find agree");
    }

    /**
     * A file pinned outside the catalogue, by its Source: its commit's file or the blob of its sha256, never another
     * version at that path; its command fetches that commit, and require fails with it.
     */
    @Test
    void aSourcePinnedOutsideTheCatalogueIsFoundAndFetchedAtItsCommit() throws Exception {
        String commit = "a".repeat(40), sha = "b".repeat(64);
        var pinned = new Source("org/Model-GGUF", "a.gguf", commit, sha);
        link("org/Model-GGUF", "0".repeat(40), "a.gguf", "another-version");
        assertEquals(Optional.empty(), HfCache.find(root, pinned), "another version at that path");
        Path linked = link("org/Model-GGUF", "1".repeat(40), "a.gguf", sha);
        assertEquals(Optional.of(linked), HfCache.find(root, pinned), "another commit's link to its blob");

        assertEquals("hf download org/Model-GGUF a.gguf --revision " + commit, HfCache.downloadCommand(pinned));
        assertEquals("hf download org/Model-GGUF a.gguf mmproj.gguf --revision " + commit,
                HfCache.downloadCommand(pinned, new Source("org/Model-GGUF", "mmproj.gguf", commit)));
        assertEquals("hf download org/Model-GGUF a.gguf", HfCache.downloadCommand(new Source("org/Model-GGUF", "a.gguf")),
                "main needs no --revision");
        assertThrows(IllegalArgumentException.class,
                () -> HfCache.downloadCommand(pinned, new Source("org/Model-GGUF", "mmproj.gguf", "c".repeat(40))));
        assertThrows(IllegalArgumentException.class, () -> HfCache.downloadCommand(pinned, new Source("other/Repo", "x.gguf", commit)));

        var absent = new Source("org/No-Such-GGUF", "a.gguf", commit, sha);   // in no cache, the real one included
        var e = assertThrows(IllegalStateException.class, () -> HfCache.require(absent));
        assertTrue(e.getMessage().startsWith("Not in the Hugging Face cache (") && e.getMessage()
                .endsWith("org/No-Such-GGUF a.gguf\n  fetch it with: " + HfCache.downloadCommand(absent)), e.getMessage());
    }

    @Test
    void aFileOutsideTheCatalogueIsInAnySnapshotRefsMainFirst() throws Exception {
        link("org/Model-GGUF", "c1", "a.gguf", "old");
        Path main = link("org/Model-GGUF", "c2", "a.gguf", "new");
        Files.createDirectories(root.resolve("models--org--Model-GGUF/refs"));
        Files.writeString(root.resolve("models--org--Model-GGUF/refs/main"), "c2");

        assertEquals(Optional.of(main), HfCache.find(root, "org/Model-GGUF", "a.gguf"));
        assertEquals(Optional.empty(), HfCache.find(root, "org/Model-GGUF", "missing.gguf"));
        assertEquals(Optional.empty(), HfCache.find(root, "no/such", "a.gguf"));
    }

    @Test
    void aRepoOrPathThatIsNotOneIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> HfCache.find(root, "no-org", "a.gguf"));
        assertThrows(IllegalArgumentException.class, () -> HfCache.find(root, "org/Model-GGUF", "../../outside.gguf"));
    }
}
