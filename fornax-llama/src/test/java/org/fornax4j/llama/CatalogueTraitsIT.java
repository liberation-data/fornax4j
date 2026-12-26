package org.fornax4j.llama;

import org.fornax4j.Models;
import org.junit.jupiter.api.Test;
import org.fornax4j.HfCache;
import org.fornax4j.api.Capability;
import org.fornax4j.hub.GgufHeader;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.ModelSet.Kind;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The catalogue's declared traits ({@link ModelCatalog#declared}), which models are listed with before they are
 * downloaded, against what their files say once they are, so the two can't drift: each chat model's template, read by
 * the engine library as a listing reads it ({@link ChatTemplates#SHARED}), gives every template trait it declares, and
 * more only where the catalogue knows the model hasn't it (a template that takes thinking on a model that never thinks);
 * each vision model's mmproj has the encoders for the images, and the audio, it declares. A model not in the Hugging
 * Face cache is skipped, and said; nothing is downloaded.
 */
@Models(reads = "qwen3-0.6b")   // headers, read: one chat model at least; any other one there is checked too
class CatalogueTraitsIT {
    /** What a template gives. */
    private static final Set<Capability> TEMPLATE = EnumSet.of(Capability.TOOLS, Capability.GENERIC_TOOLS, Capability.THINKING);
    /** What the catalogue may know a model hasn't got, though its template takes it. */
    private static final Set<Capability> MAY_LACK = EnumSet.of(Capability.THINKING);

    @Test void everyChatModelsTemplateGivesWhatTheCatalogueDeclares() {
        String lib = System.getProperty("fornax.library.path");
        assumeTrue(lib != null && new File(lib, System.mapLibraryName("fornax_llama")).isFile(), "native library not built");
        List<String> checked = new ArrayList<>(), missing = new ArrayList<>();
        for (ModelSet m : ModelCatalog.all()) {
            if (m.kind() != Kind.CHAT && m.kind() != Kind.VISION) continue;
            Optional<Path> gguf = cached(m, "gguf");
            if (gguf.isEmpty()) { missing.add(m.id()); continue; }
            Set<Capability> declared = ModelCatalog.declared(m);
            EnumSet<Capability> want = EnumSet.copyOf(TEMPLATE);
            want.retainAll(declared);
            Set<Capability> read = ChatTemplates.SHARED.traits(gguf.get());
            assertTrue(read.containsAll(want), m.id() + " declares " + want + "; its template gives " + read);
            EnumSet<Capability> extra = EnumSet.copyOf(TEMPLATE);
            extra.retainAll(read);
            extra.removeAll(want);
            assertTrue(MAY_LACK.containsAll(extra), m.id() + "'s template gives " + read + ", more than it declares (" + want
                    + ") by what only a model's own catalogue entry may take away");
            if (m.kind() == Kind.VISION) {
                Optional<Path> mmproj = cached(m, "mmproj");
                if (mmproj.isEmpty()) { missing.add(m.id() + " (mmproj)"); continue; }
                var h = GgufHeader.read(mmproj.get());
                assertEquals(Boolean.TRUE, h.get("clip.has_vision_encoder"), m.id() + " declares VISION");
                assertEquals(declared.contains(Capability.AUDIO_INPUT), Boolean.TRUE.equals(h.get("clip.has_audio_encoder")),
                        m.id() + " declares " + declared + "; its mmproj " + (Boolean.TRUE.equals(h.get("clip.has_audio_encoder"))
                                ? "has" : "hasn't") + " an audio encoder");
            } else {
                assertFalse(declared.contains(Capability.AUDIO_INPUT), m.id() + " has no mmproj to hear with");
            }
            checked.add(m.id());
        }
        System.out.println("checked " + checked + "; not in the Hugging Face cache, skipped: " + missing);
        assumeTrue(!checked.isEmpty(), "no catalogue chat model downloaded");
    }

    /** The set's file in this role, if it is in the Hugging Face cache. */
    private static Optional<Path> cached(ModelSet m, String role) {
        return m.part(role).flatMap(p -> p.sources().stream().map(HfCache::find).flatMap(Optional::stream).findFirst());
    }
}
