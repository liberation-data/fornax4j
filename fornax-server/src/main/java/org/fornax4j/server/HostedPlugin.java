package org.fornax4j.server;

import com.sun.net.httpserver.Headers;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.plugin.Admission;
import org.fornax4j.api.plugin.AudioDecoder;
import org.fornax4j.api.plugin.PluginAuth;
import org.fornax4j.api.plugin.PluginContext;
import org.fornax4j.api.plugin.PluginGuard;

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
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * What a plugin is given of the server ({@link PluginContext}): a {@code Fornax} over its providers, its own settings,
 * a log, the server's keys ({@link Auth}) and its request checks for the plugin's own listener ({@link Checks}), by
 * the server's own {@link Guard}.
 */
final class HostedPlugin implements PluginContext {
    private final Plugins.Loaded plugin;
    private final Auth auth;
    private final Checks guard;
    private final Log log;
    private final Supplier<Optional<AudioDecoder>> audio;

    HostedPlugin(Plugins.Loaded plugin, Plugins.Host host) {
        this.plugin = plugin;
        this.auth = new Auth(host.keys());
        InetSocketAddress listen = plugin.spec.listen();
        this.guard = new Checks(listen.getAddress().isLoopbackAddress(), host.origins(), host.keys(), () -> {
            if (listen.getPort() != 0) return listen.getPort();
            URI url = plugin.url();
            return url == null ? -1 : url.getPort();   // none: no Host has it, and every request is refused
        });
        this.log = new Log(plugin.name(), host.log());
        this.audio = host.audio();
    }

    @Override public Fornax fornax() { return plugin.fornax; }

    @Override public Map<String, String> config() { return plugin.spec.config(); }

    @Override public System.Logger log() { return log; }

    @Override public PluginAuth auth() { return auth; }

    @Override public InetSocketAddress listenAddress() { return plugin.spec.listen(); }

    @Override public PluginGuard guard() { return guard; }

    /** The server's one decoder, shared by its plugins ({@link PluginAudio}), or empty where it can't decode. */
    @Override public Optional<AudioDecoder> audioDecoder() { return audio.get(); }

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

        Checks(boolean loopback, java.util.Set<String> origins, Supplier<KeySet> keys, IntSupplier port) {
            this.keyed = new Guard(loopback, origins, keys);
            this.unkeyed = new Guard(loopback, origins, null);
            this.port = port;
        }

        @Override public Admission admit(String method, String host, String origin, String authorization) {
            return check(keyed, method, host, origin, authorization);
        }

        @Override public Admission admitOrigin(String method, String host, String origin) {
            return check(unkeyed, method, host, origin, null);
        }

        private Admission check(Guard guard, String method, String host, String origin, String authorization) {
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
            ApiError refused = guard.check(h, listening, preflight).refusal();
            Map<String, String> headers = new LinkedHashMap<>();
            cors.forEach((k, v) -> headers.put(headerCase(k), String.join(", ", v)));
            return new Admission(refused == null ? null : new Admission.Refusal(refused.status,
                    refused.code != null ? refused.code : refused.type, refused.getMessage()), headers,
                    preflight && refused == null);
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
