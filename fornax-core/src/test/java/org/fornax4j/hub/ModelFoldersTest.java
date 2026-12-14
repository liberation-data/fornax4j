package org.fornax4j.hub;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.fornax4j.hub.ModelSet.Part;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class ModelFoldersTest {
    @TempDir Path dir;

    private Path file(String rel) throws Exception {
        Path p = dir.resolve(rel);
        Files.createDirectories(p.getParent());
        Files.write(p, new byte[1]);
        return p;
    }

    /** The ComfyUI folder a repo's file is in, at any depth: the folder, never the file's own name (#889). */
    @Test void setFolderIsTheFoldersOfASetsParts() {
        assertEquals(Optional.of("vae"), ModelFolders.setFolder("split/vae/x.safetensors"));
        assertEquals(Optional.of("diffusion_models"), ModelFolders.setFolder("split_files/diffusion_models/x.gguf"));
        assertEquals(Optional.of("text_encoders"), ModelFolders.setFolder("text_encoders/x.gguf"));
        assertEquals(Optional.empty(), ModelFolders.setFolder("vae"));   // a file named so
        assertEquals(Optional.empty(), ModelFolders.setFolder("Q8_0/m-Q8_0.gguf"));
        assertEquals(Optional.empty(), ModelFolders.setFolder("LLM/qwen-Q4_K_M.gguf"));   // whole models
        assertEquals(Optional.empty(), ModelFolders.setFolder("checkpoints/sd15.safetensors"));
        ModelFolders.refuseSetParts("o/m", List.of("m.gguf", "Q8_0/m.gguf"));
        var e = assertThrows(IllegalArgumentException.class, () -> ModelFolders.refuseSetParts("o/m", List.of("m.gguf", "split/vae/v.safetensors")));
        assertTrue(e.getMessage().startsWith("o/m split/vae/v.safetensors is a part of a ComfyUI model set (vae/)"), e.getMessage());
    }

    @Test void findsAFileAtItsRepoPath() throws Exception {
        Path p = file("diffusion_models/ltx-2.5-22b-distilled-transformer-comfy-int8-convrot.safetensors");
        var folders = new ModelFolders(List.of(dir));
        assertEquals(Optional.of(p), folders.find(ModelCatalog.require("ltx-2.5-distilled").part("diffusion_model").orElseThrow()));
    }

    @Test void dropsComfyOrgsSplitFilesPrefix() throws Exception {
        Path p = file("vae/flux2-vae.safetensors");
        assertEquals(Optional.of(p), new ModelFolders(List.of(dir)).find(Part.of("vae", "Comfy-Org/flux2-dev", "split_files/vae/flux2-vae.safetensors")));
    }

    @Test void looksInTheRolesComfyFoldersByFileName() throws Exception {
        Path p = file("ComfyUI/models/unet/flux-2-klein-base-4b-fp8.safetensors");   // a ComfyUI root: searched in its models/
        var folders = new ModelFolders(List.of(dir.resolve("ComfyUI")));
        assertEquals(Optional.of(p), folders.find(ModelCatalog.require("flux2-klein").part("diffusion_model").orElseThrow()));
        assertEquals(Optional.empty(), folders.find(ModelCatalog.require("flux2-klein").part("vae").orElseThrow()));
    }

    @Test void theRolesFolderComesFirst() throws Exception {
        file("checkpoints/model.safetensors");
        Path vae = file("vae/model.safetensors");
        assertEquals(Optional.of(vae), new ModelFolders(List.of(dir)).find("vae", "model.safetensors"));
    }

    @Test void aProjectorWhoseNameDoesntSayItsModelIsFoundOnlyUnderItsRepo() throws Exception {
        var folders = new ModelFolders(List.of(dir));
        Part medgemma = ModelCatalog.require("medgemma-4b").part("mmproj").orElseThrow();   // mmproj-F16.gguf
        Part other = Part.of("mmproj", "unsloth/other-GGUF", "mmproj-F16.gguf");
        for (String f : List.of("", "clip/", "text_encoders/", "models/", "models/clip_vision/")) file(f + "mmproj-F16.gguf");
        assertEquals(Optional.empty(), folders.find(medgemma));   // whose is it?
        assertEquals(Optional.empty(), folders.find("mmproj", "mmproj-F16.gguf"));
        Path its = file("unsloth/medgemma-1.5-4b-it-GGUF/mmproj-F16.gguf");
        assertEquals(Optional.of(its), folders.find(medgemma));
        assertEquals(Optional.empty(), folders.find(other));
        Path byRepo = file("models/other-GGUF/mmproj-F16.gguf");
        assertEquals(Optional.of(byRepo), folders.find(other));
    }

    @Test void aModelFolderMayItselfBeTheRepos() throws Exception {
        Part medgemma = ModelCatalog.require("medgemma-4b").part("mmproj").orElseThrow();
        Path p = file("medgemma-1.5-4b-it-GGUF/mmproj-F16.gguf");
        file("medgemma-1.5-4b-it-GGUF/unsloth/medgemma-1.5-4b-it-GGUF/mmproj-F16.gguf");   // after its own
        var folders = new ModelFolders(List.of(p.getParent()));
        assertEquals(Optional.of(p), folders.find(medgemma));
        assertEquals(Optional.empty(), folders.find(Part.of("mmproj", "unsloth/4b-it-GGUF", "mmproj-F16.gguf")));
        assertEquals(Optional.empty(), folders.find("mmproj", "mmproj-F16.gguf"));
    }

    @Test void aRepoFolderMayBeRelativeOrHaveDots() throws Exception {
        Path cwd = Path.of("").toAbsolutePath();   // named as the repo is; the file is below it
        Path sub = Files.createTempDirectory(Files.createDirectories(Path.of("build")), "model-folder");
        Path p = Files.createFile(sub.resolve("mmproj-F16.gguf"));
        try {
            Part part = Part.of("mmproj", "org/" + cwd.getFileName(), p.toString().replace('\\', '/'));
            for (Path d : List.of(Path.of("."), cwd, cwd.resolve("."), cwd.resolve("build/.."), Path.of(cwd + "/")))
                assertTrue(new ModelFolders(List.of(d)).find(part).isPresent(), d.toString());
            assertEquals(Optional.empty(), new ModelFolders(List.of(cwd.getRoot())).find(part));
        } finally {
            Files.delete(p);
            Files.delete(sub);
        }
    }

    @Test void aProjectorNamedForItsModelIsStillFoundByName() throws Exception {
        Path p = file("clip/mmproj-Qwen3VL-4B-Instruct-Q8_0.gguf");
        assertEquals(Optional.of(p), new ModelFolders(List.of(dir)).find(ModelCatalog.require("qwen3-vl-4b").part("mmproj").orElseThrow()));
    }

    @Test void itsRepoFolderComesFirstForAnyFile() throws Exception {
        file("vae/v.safetensors");
        Path p = file("org/repo/vae/v.safetensors");
        assertEquals(Optional.of(p), new ModelFolders(List.of(dir)).find(Part.of("vae", "org/repo", "vae/v.safetensors")));
    }

    @Test void aRepoDoesntLeadOutOfTheFolder() throws Exception {
        file("mmproj-F16.gguf");
        var folders = new ModelFolders(List.of(Files.createDirectories(dir.resolve("a"))));
        for (String repo : List.of("org/..", "../a", "./..", "./a", "org/."))   // a/../mmproj-F16.gguf is there
            assertThrows(IllegalArgumentException.class, () -> folders.find(Part.of("mmproj", repo, "mmproj-F16.gguf")), repo);
    }

    @Test void whichProjectorNamesSayNothing() {
        for (String n : List.of("mmproj.gguf", "mmproj-F16.gguf", "mmproj-BF16.gguf", "a/mmproj-f32.gguf", "mmproj-Q8_0.gguf",
                "mmproj-Q4_K_M.gguf", "mmproj-model-f16.gguf", "mmproj-fp16.gguf", "MMPROJ-F16.GGUF",
                "mmproj_f16.gguf", "mmproj.fp32.gguf", "mmproj-Q3_K_XL.gguf")) assertTrue(ModelFolders.nameless(n), n);
        for (String n : List.of("mmproj-Qwen3VL-4B-Instruct-Q8_0.gguf", "mmproj-OCRia-1-f16.gguf", "PaddleOCR-VL-1.6-GGUF-mmproj.gguf",
                "mmproj-F16.safetensors", "model-Q8_0.gguf", "mmproj-Q8_0/model.gguf",
                "mmproj-Q8_0_medgemma.gguf")) assertFalse(ModelFolders.nameless(n), n);
    }

    @Test void readsFornaxsSettingAndStudiosOld() {
        String a = dir.resolve("a").toString(), b = dir.resolve("b").toString(), c = dir.resolve("c").toString();
        try {
            System.setProperty(ModelFolders.PROPERTY, a + File.pathSeparator + b);
            System.setProperty(ModelFolders.STUDIO_PROPERTY, c + File.pathSeparator + a);
            List<Path> dirs = ModelFolders.configured().dirs();
            assertEquals(List.of(Path.of(a), Path.of(b)), dirs.subList(0, 2));
            assertTrue(dirs.contains(Path.of(c)));
            assertEquals(dirs.size(), dirs.stream().distinct().count());
        } finally {
            System.clearProperty(ModelFolders.PROPERTY);
            System.clearProperty(ModelFolders.STUDIO_PROPERTY);
        }
    }
}
