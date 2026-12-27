package org.fornax4j.api.internal;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Checks a <a href="https://jedisct1.github.io/minisign/">minisign</a> signature with the JDK's Ed25519 (#1378): the
 * check an installer makes on a release's {@code manifest.json} before it trusts the SHA-256 of each archive in it (the
 * sharing spec, "What the installer checks"). {@link #FORNAX4J} holds Fornax4j's release key, the one the release
 * workflow signs with; {@link #of} takes another, for tests.
 *
 * <p>Releases sign in minisign's legacy mode ({@code minisign -S -l}), so the signature is Ed25519 over the file
 * itself, which the JDK checks with nothing else. A prehashed signature (algorithm {@code ED}, Ed25519 over the file's
 * BLAKE2b-512, minisign's default) would need BLAKE2b, which the JDK hasn't got, so it is refused, saying so. A
 * {@code .minisig} is four lines:
 *
 * <pre>
 * untrusted comment: &lt;anything&gt;
 * base64("Ed" || key id (8 bytes) || Ed25519 signature of the file (64 bytes))
 * trusted comment: &lt;text&gt;
 * base64(Ed25519 signature of (the file's signature || the trusted comment's bytes), 64 bytes)
 * </pre>
 *
 * {@link #verify} checks, in order, that it parses, that the algorithm is {@code Ed}, that the key id is this key's,
 * the file's signature, and the trusted comment's, and returns the trusted comment; {@link #verifyManifest} also checks
 * that comment names the manifest and a release's version, and returns the version. Each failure is a
 * {@link Failure} naming the {@link Check} that failed. It reads the file whole, so it is for small files such as the
 * manifest; an archive is checked by the SHA-256 the checked manifest gives.
 *
 * <p>Internal: it is public only so Fornax's own modules can share it, and may change in any release.
 */
public final class Minisign {
    /**
     * Fornax4j's release key, as {@code minisign -G -E} wrote it in {@code fornax4j-release.pub} at the repository's
     * root (key id {@code B65C5F3976113F2A}). MinisignTest checks the two are the same.
     */
    public static final String FORNAX4J_KEY = "RWQqPxF2OV9ctlwlyfWy16Pjj6AVjtQtmNb9ywEJl9t8q0cN8GE4h1ZU";

    /**
     * The most of a {@code .minisig} read: a release's are some 300 bytes. minisign takes a trusted comment of up to
     * about 8 KiB, so a longer one, which no release writes, is refused here.
     */
    static final int MAX_SIGNATURE_FILE_BYTES = 4 << 10;

    /** The most of a file checked: a manifest is a few KB. */
    static final int MAX_FILE_BYTES = 1 << 20;

    private static final byte[] LEGACY = {'E', 'd'};
    private static final byte[] PREHASHED = {'E', 'D'};
    private static final String UNTRUSTED = "untrusted comment: ";
    private static final String TRUSTED = "trusted comment: ";
    /** X.509 SubjectPublicKeyInfo's DER for an Ed25519 key, up to the key's 32 bytes (RFC 8410). */
    private static final byte[] ED25519_SPKI = HexFormat.of().parseHex("302a300506032b6570032100");
    private static final String MANIFEST_COMMENT = "file:manifest.json version:";
    /**
     * A release's version as scripts/release-manifest.sh takes it: major.minor.patch, no leading zeros, an optional
     * -suffix; ASCII digits alone.
     */
    private static final Pattern RELEASE_VERSION =
            Pattern.compile("(?:0|[1-9][0-9]*)\\.(?:0|[1-9][0-9]*)\\.(?:0|[1-9][0-9]*)(?:-[0-9A-Za-z.-]+)?");

    /** A checker for signatures by Fornax4j's release key (after the constants {@link #of} reads). */
    public static final Minisign FORNAX4J = of(FORNAX4J_KEY);

    /** Which check failed. */
    public enum Check {
        /** The {@code .minisig} isn't four lines in minisign's form, or is too long, or the file is too long. */
        FORMAT,
        /** Its algorithm isn't legacy Ed25519 ({@code Ed}). */
        ALGORITHM,
        /** It is by another key. */
        KEY_ID,
        /** The file's signature doesn't match the file. */
        SIGNATURE,
        /**
         * The trusted comment's signature doesn't match it, or (in {@link #verifyManifest}) the comment isn't the one
         * expected.
         */
        TRUSTED_COMMENT
    }

    /** A signature that doesn't check out: {@link #check()} says which check failed, the message how. */
    public static final class Failure extends Exception {
        private static final long serialVersionUID = 1L;
        private final Check check;

        Failure(Check check, String message) {
            super(message);
            this.check = check;
        }

        /** The check that failed. */
        public Check check() {
            return check;
        }
    }

    private final byte[] keyId;
    private final PublicKey key;

    private Minisign(byte[] keyId, PublicKey key) {
        this.keyId = keyId;
        this.key = key;
    }

    /**
     * A checker for signatures by {@code publicKey}, the base64 line of a minisign public key file (the second line,
     * or the {@code -P} argument): "Ed", the 8-byte key id and the 32-byte Ed25519 key.
     *
     * @throws IllegalArgumentException when it isn't one
     */
    public static Minisign of(String publicKey) {
        Objects.requireNonNull(publicKey, "publicKey");
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(publicKey.strip());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("not a minisign public key: not base64", e);
        }
        if (raw.length != 42 || !Arrays.equals(raw, 0, 2, LEGACY, 0, 2))
            throw new IllegalArgumentException("not a minisign Ed25519 public key: " + raw.length + " bytes");
        byte[] spki = Arrays.copyOf(ED25519_SPKI, ED25519_SPKI.length + 32);
        System.arraycopy(raw, 10, spki, ED25519_SPKI.length, 32);
        try {
            return new Minisign(Arrays.copyOfRange(raw, 2, 10),
                    KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(spki)));
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("not a minisign Ed25519 public key: " + e.getMessage(), e);
        }
    }

    /** This key's id, as minisign shows it (16 upper-case hex digits). */
    public String keyId() {
        return hexId(keyId);
    }

    /**
     * Checks {@code signatureFile}, a {@code .minisig}'s bytes, as this key's signature of {@code file}, and returns
     * its trusted comment.
     *
     * @throws Failure naming the first check that failed
     */
    public String verify(byte[] file, byte[] signatureFile) throws Failure {
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(signatureFile, "signatureFile");
        if (file.length > MAX_FILE_BYTES)
            throw new Failure(Check.FORMAT, "the file is " + file.length + " bytes, more than the " + MAX_FILE_BYTES
                    + " a signed manifest may be");
        if (signatureFile.length > MAX_SIGNATURE_FILE_BYTES)
            throw new Failure(Check.FORMAT, "the signature file is " + signatureFile.length + " bytes, more than the "
                    + MAX_SIGNATURE_FILE_BYTES + " a minisign signature may be");
        List<byte[]> lines = lines(signatureFile);
        if (!startsWith(lines.get(0), UNTRUSTED))
            throw new Failure(Check.FORMAT, "the signature file doesn't start with \"" + UNTRUSTED.strip() + "\"");
        byte[] sig = base64(lines.get(1), 74, "signature");
        byte[] trustedLine = lines.get(2);
        if (!startsWith(trustedLine, TRUSTED))
            throw new Failure(Check.FORMAT, "the signature file's third line doesn't start with \"" + TRUSTED.strip() + "\"");
        byte[] trusted = Arrays.copyOfRange(trustedLine, TRUSTED.length(), trustedLine.length);
        String comment = utf8(trusted);
        byte[] global = base64(lines.get(3), 64, "trusted comment's signature");

        if (Arrays.equals(sig, 0, 2, PREHASHED, 0, 2))
            throw new Failure(Check.ALGORITHM, "the signature is prehashed (ED, minisign's default): Fornax4j's releases"
                    + " are signed in legacy mode (minisign -S -l), and only that is checked");
        if (!Arrays.equals(sig, 0, 2, LEGACY, 0, 2))
            throw new Failure(Check.ALGORITHM, "the signature's algorithm isn't Ed25519 (Ed)");
        byte[] id = Arrays.copyOfRange(sig, 2, 10);
        if (!Arrays.equals(id, keyId))
            throw new Failure(Check.KEY_ID, "the signature is by key " + hexId(id) + ", not " + keyId());
        byte[] fileSignature = Arrays.copyOfRange(sig, 10, 74);
        if (!ed25519(fileSignature, file))
            throw new Failure(Check.SIGNATURE, "the file's signature doesn't match the file");
        byte[] signed = ByteBuffer.allocate(64 + trusted.length).put(fileSignature).put(trusted).array();
        if (!ed25519(global, signed))
            throw new Failure(Check.TRUSTED_COMMENT, "the trusted comment's signature doesn't match it");
        return comment;
    }

    /**
     * Checks {@code signatureFile} as this key's signature of {@code manifest}, a release's {@code manifest.json}, as
     * {@link #verify} does, and that its trusted comment is the one the release workflow signs it with,
     * {@code file:manifest.json version:<version>}, {@code <version>} a release's version as
     * {@code scripts/release-manifest.sh} takes it ({@code major.minor.patch}, no leading zeros, an optional
     * {@code -suffix}); and returns that version. Another file a release signs is refused. So the caller learns which release
     * the manifest is without reading the still-unchecked JSON: for the latest manifest, it asked for no version.
     *
     * <p>The installer then checks the returned version equals the manifest's own {@code version} field, and, when it
     * asked for a version, that one (the sharing spec's Rule 3.7): so another release's manifest, signed as that
     * release's, is refused.
     *
     * @return the version the trusted comment names
     * @throws Failure naming the first check that failed; {@link Check#TRUSTED_COMMENT} when the trusted comment, whose
     *     signature matches, names another file or no well-formed version
     */
    public String verifyManifest(byte[] manifest, byte[] signatureFile) throws Failure {
        String comment = verify(manifest, signatureFile);
        if (!comment.startsWith(MANIFEST_COMMENT))
            throw new Failure(Check.TRUSTED_COMMENT, "the trusted comment is \"" + comment + "\", not \""
                    + MANIFEST_COMMENT + "<version>\"");
        String version = comment.substring(MANIFEST_COMMENT.length());
        if (!RELEASE_VERSION.matcher(version).matches())
            throw new Failure(Check.TRUSTED_COMMENT, "the trusted comment's version \"" + version
                    + "\" isn't a release's version");
        return version;
    }

    /** Its four lines, split at \n (a \r before it dropped); one empty line after them at most, from the last \n. */
    private static List<byte[]> lines(byte[] in) throws Failure {
        List<byte[]> lines = new ArrayList<>(5);
        int start = 0;
        for (int i = 0; i <= in.length && lines.size() <= 5; i++) {
            if (i < in.length && in[i] != '\n') continue;
            int end = i > start && in[i - 1] == '\r' ? i - 1 : i;
            lines.add(Arrays.copyOfRange(in, start, end));
            start = i + 1;
        }
        if (lines.size() == 5 && lines.get(4).length == 0) lines.remove(4);
        if (lines.size() != 4)
            throw new Failure(Check.FORMAT, "the signature file isn't minisign's four lines");
        return lines;
    }

    private static boolean startsWith(byte[] line, String prefix) {
        byte[] p = prefix.getBytes(StandardCharsets.US_ASCII);
        return line.length >= p.length && Arrays.equals(line, 0, p.length, p, 0, p.length);
    }

    private static byte[] base64(byte[] line, int length, String what) throws Failure {
        byte[] raw;
        try {
            raw = Base64.getDecoder().decode(line);
        } catch (IllegalArgumentException e) {
            throw new Failure(Check.FORMAT, "the " + what + " isn't base64");
        }
        if (raw.length != length)
            throw new Failure(Check.FORMAT, "the " + what + " is " + raw.length + " bytes, not " + length);
        return raw;
    }

    private static String utf8(byte[] bytes) throws Failure {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new Failure(Check.FORMAT, "the trusted comment isn't UTF-8");
        }
    }

    private boolean ed25519(byte[] signature, byte[] message) {
        try {
            Signature s = Signature.getInstance("Ed25519");
            s.initVerify(key);
            s.update(message);
            return s.verify(signature);
        } catch (GeneralSecurityException e) {
            return false;   // a signature the JDK can't read is no match
        }
    }

    /** minisign shows a key id as the hex of its 8 bytes taken as a little-endian number. */
    private static String hexId(byte[] id) {
        byte[] reversed = new byte[id.length];
        for (int i = 0; i < id.length; i++) reversed[i] = id[id.length - 1 - i];
        return HexFormat.of().withUpperCase().formatHex(reversed);
    }
}
