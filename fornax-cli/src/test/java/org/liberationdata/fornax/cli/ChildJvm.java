package org.liberationdata.fornax.cli;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * {@code fornax} in a JVM of its own, for the tests of what belongs to the process (its core dump limit, its stdin, its
 * exit): offline, with an empty cache and a server data directory under {@code tmp}, and none of the settings this JVM's environment may carry, so
 * the child sees only what the test gives it.
 */
final class ChildJvm {
    private ChildJvm() {}

    /** A builder for {@code java -cp <this class path> main...}, its stderr in its stdout. */
    static ProcessBuilder builder(Path tmp, String... main) throws IOException {
        List<String> cmd = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path")));
        cmd.addAll(List.of(main));
        var pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().keySet().removeAll(List.of("FORNAX_CORE_DUMPS", "FORNAX_API_KEY", "FORNAX_KEYS_FILE",
                "FORNAX_LIBRARY_PATH", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "HF_TOKEN",
                "HUGGING_FACE_HUB_TOKEN"));
        pb.environment().put("HF_HUB_CACHE", Files.createDirectories(tmp.resolve("hub")).toString());
        pb.environment().put("HF_HUB_OFFLINE", "1");
        pb.environment().put(Server.DATA_DIR_ENV, tmp.resolve("data").toString());   // never the user's pins
        return pb;
    }

    /**
     * Collects p's output into {@code out}, completing {@code up} when a line contains {@code ready} (never, for null)
     * or when the output ends, so that a wait on it doesn't outlast a child that has gone without being ready.
     */
    static Thread read(Process p, StringBuffer out, String ready, CompletableFuture<Void> up) {
        return Thread.ofVirtual().start(() -> {
            try (var r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                for (String l; (l = r.readLine()) != null; ) {
                    out.append(l).append('\n');
                    if (ready != null && l.contains(ready)) up.complete(null);
                }
            } catch (Exception ignored) {
                // the process has gone
            }
            up.complete(null);
        });
    }
}
