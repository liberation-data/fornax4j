package org.fornax4j.api;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Where each model runs: in-process (local) or on a Fornax4j Server, by default for every model and per model, and the
 * key to give each server. Read from system properties, then the environment ({@link #fromEnvironment()}), or built:
 *
 * <pre>{@code
 * fornax.server=https://gpu-box:8080              # FORNAX_SERVER: every model on this server...
 * fornax.api.key=...                              # FORNAX_API_KEY: ...with this key
 * fornax.model.qwen3-4b.server=local              # FORNAX_MODEL_QWEN3_4B_SERVER: this one in-process
 * fornax.model.flux2-klein.server=https://render  # this one on another server...
 * fornax.model.flux2-klein.api.key=...            # FORNAX_MODEL_FLUX2_KLEIN_API_KEY: ...with that server's own key
 * fornax.stream.max.event.mb=64                   # FORNAX_STREAM_MAX_EVENT_MB: the most a server streams at once
 * }</pre>
 *
 * A server is {@code local} or an http(s) URL; the default with none set is local. A key goes only to the server it is
 * set with: the default server's to the default server, and a model's own server gets the model's own key or none. A
 * key is never sent in the clear: with one, a server must be https, or http on this machine (localhost, 127.x, ::1).
 * Each setting comes from its property, else its environment variable; a key from the environment is refused when a
 * property names a different server from the environment's, as that server would get a key not set for it.
 *
 * <p>How long each server is waited for is set in code ({@link Builder#connectTimeout}, {@link Builder#requestTimeout},
 * {@link Builder#readTimeout}), the same for every server the config names: to connect, 10 seconds; for a reply to
 * begin, an hour, as an image or a song is written only once it is made; and, once a reply has begun, for each next
 * byte of it, 5 minutes, which is what bounds a streamed chat. A server that takes longer is
 * {@link ServerUnreachableException}, its message naming the bound. An app that calls a server while a person waits
 * sets them shorter.
 *
 * <p>The most a server may send in one event of a stream, or one line, a chat's, speech's or images', is 64 MiB unless
 * {@code fornax.stream.max.event.mb} says otherwise ({@link Builder#maxStreamEvent}): one larger fails the call with an
 * {@link UnexpectedReplyException}. It holds the largest a Fornax4j Server sends, a piece of streamed speech, with room
 * to spare; it is there so that a server, or something at its address, can't make this client hold without end.
 */
public final class FornaxConfig {

    /** How long to wait to connect to a server, unless {@link Builder#connectTimeout} says otherwise: 10 seconds. */
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(10);

    /**
     * How long to wait for a reply to begin (its status and headers), unless {@link Builder#requestTimeout} says
     * otherwise: an hour, as a server writes an image, a song or a whole chat completion only once it is made, and a
     * large one on a slow machine takes many minutes.
     */
    public static final Duration DEFAULT_REQUEST_TIMEOUT = Duration.ofHours(1);

    /**
     * How long a reply that has begun may go without a byte, unless {@link Builder#readTimeout} says otherwise: 5
     * minutes. A Fornax4j Server writes a keep-alive into a streamed reply every 3 seconds from its start, through a
     * model's load and a long prompt's reading, so a stream silent this long has lost its server; the margin is for a
     * machine under heavy load and a proxy that holds a few writes back. A reply that isn't streamed comes all at once.
     */
    public static final Duration DEFAULT_READ_TIMEOUT = Duration.ofMinutes(5);

    /** The longest any of the timeouts may be: a day. Longer is a slip (hours for minutes, say) more often than a wish. */
    static final Duration MAX_TIMEOUT = Duration.ofDays(1);

    /**
     * How long to wait on a server: to connect, for a reply to begin, and for each next byte of a reply that has begun.
     * Each is from a millisecond, as the JDK's HTTP client counts them, to {@link #MAX_TIMEOUT}.
     */
    record Timeouts(Duration connect, Duration request, Duration read) {
        static final Timeouts DEFAULT = new Timeouts(DEFAULT_CONNECT_TIMEOUT, DEFAULT_REQUEST_TIMEOUT, DEFAULT_READ_TIMEOUT);

        Timeouts {
            checkTimeout("connectTimeout", connect);
            checkTimeout("requestTimeout", request);
            checkTimeout("readTimeout", read);
        }
    }

    private static void checkTimeout(String name, Duration timeout) {
        Objects.requireNonNull(timeout, name);
        if (timeout.compareTo(Duration.ofMillis(1)) < 0 || timeout.compareTo(MAX_TIMEOUT) > 0)
            throw new IllegalArgumentException(name + " must be from 1 ms to 1 day, not " + timeout);
    }

    /** {@code d} as a message says it: {@code 250 ms}, {@code 10 s}, {@code 5 min}, {@code 1 h}. */
    static String span(Duration d) {
        long ms = d.toMillis();
        if (ms % 3_600_000 == 0) return ms / 3_600_000 + " h";
        if (ms % 60_000 == 0) return ms / 60_000 + " min";
        if (ms % 1_000 == 0) return ms / 1_000 + " s";
        return ms + " ms";
    }

    /** In {@link #models}, a model run in-process whatever the default (Map.copyOf takes no nulls). */
    private static final URI LOCAL = URI.create("fornax:local");

    /** Where a model runs: a server (null for in-process) and the key for that server alone, or null. */
    record Target(URI server, Secret key) {
        Target {
            if (key != null) checkKeyCanGoTo(server);
        }

        @Override public String toString() { return describe(this); }   // never the key
    }

    /** Where a model runs that no setting of its own places. */
    Target fallback() { return fallback; }

    private final Target fallback;
    private final Map<String, Target> models;
    private final UnaryOperator<String> settings;
    private final Timeouts timeouts;
    private final long maxStreamEvent;

    /**
     * The largest cap {@link #maxStreamEvent} takes, 2047 MiB: below an array's own limit, with room for a line's field
     * name and the one byte past the cap that shows a reply is larger.
     */
    private static final int MAX_STREAM_EVENT_MB = Integer.MAX_VALUE >> 20;

    private FornaxConfig(Target fallback, Map<String, Target> models, UnaryOperator<String> settings, Timeouts timeouts,
            long maxStreamEvent) {
        this.fallback = fallback;
        this.models = Map.copyOf(models);
        this.settings = settings;
        this.timeouts = timeouts;
        this.maxStreamEvent = maxStreamEvent;
    }

    /** The most a server may send in one event of a stream, or one line, in bytes. */
    long maxStreamEvent() { return maxStreamEvent; }

    /** Everything in-process. */
    public static FornaxConfig local() { return builder().build(); }

    /**
     * From system properties, then environment variables: {@code fornax.server} and {@code fornax.api.key} read now,
     * a model's own {@code fornax.model.<id>.server} when it is opened.
     */
    public static FornaxConfig fromEnvironment() { return fromSettings(FornaxConfig::systemSetting); }

    /**
     * From {@code settings}, which gives a property's value by its name ({@code fornax.server}) or null; what it lacks
     * is looked for under the environment variable's name ({@code FORNAX_SERVER}). For tests and other sources.
     */
    public static FornaxConfig fromSettings(UnaryOperator<String> settings) {
        return new FornaxConfig(target(settings, "fornax.server", "fornax.api.key"), Map.of(), settings, Timeouts.DEFAULT,
                maxStreamEvent(settings));
    }

    /** {@code fornax.stream.max.event.mb} in bytes: a whole number of MiB, at least 1; else the default. */
    private static long maxStreamEvent(UnaryOperator<String> settings) {
        String name = "fornax.stream.max.event.mb", mb = setting(settings, name);
        if (mb == null) return RemoteServer.MAX_EVENT_BYTES;
        long n;
        try { n = Long.parseLong(mb); }
        catch (NumberFormatException e) { n = 0; }
        if (n < 1 || n > MAX_STREAM_EVENT_MB)
            throw new IllegalArgumentException(name + " must be a whole number of MiB from 1 to " + MAX_STREAM_EVENT_MB + ", not " + mb);
        return n << 20;
    }

    /** A setting from its property, else from its environment variable; null where neither has a value. */
    private static String setting(UnaryOperator<String> settings, String name) {
        String v = blankToNull(settings.apply(name));
        return v != null ? v : blankToNull(settings.apply(envName(name)));
    }

    private static String systemSetting(String name) {
        return name.startsWith("FORNAX_") ? System.getenv(name) : System.getProperty(name);
    }

    private static String blankToNull(String s) { return s == null || s.isBlank() ? null : s.strip(); }

    /** A key as given, stripped, as a {@link Secret}; null for none (null or blank). */
    private static Secret key(String s) {
        String k = blankToNull(s);
        return k == null ? null : Secret.of(k);
    }

    /** {@code fornax.model.qwen3-4b.server} -> {@code FORNAX_MODEL_QWEN3_4B_SERVER}. */
    static String envName(String property) {
        return property.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "_");
    }

    /**
     * The server a setting names and the key its own key setting gives, read from {@code settings}. A key from the
     * environment was set for the environment's server: when a property names a different one, which would get that
     * key, it is refused. A property server with an environment key and no environment server is the usual setup.
     */
    private static Target target(UnaryOperator<String> settings, String server, String key) {
        String serverEnv = envName(server), keyEnv = envName(key);
        String fromProperty = blankToNull(settings.apply(server)), fromEnv = blankToNull(settings.apply(serverEnv));
        URI where = fromProperty != null ? where(fromProperty, server) : where(fromEnv, serverEnv);
        Secret k = where == null ? null : key(setting(settings, key));   // a key for no server goes nowhere
        if (k != null && fromProperty != null && blankToNull(settings.apply(key)) == null && fromEnv != null
                && !sameServer(where, where(fromEnv, serverEnv)))
            throw new IllegalArgumentException(server + " (" + shown(fromProperty) + ") and " + serverEnv + " (" + shown(fromEnv) + ") name different "
                    + "servers, and " + keyEnv + " was set beside " + serverEnv + ": set " + key + " for " + server
                    + "'s server, or make the two agree");
        try { return new Target(where, k); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException(key + ": " + e.getMessage()); }
    }

    /**
     * A bearer key is a password: it goes over https, or over plain http only to this machine, where nothing on the
     * network can read it.
     */
    static void checkKeyCanGoTo(URI server) {
        if (server == null || "https".equalsIgnoreCase(server.getScheme()) || loopback(server.getHost())) return;
        throw new IllegalArgumentException("a key would go in the clear to " + shown(server.toString()) + ": use https, or http on this machine "
                + "(localhost, 127.0.0.1, ::1)");
    }

    /**
     * Whether {@code host}, as a URL spells it, is this machine: {@code localhost}, a {@code 127.x.y.z} literal or
     * {@code [::1]}. Decided by the spelling alone, with no lookup.
     */
    static boolean loopback(String host) {
        String h = host.toLowerCase(Locale.ROOT);
        return h.equals("localhost") || h.matches("127(\\.\\d{1,3}){3}") || h.equals("[::1]");   // not 127.0.0.1.evil.com
    }

    private static boolean sameServer(URI a, URI b) {
        return a != null && b != null && a.toString().replaceAll("/+$", "").equalsIgnoreCase(b.toString().replaceAll("/+$", ""));
    }

    /** null for local, else the server's URL. */
    private static URI where(String value, String setting) {
        if (value == null || value.equalsIgnoreCase("local")) return null;
        URI u;
        try { u = URI.create(value); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException(setting + " must be local or an http(s) URL, not " + shown(value)); }
        if (!"http".equalsIgnoreCase(u.getScheme()) && !"https".equalsIgnoreCase(u.getScheme()) || u.getHost() == null)
            throw new IllegalArgumentException(setting + " must be local or an http(s) URL, not " + shown(value));
        return u;
    }

    /** Where {@code model} runs, and with which key. */
    Target target(String model) {
        Target set = models.get(model);
        if (set != null) return set.server() == LOCAL ? new Target(null, null) : set;
        if (settings != null) {
            String prefix = "fornax.model." + model;
            if (setting(settings, prefix + ".server") != null) return target(settings, prefix + ".server", prefix + ".api.key");
        }
        return fallback;
    }

    /** The server {@code model} runs on, or null to run it in-process. */
    public URI serverFor(String model) { return target(model).server(); }

    /** The default server, or null for in-process. */
    public URI server() { return fallback.server(); }

    /** How long to wait to connect to a server ({@link Builder#connectTimeout}). */
    public Duration connectTimeout() { return timeouts.connect(); }

    /** How long to wait for a server's reply to begin ({@link Builder#requestTimeout}). */
    public Duration requestTimeout() { return timeouts.request(); }

    /** How long a server's reply that has begun may go without a byte ({@link Builder#readTimeout}). */
    public Duration readTimeout() { return timeouts.read(); }

    /** All three, for each server's client. */
    Timeouts timeouts() { return timeouts; }

    @Override public String toString() {   // never a key
        StringBuilder b = new StringBuilder("FornaxConfig[server=").append(describe(fallback)).append(", models={");
        models.forEach((m, t) -> b.append(b.charAt(b.length() - 1) == '{' ? "" : ", ").append(m).append('=').append(describe(t)));
        b.append('}');
        if (!timeouts.equals(Timeouts.DEFAULT))   // as before, unless set
            b.append(", connectTimeout=").append(span(timeouts.connect())).append(", requestTimeout=")
                    .append(span(timeouts.request())).append(", readTimeout=").append(span(timeouts.read()));
        if (maxStreamEvent != RemoteServer.MAX_EVENT_BYTES) b.append(", maxStreamEvent=").append(maxStreamEvent);
        return b.append(']').toString();
    }

    private static String describe(Target t) {
        if (t.server() == null || t.server() == LOCAL) return "local";
        return shown(t.server().toString()) + (t.key() == null ? "" : " (with a key)");
    }

    /**
     * A server as a message or {@link #toString} shows it: without user info, a query or a fragment, any of which may
     * hold a password or a token, so that one never reaches a log or a start-up failure. Taken from the text, as the
     * value may not parse as a URI: the user info is what comes before the last {@code @} in the authority, which
     * starts after the scheme and any slashes ({@code http:me:pw@host} has none). In a value that parses with a host,
     * the authority ends at the next {@code /}, {@code ?} or {@code #}; in one that doesn't, any of them may be in a
     * password ({@code http://me:p/w#1@host}), so the user info is what comes before the value's last {@code @}.
     */
    static String shown(String value) {
        Matcher scheme = SCHEME.matcher(value);
        int start = scheme.lookingAt() ? scheme.end() : 0;
        while (start < value.length() && value.charAt(start) == '/') start++;
        int end = hasHost(value) ? start : value.length();
        while (end < value.length() && "/?#".indexOf(value.charAt(end)) < 0) end++;
        int at = value.lastIndexOf('@', end - 1);
        String s = at >= start ? value.substring(0, start) + value.substring(at + 1) : value;
        int cut = s.length();
        for (char c : new char[] {'?', '#'}) {
            int i = s.indexOf(c);
            if (i >= 0) cut = Math.min(cut, i);
        }
        return s.substring(0, cut);
    }

    private static final Pattern SCHEME = Pattern.compile("[A-Za-z][A-Za-z0-9+.-]*:");

    private static boolean hasHost(String value) {
        try { return new URI(value).getHost() != null; }
        catch (URISyntaxException e) { return false; }
    }

    /** To set where models run in code rather than through properties or the environment. */
    public static Builder builder() { return new Builder(); }

    /** Builds a {@link FornaxConfig}; with nothing set, everything runs in-process. */
    public static final class Builder {
        private Target server = new Target(null, null);
        private final Map<String, Target> models = new HashMap<>();
        private Duration connectTimeout = DEFAULT_CONNECT_TIMEOUT, requestTimeout = DEFAULT_REQUEST_TIMEOUT,
                readTimeout = DEFAULT_READ_TIMEOUT;
        private long maxStreamEvent = RemoteServer.MAX_EVENT_BYTES;

        private Builder() {}

        /**
         * The most a server may send in one event of a stream, or one line, in bytes: 64 MiB unless set. One larger
         * fails the call with an {@link UnexpectedReplyException}.
         *
         * @throws IllegalArgumentException for a cap below 1 byte or past 2047 MiB
         */
        public Builder maxStreamEvent(long bytes) {
            if (bytes < 1 || bytes > (long) MAX_STREAM_EVENT_MB << 20)
                throw new IllegalArgumentException("a stream's cap must be from 1 byte to " + MAX_STREAM_EVENT_MB + " MiB, not " + bytes);
            this.maxStreamEvent = bytes;
            return this;
        }

        /** Every model on this server, unless {@link #model} says otherwise, with no key. */
        public Builder server(URI server) { return server(server, null); }

        /**
         * Every model on this server, unless {@link #model} says otherwise, giving it {@code apiKey} (what its
         * {@code --api-key} asks for; null or blank for none) and no other server. A server on this machine
         * ({@code localhost}, {@code 127.x.y.z} or {@code [::1]}) is talked to directly, never through the JVM's proxy
         * selector; one elsewhere goes through it, as it may need a proxy.
         *
         * @throws IllegalArgumentException for a key that would go in the clear (plain http to another machine)
         */
        public Builder server(URI server, String apiKey) {
            this.server = new Target(where(Objects.requireNonNull(server, "server").toString(), "server"), key(apiKey));
            return this;
        }

        /**
         * {@link #server(URI, String)} with the key as a {@link Secret}, kept as it is (not stripped): for the shared
         * server's token ({@link Fornax#shared}), which is never revealed only to be wrapped again. Named apart from
         * {@code server(URI, String)}, as an overload would make {@code server(uri, null)} ambiguous.
         *
         * @throws IllegalArgumentException for a key that would go in the clear (plain http to another machine)
         */
        Builder serverWithToken(URI server, Secret apiKey) {
            this.server = new Target(where(Objects.requireNonNull(server, "server").toString(), "server"), apiKey);
            return this;
        }

        /** {@code model} on this server with no key, or in-process for {@code local} (as {@link #local}). */
        public Builder model(String model, URI server) { return model(model, server, null); }

        /**
         * {@code model} on this server, giving it {@code apiKey} (null or blank for none); the default server's key
         * never goes to it.
         */
        public Builder model(String model, URI server, String apiKey) {
            URI where = where(Objects.requireNonNull(server, "server").toString(), "server");
            models.put(Objects.requireNonNull(model, "model"), where == null ? new Target(LOCAL, null) : new Target(where, key(apiKey)));
            return this;
        }

        /** {@code model} in-process, whatever the default. */
        public Builder local(String model) {
            models.put(Objects.requireNonNull(model, "model"), new Target(LOCAL, null));
            return this;
        }

        /**
         * How long to wait to connect to a server, every server this config names: {@link #DEFAULT_CONNECT_TIMEOUT}
         * unless set. A server not connected to in time is {@link ServerUnreachableException} ({@code can't connect}).
         *
         * @throws IllegalArgumentException for less than a millisecond or more than a day
         */
        public Builder connectTimeout(Duration timeout) {
            checkTimeout("connectTimeout", timeout);
            this.connectTimeout = timeout;
            return this;
        }

        /**
         * How long to wait for a server's reply to begin (its status and headers), every server this config names:
         * {@link #DEFAULT_REQUEST_TIMEOUT} unless set. It bounds the whole call where the server writes its answer
         * only once it is made (an image, a song, a chat that isn't streamed, a model's load), and every model route
         * ({@link Fornax#models}, {@link Fornax#open}, {@link Fornax#load} and the rest); {@code /health} is waited for
         * a minute at most. A reply not begun in time is {@link ServerUnreachableException}, and the request is
         * dropped: the server may still do the work.
         *
         * @throws IllegalArgumentException for less than a millisecond or more than a day
         */
        public Builder requestTimeout(Duration timeout) {
            checkTimeout("requestTimeout", timeout);
            this.requestTimeout = timeout;
            return this;
        }

        /**
         * How long a server's reply that has begun may go without a byte, every server this config names:
         * {@link #DEFAULT_READ_TIMEOUT} unless set. This is what bounds a streamed chat, whose reply begins at once
         * and then goes on for as long as the answer does: a stream silent this long is
         * {@link ServerUnreachableException}, and the connection is closed, which stops the generation on the server.
         * The time a caller takes over each piece ({@code onDelta}) isn't counted.
         *
         * @throws IllegalArgumentException for less than a millisecond or more than a day
         */
        public Builder readTimeout(Duration timeout) {
            checkTimeout("readTimeout", timeout);
            this.readTimeout = timeout;
            return this;
        }

        /** The config, which later changes to this builder leave as it is. */
        public FornaxConfig build() {
            return new FornaxConfig(server, models, null, new Timeouts(connectTimeout, requestTimeout, readTimeout), maxStreamEvent);
        }
    }
}
