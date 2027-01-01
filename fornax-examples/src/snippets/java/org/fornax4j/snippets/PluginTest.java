package org.fornax4j.snippets;

// --8<-- [start:standin]
import org.fornax4j.api.Speaker;
import org.fornax4j.api.Transcriber;
import org.fornax4j.server.FornaxServer;

import java.nio.file.Path;
// --8<-- [end:standin]
// --8<-- [start:testengines]
import org.fornax4j.server.TestEngines;
// --8<-- [end:testengines]

/** The stand-in and test-engines snippets of website/src/content/docs/docs/guides/server-plugins.md: compiled, never run. */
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

    void testEngines(Path dir, Path pluginsFile) throws Exception {
        // --8<-- [start:testengines]
        // dir: a folder of the test's own, such as a JUnit @TempDir; the plugins file names the plugin and its rules
        var server = TestEngines.builder(dir, "qwen3-0.6b").port(0).plugins(pluginsFile)
                .build().start();
        try {
            // POST /v1/chat/completions with "model": "qwen3-0.6b": the plugin's policy is asked to run qwen3-0.6b,
            // the engine answers "Hi.", and the plugin's recorder is given the request's record
        } finally {
            server.close();
        }
        // --8<-- [end:testengines]
    }
}
