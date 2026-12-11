package org.liberationdata.fornax.snippets;

// --8<-- [start:builder]
import org.liberationdata.fornax.server.FornaxServer;

import java.net.InetSocketAddress;
import java.util.Map;
// --8<-- [end:builder]

/** The builder-plugin snippet of website/src/content/docs/docs/guides/server-plugins.md: compiled, never run. */
class EmbeddedPlugin {
    void embed() throws Exception {
        // --8<-- [start:builder]
        // the app's own plugin, from its own code: no jar, pin or plugins file
        var server = FornaxServer.builder()
                .plugin(new ModelsPlugin(), new InetSocketAddress("127.0.0.1", 8095), Map.of("greeting", "hello"))
                .build().start();
        try {
            // the plugin is running, beside the server's own routes, on the same models
        } finally {
            server.close();
        }
        // --8<-- [end:builder]
    }
}
