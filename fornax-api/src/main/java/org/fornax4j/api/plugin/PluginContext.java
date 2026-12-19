package org.fornax4j.api.plugin;

import org.fornax4j.api.Fornax;
import org.fornax4j.api.Priority;

import java.net.InetSocketAddress;
import java.util.Map;
import java.util.Optional;

/** What a {@link ServerPlugin} is given of the server that runs it, in {@link ServerPlugin#start}. */
public interface PluginContext {

    /**
     * The server's models, in-process: a {@link Fornax} over the server's own engines and model pool, the same
     * objects {@code Fornax.open()} gives ({@code transcriber(id)}, {@code speaker(id)}, {@code chat(id)},
     * {@code models()} and the rest), so a model the server has loaded is used as it is, and what a plugin's calls
     * load and hold counts against the server's one memory budget. The server owns it: {@code close()} does nothing,
     * and it is closed once the plugin has stopped.
     */
    Fornax fornax();

    /**
     * The plugin's own settings: the plugins file's {@code plugin.NAME.KEY} lines other than the ones the server reads
     * ({@code jar}, {@code sha256} and {@code listen}), by {@code KEY}, or for a plugin given to the server's builder,
     * the settings given with it. Read-only; empty for none.
     */
    Map<String, String> config();

    /**
     * A logger named for the plugin, whose lines at INFO and above go to the server's log, prefixed with its name, each
     * on one line: line breaks and other control characters in them are written escaped.
     */
    System.Logger log();

    /** The server's API keys, for a plugin that checks a credential of its own. */
    PluginAuth auth();

    /**
     * Where the plugin's own listener is to bind: the plugins file's {@code plugin.NAME.listen}, or the address given
     * with a plugin given to the server's builder, else {@code 127.0.0.1:0} (loopback, any free port). The server
     * refuses to start with a plugin set to an address other than loopback unless it has an API key
     * ({@code --api-key} or {@code --keys}), which {@link #guard} then requires.
     */
    InetSocketAddress listenAddress();

    /**
     * The server's own request checks, for the plugin's listener: its {@code Host} check (when
     * {@link #listenAddress} is loopback, with its port, or {@link ServerPlugin#url}'s when that is 0), its
     * {@code --cors} origins, and its keys, read as each request is checked. The same rules the server's own routes
     * are held to, never a copy.
     */
    PluginGuard guard();

    /**
     * The server's audio decoder, for a plugin that takes compressed audio (MP3, Ogg Opus and Vorbis, FLAC, WebM, WAV):
     * one confined worker, shared by every plugin of the server ({@link AudioDecoder}). Empty when this server can't
     * decode: FFmpeg's libraries for fornax-av aren't on its class path, or the OS can't confine the worker (decoding is
     * on Linux only, for now). Checked once, without starting the worker, which starts on the first decode.
     *
     * <p>Empty from a server older than this method, too, so a plugin calls it on any server.
     */
    default Optional<AudioDecoder> audioDecoder() { return Optional.empty(); }

    /**
     * Runs {@code op} on this thread with the calls it makes on the server's models ({@link #fornax}) made as
     * {@code caller}: the server's access rules ({@link AccessPolicy}) decide each call as that caller's, by this
     * plugin ({@link Action#via}), so that a rule changed while a long session runs applies from its next call; its
     * records ({@link UsageRecorder}) record one event for it, with every action decided in it; and its calls run at no
     * higher a class than the caller's own ({@link Caller#priority}). For the calls a plugin makes for a request on its
     * own listener, with the caller its guard gave ({@link PluginGuard#admit(RequestHead)}). Calls made outside it are
     * the plugin's own, each decided and recorded as {@code (plugin NAME)}'s.
     *
     * <p>A loaded plugin is trusted: the server takes any caller it is given here, as the plugin built it, and can't
     * tell whether the plugin identified it. What the rules can tell is that the call came through this plugin
     * ({@link Action#via}): a rule that mustn't be met through a plugin can refuse an action whose {@code via} isn't null.
     *
     * <p>On a server older than this method, {@code op} runs at the caller's class, and nothing else.
     */
    default <T, X extends Throwable> T onBehalfOf(Caller caller, Priority.Op<T, X> op) throws X {
        java.util.Objects.requireNonNull(caller, "caller");
        return caller.priority() == null ? op.call() : Priority.where(caller.priority(), op);
    }
}
