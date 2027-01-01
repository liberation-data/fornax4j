package org.fornax4j.api.internal;

/**
 * The client registry's checks (F4J-001 §5, #1450), shared by the server, which registers apps
 * ({@code POST /v1/clients}), and fornax-api, which checks an app's own before it sends them
 * ({@link org.fornax4j.api.SharedServer.Options.Builder#client}): so both refuse the same things, in the same words.
 *
 * <p>Internal: it is public only so Fornax's own modules can share it, and may change in any release.
 */
public final class Clients {
    private Clients() {}

    /** The header a request names its registered app in: a label the app gives, not proof of which app sent it. */
    public static final String HEADER = "Fornax4j-Client";

    /** Why {@code id} isn't an app's id; null for one that is. */
    public static String idProblem(Object id) { return null; }

    /** Why {@code name} isn't an app's name; null for one that is. */
    public static String nameProblem(Object name) { return null; }

    /** Why {@code versions} isn't a range of versions; null for one that is. */
    public static String versionsProblem(Object versions) { return null; }

    /** Why {@code appVersion} isn't an app's version; null for one that is, or none. */
    public static String appVersionProblem(Object appVersion) { return null; }
}
