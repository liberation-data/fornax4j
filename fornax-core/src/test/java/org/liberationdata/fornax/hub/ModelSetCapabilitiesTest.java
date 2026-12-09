package org.liberationdata.fornax.hub;

import org.junit.jupiter.api.Test;
import org.liberationdata.fornax.api.Capability;
import org.liberationdata.fornax.hub.ModelSet.Kind;
import org.liberationdata.fornax.hub.ModelSet.Part;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ModelSetCapabilitiesTest {
    private static final ModelSet BASE = ModelSet.of("m", Kind.VISION, "M", "llama.cpp",
            Part.of("model", "r/m", "m.gguf"), Part.of("mmproj", "r/m", "mmproj.gguf"));

    /** The module that runs a set, by its engine (and, for llama.cpp, its kind); null for an engine no module binds (#580). */
    @Test void moduleByEngine() {
        Part p = Part.of("model", "r/m", "m.gguf");
        assertEquals("fornax-acestep", ModelSet.of("a", Kind.SONG, "A", "acestep.cpp", p).module());
        assertEquals("fornax-yue2", ModelSet.of("y", Kind.SONG, "Y", "yue2.cpp", p).module());
        assertEquals("fornax-llama", ModelSet.of("c", Kind.CHAT, "C", "llama.cpp", p).module());
        assertEquals("fornax-tts", ModelSet.of("s", Kind.SPEECH, "S", "llama.cpp", p).module());
        assertEquals("fornax-whisper", ModelSet.of("w", Kind.TRANSCRIPTION, "W", "whisper.cpp", p).module());
        assertNull(ModelSet.of("o", Kind.CHAT, "O", "odd.cpp", p).module());
        ModelCatalog.all().forEach(m -> assertNotNull(m.module(), m.id() + " runs on " + m.engine() + ", which no module is named for"));
    }

    /** A set the catalogue says nothing about has none, through either constructor or of(). */
    @Test void noneUnlessDeclared() {
        assertEquals(Set.of(), BASE.capabilities());
        assertEquals(Set.of(), new ModelSet("m", Kind.CHAT, "M", "x", BASE.parts(), null, false, List.of()).capabilities());
    }

    /** In Capability's order, once each, whatever order they were declared in, and not to be changed after. */
    @Test void declaredInCapabilitysOrderOnceEach() {
        ModelSet m = BASE.withCapabilities(Capability.OCR, Capability.VISION, Capability.CHAT, Capability.VISION);
        assertEquals(List.of(Capability.CHAT, Capability.VISION, Capability.OCR), List.copyOf(m.capabilities()));
        assertThrows(UnsupportedOperationException.class, () -> m.capabilities().add(Capability.TOOLS));
        assertEquals(Set.of(), m.withCapabilities().capabilities());
    }

    /** The other with...s and without() keep them; a copy can't be changed through the set it was made from. */
    @Test void keptByTheOtherCopies() {
        ModelSet m = BASE.withCapabilities(Capability.CHAT, Capability.TRANSLATION);
        Set<Capability> want = Set.of(Capability.CHAT, Capability.TRANSLATION);
        assertEquals(want, m.withLicense("l").capabilities());
        assertEquals(want, m.withGated(true).capabilities());
        assertEquals(want, m.withAliases("a").capabilities());
        assertEquals(want, m.without("mmproj", "-text", " (text)").capabilities());

        Set<Capability> mutable = new java.util.HashSet<>(want);
        ModelSet copy = new ModelSet("m", Kind.CHAT, "M", "x", BASE.parts(), null, false, List.of(), mutable);
        mutable.add(Capability.TOOLS);
        assertEquals(want, copy.capabilities());
    }
}
