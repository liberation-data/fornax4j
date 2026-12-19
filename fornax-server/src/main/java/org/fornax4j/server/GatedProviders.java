package org.fornax4j.server;

import org.fornax4j.api.Chat;
import org.fornax4j.api.ContextEstimate;
import org.fornax4j.api.Decider;
import org.fornax4j.api.Detector;
import org.fornax4j.api.Download;
import org.fornax4j.api.DownloadProgress;
import org.fornax4j.api.Embedder;
import org.fornax4j.api.ImageEditRequest;
import org.fornax4j.api.ImageEditor;
import org.fornax4j.api.ImageMaker;
import org.fornax4j.api.ImageRequest;
import org.fornax4j.api.Model;
import org.fornax4j.api.ModelInfo;
import org.fornax4j.api.Reranker;
import org.fornax4j.api.SongMaker;
import org.fornax4j.api.Speaker;
import org.fornax4j.api.StemSeparator;
import org.fornax4j.api.Transcriber;
import org.fornax4j.api.VideoMaker;
import org.fornax4j.api.Capability;
import org.fornax4j.api.plugin.AccessRefusedException;
import org.fornax4j.api.plugin.Action;
import org.fornax4j.api.plugin.Caller;
import org.fornax4j.api.plugin.Event;
import org.fornax4j.api.spi.LocalProvider;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The server's providers as a plugin's {@code Fornax} runs on them ({@code PluginContext.fornax()}), with the server's
 * access rules in front ({@link Access}): a plugin's calls go round the server's routes, and so round
 * {@link AccessEngines}, so they are decided here, by the same rules. Each call on a model it opened (a chat, a
 * transcription, ...) is decided as the call is made, before the provider loads or downloads anything (an image
 * request's text encoder named in place of its model's own as well), as are a load, an unload,
 * a pin, an unpin and a download; listing and the rest pass through. A download is stopped only by its handle's
 * {@code cancel}, which a plugin gets only from a download decided. A call is decided for the caller of the context it runs in:
 * one a plugin set for a request on its own listener ({@code PluginContext.onBehalfOf}), each call decided as it is
 * made and the whole recorded once as it ends ({@link HostedPlugin}); else the plugin's own ({@link Access#plugin}),
 * each call decided and recorded on its own. Each is decided by the plugin ({@link Action#via}). The server's own
 * providers, an embedding app's {@code FornaxServer.fornax()} runs on, are gated here too ({@link AccessEngines}), with
 * no plugin's name: in a request, as its caller's; outside one, as the server's own ({@link Access#SERVER}).
 * A refusal is an {@link AccessRefusedException}.
 *
 * <p>Every interface in fornax-api that extends {@link Model} is one of {@link #KINDS}, so each call that runs a model
 * is decided; a model's {@link Model#as} that gives something else of a provider's own is refused, as it couldn't be
 * decided.
 */
final class GatedProviders {
    private GatedProviders() {}

    /**
     * The kind of work each capability interface's calls are, and the use its model is found for: so a call through
     * {@link Chat} is a {@link Action#CHAT} on the model as a chat model.
     */
    static final Map<Class<?>, String> KINDS = new LinkedHashMap<>();   // package-private for tests

    static {
        KINDS.put(Chat.class, Action.CHAT);
        KINDS.put(Embedder.class, Action.EMBED);
        KINDS.put(Reranker.class, Action.RERANK);
        KINDS.put(Decider.class, Action.DECIDE);
        KINDS.put(Transcriber.class, Action.TRANSCRIBE);
        KINDS.put(ImageMaker.class, Action.IMAGES);
        KINDS.put(ImageEditor.class, Action.EDIT);
        KINDS.put(Speaker.class, Action.SPEAK);
        KINDS.put(SongMaker.class, Action.SONG);
        KINDS.put(StemSeparator.class, Action.STEMS);
        KINDS.put(VideoMaker.class, Action.VIDEO);
        KINDS.put(Detector.class, Action.DETECT);
    }

    /**
     * What decides and records a plugin's calls: the rules, the engines that name its models, its own caller, and its
     * name ({@link Action#via}); or the server's own calls', as {@link Access#SERVER}, by no plugin.
     */
    record Gate(Access access, Engines engines, Caller own, String via, InstantSource clock) {
        /**
         * {@code call}, decided as {@code kind} on the model named {@code model} first: in this thread's context, or,
         * with none, in one of its own for the plugin's caller, recorded as the call ends (a future's as it completes).
         */
        <T> T run(String kind, String model, Supplier<T> call) { return run(kind, model, call, true); }

        /**
         * {@link #run(String, String, Supplier)}; with {@code recordNull} false, a call that answers null isn't recorded
         * in a context of its own: a provider's null to a load, a pin or a download says the model isn't its, and
         * {@code Fornax} asks the next, whose answer is the call's one record.
         */
        <T> T run(String kind, String model, Supplier<T> call, boolean recordNull) {
            return run(kind, model, decided -> call.get(), recordNull);
        }

        /**
         * {@link #run(String, String, Supplier, boolean)}, {@code call} given the name to run the model by, as
         * {@link Access#decide} gives it: a path's real path, as decided.
         */
        <T> T run(String kind, String model, java.util.function.Function<String, T> call, boolean recordNull) {
            CallContext context = CallContext.current();
            if (context != null) return call.apply(decide(context, kind, model));
            CallContext own = new CallContext(this.own, clock.instant(), true);
            Instant started = own.started();
            T result;
            try {
                result = CallContext.where(own, () -> call.apply(decide(own, kind, model)));
            } catch (RuntimeException | Error e) {
                record(own, started, own.refused() ? Event.Outcome.REFUSED : Event.Outcome.FAILED);
                throw e;
            }
            if (result instanceof CompletionStage<?> stage)
                stage.whenComplete((r, e) -> record(own, started, e == null ? Event.Outcome.COMPLETED
                        : e instanceof java.util.concurrent.CancellationException ? Event.Outcome.CANCELLED : Event.Outcome.FAILED));
            else if (result != null || recordNull) record(own, started, Event.Outcome.COMPLETED);
            return result;
        }

        /** Decides {@code kind} on {@code model} in {@code context}: gives the name to run it by. */
        private String decide(CallContext context, String kind, String model) {
            try { return access.decide(context, kind, engines, model, via); }
            catch (ApiError e) { throw new AccessRefusedException(e.status, e.getMessage()); }
        }

        void record(CallContext context, Instant started, Event.Outcome outcome) {
            access.record(new Event(context.caller(), context.actions(), outcome, 0, started, clock.instant(), null,
                    context.request()));
        }
    }

    /** The kind of work a model route's {@code action} is, as it is decided: a load, an unload, a pin or an unpin. */
    static String kind(LocalProvider.Action action) {
        return switch (action) {
            case LOAD -> Action.LOAD;
            case UNLOAD -> Action.UNLOAD;
            case PIN -> Action.PIN;
            case UNPIN -> Action.UNPIN;
        };
    }

    /** {@code providers}, each with {@code gate} in front. */
    static List<LocalProvider> over(List<LocalProvider> providers, Gate gate) {
        List<LocalProvider> out = new ArrayList<>();
        for (LocalProvider p : providers) out.add(new Gated(p, gate));
        return List.copyOf(out);
    }

    /** A provider with the gate in front of what runs, loads or downloads a model. */
    private record Gated(LocalProvider provider, Gate gate) implements LocalProvider {
        @Override public Set<Capability> capabilities() { return provider.capabilities(); }

        /**
         * The model, its calls decided as they are made ({@link #decided}); nothing runs here, so nothing is decided.
         * Opened by the name a call on it is decided by ({@link Access#runBy}), a path by its real path, so that each
         * call runs the file decided and not one the path given names by then, or names now that another was loaded.
         */
        @Override public Model open(String id) {
            Model m = provider.open(Access.runBy(gate.engines(), id));
            return m == null ? null : decided(m, gate);
        }

        @Override public List<ModelInfo> models() { return provider.models(); }

        @Override public ModelInfo manage(String id, Action action) { return manage(id, action, 0); }

        @Override public ModelInfo manage(String id, Action action, int contextLength) {
            return gate.run(kind(action), id, decided -> provider.manage(decided, action, contextLength), false);
        }

        @Override public List<ContextEstimate> estimate(String id, List<Integer> contextLengths) {
            return provider.estimate(id, contextLengths);
        }

        @Override public Download download(String id, Consumer<DownloadProgress> progress) {
            return gate.run(org.fornax4j.api.plugin.Action.DOWNLOAD, id, () -> provider.download(id, progress), false);
        }

        @Override public Optional<Duration> idleTimeout() { return provider.idleTimeout(); }

        @Override public void close() { provider.close(); }
    }

    /**
     * {@code model} as every capability interface it is ({@link #KINDS}) and {@link Model}, each call through one of
     * those interfaces decided first as its kind; {@link Model#as} gives the same, so a handle taken as another
     * interface is held to the rules too. The plugin sees fornax-api's interfaces alone, never the provider's classes.
     */
    static Model decided(Model model, Gate gate) {
        List<Class<?>> faces = new ArrayList<>();
        faces.add(Model.class);
        for (Class<?> c : KINDS.keySet()) if (c.isInstance(model)) faces.add(c);
        return (Model) Proxy.newProxyInstance(Model.class.getClassLoader(), faces.toArray(Class<?>[]::new),
                new Handler(model, gate));
    }

    private record Handler(Model model, Gate gate) implements InvocationHandler {
        @Override public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            Class<?> declared = method.getDeclaringClass();
            if (declared == Object.class) {
                return switch (method.getName()) {
                    case "equals" -> proxy == args[0];
                    case "hashCode" -> System.identityHashCode(proxy);
                    default -> "decided " + model;
                };
            }
            if (declared == Model.class && method.getName().equals("as")) {
                Object as = model.as((Class<?>) args[0]);
                if (as == model) return proxy;
                if (as == null) return null;
                if (as instanceof Model m) return decided(m, gate);
                // a provider's own object that isn't a Model (so none of the capability interfaces, which all are):
                // its calls couldn't be decided, and might run the model, so it isn't given
                throw new AccessRefusedException(503, "the server can't decide calls through "
                        + ((Class<?>) args[0]).getSimpleName() + ", so it doesn't give it");
            }
            String kind = KINDS.get(declared);
            if (kind == null) return invoke(method, args);   // id(), capabilities(), is(): nothing runs
            String encoder = textEncoder(args);
            return gate.run(kind, model.id(), () -> {
                // run by the name decided: a path's real path
                Object[] given = encoder == null ? args
                        : withTextEncoder(args, gate.decide(CallContext.current(), kind, encoder));
                try { return invoke(method, given); }
                catch (RuntimeException | Error e) { throw e; }
                catch (Throwable t) { throw new java.lang.reflect.UndeclaredThrowableException(t); }
            });
        }

        /**
         * The text encoder an image request among {@code args} names in its model's own's place, or null: its file runs
         * too, so its action is decided on it as well, in the call's context.
         */
        private static String textEncoder(Object[] args) {
            if (args != null)
                for (Object a : args) {
                    if (a instanceof ImageRequest r && r.textEncoder() != null) return r.textEncoder();
                    if (a instanceof ImageEditRequest r && r.textEncoder() != null) return r.textEncoder();
                }
            return null;
        }

        /** {@code args} with the image request among them naming {@code encoder} as its text encoder. */
        private static Object[] withTextEncoder(Object[] args, String encoder) {
            Object[] out = args.clone();
            for (int i = 0; i < out.length; i++) {
                if (out[i] instanceof ImageRequest r && r.textEncoder() != null) out[i] = r.withTextEncoder(encoder);
                else if (out[i] instanceof ImageEditRequest r && r.textEncoder() != null) out[i] = r.withTextEncoder(encoder);
            }
            return out;
        }

        private Object invoke(Method method, Object[] args) throws Throwable {
            try { return method.invoke(model, args); }
            catch (InvocationTargetException e) { throw e.getCause(); }
        }
    }
}
