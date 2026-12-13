package org.fornax4j.api;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.List;
import java.util.Objects;

/**
 * A key, token or password that never prints its value: {@link #toString} shows at most a known prefix that says what
 * kind of secret it is, and a marker, such as {@code hf_…[hidden]} or {@code sk-…[hidden]}, so that a log line, an
 * exception's message or a record's {@code toString()} that includes one stays clean without anything having to look
 * for secrets afterwards. The value is read only through {@link #reveal()}, where it is actually used, such as to send
 * a request.
 *
 * <p>The prefix shown is the longest of {@code Bearer }, {@code sk-ant-}, {@code sk-}, {@code hf_} (a Hugging Face
 * token) and {@code fxk_} (a Fornax4j Server key) that the value starts with, and only when at least
 * {@value #MIN_REST} characters follow it; anything else, short values included, shows as {@code [hidden]} alone.
 *
 * <p>Two secrets are equal when their values are, compared in time that doesn't depend on where they differ, or on
 * their lengths: each holds a SHA-256 of its value, salted for this JVM, which {@link #equals} compares with
 * {@link MessageDigest#isEqual} and {@link #hashCode} is taken from, so neither says anything about the value outside
 * the process. Immutable and thread-safe. Not {@link java.io.Serializable}: a secret written to a stream would be a
 * secret on disk.
 */
public final class Secret {
    /** What {@link #toString} shows in place of the value. */
    public static final String HIDDEN = "[hidden]";

    /** How many characters must follow a known prefix for it to be shown: fewer, and it hides completely. */
    static final int MIN_REST = 8;

    /** The prefixes shown, longest first, so that {@code sk-ant-} wins over {@code sk-}. */
    private static final List<String> PREFIXES = List.of("Bearer ", "sk-ant-", "fxk_", "sk-", "hf_");

    /** Salts each digest, so that a hash code says nothing about a value outside this process. */
    private static final byte[] SALT = salt();

    private final String value;
    private final byte[] digest;

    private Secret(String value) {
        this.value = value;
        this.digest = digest(value);
    }

    /**
     * The secret {@code value}, as it is: nothing is trimmed, and an empty value is a secret too.
     *
     * @throws NullPointerException for null
     */
    public static Secret of(String value) {
        return new Secret(Objects.requireNonNull(value, "value"));
    }

    /** The value, for where it is used: call sites read as the deliberate act that this is. */
    public String reveal() { return value; }

    /** A known prefix and {@code …[hidden]}, or {@code [hidden]} alone; never the value. */
    @Override public String toString() {
        for (String p : PREFIXES)
            if (value.startsWith(p)) return value.length() - p.length() >= MIN_REST ? p + "…" + HIDDEN : HIDDEN;
        return HIDDEN;
    }

    @Override public boolean equals(Object o) {
        return o instanceof Secret s && MessageDigest.isEqual(digest, s.digest);
    }

    @Override public int hashCode() {
        return (digest[0] & 0xff) << 24 | (digest[1] & 0xff) << 16 | (digest[2] & 0xff) << 8 | digest[3] & 0xff;
    }

    private static byte[] salt() {
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        return salt;
    }

    private static byte[] digest(String value) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            sha.update(SALT);
            return sha.digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("every JDK has SHA-256", e);
        }
    }
}
