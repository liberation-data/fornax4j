package org.liberationdata.fornax.contract;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.liberationdata.fornax.api.Fornax;

/** {@link TranscriberContract} in-process: fornax-whisper's provider, through {@code Fornax.open()}. */
class InProcessTranscriberIT extends TranscriberContract {
    static Fornax fornax;

    @BeforeAll
    static void open() {
        Sides.assumeDownloaded(Sides.TRANSCRIPTION);
        fornax = Sides.inProcess();
    }

    @AfterAll
    static void close() { if (fornax != null) fornax.close(); }

    @Override Fornax fornax() { return fornax; }

    @Override boolean transcribesLive() { return true; }
}
