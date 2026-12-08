package org.liberationdata.fornax.api;

import org.liberationdata.fornax.api.internal.ChatAssembly;
import org.liberationdata.fornax.api.spi.LocalProvider;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * A local provider for the tests, registered in META-INF/services: one chat model, {@code echo}, and a {@link Pool}
 * from its {@code Fornax}'s shared state, as an engine's provider keeps its models' pool there.
 */
public final class FakeProvider implements LocalProvider {

    static final AtomicInteger closed = new AtomicInteger();
    static volatile RuntimeException closeFails;   // what echo's provider's close() throws, when a test sets it
    /** What closed, in order: "provider echo", "pool". */
    static final List<String> events = new CopyOnWriteArrayList<>();

    /** Shared state, one per {@code Fornax}. */
    static final class Pool implements AutoCloseable {
        volatile boolean closed;

        @Override public void close() {
            closed = true;
            events.add("pool");
        }
    }

    public static final class Factory implements LocalProvider.Factory {
        @Override public LocalProvider create(FornaxConfig config, Shared shared) { return new FakeProvider(shared, "echo"); }
    }

    /** A second engine, with a model of its own, for a test that registers it after {@link Factory}. */
    public static final class Second implements LocalProvider.Factory {
        @Override public LocalProvider create(FornaxConfig config, Shared shared) { return new FakeProvider(shared, "echo2"); }
    }

    /** A factory whose provider can't be made, for a test that registers it after {@link Factory}. */
    public static final class Failing implements LocalProvider.Factory {
        @Override public LocalProvider create(FornaxConfig config, Shared shared) { throw new IllegalStateException("can't start"); }
    }

    final Pool pool;
    private final String model;

    private FakeProvider(Shared shared, String model) {
        this.pool = shared.get(Pool.class, Pool::new);
        this.model = model;
    }

    @Override public Set<Capability> capabilities() { return Set.of(Capability.CHAT); }

    @Override public Model open(String id) { return id.equals(model) ? new Echo(id, pool) : null; }

    @Override public List<ModelInfo> models() { return List.of(new ModelInfo(model, Set.of(Capability.CHAT))); }

    /** What {@link #manage} was asked, in order: "LOAD echo". */
    static final List<String> managed = new CopyOnWriteArrayList<>();

    /**
     * Its own model as a load, an unload, a pin or an unpin leaves it (pinned by a pin alone), of 42 bytes in the budget
     * and 40 on disk; null for any other.
     */
    @Override public ModelInfo manage(String id, Action action) {
        if (!id.equals(model)) return null;
        managed.add(action + " " + id);
        return new ModelInfo(id, Set.of(Capability.CHAT), action == Action.UNLOAD ? ModelInfo.State.NOT_LOADED
                : ModelInfo.State.LOADED, action == Action.UNLOAD ? 0 : 42, 42, 40, action == Action.PIN);
    }

    /** Its pool's idle timeout: 7 minutes, so that a test can tell it from a default. */
    @Override public java.util.Optional<java.time.Duration> idleTimeout() { return java.util.Optional.of(java.time.Duration.ofMinutes(7)); }

    @Override public void close() {
        closed.incrementAndGet();
        events.add("provider " + model);
        if (closeFails != null && model.equals("echo")) throw closeFails;
    }

    record Echo(String id, Pool pool) implements Chat {
        @Override public Set<Capability> capabilities() { return Set.of(Capability.CHAT); }

        @Override public Reply chat(List<Message> messages) {
            return new Reply(messages.getLast().content(), "stop", 1, 1);
        }

        @Override public CompletableFuture<Reply> chatAsync(List<Message> messages) {
            return CompletableFuture.completedFuture(chat(messages));
        }

        /** The last message's text, word by word. */
        @Override public CompletableFuture<Reply> chatAsync(ChatRequest request, Consumer<ChatDelta> onDelta) {
            var into = new ChatAssembly(onDelta);
            for (String word : request.messages().getLast().content().split("(?<= )")) into.content(word);
            into.finish("stop");
            return CompletableFuture.completedFuture(into.reply());
        }
    }
}
