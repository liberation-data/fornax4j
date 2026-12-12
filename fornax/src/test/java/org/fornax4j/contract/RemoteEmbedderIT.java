package org.fornax4j.contract;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.fornax4j.api.Fornax;
import org.fornax4j.server.FornaxServer;

/** {@link EmbedderContract} on a Fornax4j Server in this process, through fornax-api's client. */
class RemoteEmbedderIT extends EmbedderContract {
    static FornaxServer server;
    static Fornax fornax;

    @BeforeAll
    static void start() throws Exception {
        Sides.assumeDownloaded(Sides.EMBEDDING);
        server = Sides.server(Sides.EMBEDDING);
        fornax = Sides.client(server);
    }

    @AfterAll
    static void stop() {
        if (fornax != null) fornax.close();
        if (server != null) server.close();
    }

    @Override Fornax fornax() { return fornax; }
}
