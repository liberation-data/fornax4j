package org.liberationdata.fornax.studio;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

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
}
