package org.liberationdata.fornax.snippets;

// --8<-- [start:plugin]
import com.sun.net.httpserver.HttpServer;
import org.liberationdata.fornax.api.ModelInfo;
import org.liberationdata.fornax.api.plugin.Admission;
import org.liberationdata.fornax.api.plugin.PluginContext;
import org.liberationdata.fornax.api.plugin.ServerPlugin;

import java.net.URI;
import java.nio.charset.StandardCharsets;
// --8<-- [end:plugin]

// The snippet of website/src/content/docs/docs/guides/server-plugins.md: a class of its own, public, as a plugin is for
// ServiceLoader. Compiled, never run.
// --8<-- [start:plugin]
/** Lists the server's models on a listener of its own: GET / answers with their names, one a line. */
public class ModelsPlugin implements ServerPlugin {
    private HttpServer http;

    @Override public String name() { return "models-list"; }

    @Override public void start(PluginContext ctx) throws Exception {
        http = HttpServer.create(ctx.listenAddress(), 0);
        http.createContext("/", ex -> {
            var h = ex.getRequestHeaders();
            // the server's own checks: Host, Origin and CORS, and its API key
            Admission a = ctx.guard().admit(ex.getRequestMethod(), h.getFirst("Host"), h.getFirst("Origin"),
                    h.getFirst("Authorization"));
            a.headers().forEach(ex.getResponseHeaders()::set);
            if (!a.admitted() || a.preflight()) {
                ex.sendResponseHeaders(a.admitted() ? 204 : a.refusal().status(), -1);
                ex.close();
                return;
            }
            // the server's own models, in-process: nothing loads twice
            byte[] body = String.join("\n", ctx.fornax().models().stream().map(ModelInfo::id).toList())
                    .getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            try (var out = ex.getResponseBody()) { out.write(body); }
        });
        http.start();
        ctx.log().log(System.Logger.Level.INFO, "listing models at {0}", url());
    }

    @Override public URI url() {
        return URI.create("http://127.0.0.1:" + http.getAddress().getPort() + "/");
    }

    @Override public void stop() { http.stop(1); }
}
// --8<-- [end:plugin]
