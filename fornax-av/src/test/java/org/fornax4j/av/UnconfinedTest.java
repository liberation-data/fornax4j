package org.fornax4j.av;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.fornax4j.Worker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

/** Where Linux has no Landlock (pretended): the worker refuses to decode by default, and decodes, warning, when told to. */
@EnabledOnOs(OS.LINUX)
class UnconfinedTest {
    @Test void refusesToDecodeUnconfinedByDefault() {
        Natives.assumeBundled();
        try (AudioDecoder d = AudioDecoder.open(Worker.Options.DEFAULT, Confinement.DEFAULT.pretendingNoLandlock())) {
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> d.decode(Natives.fixture("tone-s16.wav"), Decode.DEFAULT));
            assertTrue(e.getMessage().contains("fornax-av refuses to decode unconfined: this kernel has no Landlock"), e.getMessage());
        }
    }

    @Test void decodesUnconfinedWhenToldTo() {
        Natives.assumeBundled();
        try (AudioDecoder d = AudioDecoder.open(Worker.Options.DEFAULT,
                Confinement.DEFAULT.withWhenUnconfined(Confinement.Unconfined.WARN).pretendingNoLandlock())) {
            assertEquals(8000, d.decode(Natives.fixture("tone-s16.wav"), Decode.DEFAULT).sampleRate());
            assertTrue(d.confinementApplied().startsWith("none (this kernel has no Landlock)"), d.confinementApplied());
        }
    }
}
