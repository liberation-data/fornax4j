package org.liberationdata.fornax.cli;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelFolders;
import org.liberationdata.fornax.hub.ModelSet;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code fornax rm} with ACE-Step downloaded, in a cache made in a temporary folder: ace-step-turbo's files are all
 * ace-step's, so removing ace-step would break it. No network, no models.
 */
class RemoveTest {
    static final String ACE = "Serveurperso/ACE-Step-1.5-GGUF";

    @TempDir Path root;
    FornaxHub hub;
    ByteArrayOutputStream out = new ByteArrayOutputStream();

    @BeforeEach
    void cache() throws Exception {
        Path cache = root.resolve("hub");
        for (var p : ModelCatalog.require("ace-step").parts()) ModelsTest.put(cache, p.primary().repo(), p.primary().file());
        hub = FornaxHub.builder().cacheRoot(cache).modelFolders(ModelFolders.none()).offline(true).build();
    }

    int rm(String answer, boolean interactive, String... argv) throws Exception {
        Args a = Args.parse(List.of(argv), Set.of(), Remove.FLAGS);
        return Remove.run(a, hub, new PrintStream(out, true, StandardCharsets.UTF_8),
                new BufferedReader(new StringReader(answer)), interactive);
    }

    boolean available(String id) { return hub.status(ModelCatalog.require(id)).available(); }

    String said() { return out.toString(StandardCharsets.UTF_8); }

    @Test
    void removingTheLargerModelWithoutATerminalNamesTheSmallerAndRefuses() {
        var e = assertThrows(Main.Failure.class, () -> rm("", false, "ace-step"));
        assertTrue(e.getMessage().contains("ace-step-turbo"), e.getMessage());
        assertTrue(e.getMessage().contains("--dry-run") && e.getMessage().contains("--yes"), e.getMessage());
        assertTrue(available("ace-step") && available("ace-step-turbo"), "nothing deleted");
    }

    @Test
    void removingTheLargerModelOnATerminalAsksAndNoKeepsEverything() throws Exception {
        assertEquals(1, rm("\n", true, "ace-step"));
        assertTrue(said().contains("ace-step-turbo") && said().contains("[y/N]"), said());
        assertTrue(said().contains("Nothing removed"), said());
        assertTrue(available("ace-step") && available("ace-step-turbo"));

        assertEquals(0, rm("y\n", true, "ace-step"));
        assertFalse(available("ace-step"));
        assertFalse(available("ace-step-turbo"));
    }

    @Test
    void anyAnswerButYesKeepsEverythingAndYesInAnyCaseRemoves() throws Exception {
        assertEquals(1, rm("maybe\n", true, "ace-step"));
        assertEquals(1, rm("", true, "ace-step"));   // stdin closed before an answer
        assertTrue(available("ace-step") && available("ace-step-turbo"));

        assertEquals(0, rm(" YES \n", true, "ace-step"));
        assertFalse(available("ace-step"));
    }

    @Test
    void dryRunListsEachFileAndTheBrokenModelAndDeletesNothing() throws Exception {
        assertEquals(0, rm("", false, "ace-step", "--dry-run"));
        for (var p : ModelCatalog.require("ace-step").parts()) assertTrue(said().contains(p.primary().fileName()), said());
        assertTrue(said().contains("would break") && said().contains("ace-step-turbo"), said());
        assertTrue(available("ace-step") && available("ace-step-turbo"));
    }

    @Test
    void yesRemovesWithoutAsking() throws Exception {
        assertEquals(0, rm("", false, "ace-step", "--yes"));
        assertFalse(said().contains("[y/N]"), said());
        assertTrue(said().contains("ace-step-turbo will need pulling again"), said());
        assertFalse(available("ace-step"));
        assertFalse(available("ace-step-turbo"));
    }

    @Test
    void twoBrokenModelsAreBothNamed() throws Exception {
        var turbo = ModelCatalog.require("ace-step-turbo");
        var copy = new ModelSet("ace-step-turbo-copy", turbo.kind(), turbo.title(), turbo.engine(), turbo.parts(),
                turbo.license(), turbo.gated(), List.of());
        List<ModelSet> catalogue = new ArrayList<>(ModelCatalog.all());
        catalogue.add(copy);
        hub = FornaxHub.builder().cacheRoot(root.resolve("hub")).modelFolders(ModelFolders.none()).offline(true)
                .catalogue(catalogue).build();
        var e = assertThrows(Main.Failure.class, () -> rm("", false, "ace-step"));
        assertTrue(e.getMessage().contains("ace-step-turbo, ace-step-turbo-copy need, so they would"), e.getMessage());
    }

    @Test
    void removingTheSmallerModelKeepsTheLargerModelsFilesWithoutAsking() throws Exception {
        assertEquals(0, rm("", false, "ace-step-turbo"));
        assertTrue(said().contains("kept"), said());
        assertTrue(available("ace-step"));
    }

    // ---- a model pulled by reference (#758) ----

    static final String REPO = "someone/Thing-GGUF";

    Path snapshot(String file) { return root.resolve("hub/models--someone--Thing-GGUF/snapshots/abc/" + file); }

    void pulled(String... files) throws Exception {
        for (String f : files) ModelsTest.put(root.resolve("hub"), REPO, f);
    }

    @Test
    void aReferenceWithATagRemovesOnlyThatModelsFiles() throws Exception {
        pulled("Thing-Q4_K_M.gguf", "Thing-Q8_0.gguf");
        assertEquals(0, rm("", false, REPO + ":Q4_K_M"));
        assertTrue(said().contains(REPO + ":Q4_K_M: freed"), said());
        assertFalse(java.nio.file.Files.exists(snapshot("Thing-Q4_K_M.gguf"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
        assertTrue(java.nio.file.Files.isRegularFile(snapshot("Thing-Q8_0.gguf")), "the other quant stays");
        assertTrue(available("ace-step"), "catalogue models untouched");
    }

    @Test
    void aFileByItsNameIsTakenAsTheTag() throws Exception {
        pulled("Thing-Q4_K_M.gguf", "mmproj-Thing-F16.gguf");
        assertEquals(0, rm("", false, REPO + ":mmproj-Thing-F16.gguf"));
        assertFalse(java.nio.file.Files.exists(snapshot("mmproj-Thing-F16.gguf"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
        assertTrue(java.nio.file.Files.isRegularFile(snapshot("Thing-Q4_K_M.gguf")));
    }

    @Test
    void aRepoAloneRemovesEveryFileOfItInTheCache() throws Exception {
        pulled("Thing-Q4_K_M.gguf", "Thing-Q8_0.gguf", "mmproj-Thing-F16.gguf");
        assertEquals(0, rm("", false, REPO, "--dry-run"));
        for (String f : List.of("Thing-Q4_K_M.gguf", "Thing-Q8_0.gguf", "mmproj-Thing-F16.gguf"))
            assertTrue(said().contains(f), said());
        assertTrue(java.nio.file.Files.isRegularFile(snapshot("Thing-Q8_0.gguf")), "a dry run deletes nothing");
        assertEquals(0, rm("", false, REPO));
        assertFalse(java.nio.file.Files.exists(root.resolve("hub/models--someone--Thing-GGUF/blobs/Thing-Q8_0.gguf.blob")));
        assertFalse(java.nio.file.Files.exists(snapshot("Thing-Q4_K_M.gguf"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    void aReferenceAtACommitRemovesThatSnapshotsFile() throws Exception {
        pulled("Thing-Q4_K_M.gguf");
        Path repoDir = root.resolve("hub/models--someone--Thing-GGUF"), commit = repoDir.resolve("snapshots/" + "c".repeat(40));
        java.nio.file.Files.move(repoDir.resolve("snapshots/abc"), commit);
        assertEquals(0, rm("", false, REPO + "@" + "c".repeat(40) + ":Q4_K_M"));
        assertFalse(java.nio.file.Files.exists(repoDir), "its only file gone, the repo's folder goes too");
    }

    @Test
    void aSplitGgufsPartsGoTogether() throws Exception {
        pulled("Thing-Q6_K-00001-of-00002.gguf", "Thing-Q6_K-00002-of-00002.gguf", "Thing-Q8_0.gguf");
        assertEquals(0, rm("", false, REPO + ":Q6_K"));
        assertFalse(java.nio.file.Files.exists(snapshot("Thing-Q6_K-00001-of-00002.gguf"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
        assertFalse(java.nio.file.Files.exists(snapshot("Thing-Q6_K-00002-of-00002.gguf"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
        assertTrue(java.nio.file.Files.isRegularFile(snapshot("Thing-Q8_0.gguf")));
    }

    @Test
    void aTagMatchingSeveralModelsInTheCacheNamesThemAndRemovesNothing() throws Exception {
        pulled("Thing-Q4_K_M.gguf", "Thing-UD-Q4_K_M.gguf");
        var e = assertThrows(Main.Failure.class, () -> rm("", false, REPO + ":Q4_K_M"));
        assertTrue(e.getMessage().contains(REPO + ":Thing-Q4_K_M.gguf") && e.getMessage().contains(REPO + ":Thing-UD-Q4_K_M.gguf"),
                e.getMessage());
        assertTrue(java.nio.file.Files.isRegularFile(snapshot("Thing-Q4_K_M.gguf")));
    }

    @Test
    void aReferenceToACatalogueModelsFileKeepsItWhileThatModelIsDownloaded() throws Exception {
        String vae = ModelCatalog.require("ace-step").parts().stream().filter(p -> p.role().equals("vae")).findFirst()
                .orElseThrow().primary().file();
        assertEquals(0, rm("", false, ACE + ":" + vae));
        assertTrue(said().contains("kept"), said());
        assertTrue(available("ace-step") && available("ace-step-turbo"));
    }

    @Test
    void aReferenceNotInTheCacheOrOnABranchIsRefusedInWords() throws Exception {
        pulled("Thing-Q4_K_M.gguf");
        var missing = assertThrows(Main.Failure.class, () -> rm("", false, "someone/Other-GGUF"));
        assertTrue(missing.getMessage().contains("isn't in the Hugging Face cache"), missing.getMessage());
        var noQuant = assertThrows(Main.Failure.class, () -> rm("", false, REPO + ":Q2_K"));
        assertTrue(noQuant.getMessage().contains("isn't in the Hugging Face cache"), noQuant.getMessage());
        var branch = assertThrows(Main.Failure.class, () -> rm("", false, REPO + "@dev:Q4_K_M"));
        assertTrue(branch.getMessage().contains("without the revision, or at a commit"), branch.getMessage());
        var commit = assertThrows(Main.Failure.class, () -> rm("", false, REPO + "@" + "c".repeat(40) + ":Q4_K_M"));
        assertTrue(commit.getMessage().contains("isn't in the Hugging Face cache"), commit.getMessage());
        var alias = assertThrows(Main.Failure.class, () -> rm("", false, "no-such-alias"));
        assertTrue(alias.getMessage().contains("org/name[:file]"), alias.getMessage());
        assertTrue(java.nio.file.Files.isRegularFile(snapshot("Thing-Q4_K_M.gguf")));
    }
}
