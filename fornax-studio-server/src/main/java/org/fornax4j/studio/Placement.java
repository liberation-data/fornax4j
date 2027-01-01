package org.fornax4j.studio;

import org.fornax4j.api.Capability;
import org.fornax4j.api.ChatDelta;
import org.fornax4j.api.ContextEstimate;
import org.fornax4j.api.ContextLengthException;
import org.fornax4j.api.ContextMismatchException;
import org.fornax4j.api.Download;
import org.fornax4j.api.DownloadProgress;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.FornaxConfig;
import org.fornax4j.api.HubAccessDeniedException;
import org.fornax4j.api.ImageEditor;
import org.fornax4j.api.ImageMaker;
import org.fornax4j.api.ModelFailedException;
import org.fornax4j.api.ModelInfo;
import org.fornax4j.api.ModelRefusedException;
import org.fornax4j.api.NoRoomException;
import org.fornax4j.api.ServerFailedException;
import org.fornax4j.api.ServerRefusedException;
import org.fornax4j.api.ServerUnreachableException;
import org.fornax4j.api.ServerDiscovery.RunningServer;
import org.fornax4j.api.SharedServer;
import org.fornax4j.api.SharedServerException;
import org.fornax4j.api.SongMaker;
import org.fornax4j.api.Transcriber;
import org.fornax4j.api.UnexpectedReplyException;
import org.fornax4j.api.UnknownModelException;
import org.fornax4j.api.UnsupportedByServerException;
import org.fornax4j.api.internal.DirectHere;
import org.fornax4j.hub.GgufFiles;
import org.fornax4j.hub.ModelRef;
import org.fornax4j.hub.ModelSet;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * Where the studio's models run: on this computer, as they always have, or on a Fornax4j Server, through fornax-api.
 *
 * <p>Set by the environment, as {@link FornaxConfig} reads it: {@code FORNAX_SERVER} (a URL, or {@code local}) and
 * {@code FORNAX_API_KEY}, with {@code FORNAX_STUDIO_PLACEMENT} saying who chose them, as there is one way in and two
 * choosers ({@link #of}):
 * <ul>
 * <li>{@code provided} (the default when only {@code FORNAX_SERVER} is set): an app that embeds Studio and runs a
 *     server of its own (Worlds), or a headless run, chose it, so Studio shows it and doesn't offer to change it. One
 *     that can't be used stops the backend at start, saying why in fixed words that never hold the key or the URL
 *     (whose password {@link FornaxConfig}'s message would repeat), so that the app sees an exit rather than a studio
 *     that can't do what it was started for.</li>
 * <li>{@code settings}: Studio's own settings chose it, and the app started the backend with it, so the status says
 *     it isn't provided. One that can't be used (a URL that isn't one, one with user info, a query or a fragment, or
 *     a key for plain http to another computer) doesn't stop the backend: a server mistyped in Settings mustn't leave
 *     Studio unable to start and so to fix it.
 *     The backend starts {@linkplain #valid() invalid} instead, with a fixed problem in the status, and what would ask
 *     the server fails naming it ({@link #place}).</li>
 * </ul>
 * Without {@code FORNAX_SERVER} every model runs here; the marker still says who chose that ({@code provided}: the app
 * chose this computer, so Studio doesn't offer to change it; {@code settings} or none: Studio's to change). Any other
 * marker stops the backend at start. The key is read from the environment only, as the studio's secret is, so that
 * {@code ps} doesn't show it; it is held by fornax-api's client and, for the server's {@code /health} alone
 * ({@link #health}), by this, never reported, logged or given to a process the backend starts (fornax-sd's {@code Mp4}). With no server, {@code FORNAX_LOCAL=off} makes every model refuse; with one it
 * changes nothing, as then no model runs on this computer at all (fornax4j#417).
 *
 * <p>Each chat, tool-calling, vision, image, song, video and transcription request is placed on its own ({@link #place}): a
 * model the server serves, with the traits the request needs, runs there, and any other is refused
 * ({@link #MODEL_NOT_SERVED}), never run here. A server that can't be reached, refuses the key or fails is the request's
 * error, naming it, and nothing runs here instead; with a server set in Settings that can't be used, which was never
 * asked, every such request is an error naming the problem ({@link #SERVER_UNUSABLE}). A video is made there as a
 * job (fornax4j#1206).
 * Loading, unloading and pinning a model go to the server's model routes ({@link #manage}), as the server's health
 * says it has them ({@link #loads}).
 *
 * <p>The shared server ({@code FORNAX_STUDIO_ENGINE=shared}, {@link #shared}, fornax4j#1205) is a server too, the one
 * this user's apps share on this computer, asked through fornax-api's {@link Fornax#shared(SharedServer.Options)},
 * which finds it or starts it, and joins it again when it restarts (a new token, and maybe a new port). That client's
 * rule is the one rule for sending a request again: only one no server could have acted on (a 401 for the old token,
 * a connection never made) is sent again, once; one lost once sent fails, and is never sent twice. The status says
 * it is the shared one ({@code shared}), and which installed launcher was passed over for Studio's own, and why
 * ({@code olderInstall}).
 *
 * <p>The studio knows a model by its own id ({@link Catalog}); a server by the names Fornax gives it in
 * {@code /v1/models} ({@link #serverName}): the catalogue's set ids ({@code qwen3-4b}, {@code qwen3-vl-4b}), and the
 * Hugging Face references it was started with ({@code owner/repo:tag}).
 */
final class Placement implements AutoCloseable {
    /** Where a request ran that ran here. */
    static final String THIS_COMPUTER = "this computer";

    /** Who chose the server: the app that started the backend ({@code provided}), or Studio's ({@code settings}). */
    static final String MARKER = "FORNAX_STUDIO_PLACEMENT";

    /** The problem of a server set in Settings that isn't an http(s) URL: fixed words, as a URL may hold a password. */
    static final String NOT_A_URL = "the server set in Settings isn't an http(s) URL";

    /**
     * Why a provided server (or one given in code) can't be used as a URL: fixed words, as a URL may hold a password,
     * in place of {@link FornaxConfig}'s, which repeat it.
     */
    static final String SERVER_NOT_A_URL = "the server must be local or an http(s) URL";

    /** The problem of a server set in Settings that a key would reach in the clear, as {@link FornaxConfig} refuses. */
    static final String KEY_IN_CLEAR =
            "a key isn't sent over plain http to another computer: use https, or http on this computer";

    /** A request's model runs here, with no server: nothing to ask one for. */
    static final Where HERE = new Where(null, THIS_COMPUTER);

    /**
     * The server, as one connection, so that the shared server joined again ({@link #rejoined}) changes all of it at
     * once: its URL (null: every model runs here, or the shared server's isn't known), that as reported (no user info,
     * query or fragment), fornax-api's client on it (null without a server, or with one that can't be used, or the
     * shared server not joined yet), and the key for {@code /health} alone ({@link #health}); fornax-api's client holds
     * its own, and follows the shared server itself.
     */
    private record Link(URI server, String shown, Fornax fornax, String key) {
        static final Link NONE = new Link(null, null, null, null);

        /** Only as shown: never the key, nor the URL's user info, which may hold a password. */
        @Override public String toString() { return "Link[" + shown + "]"; }
    }

    private volatile Link link;
    private final boolean provided;
    private final boolean local;
    private final String problem;  // why the server set in Settings can't be used, in fixed words; null when it can
    private final Shared shared;   // how the shared server is joined (shared()); null for any other placement
    private final boolean inProcess;   // the server runs in this backend: its Fornax is its own, no HTTP (hosted())
    private final Integer portTaken;   // the port the server in this backend wanted, in use by another program; else null
    /**
     * What asks the server's {@code /health}: redirects not followed, so the key goes nowhere else, and a server on
     * this machine asked directly, never through a proxy the JVM is set to use ({@link DirectHere}), as fornax-api's
     * client asks it.
     */
    private final HttpClient health = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
            .proxy(DirectHere.SELECTOR).connectTimeout(Duration.ofSeconds(5)).build();

    /**
     * @param server   the server's URL, null or {@code local} for none
     * @param key      the key the server asks for, or null
     * @param provided whether the app that started the backend chose the server, not Studio's settings
     * @param local    false to refuse every model with no server (with one, none runs on this computer anyway)
     * @throws IllegalArgumentException for a server that isn't an http(s) URL ({@link #SERVER_NOT_A_URL}), or a key
     *                                  that would go to it in the clear ({@link #KEY_IN_CLEAR}), {@link FornaxConfig}'s
     *                                  own checks, or one with user info, a query or a fragment
     *                                  ({@link #CHECK_URL_PARTS}); always in fixed words, never FornaxConfig's, which
     *                                  repeat the URL and so any password in it, nor with them as the cause, which a
     *                                  start-up failure prints too
     */
    Placement(String server, String key, boolean provided, boolean local) {
        URI uri = server == null || server.isBlank() ? null : uri(server.strip());
        if (uri != null && hasUrlParts(uri)) throw new IllegalArgumentException(CHECK_URL_PARTS);
        FornaxConfig config;
        try { config = uri == null ? FornaxConfig.local() : FornaxConfig.builder().server(uri, key).build(); }
        catch (IllegalArgumentException repeatsTheUrl) {   // not chained: a start-up failure prints its cause's words
            URI u = httpUrl(server);
            throw new IllegalArgumentException(u != null && key != null && inClear(u) ? KEY_IN_CLEAR : SERVER_NOT_A_URL);
        }
        URI at = config.server();
        this.link = at == null ? Link.NONE : new Link(at, shown(at), Fornax.open(config), blankToNull(key));
        this.provided = provided;
        this.local = local;
        this.problem = null;
        this.shared = null;
        this.inProcess = false;
        this.portTaken = null;
    }

    /** A server running in this backend ({@link #hosted}). */
    private Placement(URI server, String key, Fornax fornax, Integer portTaken) {
        this.link = new Link(server, shown(server), fornax, key);
        this.provided = true;
        this.local = true;
        this.problem = null;
        this.shared = null;
        this.inProcess = true;
        this.portTaken = portTaken;
    }

    /** The shared server, joined by {@code shared} ({@link #shared}). */
    private Placement(Shared shared) {
        this.link = Link.NONE;
        this.provided = true;
        this.local = true;
        this.problem = null;
        this.shared = shared;
        this.inProcess = false;
        this.portTaken = null;
    }

    /**
     * A Fornax4j Server running in this backend ({@code FORNAX_STUDIO_ENGINE=server}): every request is placed as on a
     * server ({@link #place}), and runs on {@code fornax}, the server's own ({@code FornaxServer.fornax()}), without
     * HTTP; its {@code /health} is asked at {@code server} (its base URL, on this computer) with {@code key}. Provided:
     * the backend chose it, so Studio's settings don't offer to change it.
     */
    static Placement hosted(URI server, String key, Fornax fornax) { return hosted(server, key, fornax, null); }

    /**
     * {@link #hosted(URI, String, Fornax)}, for a server that listens on {@code server}'s port because
     * {@code portTaken}, the one it wanted, is in use by another program ({@code StudioServer.listen}); null when
     * it listens on the port it wanted. The status says so ({@code portTaken}), for the app to tell the person that
     * other apps find the server at this address, not that one.
     */
    static Placement hosted(URI server, String key, Fornax fornax, Integer portTaken) {
        if (!"http".equalsIgnoreCase(server.getScheme()) || !loopback(server.getHost()))
            throw new IllegalArgumentException("a server in this backend listens on this computer, over http");
        return new Placement(server, blankToNull(key), java.util.Objects.requireNonNull(fornax, "fornax"), portTaken);
    }

    /**
     * The server this user's apps share on this computer ({@code FORNAX_STUDIO_ENGINE=shared}, fornax4j#1205), joined
     * now by {@code open} ({@link Fornax#shared(SharedServer.Options)}, which finds it or starts it): every request is
     * placed as on a server ({@link #place}) and sent through that client. Provided: the backend chose it, so Settings'
     * server field doesn't offer to change it. One that can't be joined now doesn't stop the backend, so that the
     * person can choose Studio's own server in Settings: its status says why ({@code notJoined}), and each request
     * that needs it tries to join it, once, before it sends anything, and is that one's error ({@link ServerFailure})
     * should it fail again.
     *
     * <p>Once it is joined, the client joins it again when it restarts, as {@link Fornax#shared} says, and is the one
     * rule for what is sent again: a request no server could have acted on (a 401 for the old token, a connection never
     * made) is sent again, once, to the server joined; one lost once sent (a load whose reply was lost, a chat cut off)
     * fails as the server lost ({@link #failure}), and is never sent twice, so a generation never runs twice. Each
     * server it joins so is told to {@link #rejoined}, which logs it, in one line, and moves the status's
     * {@code server} and {@link #health} to it. A join there that fails is the request's error, saying so, and logged.
     *
     * @param options how to join ({@link StudioServer#sharedOptions}, a test's), told here of an installed launcher
     *                passed over for Studio's own ({@link SharedServer.Options.Builder#olderInstall}) and of each
     *                server joined again ({@link SharedServer.Options.Builder#onRejoin}), which this sets
     * @param open    what opens the client on those options: {@link Fornax#shared(SharedServer.Options)}, a test's
     * @param log     where a join's lines go: the backend's log
     */
    static Placement shared(SharedServer.Options.Builder options, Function<SharedServer.Options, Fornax> open,
                            Consumer<String> log) {
        var shared = new Shared(java.util.Objects.requireNonNull(open, "open"),
                java.util.Objects.requireNonNull(log, "log"));
        var p = new Placement(shared);
        shared.options = options.olderInstall(p::passedOver).onRejoin(p::rejoined).build();
        shared.joinOptions = options.start(false).build();
        try { p.join(); }
        catch (ServerFailure e) { /* said in the status (notJoined), and tried again by the next request */ }
        return p;
    }

    /** How the shared server is joined, and what is known of the last join. */
    private static final class Shared {
        final Function<SharedServer.Options, Fornax> open;
        final Consumer<String> log;
        final Object joining = new Object();   // one join at a time: another request waits, then uses it
        final Object moving = new Object();   // one move of the link to a server joined again at a time (rejoined)
        SharedServer.Options options;   // set once, before the first join, which reads it under joining
        SharedServer.Options joinOptions;   // options, but never starting a server: while stopped (holdOff)
        /**
         * Held off the shared server ({@link #holdOff}): Studio stopped it, so a join finds one running and never
         * starts one, until {@link #startShared} or {@link #release}.
         */
        volatile boolean joinOnly;
        volatile String notJoined;   // why the last join failed, in SharedServer's words (never the token); else null
        volatile SharedServer.OlderInstall olderInstall;   // the installed launcher passed over, once one was
        volatile boolean closed;   // the placement closed: a join that ends after closes what it joined
        int tries;   // under joining: the first, at start, isn't logged, as the backend's start line names the server

        Shared(Function<SharedServer.Options, Fornax> open, Consumer<String> log) {
            this.open = open;
            this.log = log;
        }
    }

    /** The words of a request's failure when the shared server can't be joined: SharedServer's follow. */
    static final String NOT_JOINED = "couldn't join the shared Fornax4j server";

    /** What a request is told once the placement is closed (the backend stopping). */
    private static final String STOPPING = "Studio's server is stopping";

    /**
     * The connection to ask, with the shared server joined first should it not be yet ({@link #join}); as it is for
     * any other placement.
     *
     * @throws ServerFailure when the shared server can't be joined
     */
    private Link joined() {
        Link l = link;
        return shared != null && l.fornax() == null ? join() : l;
    }

    /**
     * Joins the shared server, as it isn't yet: opens fornax-api's client on it ({@link Shared#open}), which joins it
     * again by itself from then on, and returns the connection; or the one another request has joined since, rather
     * than join twice. Nothing has been sent yet, so this is no request sent again. None once the placement is
     * closed: a join could start the shared server, which goes on after Studio quits. The server's URL and token, for
     * the status and {@link #health}, are those of the server the client joined ({@link Fornax#server}).
     *
     * @throws ServerFailure         when it can't be joined ({@link #NOT_JOINED}, then SharedServer's words, which
     *                               name the launcher and the data directory, never the token), kept for the status
     * @throws CancellationException once the placement is closed, before a join or during one
     */
    private Link join() {
        synchronized (shared.joining) {
            if (link.fornax() != null) return link;
            return open(shared.joinOnly ? shared.joinOptions : shared.options);
        }
    }

    /** {@link #join}'s work, under {@link Shared#joining}, on {@code options}. */
    private Link open(SharedServer.Options options) {
        synchronized (shared.joining) {
            if (shared.closed) throw new CancellationException(STOPPING);
            boolean logged = shared.tries++ > 0;
            Fornax fornax;
            try {
                fornax = shared.open.apply(options);
            } catch (RuntimeException e) {   // SharedServerException, or UnsupportedOperationException on Windows
                String why = words(e);
                shared.notJoined = why;
                if (logged) shared.log.accept(NOT_JOINED + " again: " + why);
                throw new ServerFailure(NOT_JOINED + ": " + why + NOTHING_RAN_HERE, e);
            }
            RunningServer s = fornax.server().orElse(null);   // never empty from Fornax.shared; a test's own may be
            Link next = linkTo(fornax, s);
            link = next;
            if (shared.closed) {   // after link is set, so that close() or this closes it, whichever is last
                fornax.close();
                throw new CancellationException(STOPPING);
            }
            shared.notJoined = null;
            if (logged)
                shared.log.accept("joined the shared Fornax4j server, at " + next.shown()
                        + (s == null ? "" : " (pid " + s.pid() + ")") + ", as it couldn't be joined before");
            return next;
        }
    }

    /** The connection of {@code fornax} on the shared server {@code s}: its URL, as shown, and its token for health. */
    private static Link linkTo(Fornax fornax, RunningServer s) {
        URI at = s == null ? null : s.url();
        return new Link(at, at == null ? null : shown(at), fornax, s == null ? null : s.token().reveal());
    }

    /**
     * fornax-api's client has joined the shared server again ({@link SharedServer.Options.Builder#onRejoin}), on the
     * thread of the request that found it gone: the status's {@code server} and {@link #health} move to the server the
     * client is on now ({@link Fornax#server}), the client being the same, and it is logged, in one line. The server
     * told ({@code told}) is not taken: two joins close on each other, on two threads, may tell their listeners in
     * either order, and the later notice would leave the status on the older server. The current one is read, and
     * set, under {@link Shared#moving}, so that whichever is set last was read last.
     */
    private void rejoined(RunningServer told) {
        Link next;
        RunningServer s;
        synchronized (shared.moving) {
            Fornax fornax = link.fornax();
            if (fornax == null) return;   // never: the client tells only of its own joins
            s = fornax.server().orElse(told);
            next = linkTo(fornax, s);
            link = next;
        }
        shared.notJoined = null;
        shared.log.accept("joined the shared Fornax4j server again, at " + next.shown() + " (pid " + s.pid()
                + "), as a request found it stopped or restarted");
    }

    /**
     * Holds Studio off the shared server, before {@code POST /api/server/stop} stops it: the client on it is closed (so
     * it doesn't join again, starting a server, when a request finds it gone), and from now on a join finds a server
     * running and never starts one ({@link Shared#joinOnly}), until {@link #startShared}, or {@link #release} should
     * the stop fail. A request that needs the server meanwhile fails, saying none is running, unless another app has
     * started one, which it joins. Nothing for another placement.
     */
    void holdOff() {
        if (shared == null) return;
        synchronized (shared.joining) {
            shared.joinOnly = true;
            Fornax fornax = link.fornax();
            link = Link.NONE;
            shared.notJoined = null;
            if (fornax != null) fornax.close();
        }
    }

    /** Ends {@link #holdOff}, the server not having stopped: the next request joins it, as before. */
    void release() {
        if (shared != null) shared.joinOnly = false;
    }

    /** Whether Studio is held off the shared server ({@link #holdOff}): the status's {@code stopped}. */
    boolean stopped() { return shared != null && shared.joinOnly; }

    /**
     * {@code POST /api/server/start}: ends {@link #holdOff} and joins the shared server, starting one when none runs, as
     * {@link SharedServer#connect} reports it: {@code {outcome, reason}}, outcome {@code joined} (Studio was on it
     * already, and it still answers its health: nothing was done), {@code found} (one was running, and is joined), {@code started} (none was, and one
     * was started and joined), or {@code could_not_start} with connect's words for why (never the token). Another
     * placement isn't on the shared server, so it can't start it: {@code could_not_start}, saying so.
     */
    Map<String, Object> startShared() {
        if (shared == null)
            return Json.obj("outcome", "could_not_start", "reason", "Studio doesn't run its models on the shared "
                    + "Fornax4j server (FORNAX_STUDIO_ENGINE=shared), so it doesn't start it");
        synchronized (shared.joining) {
            boolean held = shared.joinOnly;
            shared.joinOnly = false;
            // on it, and it still answers: a server stopped by another app (fornax server stop) is started below
            if (!held && link.fornax() != null && health() != Health.UNKNOWN)
                return Json.obj("outcome", "joined", "reason", "already on the shared Fornax4j server at " + link.shown());
            String outcome = "found";
            try {
                // one running, joined without starting one: then the client is opened again as for every join, so
                // that it starts the server again should it stop later
                Fornax probe = shared.open.apply(shared.joinOptions);
                probe.close();
            } catch (SharedServerException.NotRunning e) {
                outcome = "started";
            } catch (RuntimeException e) {   // SharedServerException, or UnsupportedOperationException on Windows
                shared.notJoined = words(e);
                return Json.obj("outcome", "could_not_start", "reason", words(e));
            }
            // a client joined while held off, which never starts the server, is closed for the one opened here
            Fornax joinedOnly = link.fornax();
            link = Link.NONE;
            if (joinedOnly != null) joinedOnly.close();
            try {
                Link l = open(shared.options);
                return Json.obj("outcome", outcome, "reason", (outcome.equals("found") ? "joined the shared Fornax4j "
                        + "server at " : "started the shared Fornax4j server, and joined it, at ") + l.shown());
            } catch (ServerFailure | CancellationException e) {
                return Json.obj("outcome", "could_not_start", "reason", shared.notJoined != null ? shared.notJoined
                        : words(e));
            }
        }
    }

    /** An installed launcher passed over for Studio's own, at a join: logged, in one line, and kept for the status. */
    private void passedOver(SharedServer.OlderInstall older) {
        shared.olderInstall = older;
        shared.log.accept("passed over the installed Fornax4j launcher " + older.launcher()
                + (older.version() == null ? "" : " (" + older.version() + ")") + ", as " + older.reason()
                + ": started the shared server with Studio's own launcher");
    }

    /**
     * Why fornax-api's client couldn't join the shared server again, for a request that failed so ({@code e}, a
     * request that no server acted on, its join's failure added to it as suppressed), in SharedServer's words; null
     * for any other failure, or another placement.
     */
    private String rejoinFailure(RuntimeException e) {
        if (shared == null) return null;
        for (Throwable t : e.getSuppressed())
            if (t instanceof SharedServerException || t instanceof UnsupportedOperationException)
                return words((RuntimeException) t);
        return null;
    }

    /** {@code e}'s message, or its type's name with none. */
    private static String words(RuntimeException e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    /**
     * How long a request asked for {@code wait} waits for the server: that, and on the shared server as long again as
     * a start of it may take ({@link SharedServer.Options#timeout}, 30 s unless set), which the request's join may
     * need. A server that doesn't answer is still found out, that much later.
     */
    private Duration waitFor(Duration wait) {
        return shared == null ? wait : wait.plus(shared.options.timeout());
    }

    /** A server set in Settings that can't be used, for {@code problem}: shown as far as it is a URL, never asked. */
    private Placement(String server, boolean local, String problem) {
        this.link = new Link(null, shownOrNull(server), null, null);
        this.provided = false;
        this.local = local;
        this.problem = problem;
        this.shared = null;
        this.inProcess = false;
        this.portTaken = null;
    }

    /** Every model here. */
    static Placement here() { return new Placement(null, null, false, true); }

    /** From this backend's environment, as the class comment says. */
    static Placement fromEnvironment() { return of(System::getenv); }

    /**
     * From these environment variables, as the class comment says.
     *
     * @throws IllegalArgumentException for a marker that is neither {@code provided} nor {@code settings}, a
     *                                  {@code FORNAX_LOCAL} that is neither on nor off, or a provided server that can't
     *                                  be used: each stops the backend at start
     */
    static Placement of(UnaryOperator<String> environment) {
        String server = blankToNull(environment.apply("FORNAX_SERVER"));
        String marker = blankToNull(environment.apply(MARKER));
        if (marker != null && !marker.equalsIgnoreCase("provided") && !marker.equalsIgnoreCase("settings"))
            throw new IllegalArgumentException(MARKER + " is provided or settings");
        String local = blankToNull(environment.apply("FORNAX_LOCAL"));
        if (local != null && !local.equalsIgnoreCase("on") && !local.equalsIgnoreCase("off"))
            throw new IllegalArgumentException("FORNAX_LOCAL is on or off");
        boolean here = local == null || local.equalsIgnoreCase("on");
        String key = blankToNull(environment.apply("FORNAX_API_KEY"));
        if (marker == null || marker.equalsIgnoreCase("provided"))
            return new Placement(server, key, marker != null || server != null, here);
        String problem = problem(server, key);
        return problem == null ? new Placement(server, key, false, here) : new Placement(server, here, problem);
    }

    /**
     * Why a server set in Settings can't be used, in fixed words ({@link #NOT_A_URL}, {@link #CHECK_URL_PARTS},
     * {@link #KEY_IN_CLEAR}), or null when it can: {@link FornaxConfig}'s own checks, made here so that its words,
     * which repeat the URL, aren't shown, and the check's own refusal ({@link #check}), so that a URL the check
     * refuses isn't saved and used unchecked.
     */
    static String problem(String server, String key) {
        if (server == null || server.equalsIgnoreCase("local")) return null;
        URI u = httpUrl(server);
        if (u == null) return NOT_A_URL;
        if (hasUrlParts(u)) return CHECK_URL_PARTS;
        return key != null && inClear(u) ? KEY_IN_CLEAR : null;
    }

    /**
     * Whether a server's URL has user info, a query or a fragment: refused wherever a server is taken (the check, a
     * server set in Settings, a provided one), as the studio shows a URL without them ({@link #shown}), so a server
     * used or checked with them wouldn't be the one shown, and a password in one would go wherever the URL does. User
     * info is an {@code @} in the authority, as {@link URI} parses none from one whose host it can't parse
     * ({@code http://me:pw@my_host}), whose password {@link FornaxConfig}'s words would otherwise repeat. A URL without
     * the slashes ({@code http:me:pw@my-host}) is opaque to {@link URI}, which then parses no authority or query,
     * though a browser reads them there, so an {@code @} or {@code ?} anywhere in it counts.
     */
    private static boolean hasUrlParts(URI u) {
        if (u.isOpaque()) return u.getRawSchemeSpecificPart().matches(".*[@?].*") || u.getRawFragment() != null;
        return u.getRawAuthority() != null && u.getRawAuthority().contains("@") || u.getRawQuery() != null
                || u.getRawFragment() != null;
    }

    /** {@code s} as an http(s) URL with a host, as {@link FornaxConfig} takes a server, or null when it isn't one. */
    private static URI httpUrl(String s) {
        URI u;
        try { u = s == null || s.isBlank() ? null : new URI(s.strip()); }
        catch (URISyntaxException e) { return null; }
        boolean http = u != null && ("http".equalsIgnoreCase(u.getScheme()) || "https".equalsIgnoreCase(u.getScheme()));
        return http && u.getHost() != null ? u : null;
    }

    /** Plain http to another computer: anyone on the network can read what goes there, a key among it. */
    private static boolean inClear(URI u) { return "http".equalsIgnoreCase(u.getScheme()) && !loopback(u.getHost()); }

    /** {@code s} as {@link #shown} shows it, or null when it hasn't a scheme and a host to show. */
    private static String shownOrNull(String s) {
        try {
            URI u = s == null ? null : new URI(s);
            return u == null || u.getScheme() == null || u.getHost() == null ? null : shown(u);
        } catch (URISyntaxException | IllegalArgumentException e) {
            return null;
        }
    }

    private static String blankToNull(String s) { return s == null || s.isBlank() ? null : s.strip(); }

    private static URI uri(String s) {
        try { return new URI(s); }
        catch (URISyntaxException e) { throw new IllegalArgumentException(SERVER_NOT_A_URL); }
    }

    /** The server as the studio shows it, and as a request says it ran there: its scheme, host, port and path. */
    static String shown(URI u) {
        try {
            String path = u.getPath() == null ? "" : u.getPath().replaceAll("/+$", "");
            return new URI(u.getScheme().toLowerCase(Locale.ROOT), null, u.getHost(), u.getPort(), path, null, null).toString();
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException(SERVER_NOT_A_URL);
        }
    }

    /** The server's URL as shown, or null when every model runs here or the server set can't be shown. */
    String server() { return link.shown(); }

    /** Whether the app that started the backend chose where models run, so that Studio's settings don't. */
    boolean provided() { return provided; }

    /** Whether the server runs in this backend ({@link #hosted}). */
    boolean inProcess() { return inProcess; }

    /** Whether the server is the one this user's apps share ({@link #shared}). */
    boolean shared() { return shared != null; }

    /**
     * Why the shared server couldn't be joined the last time it was tried, while it isn't joined, in SharedServer's
     * words (never the token); null once it is, or for any other placement.
     */
    String notJoined() { return shared == null || link.fornax() != null ? null : shared.notJoined; }

    /** Whether the server can be used: false for one set in Settings that can't be ({@link #problem()}). */
    boolean valid() { return problem == null; }

    /** Why the server set in Settings can't be used, in fixed words, or null when it can. */
    String problem() { return problem; }

    /**
     * What {@code GET /api/placement} answers: {@code placement} ({@code local} or {@code server}), {@code server} (its
     * URL without user info, query or fragment, or null), {@code provided} (set by the app that started the backend,
     * so not Studio's to change), {@code valid} and {@code problem} (false, and why in fixed words, for a server set in
     * Settings that can't be used), {@code local} ({@code on} or {@code off}) and {@code features} (where each feature
     * runs, {@link Features#of}); and with a server whose health says its idle timeout, {@code idleMinutes}: how long an
     * unpinned model stays loaded unused there, or null when it never unloads one for being idle ({@link Idle}). Absent
     * where that isn't known. {@code devices}: what models run on there, as its health says ({@link #devices}), empty
     * where it doesn't. {@code inProcess}: true for a server running in this backend ({@link #hosted}), which is
     * {@code placement} {@code server} too; absent otherwise. {@code portTaken}: for that server, the port it wanted,
     * which another program holds, so it listens on the one in {@code server} instead; absent otherwise.
     * {@code shared}: true for the server this user's apps share ({@link #shared}), {@code placement} {@code server}
     * and {@code provided} too, as the backend chose it, not Settings' server field; absent otherwise. With it,
     * {@code notJoined}: why it couldn't be joined last time it was tried, until it is (its {@code server} null till
     * then); and {@code olderInstall}: the installed launcher passed over for Studio's own, {@code {launcher, version,
     * reason}} ({@link SharedServer.OlderInstall}), once one was, for the app to offer to update it; and
     * {@code stopped}: true while Studio stopped it and holds off it ({@link #holdOff}), absent otherwise. Never the key.
     * The server's health is asked once for all of it.
     */
    Map<String, Object> status() {
        Health health = onServer() ? health() : Health.UNKNOWN;
        Map<String, Object> out = Json.obj("placement", onServer() ? "server" : "local", "server", link.shown(),
                "provided", provided, "valid", problem == null, "problem", problem, "local", local ? "on" : "off",
                "features", Features.of(this, health), "devices", health.devices());
        if (inProcess) out.put("inProcess", true);
        if (portTaken != null) out.put("portTaken", portTaken);
        if (shared != null) {
            out.put("shared", true);
            if (notJoined() != null) out.put("notJoined", notJoined());
            if (stopped()) out.put("stopped", true);
            SharedServer.OlderInstall older = shared.olderInstall;
            if (older != null)
                out.put("olderInstall", Json.obj("launcher", older.launcher().toString(), "version", older.version(),
                        "reason", older.reason()));
        }
        if (health.idle().said()) out.put("idleMinutes", health.idle().minutes());
        return out;
    }

    /**
     * Whether a server is the placement: provided, or set in Settings even where it can't be used, as what it would
     * serve still mustn't run here instead.
     */
    boolean onServer() { return link.server() != null || problem != null || shared != null; }

    /** Where one request's model runs: the server, under its name there, or here with no server ({@link #HERE}). */
    record Where(String serverName, String ranOn) {
        boolean remote() { return serverName != null; }
    }

    /**
     * Where {@code m} runs for a request that needs {@code needs}: with a server, there, when it serves the model with
     * those traits; with none, here. The server is asked each time, so a model it starts serving is used from the next
     * request.
     *
     * <p>With a server, nothing runs on this computer (fornax4j#417): a model the server doesn't serve is refused,
     * naming the server ({@link #MODEL_NOT_SERVED}), whatever {@code FORNAX_LOCAL} says; and with a server set in
     * Settings that can't be used, no model is placed at all ({@link #SERVER_UNUSABLE}). An explicit load doesn't come
     * here: with a server it goes to the server's model routes ({@link #manage}).
     *
     * @throws ServerFailure            when the server can't be reached, refuses the key, or fails: never run here instead
     * @throws InvalidServer            when the server set in Settings can't be used, or doesn't serve the model: never
     *                                  run here instead
     * @throws IllegalArgumentException with no server, when models here are off ({@code FORNAX_LOCAL=off})
     */
    Where place(Catalog.Model m, Set<Capability> needs) { return place(m, needs, served()); }

    /**
     * {@link #place}, by what the server serves as {@link #served} listed it once for the request, so that a request
     * placing more than one model asks the server once.
     */
    Where place(Catalog.Model m, Set<Capability> needs, List<ModelInfo> served) {
        if (served == null) {
            requireLocal(m);
            return HERE;
        }
        // one the server has ready, first: a failed or downloading copy is said only when there is no ready one
        String ready = serverName(m, served.stream().filter(Placement::ready).toList(), needs);
        String shown = link.shown();
        if (ready != null) return new Where(ready, shown);
        String name = serverName(m, served, needs);
        if (name == null)
            throw new InvalidServer(m.name() + " is not served by " + shown + NOTHING_RAN_HERE, MODEL_NOT_SERVED);
        ModelInfo info = served.stream().filter(s -> s.id().equals(name)).findFirst().orElseThrow();
        if (failed(info))
            throw new InvalidServer(m.name() + "'s download failed, " + attributed(info.downloadError().message())
                    + NOTHING_RAN_HERE, MODEL_NOT_SERVED);
        throw new InvalidServer(m.name() + " is still downloading on " + shown + NOTHING_RAN_HERE, MODEL_NOT_SERVED);
    }

    /** Whether the server has the model ready to run: not downloading, and its last download didn't fail. */
    static boolean ready(ModelInfo m) { return m.state() != ModelInfo.State.DOWNLOADING && !failed(m); }

    /** Whether the server says the model's last download failed: not loaded, with its {@code state.error} (#489). */
    static boolean failed(ModelInfo m) { return m.downloadError() != null && m.state() == ModelInfo.State.NOT_LOADED; }

    /**
     * What the server serves, asked once, for {@link #place} and {@link #firstServed}; null with no server.
     *
     * @throws ServerFailure  when the server can't be reached, refuses the key, fails, or doesn't list its models
     * @throws InvalidServer  when the server set in Settings can't be used ({@link #SERVER_UNUSABLE})
     */
    List<ModelInfo> served() { return served(askTimeout); }

    /** {@link #served}, waiting at most {@code wait} for the server: the Models window's list, polled, waits less. */
    List<ModelInfo> served(Duration wait) {
        if (problem != null)
            throw new InvalidServer(problem + NOTHING_RAN_HERE + " (change the server in Settings)", SERVER_UNUSABLE);
        if (joined().fornax() == null) return null;
        try { return asked(Fornax::models, wait); }
        catch (RuntimeException e) {
            // Nothing the request said is in a listing: whatever goes wrong with one is the server's (a 404 from a URL
            // that isn't a Fornax4j Server's, or a reply that isn't a list), not the request's 400 nor this one's 500.
            RuntimeException f = failure(e);
            if (f instanceof ServerFailure || f instanceof CancellationException) throw f;
            throw new ServerFailure("the server (" + link.shown() + ") didn't list its models" + NOTHING_RAN_HERE, e);
        }
    }

    /** A model a request runs, and where. */
    record Placed(Catalog.Model model, Where where) {}

    /**
     * The first of {@code candidates} the server serves with {@code needs}, as {@link #served} listed them, and where,
     * or null when it serves none of them ready to run: what the server can run, not what is downloaded here.
     */
    Placed firstServed(List<Catalog.Model> candidates, Set<Capability> needs, List<ModelInfo> served) {
        List<ModelInfo> readyOnes = served.stream().filter(Placement::ready).toList();
        for (Catalog.Model m : candidates) {
            String name = serverName(m, readyOnes, needs);
            if (name != null) return new Placed(m, new Where(name, link.shown()));
        }
        return null;
    }

    /**
     * Refuses a model that would run here where none may: with a server, always (fornax4j#417: their routes and
     * {@link #place} refuse first, so this is the last word, should any other path come here), and with none, while
     * models here are off. Every kind's, images and songs too.
     */
    void requireLocal(Catalog.Model m) {
        if (onServer())
            throw new InvalidServer(m.name() + " would run on this computer, and nothing does with a server"
                    + (problem == null ? " (" + link.shown() + ")" : "; " + problem), problem == null ? MODEL_NOT_SERVED : SERVER_UNUSABLE);
        if (local) return;
        throw new IllegalArgumentException(
                m.name() + " would run on this computer, and models here are off (FORNAX_LOCAL=off) with no server set");
    }

    /** The model on the server, as the studio's chat and vision engines, its load told to {@code onLoad}. */
    RemoteChat remote(Where where, Consumer<ChatDelta> onLoad) {
        if (!where.remote()) throw new IllegalArgumentException("the model runs here");
        try { return new RemoteChat(asked(f -> f.chat(where.serverName())), onLoad, this::failure); }
        catch (RuntimeException e) { throw failure(e); }
    }

    /**
     * The model on the server as fornax-api's handle for {@code api} ({@link ImageMaker}, {@link ImageEditor},
     * {@link SongMaker}, {@link Transcriber}): what the image, song and transcription routes call there, as
     * {@link #remote(Where, Consumer)} is what chat calls. Asked within {@link #askTimeout}; the call made on it then
     * waits as long as the work takes.
     *
     * @throws ServerFailure when the server can't be reached, refuses the key, or fails ({@link #failure})
     */
    <T> T remote(Where where, Class<T> api) {
        if (!where.remote()) throw new IllegalArgumentException("the model runs here");
        try { return asked(f -> f.open(where.serverName()).as(api)); }
        catch (RuntimeException e) { throw failure(e); }
    }

    /**
     * Downloads {@code name} to the server's disk (fornax-api's {@link Fornax#download}, {@code POST
     * /v1/models/{id}/download}), {@code progress} told how far it has got from another thread: a catalogue alias or a
     * Hugging Face reference ({@code org/name[@revision][:TAG]}), as {@code fornax pull} takes them. A download of the
     * model under way on the server, started by anyone, is joined. Nothing downloads to this computer.
     *
     * @throws InvalidServer   when the server set in Settings can't be used ({@link #SERVER_UNUSABLE})
     * @throws ServerFailure   when the server can't be reached, refuses the key, or fails ({@link #failure})
     * @throws RuntimeException fornax-api's refusals as they are, the server named in their words where it isn't:
     *                         {@link org.fornax4j.api.NoDiskSpaceException} (no room on its disk),
     *                         {@link org.fornax4j.api.HubAccessDeniedException} (a repo its Hugging Face
     *                         access can't read),
     *                         {@link org.fornax4j.api.UnknownModelException} (a name it, or the Hub,
     *                         hasn't), {@link org.fornax4j.api.ModelRefusedException} (one nothing there
     *                         runs) and {@link IllegalArgumentException} (a path or a URL)
     * @throws IllegalStateException with no server
     */
    Download download(String name, Consumer<DownloadProgress> progress) {
        if (problem != null)
            throw new InvalidServer(problem + "; nothing was downloaded (change the server in Settings)", SERVER_UNUSABLE);
        if (joined().fornax() == null) throw new IllegalStateException("no server to download to");
        try { return asked(f -> f.download(name, progress)); }
        catch (org.fornax4j.api.NoDiskSpaceException e) { throw e; }   // its words name the model and the room
        catch (org.fornax4j.api.HubAccessDeniedException e) { throw e; }   // the server's Hub access, not the server failing
        catch (RuntimeException e) { throw failure(e); }
    }

    /**
     * Whether the server downloads a model on request, as its {@code GET /health} says ({@code "downloads"}): false
     * where its host turned the route off ({@code --no-download-route}), or for a server older than the route, whose
     * health doesn't say; null with no usable server, or one that doesn't answer now, so that the download is tried
     * and its failure names the server.
     */
    Boolean downloads() { return health().downloads(); }

    /**
     * Whether the server loads, unloads and pins a model on request, as its {@code GET /health} says: it names how it
     * loads ({@code "load"}: {@code on-request} or {@code explicit}) from the release that added its model routes
     * ({@code POST /v1/models/{id}/load}, {@code /unload}, {@code /pin}), so a server whose health doesn't say is older
     * than them, and false; null with no usable server, or one that doesn't answer now, so that a load is tried and its
     * failure names the server. No server turns the routes off: with keys, every key may use them.
     */
    Boolean loads() { return health().loads(); }

    /**
     * What the server's health says of its routes: each null where it isn't known now ({@link #health}).
     *
     * @param contextSizes whether a load or pin takes a context size, and the estimate route answers
     *                     ({@code "context_sizes": true}): false for a server from before sizes, which drops one it is
     *                     sent, so that the context picker isn't offered against it
     * @param idle         the server's idle timeout, where its health says it ({@link Idle}), so that Load and Pin can
     *                     say when a model unloads there
     * @param devices      what models run on there, as its health says ({@link #devices}): empty where it doesn't
     * @param video        whether the server makes videos, as its health says ({@code "video"}, fornax4j#1206): false
     *                     where it has no ffmpeg to encode a clip with, so that Studio says video is off there and
     *                     sends it none; null where it doesn't say (a server from before the field), so that a clip is
     *                     tried and the server's own refusal names it
     */
    record Health(Boolean downloads, Boolean loads, Boolean contextSizes, Idle idle, List<Map<String, Object>> devices,
            Boolean video) {
        static final Health UNKNOWN = new Health(null, null, null);

        Health {
            devices = List.copyOf(devices);
        }

        /** What the server said, whether it makes videos not said. */
        Health(Boolean downloads, Boolean loads, Boolean contextSizes, Idle idle, List<Map<String, Object>> devices) {
            this(downloads, loads, contextSizes, idle, devices, null);
        }

        /** What the server said, its idle timeout and devices not said. */
        Health(Boolean downloads, Boolean loads, Boolean contextSizes) {
            this(downloads, loads, contextSizes, Idle.UNSAID);
        }

        /** What the server said, its devices not said. */
        Health(Boolean downloads, Boolean loads, Boolean contextSizes, Idle idle) {
            this(downloads, loads, contextSizes, idle, List.of());
        }
    }

    /** The most devices taken from a server's health, and the longest text of one: what About has room for. */
    static final int MOST_DEVICES = 16, LONGEST_TEXT = 200;

    /**
     * The devices a server's {@code /health} says models run on there ({@code "devices"}, fornax4j#622), as
     * {@code name}, {@code backend}, {@code type} and {@code label}: each a string, or null where it isn't one, and
     * no longer than {@link #LONGEST_TEXT}. A device without a label is left out; at most {@link #MOST_DEVICES}. Empty
     * for a server from before the list, or one that says something else. They are shown, as About's
     * "Models run on", so nothing but these strings is taken.
     */
    static List<Map<String, Object>> devices(Map<String, Object> health) {
        if (!(health.get("devices") instanceof List<?> listed)) return List.of();
        return listed.stream().filter(d -> d instanceof Map<?, ?> m && text(m.get("label")) != null).limit(MOST_DEVICES)
                .map(d -> (Map<?, ?>) d)
                .map(d -> Json.obj("name", text(d.get("name")), "backend", text(d.get("backend")),
                        "type", text(d.get("type")), "label", text(d.get("label"))))
                .toList();
    }

    /**
     * {@code v} where it is a string with something in it, cut to {@link #LONGEST_TEXT}; else null. A control character
     * in it is {@code ?}, so that what a server says stays one line in About.
     */
    private static String text(Object v) {
        if (!(v instanceof String s) || s.isBlank()) return null;
        String t = s.strip().replaceAll("\\p{Cc}", "?");
        return t.length() <= LONGEST_TEXT ? t : t.substring(0, LONGEST_TEXT - 1) + "…";
    }

    /**
     * The server's idle timeout, as {@code /health}'s {@code idle_minutes} says it (fornax4j#542): whether it said, and
     * then the minutes an unpinned model stays loaded unused, or null when the server never unloads one for being idle.
     * A server from before the field says nothing, so Studio says nothing of when a model unloads there.
     */
    record Idle(boolean said, Double minutes) {
        static final Idle UNSAID = new Idle(false, null);

        /** {@code idle_minutes} as the health gives it: a number of minutes, null (never), or absent or another type. */
        static Idle of(Map<String, Object> health) {
            if (!health.containsKey("idle_minutes")) return UNSAID;
            Object v = health.get("idle_minutes");
            if (v == null) return new Idle(true, null);
            return v instanceof Number n && n.doubleValue() > 0 && Double.isFinite(n.doubleValue())
                    ? new Idle(true, n.doubleValue()) : UNSAID;
        }
    }

    /**
     * The server's {@code GET /health}, as {@link #downloads}, {@link #loads} and {@link Features} read it. Asked
     * each time, for at most {@link #askTimeout}, with the server's key (its health needs one when the server has
     * keys), sent to that server alone, as no redirect is followed. Only the fields' types are read, and nothing the
     * server says is shown but its devices' names, backends, types and labels ({@link #devices}).
     */
    Health health() {
        Link l = link;   // not joined here: a status polled while the shared server is down mustn't start it
        if (l.fornax() == null || l.server() == null) return Health.UNKNOWN;
        var req = HttpRequest.newBuilder(URI.create(base(l.server()) + "/health")).timeout(askTimeout).GET();
        if (l.key() != null) req.header("Authorization", "Bearer " + l.key());
        try {
            HttpResponse<String> r = health.send(req.build(), HttpResponse.BodyHandlers.ofString());
            // a server without a health route has neither the download route nor the model routes
            if (r.statusCode() == 404) return new Health(false, false, false);
            if (r.statusCode() != 200) return Health.UNKNOWN;
            Map<String, Object> said = Json.object(r.body());
            return new Health(said.get("downloads") instanceof Boolean b ? b : Boolean.FALSE,
                    said.get("load") instanceof String, Boolean.TRUE.equals(said.get("context_sizes")), Idle.of(said),
                    devices(said), said.get("video") instanceof Boolean v ? v : null);
        } catch (IOException | IllegalArgumentException e) {   // can't be reached, or answered with something else
            return Health.UNKNOWN;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Health.UNKNOWN;
        }
    }

    /** What is asked of one of the server's models through its model routes ({@link #manage}). */
    enum Manage {
        /** {@code POST /v1/models/{id}/load}: making room as a request's load does; done at once when it is loaded. */
        LOAD,
        /** {@code POST /v1/models/{id}/unload}: once its requests are done; unpins it too. */
        UNLOAD,
        /** {@code POST /v1/models/{id}/pin}: loads it first as a load does, then keeps it loaded. */
        PIN,
        /** {@code DELETE /v1/models/{id}/pin}: it stays loaded, and may be unloaded as any other. */
        UNPIN
    }

    /**
     * How long a load, unload or pin waits, from when its server's models are asked for, before the route answers that
     * it is still under way: a large model takes minutes to load, an unload waits for the replies running on it, and the
     * studio's proxy gives up on a reply silent for five minutes. The route may first wait for the server's health and
     * its models ({@link #askTimeout} each, and a connect), so this leaves them room within the five. The server's work
     * goes on after: the listing, polled, shows how it ends. A test shortens it.
     */
    static volatile Duration manageTimeout = Duration.ofSeconds(210);

    /**
     * {@code action} on the server's model {@code name}, through fornax-api ({@link Fornax#load}, {@link Fornax#unload},
     * {@link Fornax#pin}, {@link Fornax#unpin}) with the server's key, started now on a virtual thread of its own, so
     * that more than one can be asked at once ({@link #answer}).
     */
    FutureTask<ModelInfo> manage(String name, Manage action) { return manage(name, action, 0); }

    /**
     * {@link #manage(String, Manage)}, a load or pin with a context of {@code contextLength} tokens
     * ({@link Fornax#load(String, int)}, {@link Fornax#pin(String, int)}); 0 for the server's default, or a pin's saved
     * size. An unload or unpin takes none.
     */
    FutureTask<ModelInfo> manage(String name, Manage action, int contextLength) {
        if (problem != null)
            throw new InvalidServer(problem + "; nothing was asked of a model (change the server in Settings)", SERVER_UNUSABLE);
        Fornax fornax = joined().fornax();
        if (fornax == null) throw new IllegalStateException("no server to ask");
        var task = new FutureTask<>(() -> switch (action) {
            case LOAD -> contextLength > 0 ? fornax.load(name, contextLength) : fornax.load(name);
            case UNLOAD -> fornax.unload(name);
            case PIN -> contextLength > 0 ? fornax.pin(name, contextLength) : fornax.pin(name);
            case UNPIN -> fornax.unpin(name);
        });
        Thread.ofVirtual().name("fornax-studio-manage").start(task);
        return task;
    }

    /**
     * What a load of the server's model {@code name} with each of {@code contextLengths} would take, and whether it would
     * fit there now, in the order asked ({@link Fornax#estimate}), within {@link #askTimeout}.
     *
     * @throws ServerRefusal   the server refused it ({@link #refusal})
     * @throws ServerFailure   the server can't be reached, refused the key, or failed ({@link #failure})
     */
    List<ContextEstimate> estimate(String name, int... contextLengths) {
        if (problem != null)
            throw new InvalidServer(problem + "; nothing was asked of a model (change the server in Settings)", SERVER_UNUSABLE);
        if (joined().fornax() == null) throw new IllegalStateException("no server to ask");
        try {
            return asked(f -> f.estimate(name, contextLengths));
        } catch (ServerFailure | CancellationException | InvalidServer e) {
            throw e;
        } catch (RuntimeException e) {
            throw refusal(e);
        }
    }

    /**
     * The model as the server's answer to {@link #manage} gives it, waiting until {@code deadline} (a
     * {@link System#nanoTime}); null when it hasn't answered by then, its work still under way there (not hung up on:
     * a load stopped half-way would only be asked again).
     *
     * @throws ServerRefusal   the server refused it, in its words under its name ({@link #refusal})
     * @throws ServerFailure   the server can't be reached, refused the key, or failed ({@link #failure})
     */
    ModelInfo answer(FutureTask<ModelInfo> task, long deadline) {
        try {
            return task.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new CancellationException("interrupted while asking " + link.shown());
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException re) throw refusal(re);
            if (e.getCause() instanceof Error err) throw err;
            throw new IllegalStateException(e.getCause());
        }
    }

    /**
     * A model route's failure as the request reports it. By fornax-api's type, never by its words: the server's 409
     * {@code insufficient_memory} ({@link NoRoomException}), its 404 {@code model_not_found}
     * ({@link UnknownModelException}), a model nothing there runs ({@link ModelRefusedException}) and its other 400s
     * and 404s ({@link IllegalArgumentException}) are its refusals, a {@link ServerRefusal} with a code for each, whose
     * words are the server's and so said under its name ({@link #attributed}), however they read; a size not sent to a
     * server too old for it ({@link UnsupportedByServerException}) is refused in fornax-api's words
     * ({@link #apiSaid}). A model that failed to load there ({@link ModelFailedException}, its 503
     * {@code model_failed}) is the server's failure, in its words under its name too, which {@link #failure} leaves as
     * it is for a chat's stream; anything else is {@link #failure}'s.
     */
    RuntimeException refusal(RuntimeException e) {
        String said = e.getMessage() == null ? String.valueOf(e) : e.getMessage();
        if (e instanceof ModelFailedException) return new ServerFailure(attributed(said), e);
        // a size refused: its figures go with it, for the page to offer one that will do
        switch (e) {
            case ContextLengthException x -> {
                return x.reason() == ContextLengthException.Reason.CONTEXT_TOO_LARGE
                        ? new ServerRefusal(attributed(said), REFUSED_CONTEXT_TOO_LARGE, 400,
                                x.maxContextLength() > 0 ? Json.obj("maxContextLength", x.maxContextLength()) : Map.of(), e)
                        : new ServerRefusal(attributed(said), REFUSED_CONTEXT_UNSUPPORTED, 400, Map.of(), e);
            }
            // a server older than context sizes: nothing was sent, and the size is one it doesn't take
            case UnsupportedByServerException x -> {
                return new ServerRefusal(apiSaid(said), REFUSED_CONTEXT_UNSUPPORTED, 400, Map.of(), e);
            }
            case ContextMismatchException x -> {
                return new ServerRefusal(attributed(said), REFUSED_CONTEXT_MISMATCH, 409,
                        x.contextLength() > 0 ? Json.obj("contextLength", x.contextLength()) : Map.of(), e);
            }
            case NoRoomException x -> {
                var figures = Json.obj("neededBytes", x.needed());
                // what is free, where the server said it: one may leave it out (a caller its policy doesn't let
                // observe it), and that isn't 0 free
                if (x.available() >= 0) figures.put("availableBytes", x.available());
                if (x.budgetBytes() > 0) figures.put("budgetBytes", x.budgetBytes());
                // what refused it, budget or pin cap, told by limit, as the cap may be left out with the totals;
                // a pin refused for the server's pin cap says the cap where it is known
                figures.put("limit", x.limit());
                if (NoRoomException.PIN_CAP.equals(x.limit()) && x.pinCapBytes() >= 0)
                    figures.put("pinCapBytes", x.pinCapBytes());
                if (x.maxContextLength() > 0) figures.put("maxContextLength", x.maxContextLength());
                return new ServerRefusal(attributed(said), REFUSED_NO_ROOM, 409, figures, e);
            }
            default -> { }
        }
        String code = switch (e) {
            case UnknownModelException x -> REFUSED_NOT_FOUND;
            case ModelRefusedException x -> REFUSED_MODEL;
            case IllegalArgumentException x -> REFUSED_REQUEST;
            default -> null;
        };
        return code == null ? failure(e) : new ServerRefusal(attributed(said), code, e);
    }

    /** A refusal's code: the server hasn't the memory for it now, the pins with it would be over its cap included. */
    static final String REFUSED_NO_ROOM = "insufficient_memory";

    /** A refusal's code, a 400: a context past the window the model was trained for ({@code maxContextLength} with it). */
    static final String REFUSED_CONTEXT_TOO_LARGE = "context_too_large";

    /** A refusal's code, a 400: a context size for a model that takes none (an embedding model, a reranker). */
    static final String REFUSED_CONTEXT_UNSUPPORTED = "context_length_unsupported";

    /** A refusal's code: the model is loaded, or loading, with another context ({@code contextLength} with it). */
    static final String REFUSED_CONTEXT_MISMATCH = "context_mismatch";

    /** A refusal's code: the server has no model by that name, or not on its disk. */
    static final String REFUSED_NOT_FOUND = "model_not_found";

    /** A refusal's code: nothing on the server runs that model. */
    static final String REFUSED_MODEL = "model_refused";

    /** A refusal's code: the server refused the request otherwise (its other 400s and 404s). */
    static final String REFUSED_REQUEST = "server_refused";

    /**
     * The server refused what was asked of a model ({@link #refusal}): a 409, with its {@link #code}, as the request
     * conflicts with the server's state, or a 400 for a context size the model can't take; its message is the server's
     * words under its name, and its {@link #details} the figures the server gave, for the page to offer what will do.
     */
    static final class ServerRefusal extends RuntimeException {
        private static final long serialVersionUID = 1L;

        /**
         * {@link #REFUSED_NO_ROOM}, {@link #REFUSED_NOT_FOUND}, {@link #REFUSED_MODEL}, {@link #REFUSED_REQUEST},
         * {@link #REFUSED_CONTEXT_TOO_LARGE}, {@link #REFUSED_CONTEXT_UNSUPPORTED} or {@link #REFUSED_CONTEXT_MISMATCH}.
         */
        final String code;
        /** The route's status: 409, or 400 for a context size the model can't take. */
        final int status;
        /** What the refusal carries besides its words: a context's sizes, or the memory's figures. */
        final transient Map<String, Object> details;

        ServerRefusal(String message, String code, Throwable cause) { this(message, code, 409, Map.of(), cause); }

        ServerRefusal(String message, String code, int status, Map<String, Object> details, Throwable cause) {
            super(message, cause);
            this.code = code;
            this.status = status;
            this.details = Map.copyOf(details);
        }
    }

    /**
     * How long the server has to answer what {@link #place} and {@link #remote} ask it (its models, and one model's
     * traits) before the request is its error. Not fornax-api's own wait, which is an hour, made for a generation: a
     * server that has hung would hold every request that long before its stream even began, saying nothing, while the
     * studio's proxy gives up on a reply silent for five minutes. A test shortens it.
     */
    static volatile Duration askTimeout = Duration.ofSeconds(30);

    /** What a refusal of a request with a server ends with: nothing ran here instead. A listing ends without it. */
    static final String NOTHING_RAN_HERE = "; nothing ran on this computer instead";

    /**
     * {@code ask} of the server's client, for at most {@link #askTimeout}: then it is interrupted, which hangs up its
     * request, and the server's {@link ServerFailure}. Its own exception is thrown as it is.
     */
    private <T> T asked(Function<Fornax, T> ask) { return asked(ask, askTimeout); }

    /**
     * {@link #asked(Function)}, for at most {@code wait}, of the client of the connection now (the shared server joined
     * first, should it not be yet: {@link #joined}). It is sent once here: on the shared server, fornax-api's client
     * sends it again, once, only as {@link #shared} says. On the shared server the wait is longer by the start's own
     * ({@link SharedServer.Options#timeout}, {@link #waitFor}), as a request that finds the server stopped joins it
     * again inside the call, which may start it, and a start mustn't fail the request it serves.
     */
    private <T> T asked(Function<Fornax, T> ask, Duration asked) {
        Fornax fornax = joined().fornax();
        Duration wait = waitFor(asked);
        var task = new FutureTask<>(() -> ask.apply(fornax));
        Thread.ofVirtual().name("fornax-studio-ask").start(task);
        try {
            return task.get(wait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            task.cancel(true);
            throw new ServerFailure("the server (" + link.shown() + ") didn't answer in " + wait.toSeconds() + " seconds" + NOTHING_RAN_HERE, e);
        } catch (InterruptedException e) {
            task.cancel(true);
            Thread.currentThread().interrupt();
            throw new CancellationException("interrupted while asking " + link.shown());
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException re) throw re;
            if (e.getCause() instanceof Error err) throw err;
            throw new IllegalStateException(e.getCause());
        }
    }

    /**
     * A failure of the server as the request reports it, a {@link ServerFailure} naming it, by fornax-api's type: one
     * that can't be reached or is lost ({@link ServerUnreachableException}, or any other {@link UncheckedIOException}),
     * or that refuses the key ({@link ServerRefusedException}: not tried again, as the same key would be refused again),
     * in fixed words; one that fails otherwise ({@link ServerFailedException}) in its own words, under its name
     * ({@link #said}); and one that answers with something that isn't what was asked for
     * ({@link UnexpectedReplyException}), or too old for what was asked ({@link UnsupportedByServerException}), in
     * fornax-api's, under fornax-api's naming it ({@link #apiSaid}), as they aren't the server's. Everything that comes
     * here came from the server, whatever fornax-api's type for it: a 409 such as {@code insufficient_memory} or
     * {@code model_not_loaded} is the server's failure, a 502 like any other,
     * never this computer's 409; and any other {@link RuntimeException} is said as it is, under its name. Not the
     * request's fault (a 400 from the server, as from a model here), nor the model's ({@code ModelFailedException}),
     * nor a page that left, which stay as they are. On the shared server, a request fornax-api's client would have
     * sent again but couldn't join a server for ({@link #rejoinFailure}) says that, in SharedServer's words
     * ({@link #NOT_JOINED}), and is logged.
     */
    RuntimeException failure(RuntimeException e) {
        if (e instanceof ServerFailure) return e;
        String notJoined = rejoinFailure(e);
        if (notJoined != null) {
            shared.log.accept(NOT_JOINED + " again: " + notJoined);
            return new ServerFailure(NOT_JOINED + ": " + notJoined + NOTHING_RAN_HERE, e);
        }
        if (e instanceof UncheckedIOException)
            return new ServerFailure("can't reach the server (" + link.shown() + ")" + NOTHING_RAN_HERE, e);
        if (e instanceof IllegalArgumentException || e instanceof ModelFailedException || e instanceof CancellationException)
            return e;
        if (e instanceof ServerRefusedException)
            return new ServerFailure("the server refused the key (" + link.shown() + ")", e);
        return new ServerFailure(apisOwn(e) ? apiSaid(said(e)) : attributed(said(e)), e);
    }

    /**
     * What a failure from the server says, by fornax-api's type, never read from its words: a
     * {@link ServerFailedException}'s are the server's own ({@link ServerFailedException#serverMessage}), or its status
     * where it gave none; an {@link UnexpectedReplyException}'s are fornax-api's, naming the API base, as they are;
     * anything else's, its message (or itself, with none). A {@link HubAccessDeniedException} from the server's 502 is
     * the one whose message still starts with fornax-api's naming of the server ({@code "<server>/v1: ..."}), as it
     * carries no server apart: that is left off, so that the server is named once.
     */
    String said(Throwable e) {
        if (e instanceof ServerFailedException f)
            return f.serverMessage() != null ? f.serverMessage()
                    : f.status() == ServerFailedException.IN_STREAM ? "an error mid-stream" : "HTTP " + f.status();
        String said = e.getMessage() != null ? e.getMessage() : e.toString();
        String shown = link.shown();
        if (e instanceof HubAccessDeniedException && shown != null)
            said = said.replaceFirst("^" + Pattern.quote(shown) + "(/[^\\s:]*)?: ", "");
        return said;
    }

    /**
     * The server's words always under its name, as they are: never by whether they mention it, which words the server
     * writes could do to pass for Studio's. The type says whose they are ({@link #said}, {@link #apisOwn}), never they.
     */
    String attributed(String said) { return "the server (" + link.shown() + "): " + said; }

    /**
     * fornax-api's own words about the server, by their type: a reply it couldn't read ({@link UnexpectedReplyException})
     * or a request it didn't send, the server being too old for it ({@link UnsupportedByServerException}). Said as
     * fornax-api's, naming the server, rather than as the server's, which they aren't.
     */
    String apiSaid(String said) { return "fornax-api, with the server (" + link.shown() + "): " + said; }

    /** Whether {@code e}'s words are fornax-api's own about the server, not the server's ({@link #apiSaid}). */
    static boolean apisOwn(Throwable e) { return e instanceof UnexpectedReplyException || e instanceof UnsupportedByServerException; }

    /** The server failed the request: a 502, or the stream's error, with a message that names the server. */
    static final class ServerFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;

        ServerFailure(String message, Throwable cause) { super(message, cause); }
    }

    /** The code of a 409 for a server set in Settings that can't be used ({@link #problem()}). */
    static final String SERVER_UNUSABLE = "server_unusable";

    /** The code of a 409 for a model the server doesn't serve, which with a server doesn't run here either. */
    static final String MODEL_NOT_SERVED = "model_not_served";

    /** The code of a 409 for what only a server chosen in Settings allows ({@link #CHECK_PROVIDED}). */
    static final String SERVER_PROVIDED = "server_provided";

    /**
     * The server set in Settings can't be used ({@link #problem()}), the server doesn't serve the model, or the request
     * is one only a server chosen in Settings can make ({@link #CHECK_PROVIDED}): a 409 with its {@link #code}, as the
     * request conflicts with how the backend was started, not a fault of the request; and nothing ran here instead.
     */
    static final class InvalidServer extends RuntimeException {
        private static final long serialVersionUID = 1L;

        /** {@link #SERVER_UNUSABLE}, {@link #MODEL_NOT_SERVED} or {@link #SERVER_PROVIDED}: which, for the page. */
        final String code;

        InvalidServer(String message, String code) {
            super(message);
            this.code = code;
        }
    }

    // ---- the studio's models by the server's names ----

    /**
     * The server's name for {@code m}, among those it serves with every trait in {@code needs}, or null when it serves
     * none of them. In order: the server's own name, as {@link ServerModels} lists it after the kind ({@code chat:},
     * {@code vision:}, {@code image:} and the rest); one of {@link #names}, the catalogue's (case aside, as the server takes them); then a
     * Hugging Face reference the server was started with ({@code owner/repo[:tag]}) for the repo of {@code m}'s GGUF,
     * whose tag picks its file as the server's own lookup does: no tag (the repo's only GGUF), the file's name or path,
     * or a part of its path (a quant such as {@code Q4_K_M}, which may be a folder's name).
     */
    static String serverName(Catalog.Model m, List<ModelInfo> served, Set<Capability> needs) {
        List<ModelInfo> usable = served.stream().filter(s -> s.capabilities().containsAll(needs)).toList();
        // the server's own name, as its listing gave it (ServerModels: chat:, image: and so on, then <name>), case aside
        String own = m.id().substring(m.id().indexOf(':') + 1);
        for (ModelInfo s : usable) if (s.id().equalsIgnoreCase(own)) return s.id();
        for (String name : names(m))
            for (ModelInfo s : usable) if (s.id().equalsIgnoreCase(name)) return s.id();
        Catalog.Part gguf = m.parts().stream().filter(p -> p.role().equals("gguf")).findFirst().orElse(null);
        if (gguf == null) return null;
        for (ModelInfo s : usable) {
            var ref = ModelRef.tryParse(s.id()).orElse(null);
            if (ref != null && ref.repo().equalsIgnoreCase(gguf.repo()) && picks(ref.tag(), gguf.file())) return s.id();
        }
        return null;
    }

    /**
     * The catalogue's names for {@code m}: its set's ({@link Catalog#set}), by its id, then its aliases.
     */
    static List<String> names(Catalog.Model m) {
        List<String> out = new ArrayList<>();
        ModelSet set = Catalog.set(m);
        if (set != null) {
            out.add(set.id());
            out.addAll(set.aliases());
        }
        return out;
    }

    /** Whether the reference's tag picks {@code file}: the server's own match ({@link GgufFiles#match}), or no tag. */
    private static boolean picks(String tag, String file) {
        return tag == null || !GgufFiles.match(Map.of(file, List.of(file)), tag).isEmpty();
    }

    // ---- checking a server before it is used ----

    /** The most of {@code /v1/models}' reply read: a long list is a few hundred kilobytes. */
    static final int MAX_CHECK_BYTES = 4 << 20;

    /**
     * How long the check waits for the server's answer to begin, connecting included: a server that is there answers
     * {@code /v1/models} at once, and Settings waits on the check. Reading the answer gets as long again. A test
     * shortens it.
     */
    static volatile Duration checkTimeout = Duration.ofSeconds(5);

    /**
     * Why the check is refused with a provided server: the app that started the backend chose it, so Settings can't
     * change it, and there is no server being saved to check.
     */
    static final String CHECK_PROVIDED =
            "the server is provided by the app that started Studio, so Settings has no server to check";

    /** Why a server's URL with user info, a query or a fragment is refused ({@link #hasUrlParts}), by the check too. */
    static final String CHECK_URL_PARTS = "the server's URL can't have a user, a query or a fragment";

    /**
     * What {@code POST /api/placement/check} answers for a server and a key, for Studio's settings to show before the
     * backend is restarted with them; the route refuses it outright when the server is {@linkplain #provided()
     * provided}. It is one request, {@code GET <url>/v1/models}, and nothing else: the URL is taken as a server being
     * saved in Settings is ({@link #httpUrl}, {@link #hasUrlParts}, {@link #inClear}), less a trailing slash or
     * {@code /v1}, as fornax-api's client takes it, so that the URL asked is the one the backend will use. A redirect
     * isn't followed (the caller's client doesn't, and its 3xx is a failure here), so the key, sent only in that
     * request's {@code Authorization} header, reaches that server alone. The answer must begin within
     * {@link #checkTimeout} of the request, connecting included, and the whole check end within twice that.
     *
     * <p>{@code status} is {@code ok} (with {@code models}, how many it serves), {@code unreachable},
     * {@code key-refused} (a 401 or 403), {@code failed} (another answer), or {@code insecure} (a key, not sent, for
     * plain http to another computer, which fornax-api would refuse); {@code reachable} and {@code ok} say it too.
     * {@code warning} is set for plain http to another computer, whose traffic anyone on the network can read. The
     * messages are fixed: never the key, nor anything the server said, which a page would otherwise show as the
     * studio's own words; of the server's answer only its status code and the length of its model list are used.
     *
     * @param http a client that doesn't follow redirects, and asks a server on this machine directly
     *             ({@link DirectHere})
     * @throws IllegalArgumentException for a URL that isn't http(s), or has user info, a query or a fragment, or a key
     *                                  that isn't one, in fixed words
     */
    static Map<String, Object> check(HttpClient http, String url, String key) {
        URI u = httpUrl(url);
        if (u == null) throw new IllegalArgumentException("the server must be an http(s) URL");
        if (hasUrlParts(u)) throw new IllegalArgumentException(CHECK_URL_PARTS);
        if (key != null && !key.matches("[\\x21-\\x7e]{1,512}")) throw new IllegalArgumentException("the key isn't a key");
        String warning = inClear(u)
                ? "plain http to another computer: anyone on the network can read the prompts and replies; use https" : null;
        if (key != null && warning != null)
            return result("insecure", false, null, "a key isn't sent over plain http to another computer: use https", warning);
        Duration timeout = checkTimeout;
        var req = HttpRequest.newBuilder(URI.create(base(u) + "/v1/models")).timeout(timeout).GET();
        if (key != null) req.header("Authorization", "Bearer " + key);
        var exchange = new FutureTask<>(() -> {
            HttpResponse<InputStream> res = http.send(req.build(), HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = res.body()) {   // only a list is read: any other answer's body is dropped unread
                return new Answer(res.statusCode(), res.statusCode() / 100 == 2 ? in.readNBytes(MAX_CHECK_BYTES) : null);
            }
        });
        Thread.ofVirtual().name("fornax-studio-check").start(exchange);
        Answer answer;
        try {
            answer = exchange.get(timeout.multipliedBy(2).toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {   // a server that answers too slowly: hung up on, as one that can't be reached
            exchange.cancel(true);
            return result("unreachable", false, null, "the server didn't answer in time", warning);
        } catch (InterruptedException e) {
            exchange.cancel(true);
            Thread.currentThread().interrupt();
            return result("unreachable", false, null, "the check was interrupted", warning);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException)
                return result("unreachable", false, null, "can't reach the server", warning);
            if (e.getCause() instanceof InterruptedException) {
                Thread.currentThread().interrupt();
                return result("unreachable", false, null, "the check was interrupted", warning);
            }
            if (e.getCause() instanceof RuntimeException re) throw re;
            if (e.getCause() instanceof Error err) throw err;
            throw new IllegalStateException(e.getCause());
        }
        int status = answer.status();
        if (status == 401 || status == 403)
            return result("key-refused", true, null, key == null ? "the server needs a key" : "the server refused the key", warning);
        if (status / 100 != 2) return result("failed", true, null, "the server answered with HTTP " + status, warning);
        Object models;
        try { models = Json.object(new String(answer.body(), StandardCharsets.UTF_8)).get("data"); }
        catch (IllegalArgumentException notJson) { models = null; }
        if (!(models instanceof List<?> list))
            return result("failed", true, null, "the server answered, but not with a list of models", warning);
        return result("ok", true, (long) list.size(), "the server answered", warning);
    }

    /**
     * The server's URL as written, less a trailing slash or {@code /v1}, as fornax-api's client takes it, for the routes
     * asked of it here: {@link #shown} decodes the path, so it can name another path.
     */
    private static String base(URI u) { return u.toString().replaceAll("/+$", "").replaceAll("/v1$", ""); }

    /** The check's answer: its status code, and its body for a 2xx (at most {@link #MAX_CHECK_BYTES}), else null. */
    private record Answer(int status, byte[] body) {}

    private static Map<String, Object> result(String status, boolean reachable, Long models, String message, String warning) {
        return Json.obj("status", status, "reachable", reachable, "ok", status.equals("ok"), "models", models,
                "message", message, "warning", warning);
    }

    /** localhost, a 127.x address or [::1]: plain http there doesn't cross the network. */
    static boolean loopback(String host) { return org.fornax4j.http.Loopback.name(host); }

    @Override public void close() {
        if (shared != null) shared.closed = true;   // a join under way closes what it joined, rather than keep it
        Fornax fornax = link.fornax();
        if (fornax != null) fornax.close();
        health.shutdownNow();   // a health check under way too
    }
}
