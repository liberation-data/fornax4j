package org.liberationdata.fornax.studio;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Where each of the studio's features runs in a placement (fornax4j#417), the one check both the backend's routes and
 * the page go by: a page shows a feature as not supported because this table says so, never by deciding it itself, and
 * a route refuses it for the same reason, so the two can't disagree.
 *
 * <p>In server placement (a server provided by the app, or set in Settings, usable or not), a feature with a remote
 * path ({@link Use#SERVER}: chat, tools, Inspect) goes to the server, and every other is {@link Use#UNSUPPORTED}: its
 * route answers {@link NotSupported} and it never runs on this computer instead. Each lifts its refusal here as its
 * remote path lands. With no server, every feature runs here ({@link Use#LOCAL}).
 */
final class Features {

    private Features() {}

    /** A feature, by the key the page and a refusal name it with. */
    enum Feature {
        CHAT("chat"), TOOLS("tools"), INSPECT("inspect"), IMAGE("image"), SONG("song"), VIDEO("video"),
        TRANSCRIPTION("transcription"),
        /** Loading, unloading and pinning models. */
        LOAD("load"),
        /** Downloading models: pulling one, cancelling a pull, and planning one. */
        PULL("pull"),
        /** Setting the Hugging Face token (reading whether one is set stays open). */
        HUB_TOKEN("hubToken");

        final String key;

        Feature(String key) { this.key = key; }
    }

    /** Where a feature runs. */
    enum Use {
        /**
         * Through the server: a model it serves runs there, and one it answered it doesn't serve runs here only while
         * models here are on ({@code FORNAX_LOCAL}; a hosted Studio has them off), never when it can't be asked.
         */
        SERVER("server"),
        LOCAL("local"),
        UNSUPPORTED("unsupported");

        final String key;

        Use(String key) { this.key = key; }
    }

    /** The words of every refusal, the page's as the backend's. */
    static final String NOT_SUPPORTED = "Not supported in server mode yet";

    /** The refusal's code. */
    static final String NOT_SUPPORTED_CODE = "not_supported_in_server_mode";

    /** Where {@code f} runs in {@code p}. */
    static Use use(Placement p, Feature f) {
        if (!p.onServer()) return Use.LOCAL;
        return switch (f) {
            case CHAT, TOOLS, INSPECT -> Use.SERVER;
            case IMAGE, SONG, VIDEO, TRANSCRIPTION, LOAD, PULL, HUB_TOKEN -> Use.UNSUPPORTED;
        };
    }

    /** The table as {@code /api/placement} gives it: each feature's key to its use's. */
    static Map<String, Object> of(Placement p) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (Feature f : Feature.values()) m.put(f.key, use(p, f).key);
        return m;
    }

    /** Refuses {@code f} where it isn't supported in {@code p}. */
    static void require(Placement p, Feature f) {
        if (use(p, f) == Use.UNSUPPORTED) throw new NotSupported(f);
    }

    /** A feature that isn't supported in this placement: a 409 naming it, as the request conflicts with how Studio runs. */
    static final class NotSupported extends RuntimeException {
        private static final long serialVersionUID = 1L;

        final transient Feature feature;

        NotSupported(Feature feature) {
            super(NOT_SUPPORTED);
            this.feature = feature;
        }
    }
}
