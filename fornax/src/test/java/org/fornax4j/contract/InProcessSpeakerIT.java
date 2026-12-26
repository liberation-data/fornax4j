package org.fornax4j.contract;

import org.fornax4j.Models;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.fornax4j.api.Fornax;

/** {@link SpeakerContract} in-process: through {@code Fornax.open()} and the engine module's provider. */
@Models("kokoro")
class InProcessSpeakerIT extends SpeakerContract {
    static Fornax fornax;

    @BeforeAll
    static void open() {
        Sides.assumeDownloaded(Sides.SPEECH);
        fornax = Sides.inProcess();
    }

    @AfterAll
    static void close() { if (fornax != null) fornax.close(); }

    @Override Fornax fornax() { return fornax; }

    @Override String side() { return "in-process"; }
}
