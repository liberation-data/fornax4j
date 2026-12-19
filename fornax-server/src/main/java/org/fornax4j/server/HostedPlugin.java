package org.fornax4j.server;

import com.sun.net.httpserver.Headers;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.Priority;
import org.fornax4j.api.plugin.Admission;
import org.fornax4j.api.plugin.AudioDecoder;
import org.fornax4j.api.plugin.Caller;
import org.fornax4j.api.plugin.Event;
import org.fornax4j.api.plugin.PluginAuth;
import org.fornax4j.api.plugin.PluginContext;
import org.fornax4j.api.plugin.PluginGuard;
import org.fornax4j.api.plugin.RequestHead;

import java.net.InetSocketAddress;
import java.net.URI;
import java.text.MessageFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.ResourceBundle;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * What a plugin is given of the server ({@link PluginContext}): a {@code Fornax} over its providers, its own settings,
 * a log, the server's keys ({@link Auth}) and its request checks for the plugin's own listener ({@link Checks}), by
 * the server's own {@link Guard}, and its extension points ({@link Plugins.Gates}): a caller identified on the plugin's
 * listener as on the server's routes, and the plugin's calls decided and recorded for it ({@link #onBehalfOf}).
 */
final class HostedPlugin implements PluginContext {
    private final Plugins.Loaded plugin;
    private final Auth auth;
    private final Checks guard;
    private final Log log;
    private final Supplier<Optional<AudioDecoder>> audio;
    private final Plugins.Gates gates;

    HostedPlugin(Plugins.Loaded plugin, Plugins.Host host) {
        this.plugin = plugin;
        this.auth = new Auth(host.keys());
        InetSocketAddress listen = plugin.spec.listen();
        this.guard = new Checks(listen.getAddress().isLoopbackAddress(), host.origins(), host.keys(), () -> {
            if (listen.getPort() != 0) return listen.getPort();
            URI url = plugin.url();
            return url == null ? -1 : url.getPort();   // none: no Host has it, and every request is refused
        }, host.gates().access());
        this.log = new Log(plugin.name(), host.log());
        this.audio = host.audio();
        this.gates = host.gates();
    }

    @Override public Fornax fornax() { return plugin.fornax; }

    @Override public Map<String, String> config() { return plugin.spec.config(); }

    @Override public System.Logger log() { return log; }

    @Override public PluginAuth auth() { return auth; }

    @Override public InetSocketAddress listenAddress() { return plugin.spec.listen(); }

    @Override public PluginGuard guard() { return guard; }

    /** The server's one decoder, shared by its plugins ({@link PluginAudio}), or empty where it can't decode. */
    @Override public Optional<AudioDecoder> audioDecoder() { return audio.get(); }

    /**
     * {@code op} in a context of {@code caller}'s ({@link CallContext}), where the plugin's calls are decided at each
     * call, by this plugin ({@code via}), and run at no higher a class than the caller's; recorded once as it ends, with
     * every action decided in it, its outcome as it ended. The caller is taken as the plugin gives it: a loaded plugin
     * is trusted. Without extension points to hold it to, as the interface's default: at the caller's class, and
     * nothing else.
     */
    @Override public <T, X extends Throwable> T onBehalfOf(Caller caller, Priority.Op<T, X> op) throws X {
        Objects.requireNonNull(caller, "caller");
        Objects.requireNonNull(op, "op");
        if (!gates.access().gates()) return PluginContext.super.onBehalfOf(caller, op);
        // inside another context (a request's), its id: the plugin's calls for it are that request's
        CallContext enclosing = CallContext.current();
        CallContext context = new CallContext(caller, gates.clock().instant(), false,
                enclosing != null ? enclosing.request() : CallContext.newId());
        java.time.Instant started = context.started();
        boolean ok = false;
        try {
            T result = CallContext.where(context, op);
            ok = true;
            return result;
        } finally {
            gates.gate(plugin.name()).record(context, started,
                    ok ? Event.Outcome.COMPLETED : context.refused() ? Event.Outcome.REFUSED : Event.Outcome.FAILED);
        }
    }

    /** The server's keys, read as each key is checked: a reload is seen. */
    record Auth(Supplier<KeySet> keys) implements PluginAuth {
        @Override public boolean accepts(String key) {
            if (keys == null || key == null) return false;
            KeySet set = keys.get();   // null while the keys file can't be read: nothing is accepted
            return set != null && set.match(key) != null;
        }

        @Override public boolean required() { return keys != null; }
    }

    /**
     * {@link Guard}'s checks on a plugin's listener: two guards, one with the server's keys and one without, for
     * {@link #admitOrigin}, so the rules are the server's own and skipping the key is a method of its own.
     */
    static final class Checks implements PluginGuard {
        private final Guard keyed, unkeyed;
        private final IntSupplier port;
        private final Access access;

        Checks(boolean loopback, java.util.Set<String> origins, Supplier<KeySet> keys, IntSupplier port) {
            this(loopback, origins, keys, port, Access.NONE);
        }

        /**
         * @param access the server's extension points: where a plugin identifies callers ({@link Access#identifies}),
         *               it does here too, in place of the keys, as on the server's own routes
         */
        Checks(boolean loopback, java.util.Set<String> origins, Supplier<KeySet> keys, IntSupplier port, Access access) {
            this.keyed = new Guard(loopback, origins, keys);
            this.unkeyed = new Guard(loopback, origins, null);
            this.port = port;
            this.access = access;
        }

        /**
         * The keys, as before, with no caller given; or, where a plugin identifies callers, it, from these headers alone,
         * with the caller it gave.
         */
        @Override public Admission admit(String method, String host, String origin, String authorization) {
            if (!access.identifies()) return check(keyed, method, host, origin, authorization, key -> null);
            return check(unkeyed, method, host, origin, authorization,
                    key -> access.identify(head(method, host, origin, authorization)));
        }

        /** As the server's routes have it: the keys' caller, or the identifier's, from the whole head. */
        @Override public Admission admit(RequestHead head) {
            Objects.requireNonNull(head, "head");
            String host = head.header("host"), origin = head.header("origin"), authorization = head.header("authorization");
            if (!access.identifies()) return check(keyed, head.method(), host, origin, authorization, Access::byKey);
            return check(unkeyed, head.method(), host, origin, authorization, key -> access.identify(head));
        }

        @Override public Admission admitOrigin(String method, String host, String origin) {
            return check(unkeyed, method, host, origin, null, key -> null);
        }

        /** A head of the three headers the guard's older method is given, for an identifier. */
        private static RequestHead head(String method, String host, String origin, String authorization) {
            Map<String, java.util.List<String>> h = new LinkedHashMap<>();
            if (host != null) h.put("host", java.util.List.of(host));
            if (origin != null) h.put("origin", java.util.List.of(origin));
            if (authorization != null) h.put("authorization", java.util.List.of(authorization));
            return new RequestHead(method, "", h, null, null);
        }

        /**
         * {@code guard}'s checks, then, for a request it admits that isn't a preflight, its caller by {@code who}, from
         * the key it carried (null for none): {@code who}'s refusal ({@link ApiError}) is the request's.
         */
        private Admission check(Guard guard, String method, String host, String origin, String authorization,
                                Function<String, Caller> who) {
            Objects.requireNonNull(method, "method");
            int listening = port.getAsInt();
            if (listening < 1) host = null;   // no port known: no Host has it, "localhost:-1" included
            Headers h = new Headers();
            if (host != null) h.add("Host", host);
            if (origin != null) h.add("Origin", origin);
            if (authorization != null) h.add("Authorization", authorization);
            boolean preflight = method.equals("OPTIONS") && origin != null;
            Headers cors = new Headers();
            guard.cors(h, cors, preflight);
            Guard.Verdict verdict = guard.check(h, listening, preflight);
            ApiError refused = verdict.refusal();
            Caller caller = null;
            if (refused == null && !preflight) {
                try { caller = who.apply(verdict.key()); }
                catch (ApiError e) { refused = e; }
            }
            Map<String, String> headers = new LinkedHashMap<>();
            cors.forEach((k, v) -> headers.put(headerCase(k), String.join(", ", v)));
            if (refused != null && refused.challenge != null) headers.put("WWW-Authenticate", refused.challenge);
            return new Admission(refused == null ? null : new Admission.Refusal(refused.status,
                    refused.code != null ? refused.code : refused.type, refused.getMessage()), headers,
                    preflight && refused == null, caller);
        }

        /** {@code Access-Control-Allow-Origin}, as the JDK's {@link Headers} keeps it: {@code Access-control-allow-origin}. */
        static String headerCase(String name) {
            StringBuilder b = new StringBuilder(name.length());
            boolean up = true;
            for (char c : name.toCharArray()) {
                b.append(up ? Character.toUpperCase(c) : Character.toLowerCase(c));
                up = c == '-';
            }
            return b.toString();
        }
    }

    /**
     * A logger named for the plugin: INFO and above to the server's log, prefixed {@code plugin NAME:}, on one line
     * ({@link #oneLine}); finer, to the {@link System#getLogger} of its name, off by default.
     */
    static final class Log implements System.Logger {
        private final String plugin;
        private final Consumer<String> sink;
        private final System.Logger finer;

        Log(String plugin, Consumer<String> sink) {
            this.plugin = plugin;
            this.sink = sink;
            this.finer = System.getLogger(getName());
        }

        @Override public String getName() { return "org.fornax4j.plugin." + plugin; }

        private static boolean ours(Level level) {
            return level != Level.OFF && level.getSeverity() >= Level.INFO.getSeverity();
        }

        @Override public boolean isLoggable(Level level) { return ours(level) || level != Level.OFF && finer.isLoggable(level); }

        @Override public void log(Level level, ResourceBundle bundle, String msg, Throwable thrown) {
            if (!ours(level)) {
                finer.log(level, bundle, msg, thrown);
                return;
            }
            sink.accept("plugin " + plugin + ": " + (level == Level.INFO ? "" : level.getName().toLowerCase(Locale.ROOT) + ": ")
                    + oneLine(localized(bundle, msg) + (thrown == null ? "" : ": " + thrown)));
        }

        /**
         * {@code text} with its line breaks and other control characters escaped ({@code \n}, {@code \r}, the rest by
         * their code), tabs aside: what a plugin logs, a request's text in it perhaps, can't start a line that passes for the server's.
         */
        static String oneLine(String text) {
            StringBuilder b = new StringBuilder(text.length());
            for (char c : text.toCharArray()) {
                if (c == '\n') b.append("\\n");
                else if (c == '\r') b.append("\\r");
                else if (c != '\t' && Character.isISOControl(c) || c == '\u2028' || c == '\u2029')
                    b.append(String.format("\\u%04x", (int) c));
                else b.append(c);
            }
            return b.toString();
        }

        @Override public void log(Level level, ResourceBundle bundle, String format, Object... params) {
            if (!ours(level)) {
                finer.log(level, bundle, format, params);
                return;
            }
            String text = localized(bundle, format);
            log(level, null, params == null || params.length == 0 ? text : MessageFormat.format(text, params), (Throwable) null);
        }

        private static String localized(ResourceBundle bundle, String key) {
            if (bundle == null || key == null) return String.valueOf(key);
            try { return bundle.getString(key); }
            catch (java.util.MissingResourceException e) { return key; }
        }
    }
}
