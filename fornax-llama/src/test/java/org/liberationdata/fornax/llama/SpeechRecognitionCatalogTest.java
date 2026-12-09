package org.liberationdata.fornax.llama;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.hub.FornaxHub;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelFolders;
import org.liberationdata.fornax.hub.ModelSet;
import org.liberationdata.fornax.llama.LlamaModel.Weights;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The catalogue's Qwen3-ASR and LFM3-Audio transcription sets are the files LlamaModel.Weights names, so fornax pull fetches what LlamaModel loads,
 * and LlamaModel loads one by its alias with its mmproj. No native library needed.
 */
class SpeechRecognitionCatalogTest {
    @TempDir Path dir;

    @Test void eachLlamaCppTranscriptionSetHasItsWeightsFiles() {
        Map.of("qwen3-asr-0.6b", Weights.QWEN3_ASR_0_6B, "qwen3-asr-1.7b", Weights.QWEN3_ASR_1_7B,
                "lfm3-audio-asr", Weights.LFM3_AUDIO).forEach((id, w) -> {
            ModelSet m = ModelCatalog.require(id);
            assertEquals(ModelSet.Kind.TRANSCRIPTION, m.kind(), id);
            assertEquals("llama.cpp", m.engine(), id);
            var gguf = m.part("gguf").orElseThrow().primary();
            var mmproj = m.part("mmproj").orElseThrow().primary();
            assertEquals(List.of(w.repo, w.modelFile, w.repo, w.mmprojFile), List.of(gguf.repo(), gguf.file(), mmproj.repo(), mmproj.file()), id);
            assertTrue(w.audio(), id);
            assertFalse(w.vision(), id);
        });
    }

    @Test void anAliasBringsItsMmprojAndAWhisperAliasIsRefused() throws Exception {
        Weights w = Weights.QWEN3_ASR_0_6B;
        Path snapshot = dir.resolve("models--" + w.repo.replace("/", "--")).resolve("snapshots")
                .resolve(ModelCatalog.require("qwen3-asr-0.6b").part("gguf").orElseThrow().primary().revision());   // the commit it's pinned to
        Files.createDirectories(snapshot);
        Files.writeString(snapshot.resolve(w.modelFile), "gguf");
        Files.writeString(snapshot.resolve(w.mmprojFile), "mmproj");
        FornaxHub hub = FornaxHub.builder().cacheRoot(dir).modelFolders(ModelFolders.none()).token(null).offline(true).build();

        String[] files = LlamaModel.locate("qwen3-asr-0.6b", null, LlamaModel.Mode.CHAT, hub);
        assertEquals(snapshot.resolve(w.modelFile).toString(), files[0]);
        assertEquals(snapshot.resolve(w.mmprojFile).toString(), files[1]);
        var e = assertThrows(IllegalArgumentException.class, () -> LlamaModel.locate("whisper-base.en", null, LlamaModel.Mode.CHAT, hub));
        assertTrue(e.getMessage().contains("isn't a GGUF language model"), e.getMessage());
    }
}
