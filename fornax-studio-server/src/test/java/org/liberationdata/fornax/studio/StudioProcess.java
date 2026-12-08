package org.liberationdata.fornax.studio;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Studio's server in a JVM of its own, for a test of what happens to the process: no models, every engine that can be a
 * stub one, an empty home and Hugging Face cache under {@code tmp}, offline, and none of this JVM's settings or tokens
 * that would change it. Output and errors come back together.
 */
final class StudioProcess {
    private StudioProcess() {}

    /** The settings a test's server takes from this JVM's environment, removed so they can't change it. */
    static final List<String> INHERITED = List.of("FORNAX_CORE_DUMPS", "FORNAX_STUDIO_SECRET", "FORNAX_STUDIO_PARENT_PID",
            "FORNAX_LIBRARY_PATH", "FORNAX_MODEL_DIRS", "FORNAX_STUDIO_MODEL_DIRS", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS",
            "_JAVA_OPTIONS", "HF_TOKEN", "HUGGING_FACE_HUB_TOKEN");

    /** The line the server prints once it answers, which the desktop app waits for. */
    static final String LISTENING = "[fornax-studio] listening";

    /** A process running {@code main}'s main, on this JVM's class path, with {@code env} over the settings above. */
    static ProcessBuilder of(Class<?> main, Path tmp, Map<String, String> env) throws IOException {
        var pb = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "--enable-native-access=ALL-UNNAMED",
                "-cp", System.getProperty("java.class.path"), main.getName()).redirectErrorStream(true);
        pb.environment().keySet().removeAll(INHERITED);
        pb.environment().putAll(Map.of("FORNAX_STUDIO_PORT", "0", "FORNAX_STUDIO_STUB", "chat,image,song,video,vision,transcription",
                "FORNAX_STUDIO_HOME", tmp.resolve("studio").toString(), "FORNAX_STUDIO_FFMPEG", tmp.resolve("no-ffmpeg").toString(),
                "HF_HUB_CACHE", Files.createDirectories(tmp.resolve("hub")).toString(), "HF_HUB_OFFLINE", "1"));
        pb.environment().putAll(env);
        return pb;
    }

    /** The server's output as it comes, and when it says it listens: never, if it ends first. */
    static final class Output {
        final StringBuffer text = new StringBuffer();
        final CompletableFuture<Void> listening = new CompletableFuture<>();
        final Thread reader;

        Output(Process p) {
            reader = Thread.ofVirtual().start(() -> {
                try (var r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    for (String l; (l = r.readLine()) != null; ) {
                        text.append(l).append('\n');
                        if (l.contains(LISTENING)) listening.complete(null);
                    }
                } catch (Exception ignored) {
                    // the process has gone
                }
                listening.completeExceptionally(new AssertionError("ended without listening: " + text));
            });
        }

        String text() { return text.toString(); }
    }
}
