package org.liberationdata.fornax.api;

import org.liberationdata.fornax.api.internal.SharedState;
import org.liberationdata.fornax.api.spi.LocalProvider;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Ask for a capability, not an engine. One per application: thread-safe, and closing it unloads what it loaded.
 *
 * <pre>{@code
 * try (Fornax fornax = Fornax.open()) {
 *     Chat chat = fornax.chat("qwen3-4b");       // in-process, or on a Fornax4j Server: the config decides
 *     String answer = chat.chat(List.of(Message.user("Why is the sky blue?"))).text();
 * }
 * }</pre>
 *
 * Where each model runs is {@link FornaxConfig}'s. In-process models come from the engine modules on the classpath
 * ({@link LocalProvider}): {@code org.fornax4j:fornax} for every engine, or an engine's own module, such as
 * {@code org.fornax4j:fornax-llama} (chat and embeddings), {@code org.fornax4j:fornax-whisper} (transcription),
 * {@code org.fornax4j:fornax-sd} (images) or {@code org.fornax4j:fornax-tts} (speech), for an app that carries only
 * what it uses. Its engines share one memory budget for the models they load
 * ({@link LocalProvider.Shared}); another {@code Fornax} has its own.
 */
public final class Fornax implements AutoCloseable {

    private final FornaxConfig config;
    private final Map<FornaxConfig.Target, RemoteServer> servers = new LinkedHashMap<>();   // one per server and key
    private final ClassLoader loader;
    private List<LocalProvider> providers;   // found on first in-process use
    private SharedState shared;   // what those providers share: made with them, closed after them
    private boolean closed;

    private Fornax(FornaxConfig config, ClassLoader loader) {
        this.config = Objects.requireNonNull(config, "config");
        this.loader = loader;
    }

    /** Configured from system properties and the environment ({@link FornaxConfig#fromEnvironment()}). */
    public static Fornax open() { return open(FornaxConfig.fromEnvironment()); }

    /** Configured by {@code config}: for tests, and for apps that keep their settings elsewhere. */
    public static Fornax open(FornaxConfig config) {
        return new Fornax(config, Thread.currentThread().getContextClassLoader());
    }

    /**
     * The model by this name, where the config puts it, as every interface its traits allow ({@link Model#as}).
     * Nothing loads yet; a server is asked for the model's traits.
     *
     * @throws IllegalArgumentException if no server or engine here has a model by this name
     * @throws IllegalStateException if it would run in-process and no engine module is here
     */
    public Model open(String id) {
        Objects.requireNonNull(id, "id");
        FornaxConfig.Target target = config.target(id);
        if (target.server() != null) return server(target).open(id);
        for (LocalProvider p : providers()) {
            Model m = p.open(id);
            if (m != null) return m;
        }
        if (providers().isEmpty()) throw noProvider(null);
        throw new IllegalArgumentException("no model " + id + " here (models() lists them)");
    }

    /**
     * {@code open(id).as(Chat.class)}, but an {@link IllegalStateException} saying which module to add, before
     * anything else, if it would run in-process and no engine here chats.
     */
    public Chat chat(String id) { return open(id, Chat.class); }

    /** {@code open(id).as(Embedder.class)}, refused first as {@link #chat} is. */
    public Embedder embedder(String id) { return open(id, Embedder.class); }

    /** {@code open(id).as(Transcriber.class)}, refused first as {@link #chat} is. */
    public Transcriber transcriber(String id) { return open(id, Transcriber.class); }

    /** {@code open(id).as(ImageMaker.class)}, refused first as {@link #chat} is. */
    public ImageMaker imageMaker(String id) { return open(id, ImageMaker.class); }

    /** {@code open(id).as(Speaker.class)}, refused first as {@link #chat} is. */
    public Speaker speaker(String id) { return open(id, Speaker.class); }

    private <T> T open(String id, Class<T> api) {
        Capability c = Capability.of(api);
        if (config.serverFor(id) == null && providers().stream().noneMatch(p -> p.capabilities().contains(c))) throw noProvider(c);
        return open(id).as(api);
    }

    /**
     * The models that have every one of {@code traits} (all of them with none), from the default server or, with no
     * default server, from the engines here. With a default server, the models a per-model setting runs in-process (or
     * on another server) aren't among them: a setting from the environment names one model, and can't be listed.
     *
     * @throws IllegalStateException from a default server that answers with something that isn't a list of models,
     *         rather than taking it for none, or that refuses the key or fails
     * @throws java.io.UncheckedIOException for a default server that can't be reached, naming it
     */
    public List<ModelInfo> models(Capability... traits) {
        Set<Capability> want = traits.length == 0 ? EnumSet.noneOf(Capability.class) : EnumSet.copyOf(Arrays.asList(traits));
        List<ModelInfo> all = new ArrayList<>();
        if (config.server() != null) all.addAll(server(config.fallback()).models());
        else for (LocalProvider p : providers()) all.addAll(p.models());
        return all.stream().filter(m -> m.capabilities().containsAll(want)).toList();
    }

    private synchronized RemoteServer server(FornaxConfig.Target target) {
        checkOpen();
        return servers.computeIfAbsent(target, t -> new RemoteServer(t.server(), t.key()));
    }

    private synchronized List<LocalProvider> providers() {
        checkOpen();
        if (providers == null) {
            List<LocalProvider> found = new ArrayList<>();
            SharedState state = new SharedState();
            try {
                for (LocalProvider.Factory f : ServiceLoader.load(LocalProvider.Factory.class, loader)) found.add(f.create(config, state));
            } catch (RuntimeException | ServiceConfigurationError e) {   // else those made already stay open, unclosable
                RuntimeException c = state.closeAfter(found);
                if (c != null) e.addSuppressed(c);
                throw e;
            }
            providers = List.copyOf(found);
            shared = state;
        }
        return providers;
    }

    /**
     * What to add when no engine here runs a model in-process: the trait's own module, for an app that carries only
     * what it uses, or org.fornax4j:fornax, which brings every engine.
     */
    static IllegalStateException noProvider(Capability c) {
        if (c == null)
            return new IllegalStateException("No engine here to run a model in-process: add org.fornax4j:fornax (every "
                    + "engine) or an engine's own module (such as org.fornax4j:fornax-llama), or set fornax.server to use a "
                    + "Fornax4j Server");
        if (c.module() == null)
            return new IllegalStateException(c + " isn't available in-process yet: set fornax.server to use a Fornax4j Server that has it");
        return new IllegalStateException("No local provider for " + c + ": add org.fornax4j:" + c.module()
                + " (or org.fornax4j:fornax, every engine), or set fornax.server to use a Fornax4j Server");
    }

    private void checkOpen() {
        if (closed) throw new IllegalStateException("this Fornax is closed");
    }

    /**
     * Closes the engines here, which cuts off their calls under way, then what they share (their models' pool, which
     * unloads what they loaded), and cuts off calls under way on servers. Models opened from it can't be used after.
     */
    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        RuntimeException first = providers == null ? null : shared.closeAfter(providers);
        for (RemoteServer s : servers.values()) s.close();
        servers.clear();
        if (first != null) throw first;
    }

    @Override public String toString() {
        return "Fornax[" + config + ", local providers: " + (providers == null ? "not looked for"
                : providers.stream().map(p -> p.getClass().getSimpleName()).collect(Collectors.joining(", "))) + "]";
    }
}
