package org.liberationdata.fornax.studio;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Where each of the studio's features runs in a placement (fornax4j#417), the one check both the backend's routes and
 * the page go by: a page shows a feature as not supported because this table says so, never by deciding it itself, and
 * a route refuses it for the same reason, so the two can't disagree.
 *
 * <p>In server placement (a server provided by the app, or set in Settings, usable or not), a feature with a remote
 * path ({@link Use#SERVER}: chat, tools, Inspect, and downloading models) goes to the server, and every other is
 * {@link Use#UNSUPPORTED}: its route answers {@link NotSupported} and it never runs on this computer instead. Each lifts
 * its refusal here as its remote path lands. Downloading is {@link Use#OFF} where the server says it doesn't download a
 * model on request ({@link Placement#downloads}: its host manages its models, or it is older than its download route),
 * refused at its route as not supported is, in its own words. With no server, every feature runs here
 * ({@link Use#LOCAL}).
 */
final class Features {

    private Features() {}

    /** A feature, by the key the page and a refusal name it with. */
    enum Feature {
        CHAT("chat"), TOOLS("tools"), INSPECT("inspect"), IMAGE("image"), SONG("song"), VIDEO("video"),
        TRANSCRIPTION("transcription"),
        /** Loading, unloading and pinning models. */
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
        /** The server could, and says it doesn't: its host manages it (downloading models, {@link Placement#downloads}). */
        OFF("off");

        final String key;

        Use(String key) { this.key = key; }
    }

    /** The words of every refusal, the page's as the backend's. */
    static final String NOT_SUPPORTED = "Not supported in server mode yet";

    /** The refusal's code. */
    static final String NOT_SUPPORTED_CODE = "not_supported_in_server_mode";

    /** The code of a feature the server turns off ({@link Use#OFF}). */
    static final String OFF_CODE = "off_on_server";

    /** Where {@code f} runs in {@code p}. */
    static Use use(Placement p, Feature f) {
        if (!p.onServer()) return Use.LOCAL;
        return switch (f) {
            case CHAT, TOOLS, INSPECT -> Use.SERVER;
            // asked of the server each time: one that can't be asked is tried, and its failure names it
            case PULL -> p.downloads() == Boolean.FALSE ? Use.OFF : Use.SERVER;
            case IMAGE, SONG, VIDEO, TRANSCRIPTION, LOAD, HUB_TOKEN -> Use.UNSUPPORTED;
        };
    }

    /** The table as {@code /api/placement} gives it: each feature's key to its use's. */
    static Map<String, Object> of(Placement p) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (Feature f : Feature.values()) m.put(f.key, use(p, f).key);
        return m;
    }

    /** Refuses {@code f} where it isn't supported in {@code p}, or the server turns it off. */
    static void require(Placement p, Feature f) {
        Use use = use(p, f);
        if (use == Use.UNSUPPORTED) throw new NotSupported(f);
        if (use == Use.OFF) throw new NotSupported(f, p.server() + " doesn't download models on request (its host manages its "
                + "models, or it predates the download route)", OFF_CODE);
    }

    /**
     * A feature that isn't supported in this placement, or that the server turns off: a 409 naming it, as the request
     * conflicts with how Studio runs.
     */
    static final class NotSupported extends RuntimeException {
        private static final long serialVersionUID = 1L;

        final transient Feature feature;
        /** {@link #NOT_SUPPORTED_CODE} or {@link #OFF_CODE}. */
        final String code;

        NotSupported(Feature feature) { this(feature, NOT_SUPPORTED, NOT_SUPPORTED_CODE); }

        NotSupported(Feature feature, String message, String code) {
            super(message);
            this.feature = feature;
            this.code = code;
        }
    }
}
