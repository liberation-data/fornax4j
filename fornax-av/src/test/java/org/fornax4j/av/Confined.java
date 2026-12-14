package org.fornax4j.av;

import org.fornax4j.Worker;

/**
 * A decoder for the tests: confined as by default where the machine allows (Landlock with every thread at once, on
 * Linux), else as {@link Confinement.Unconfined#WARN} allows, so that the decoding tests run on any machine; the
 * Landlock tests then skip ({@link #full}).
 */
final class Confined {
    private static Boolean full;

    private Confined() {}

    static synchronized AudioDecoder decoder(Worker.Options options) {
        if (full == null || full) {
            AudioDecoder d = AudioDecoder.open(options);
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
        return AudioDecoder.open(options, Confinement.DEFAULT.withWhenUnconfined(Confinement.Unconfined.WARN));
    }

    /** Whether the worker confines itself fully here (asks once, by opening one). */
    static synchronized boolean full() {
        if (full == null) decoder(Worker.Options.DEFAULT).close();
        return full;
    }
}
