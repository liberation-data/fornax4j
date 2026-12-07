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
