package org.fornax4j.studio;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Where each of the studio's features runs in a placement (fornax4j#417), the one check both the backend's routes and
 * the page go by: a page shows a feature as not supported because this table says so, never by deciding it itself, and
 * a route refuses it for the same reason, so the two can't disagree.
 *
 * <p>In server placement (a server provided by the app, or set in Settings, usable or not), a feature with a remote
 * path ({@link Use#SERVER}: chat, tools, Inspect, images, songs, transcription, stems, loading models and
 * downloading them)
 * goes to the server, and every other (video, which a server serves since fornax4j#554 but Studio doesn't make there
 * yet, and setting the hub token, which is {@link Use#LOCAL} for a server in this backend, whose hub reads the token
 * set here) is {@link Use#UNSUPPORTED}: its route answers {@link NotSupported} and it never
 * runs on this computer instead. Each lifts its refusal here as its remote path lands. Downloading is {@link Use#OFF} where the server says it doesn't
 * download a model on request ({@link Placement#downloads}: its host manages its models, or it is older than its
 * download route), and loading where the server is older than its model routes ({@link Placement#loads}), each refused
 * at its route as not supported is, in its own words. With no server, every feature runs here ({@link Use#LOCAL}), but
 * splitting a track into stems, which Studio's own pool has no engine for yet ({@link Use#NEEDS_SERVER}).
 *
 * <p>With the shared server ({@link Placement#shared}) the table is a server's, and a refusal says plainly what to do
 * instead: video needs Studio's own server ({@link #VIDEO_NEEDS_OWN_SERVER}), until a remote video path lands; and the
 * Hugging Face token isn't Studio's to set, as the shared server reads its model cache's token file ({@link #HUB_TOKEN_SHARED}).
 * Plugins, which aren't a feature here, are refused at the backend's start in the same words' spirit
 * ({@code StudioServer.sharedNotes}).
 */
final class Features {

    private Features() {}

    /** A feature, by the key the page and a refusal name it with. */
    enum Feature {
        CHAT("chat"), TOOLS("tools"), INSPECT("inspect"), IMAGE("image"), SONG("song"), VIDEO("video"),
        TRANSCRIPTION("transcription"),
        /**
         * Splitting a track into stems (fornax4j#1031): on a server only for now, through its {@code /v1/audio/stems}.
         * With no server, Studio's own pool has no stems engine yet, so it is {@link Use#NEEDS_SERVER}.
         */
        STEMS("stems"),
        /** Loading and unloading models, and with a server pinning them; on the server with one. */
        LOAD("load"),
        /** Downloading models: pulling one, cancelling a pull, and planning one; on the server's disk with a server. */
        PULL("pull"),
        /** Setting the Hugging Face token (reading whether one is set stays open). */
        HUB_TOKEN("hubToken");

        final String key;

        Feature(String key) { this.key = key; }
    }

    /** Where a feature runs. */
    enum Use {
        /** On the server: a model it doesn't serve is refused, never run here instead. */
        SERVER("server"),
        LOCAL("local"),
        UNSUPPORTED("unsupported"),
        /**
         * The server could, and says it doesn't: its host manages it (downloading models, {@link Placement#downloads}),
         * or it is older than the route (loading them, {@link Placement#loads}).
         */
        OFF("off"),
        /**
         * Runs on a server only, and there is none: one set in Settings, or the server Studio runs for other apps
         * (Settings → Other apps), runs it.
         */
        NEEDS_SERVER("needsServer");

        final String key;

        Use(String key) { this.key = key; }
    }

    /** The words of every refusal, the page's as the backend's. */
    static final String NOT_SUPPORTED = "Not supported in server mode yet";

    /** The refusal's code. */
    static final String NOT_SUPPORTED_CODE = "not_supported_in_server_mode";

    /** Video's refusal with the shared server: it needs Studio's own, so that the person knows what to choose. */
    static final String VIDEO_NEEDS_OWN_SERVER = "Video needs Studio's own server: the shared Fornax4j server doesn't "
            + "make Studio's videos yet. Choose Studio's own server in Settings, and start Studio again";

    /**
     * The words of setting the Hugging Face token with the shared server: Studio passes it none (fornax4j#1205), as the
     * server reads its model cache's token file alone (#1261).
     */
    static final String HUB_TOKEN_SHARED = "The shared Fornax4j server reads its Hugging Face token from its model "
            + "cache's token file alone, never HF_TOKEN, so Studio doesn't send it one: put it in that file (fornax info "
            + "names it; hf auth login with that HF_HOME writes it), then restart the server";

    /** The code of a feature that runs on a server only, with none ({@link Use#NEEDS_SERVER}). */
    static final String NEEDS_SERVER_CODE = "needs_server";

    /** The code of a feature the server turns off ({@link Use#OFF}). */
    static final String OFF_CODE = "off_on_server";

    /** Where {@code f} runs in {@code p}, the server's health asked if {@code f} needs it. */
    static Use use(Placement p, Feature f) {
        return use(p, f, p.onServer() && (f == Feature.PULL || f == Feature.LOAD) ? p.health() : Placement.Health.UNKNOWN);
    }

    /** Where {@code f} runs in {@code p}, by what the server's health said ({@code health}). */
    private static Use use(Placement p, Feature f, Placement.Health health) {
        if (!p.onServer()) return f == Feature.STEMS ? Use.NEEDS_SERVER : Use.LOCAL;
        return switch (f) {
            // images, songs and transcription through fornax-api's typed remote calls (fornax-studio#143)
            case CHAT, TOOLS, INSPECT, IMAGE, SONG, TRANSCRIPTION, STEMS -> Use.SERVER;
            // asked of the server each time: one that can't be asked is tried, and its failure names it
            case PULL -> health.downloads() == Boolean.FALSE ? Use.OFF : Use.SERVER;
            case LOAD -> health.loads() == Boolean.FALSE ? Use.OFF : Use.SERVER;
            case VIDEO -> Use.UNSUPPORTED;
            // a server in this backend reads the token Studio's app sets here, at each Hub request (fornax4j#797); a
            // server elsewhere has its own
            case HUB_TOKEN -> p.inProcess() ? Use.LOCAL : Use.UNSUPPORTED;
        };
    }

    /** The table as {@code /api/placement} gives it: each feature's key to its use's, by the server's {@code health}. */
    static Map<String, Object> of(Placement p, Placement.Health health) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (Feature f : Feature.values()) m.put(f.key, use(p, f, health).key);
        return m;
    }

    /** Refuses {@code f} where it isn't supported in {@code p}, the server turns it off, or it needs a server and there is none. */
    static void require(Placement p, Feature f) {
        Use use = use(p, f);
        if (use == Use.UNSUPPORTED) throw !p.shared() ? new NotSupported(f) : switch (f) {
            case VIDEO -> new NotSupported(f, VIDEO_NEEDS_OWN_SERVER, NOT_SUPPORTED_CODE);
            case HUB_TOKEN -> new NotSupported(f, HUB_TOKEN_SHARED, NOT_SUPPORTED_CODE);
            default -> new NotSupported(f);
        };
        if (use == Use.NEEDS_SERVER) throw new NotSupported(f, "Splitting a track into stems runs on a Fornax4j server:"
                + " turn on Settings → Other apps and start Studio again, or set a server in Settings", NEEDS_SERVER_CODE);
        if (use == Use.OFF) throw new NotSupported(f, p.server() + switch (f) {
            case LOAD -> " doesn't load models on request: it predates the model routes";
            default -> " doesn't download models on request (its host manages its models, or it predates the download route)";
        }, OFF_CODE);
    }

    /**
     * A feature that isn't supported in this placement, that the server turns off, or that needs a server and there is
     * none: a 409 naming it, as the request conflicts with how Studio runs.
     */
    static final class NotSupported extends RuntimeException {
        private static final long serialVersionUID = 1L;

        final transient Feature feature;
        /** {@link #NOT_SUPPORTED_CODE}, {@link #OFF_CODE} or {@link #NEEDS_SERVER_CODE}. */
        final String code;

        NotSupported(Feature feature) { this(feature, NOT_SUPPORTED, NOT_SUPPORTED_CODE); }

        NotSupported(Feature feature, String message, String code) {
            super(message);
            this.feature = feature;
            this.code = code;
        }
    }
}
