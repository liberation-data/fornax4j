package org.fornax4j.server;

import org.fornax4j.NativeLibrary;
import org.fornax4j.api.Capability;
import org.fornax4j.api.Model;
import org.fornax4j.api.ModelInfo;
import org.fornax4j.api.spi.LocalProvider;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.GgufHeaderTest;
import org.fornax4j.hub.ModelFolders;
import org.fornax4j.hub.PullListener;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A server with a plugin loaded from its jar ({@link PluginJars}: its own class loader, over the plugin API alone) whose
 * start lists the server's models, as the voice plugin's does: on the plugin's thread, with the plugin's loader as its
 * context loader. Run by {@link PluginNativesTest} and {@link PluginNativesIT} in a JVM of its own, whose class path
 * has a natives jar on it, as an app's or the CLI's does, and no library folder ({@code fornax.library.path}). Says
 * what happened a line at a time on standard output.
 *
 * <ul>
 *   <li>{@code find DIR NAME}: over stand-in engines, whose provider, as the plugin lists its models, finds library
 *       {@code NAME} ({@link NativeLibrary#find}): {@code context LOADER}, then {@code found PATH} or
 *       {@code missing MESSAGE}.</li>
 *   <li>{@code gguf DIR}: over the server's own engines and a cache holding one chat GGUF (a header alone), whose
 *       listing reads its header through the engine's library; then the server's estimate for it, over HTTP:
 *       {@code estimate STATUS BODY}.</li>
 * </ul>
 */
public final class PluginNatives {
    private PluginNatives() {}

    static final String CHAT = "someone/chat-GGUF:chat-Q8_0.gguf";

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[1]);
        List<String> events = new CopyOnWriteArrayList<>();
        String key = "fornax.test.plugin.natives";
        System.getProperties().put(key, events);
        Path plugins = PluginJars.file(dir, PluginJars.entry("lister", PluginJars.jar(dir, "lister"), key));
        switch (args[0]) {
            case "find" -> {
                var engines = new StubEngines();
                List<String> told = new CopyOnWriteArrayList<>();
                engines.providers = List.of(new FindsLibrary(args[2], told));
                try (var server = FornaxServer.builder().port(0).engines(engines).log(s -> {}).plugins(plugins).build().start()) {
                    told.forEach(System.out::println);
                }
            }
            case "gguf" -> {
                Path hf = dir.resolve("hf");
                Path repo = Files.createDirectories(hf.resolve("models--someone--chat-GGUF"));
                String commit = "c".repeat(40);
                Files.createDirectories(repo.resolve("refs"));
                Files.writeString(repo.resolve("refs/main"), commit);
                Files.write(Files.createDirectories(repo.resolve("snapshots/" + commit)).resolve("chat-Q8_0.gguf"),
                        GgufHeaderTest.gguf("general.architecture", "qwen3", "tokenizer.ggml.model", "gpt2"));
                var hub = FornaxHub.builder().cacheRoot(hf).modelFolders(ModelFolders.none()).offline(true).build();
                var engines = ProviderEnginesTest.engines(hub, List.of(), 0, 1, PullListener.NONE, s -> {}, false);
                try (var server = FornaxServer.builder().port(0).engines(engines).log(System.out::println).plugins(plugins).build().start()) {
                    var r = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port()
                            + "/v1/models/" + CHAT + "/estimate?context_length=4096")).build(), HttpResponse.BodyHandlers.ofString());
                    System.out.println("estimate " + r.statusCode() + " " + r.body());
                }
            }
            default -> throw new IllegalArgumentException(args[0]);
        }
        events.forEach(e -> System.out.println("event " + e));
    }

    /** A provider with no models that, as they're listed, finds library {@code name} and tells {@code told} how. */
    record FindsLibrary(String name, List<String> told) implements LocalProvider {
        @Override public Set<Capability> capabilities() { return Set.of(Capability.CHAT); }

        @Override public Model open(String id) { return null; }

        @Override public List<ModelInfo> models() {
            ClassLoader context = Thread.currentThread().getContextClassLoader();
            told.add("context " + (context == null ? "none" : context.getName()));
            try { told.add("found " + NativeLibrary.find(name)); }
            catch (UnsatisfiedLinkError e) { told.add("missing " + e.getMessage()); }
            return List.of();
        }

        @Override public void close() {}
    }
}
