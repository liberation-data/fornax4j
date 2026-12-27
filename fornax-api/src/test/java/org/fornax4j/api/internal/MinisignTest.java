package org.fornax4j.api.internal;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link Minisign} on signatures minisign made (minisign/make-fixtures.sh, with a throwaway key whose secret half was
 * deleted): a good one passes and gives its trusted comment; one byte changed in the file, the signature, the trusted
 * comment or its signature, another key's signature, a prehashed one, and a truncated or garbled file each fail,
 * naming the check, as does a signature the JDK can't read. A manifest's signature passes and gives the version its
 * trusted comment names; one naming another file or a malformed version is refused. And the key built in is the
 * repository's {@code fornax4j-release.pub}.
 */
class MinisignTest {
    private static final Minisign TEST_KEY = Minisign.of(publicKeyLine(text("test.pub")));

    @Test void aGoodSignaturePassesAndGivesItsTrustedComment() throws Minisign.Failure {
        assertEquals("file:good.txt version:test", TEST_KEY.verify(bytes("good.txt"), bytes("good.txt.minisig")));
    }

    /** A release's manifest, signed as the release workflow signs it: its trusted comment gives the version. */
    @Test void aManifestPassesAndGivesItsVersion() throws Minisign.Failure {
        assertEquals("0.4.10", TEST_KEY.verifyManifest(bytes("manifest.json"), bytes("manifest.json.minisig")));
    }

    /** Another file's good signature, by the same key, isn't a manifest's: its trusted comment names that file. */
    @Test void anotherFilesSignatureIsNoManifests() {
        var f = assertThrows(Minisign.Failure.class,
                () -> TEST_KEY.verifyManifest(bytes("good.txt"), bytes("good.txt.minisig")));
        assertEquals(Minisign.Check.TRUSTED_COMMENT, f.check());
        assertEquals("the trusted comment is \"file:good.txt version:test\", not \"file:manifest.json version:<version>\"",
                f.getMessage());
    }

    /** A manifest whose signed comment names no release's version (a leading zero, as release-manifest.sh refuses). */
    @Test void aManifestNamingAMalformedVersionIsRefused() {
        var f = assertThrows(Minisign.Failure.class,
                () -> TEST_KEY.verifyManifest(bytes("manifest.json"), bytes("bad-version.minisig")));
        assertEquals(Minisign.Check.TRUSTED_COMMENT, f.check());
        assertEquals("the trusted comment's version \"0.04.10\" isn't a release's version", f.getMessage());
    }

    /** The signature is checked before the comment: a changed manifest fails on its signature. */
    @Test void aChangedManifestFailsOnItsSignature() {
        byte[] changed = bytes("manifest.json");
        changed[changed.length - 3]++;
        var f = assertThrows(Minisign.Failure.class,
                () -> TEST_KEY.verifyManifest(changed, bytes("manifest.json.minisig")));
        assertEquals(Minisign.Check.SIGNATURE, f.check());
    }

    /** minisign writes \n; a .minisig that went through a Windows checkout (\r\n), or lost its last \n, still reads. */
    @Test void crlfAndNoFinalNewlineStillRead() throws Minisign.Failure {
        String sig = text("good.txt.minisig");
        byte[] crlf = sig.replace("\n", "\r\n").getBytes(StandardCharsets.UTF_8);
        assertEquals("file:good.txt version:test", TEST_KEY.verify(bytes("good.txt"), crlf));
        byte[] bare = sig.stripTrailing().getBytes(StandardCharsets.UTF_8);
        assertEquals("file:good.txt version:test", TEST_KEY.verify(bytes("good.txt"), bare));
    }

    @Test void aChangedByteInTheFileFails() {
        assertFails(Minisign.Check.SIGNATURE, "doesn't match the file", bytes("changed-file.txt"), bytes("good.txt.minisig"));
    }

    @Test void aChangedByteInTheSignatureFails() {
        assertFails(Minisign.Check.SIGNATURE, "doesn't match the file", bytes("good.txt"), bytes("changed-signature.minisig"));
    }

    @Test void aChangedTrustedCommentFails() {
        assertFails(Minisign.Check.TRUSTED_COMMENT, "trusted comment", bytes("good.txt"), bytes("changed-comment.minisig"));
    }

    @Test void aChangedByteInTheTrustedCommentsSignatureFails() {
        assertFails(Minisign.Check.TRUSTED_COMMENT, "trusted comment", bytes("good.txt"), bytes("changed-global.minisig"));
    }

    @Test void anotherKeysSignatureFailsNamingBothKeys() {
        var f = assertFails(Minisign.Check.KEY_ID, "not " + TEST_KEY.keyId(), bytes("good.txt"), bytes("other-key.minisig"));
        assertTrue(f.getMessage().matches("the signature is by key [0-9A-F]{16}, not [0-9A-F]{16}"), f.getMessage());
    }

    /** Fornax4j's own key refuses the test key's good signature: the key built in is no stand-in. */
    @Test void fornax4jsKeyRefusesTheTestKeysSignature() {
        var f = assertThrows(Minisign.Failure.class,
                () -> Minisign.FORNAX4J.verify(bytes("good.txt"), bytes("good.txt.minisig")));
        assertEquals(Minisign.Check.KEY_ID, f.check());
    }

    /** A signature the JDK won't read (its S past the group order, all 0xFF) is a mismatch, not an exception. */
    @Test void aSignatureTheJdkCantReadIsNoMatch() {
        List<String> good = text("good.txt.minisig").lines().toList();
        byte[] raw = java.util.Base64.getDecoder().decode(good.get(1));
        java.util.Arrays.fill(raw, 42, 74, (byte) 0xFF);   // "Ed", the key id, R (32 bytes), then S
        byte[] sig = join(good.get(0), java.util.Base64.getEncoder().encodeToString(raw), good.get(2), good.get(3));
        assertFails(Minisign.Check.SIGNATURE, "doesn't match the file", bytes("good.txt"), sig);
    }

    /** minisign's default, prehashed with BLAKE2b, is refused, saying releases sign in legacy mode. */
    @Test void aPrehashedSignatureIsRefused() {
        assertFails(Minisign.Check.ALGORITHM, "legacy mode (minisign -S -l)", bytes("good.txt"), bytes("prehashed.minisig"));
    }

    /** An algorithm that is neither Ed nor ED, in an otherwise good file. */
    @Test void anUnknownAlgorithmIsRefused() {
        assertFails(Minisign.Check.ALGORITHM, "isn't Ed25519", bytes("good.txt"), withSignatureHeader('X', 'x'));
    }

    @Test void aTruncatedSignatureFileFails() {
        assertFails(Minisign.Check.FORMAT, "four lines", bytes("good.txt"), bytes("truncated.minisig"));
    }

    @Test void aGarbledSignatureFails() {
        assertFails(Minisign.Check.FORMAT, "signature isn't base64", bytes("good.txt"), bytes("garbled.minisig"));
    }

    /** Each line of the form checked: the comments' prefixes, each base64 line's length, line count, UTF-8. */
    @Test void eachPartOfTheFormIsChecked() {
        List<String> good = text("good.txt.minisig").lines().toList();
        byte[] file = bytes("good.txt");
        assertFails(Minisign.Check.FORMAT, "four lines", file, new byte[0]);
        assertFails(Minisign.Check.FORMAT, "doesn't start with \"untrusted comment:\"", file,
                join("comment: x", good.get(1), good.get(2), good.get(3)));
        assertFails(Minisign.Check.FORMAT, "third line doesn't start with \"trusted comment:\"", file,
                join(good.get(0), good.get(1), "trusted: x", good.get(3)));
        assertFails(Minisign.Check.FORMAT, "the signature is 3 bytes, not 74", file,
                join(good.get(0), "AAAA", good.get(2), good.get(3)));
        assertFails(Minisign.Check.FORMAT, "the trusted comment's signature is 3 bytes, not 64", file,
                join(good.get(0), good.get(1), good.get(2), "AAAA"));
        assertFails(Minisign.Check.FORMAT, "four lines", file, join(good.get(0), good.get(1), good.get(2), good.get(3), "more"));
        // one empty line after the last \n is the file's end; a blank line more is a fifth line
        assertFails(Minisign.Check.FORMAT, "four lines", file, join(good.get(0), good.get(1), good.get(2), good.get(3), ""));
        // base64 with a space after it isn't minisign's line
        assertFails(Minisign.Check.FORMAT, "signature isn't base64", file, join(good.get(0), good.get(1) + " ", good.get(2), good.get(3)));
        var latin1 = new java.io.ByteArrayOutputStream();
        latin1.writeBytes((good.get(0) + "\n" + good.get(1) + "\ntrusted comment: caf").getBytes(StandardCharsets.UTF_8));
        latin1.write(0xE9);   // é in Latin-1, no UTF-8
        latin1.writeBytes(("\n" + good.get(3) + "\n").getBytes(StandardCharsets.UTF_8));
        assertFails(Minisign.Check.FORMAT, "isn't UTF-8", file, latin1.toByteArray());
    }

    /** Input past the bounds is refused before it is parsed or hashed. */
    @Test void oversizedInputIsRefused() {
        byte[] sig = bytes("good.txt.minisig");
        assertFails(Minisign.Check.FORMAT, "more than the", bytes("good.txt"), new byte[Minisign.MAX_SIGNATURE_FILE_BYTES + 1]);
        assertFails(Minisign.Check.FORMAT, "a signed manifest may be", new byte[Minisign.MAX_FILE_BYTES + 1], sig);
    }

    @Test void aPublicKeyThatIsntOneIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> Minisign.of("not base64!"));
        assertThrows(IllegalArgumentException.class, () -> Minisign.of("AAAA"));
        // a key's length, but not an Ed25519 key's ("ED" in place of "Ed")
        byte[] raw = java.util.Base64.getDecoder().decode(Minisign.FORNAX4J_KEY);
        raw[1] = 'D';
        String notEd = java.util.Base64.getEncoder().encodeToString(raw);
        assertThrows(IllegalArgumentException.class, () -> Minisign.of(notEd));
        // a signature line is base64 of the wrong length for a key
        assertThrows(IllegalArgumentException.class, () -> Minisign.of(text("good.txt.minisig").lines().toList().get(1)));
    }

    /** The key built in is the repository's fornax4j-release.pub, line for line, and its id is the file's. */
    @Test void theBuiltInKeyIsTheRepositorysPublicKeyFile() throws IOException {
        Path pub = Path.of(System.getProperty("fornax.repo"), "fornax4j-release.pub");
        String text = Files.readString(pub);
        assertEquals(Minisign.FORNAX4J_KEY, publicKeyLine(text));
        assertEquals("untrusted comment: minisign public key " + Minisign.FORNAX4J.keyId(), text.lines().findFirst().orElseThrow());
        assertEquals("B65C5F3976113F2A", Minisign.FORNAX4J.keyId());
    }

    @Test void theTestKeysIdIsTheOneMinisignShows() {
        assertEquals("untrusted comment: minisign public key " + TEST_KEY.keyId(), text("test.pub").lines().findFirst().orElseThrow());
    }

    private static Minisign.Failure assertFails(Minisign.Check check, String says, byte[] file, byte[] sig) {
        var f = assertThrows(Minisign.Failure.class, () -> TEST_KEY.verify(file, sig));
        assertEquals(check, f.check(), f.getMessage());
        assertTrue(f.getMessage().contains(says), f.getMessage());
        return f;
    }

    /** good.txt.minisig with its signature line's first two bytes (the algorithm) set to a and b. */
    private static byte[] withSignatureHeader(char a, char b) {
        List<String> good = text("good.txt.minisig").lines().toList();
        byte[] raw = java.util.Base64.getDecoder().decode(good.get(1));
        raw[0] = (byte) a;
        raw[1] = (byte) b;
        return join(good.get(0), java.util.Base64.getEncoder().encodeToString(raw), good.get(2), good.get(3));
    }

    private static byte[] join(String... lines) {
        return (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    /** A minisign public key file's second line. */
    private static String publicKeyLine(String file) {
        List<String> lines = file.lines().toList();
        assertEquals(2, lines.size(), file);
        return lines.get(1);
    }

    private static String text(String name) {
        return new String(bytes(name), StandardCharsets.UTF_8);
    }

    private static byte[] bytes(String name) {
        try (InputStream in = MinisignTest.class.getResourceAsStream("minisign/" + name)) {
            assertNotNull(in, name);
            return in.readAllBytes();
        } catch (IOException e) {
            throw new AssertionError(name, e);
        }
    }
}
