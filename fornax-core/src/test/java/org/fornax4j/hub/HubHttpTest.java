package org.fornax4j.hub;

import org.junit.jupiter.api.Test;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HubHttpTest {
    private static final URI HUB = URI.create("https://huggingface.co");

    @Test void theTokenGoesToTheHubItself() {
        assertTrue(HubHttp.sendsToken(URI.create("https://huggingface.co/org/repo/resolve/main/a.gguf"), HUB));
        assertTrue(HubHttp.sendsToken(URI.create("HTTPS://HuggingFace.co/x"), HUB));
    }

    /** A found token prints as its kind and where it came from, never its value (#886). */
    @Test void aFoundTokenPrintsNoValue() {
        String token = "hf_" + "Abc123xyz789QRS";
        HubToken.Found found = HubToken.fixed("  " + token + " ", "HF_TOKEN").get();
        assertEquals(token, found.token().reveal(), "trimmed, as before");
        assertEquals("Found[token=hf_…[hidden], from=HF_TOKEN]", found.toString());
    }

    @Test void theTokenIsNotSentInTheClearOnARedirectToHttp() {
        assertFalse(HubHttp.sendsToken(URI.create("http://huggingface.co/org/repo/resolve/main/a.gguf"), HUB));
    }

    /** A refused address is made into a HubHttp, and refused again, with the same words, by a HEAD and a download. */
    @Test void aRefusedEndpointIsRefusedByEachRequest(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var refused = RepoIndex.Endpoint.of(() -> RepoIndex.endpoint("someone:pa55-in-the-endpoint@hub.example"));
        var http = new HubHttp(refused, HubToken.fixed(null, null), HubHttp.defaultClient(), java.time.Duration.ofMillis(1));
        assertEquals("an unusable Hub URL", http.endpoint().toString());
        var source = new ModelSet.Source("o/m", "m.gguf", "main");
        for (org.junit.jupiter.api.function.Executable request : java.util.List.<org.junit.jupiter.api.function.Executable>of(
                () -> http.head(source, new HubHttp.Cancel()),
                () -> http.download(new HubHttp.RemoteFile(source, "0".repeat(40), "e", 1), dir.resolve("part"), b -> {}, new HubHttp.Cancel()))) {
            var e = assertThrows(IllegalArgumentException.class, request);
            assertEquals("HF_ENDPOINT has no host; set it to a URL that starts with https://, such as https://huggingface.co", e.getMessage());
        }
    }

    @Test void theTokenIsNotSentToAnotherHostOrPort() {
        assertFalse(HubHttp.sendsToken(URI.create("https://cdn-lfs.huggingface.co/x"), HUB));
        assertFalse(HubHttp.sendsToken(URI.create("https://huggingface.co:8443/x"), HUB));
    }

    /**
     * A token that changes is read once for each request: every hop of a renamed repo's redirects sends the same one,
     * and a refusal names where the one it sent came from.
     */
    @Test void aRequestsRedirectsAllSendTheTokenItStartedWith() throws Exception {
        try (var fake = new FakeHub()) {
            fake.add("new/Repo", "a.gguf", 10, true);
            fake.gate("new/Repo");
            fake.rename("old/Repo", "new/Repo");
            var asked = new java.util.concurrent.atomic.AtomicInteger();
            java.util.function.Supplier<HubToken.Found> token = () -> asked.getAndIncrement() == 0
                    ? new HubToken.Found(fake.token, "the app's settings") : new HubToken.Found("hf_later", "the new settings");
            var http = new HubHttp(RepoIndex.Endpoint.of(fake::endpoint), token, HubHttp.defaultClient(), java.time.Duration.ofMillis(1));
            var source = new ModelSet.Source("old/Repo", "a.gguf", "main");
            assertEquals(10, http.head(source, new HubHttp.Cancel()).size());
            var refused = assertThrows(HubException.class, () -> http.head(source, new HubHttp.Cancel()));
            assertTrue(refused.getMessage().contains("The token from the new settings was sent"), refused.getMessage());
            assertFalse(refused.getMessage().contains("hf_later"), refused.getMessage());
        }
    }
}
