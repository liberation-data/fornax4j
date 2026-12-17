package org.fornax4j.av;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.fornax4j.Worker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

/**
 * Where Linux has no Landlock (pretended): the worker refuses to decode by default, and decodes, warning, when told to.
 * And on macOS and Windows (the refusal, for their names) it refuses whatever it is told.
 */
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
            // even so, the worker starts no process: its guard stops ProcessBuilder and Runtime.exec, Landlock or not
            var probe = d.worker().open(LandlockProbe.class.getName(), new byte[0]);
            String answer = new String(probe.invoke("exec", "/bin/true".getBytes(java.nio.charset.StandardCharsets.UTF_8)), java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(answer.startsWith("denied: ") && LandlockTest.guarded(answer), answer);
        }
    }

    @Test void saysWhetherItCanDecodeWithoutStartingItsWorker() {
        Natives.assumeBundled();
        try (AudioDecoder refusing = AudioDecoder.open(Worker.Options.DEFAULT, Confinement.DEFAULT.pretendingNoLandlock());
             AudioDecoder warning = AudioDecoder.open(Worker.Options.DEFAULT,
                     Confinement.DEFAULT.withWhenUnconfined(Confinement.Unconfined.WARN).pretendingNoLandlock())) {
            AudioDecoder.Unavailable refused = refusing.unavailable().orElseThrow();
            assertTrue(refused.settled());
            String why = refused.reason();
            assertTrue(why.contains("fornax-av refuses to decode unconfined: this kernel has no Landlock"), why);
            assertEquals(java.util.Optional.empty(), warning.unavailable());
            assertTrue(refusing.workerIfStarted() == null && warning.workerIfStarted() == null, "a worker started");
        }
    }

    @Test void saysSoWhenItFindsNoFfmpegLibraries() {
        String before = System.getProperty(FfmpegNatives.PROPERTY);
        System.setProperty(FfmpegNatives.PROPERTY, "relative/folder");
        try (AudioDecoder d = AudioDecoder.open()) {
            String why = d.unavailable().orElseThrow().reason();
            assertTrue(why.contains("is a relative path"), why);
        } finally {
            if (before == null) System.clearProperty(FfmpegNatives.PROPERTY); else System.setProperty(FfmpegNatives.PROPERTY, before);
        }
    }

    @Test void macOSAndWindowsAreRefusedWhateverTheConfinement() {
        assertEquals(null, AudioDecoder.refusal("Linux"));
        for (String os : new String[] {"Mac OS X", "Windows 11", "Windows Server 2025"}) {
            String m = AudioDecoder.refusal(os);
            assertTrue(m.startsWith("fornax-av decodes only on Linux for now: on " + (os.startsWith("Mac") ? "macOS" : "Windows")
                    + " its worker isn't confined yet, so it refuses (see " + AudioDecoder.WHERE_IT_DECODES + ")"), m);
        }
        assertTrue(AudioDecoder.refusal("FreeBSD").contains("on FreeBSD its worker isn't confined yet"));
    }
}
