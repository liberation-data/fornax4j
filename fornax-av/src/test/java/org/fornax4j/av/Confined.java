package org.fornax4j.av;

import org.fornax4j.Worker;

/**
 * A decoder for the tests: confined as by default where the machine allows (Landlock ABI 4, through
 * fornax-av-sandbox), else as {@link Confinement.Unconfined#WARN} allows, so that the decoding tests run on any Linux
 * machine; the Landlock tests then skip ({@link #full}).
 */
final class Confined {
    private static Boolean full;

    private Confined() {}

    static AudioDecoder decoder(Worker.Options options) { return decoder(options, Confinement.DEFAULT); }

    /** As {@link #decoder(Worker.Options)}, from {@code confinement} rather than the default. */
    static synchronized AudioDecoder decoder(Worker.Options options, Confinement confinement) {
        org.junit.jupiter.api.Assumptions.assumeTrue(Natives.linux(),
                "fornax-av decodes only on Linux for now: on macOS and Windows its worker isn't confined yet (#900)");
        if (full == null || full) {
            AudioDecoder d = AudioDecoder.open(options, confinement);
            try {
                d.confinementApplied();
                full = true;
                return d;
            } catch (IllegalStateException e) {
                d.close();
                if (!String.valueOf(e.getMessage()).contains("refuses to decode unconfined")) throw e;
                full = false;
                System.err.println("fornax-av tests: no full Landlock here (" + e.getMessage() + "): decoding with Confinement.Unconfined.WARN");
            }
        }
        return AudioDecoder.open(options, confinement.withWhenUnconfined(Confinement.Unconfined.WARN));
    }

    /** Whether the worker confines itself fully here (asks once, by opening one). */
    static synchronized boolean full() {
        if (full == null) decoder(Worker.Options.DEFAULT).close();
        return full;
    }
}
