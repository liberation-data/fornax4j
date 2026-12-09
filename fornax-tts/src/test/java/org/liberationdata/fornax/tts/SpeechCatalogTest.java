package org.liberationdata.fornax.tts;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.hub.ModelCatalog;
import org.liberationdata.fornax.hub.ModelSet;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The catalogue's speech sets are the files TtsModel.Weights names, so fornax pull fetches what TtsModel loads. */
class SpeechCatalogTest {
    @Test void eachSpeechSetHasItsWeightsFiles() {
        Map<String, TtsModel.Weights> sets = Map.of("kokoro", TtsModel.Weights.KOKORO, "zonos3-mini", TtsModel.Weights.ZONOS3,
                "voxcpm2", TtsModel.Weights.VOXCPM2, "lfm3-audio", TtsModel.Weights.LFM3_AUDIO);
        sets.forEach((id, w) -> {
            ModelSet m = ModelCatalog.require(id);
            assertEquals(ModelSet.Kind.SPEECH, m.kind(), id);
            var gguf = m.part("gguf").orElseThrow().primary();
            var mmproj = m.part("mmproj").orElseThrow().primary();
            assertEquals(w.repo, gguf.repo(), id);
            assertEquals(w.modelFile, gguf.file(), id);
            assertEquals(w.repo, mmproj.repo(), id);
            assertEquals(w.mmprojFile, mmproj.file(), id);
            assertEquals("fornax pull " + id, w.downloadCommand(), id);
        });
    }

    /** LFM3-Audio's speech set is TtsModel's by its name, and shows its licence before anything downloads. */
    @Test void lfm3AudioIsNamedAsTtsModelNamesItAndShowsItsLicence() {
        ModelSet m = ModelCatalog.require("lfm3-audio");
        assertEquals(TtsModel.Weights.LFM3_AUDIO, TtsModel.Weights.named(m.id()));
        assertEquals(ModelCatalog.LFM3_LICENSE, m.license());
    }

    /** Weights outside the catalogue are fetched with hf, model and mmproj in one command. */
    @Test void weightsOutsideTheCatalogueAreFetchedWithHf() {
        var w = TtsModel.Weights.TINY_VOCA;
        assertEquals("hf download " + w.repo + " " + w.modelFile + " " + w.mmprojFile, w.downloadCommand());
    }
}
