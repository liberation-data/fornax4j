package org.fornax4j.snippets;

// --8<-- [start:standin]
import org.fornax4j.api.Speaker;
import org.fornax4j.api.Transcriber;
import org.fornax4j.server.FornaxServer;

import java.nio.file.Path;
// --8<-- [end:standin]

/** The stand-in snippet of website/src/content/docs/docs/guides/server-plugins.md: compiled, never run. */
class PluginTest {
    void standIn(Path pluginsFile, Transcriber ears, Speaker voice) throws Exception {
        // --8<-- [start:standin]
        // ears and voice: the test's own Transcriber and Speaker, with the ids the plugin asks for
        var server = FornaxServer.builder().port(0).plugins(pluginsFile)
                .standIn(ears).standIn(voice)
                .build().start();
        try {
            // the plugin is running: call its listener; its ctx.fornax().transcriber(ears.id()) gives ears
        } finally {
            server.close();
        }
        // --8<-- [end:standin]
    }
}
