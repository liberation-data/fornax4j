package org.liberationdata.fornax.studio;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.liberationdata.fornax.hub.ModelCatalog;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/** A model's description, notes and usage (fornax4j#678), from a Hub on localhost: no network. */
class ModelAboutTest {
    @TempDir Path home;
    private HttpServer hub;
    private URI endpoint;
    /** The READMEs the Hub has, by repo; a repo it hasn't is a 404, and one in {@link #status} answers that. */
    private final Map<String, String> readmes = new ConcurrentHashMap<>();
    private final Map<String, Integer> status = new ConcurrentHashMap<>();
    /** Where the Hub redirects a repo's README, by repo. */
    private final Map<String, String> redirects = new ConcurrentHashMap<>();
    private final List<String> asked = new CopyOnWriteArrayList<>();
    private final List<String> authorizations = new CopyOnWriteArrayList<>();
    private final ByteArrayOutputStream warned = new ByteArrayOutputStream();
    private final PrintStream err = new PrintStream(warned, true, StandardCharsets.UTF_8);
    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-10T09:00:00Z"));

    @BeforeEach void start() throws Exception {
        hub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        hub.createContext("/", ex -> {
            var m = java.util.regex.Pattern.compile("/(.+?/.+?)/resolve/main/README\\.md").matcher(ex.getRequestURI().getPath());
            String repo = m.matches() ? m.group(1) : null;
            asked.add(repo);
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            if (auth != null) authorizations.add(auth);
            String moved = repo == null ? null : redirects.get(repo);
            if (moved != null) {
                ex.getResponseHeaders().set("Location", moved);
                ex.sendResponseHeaders(302, -1);
                ex.close();
                return;
            }
            Integer refused = repo == null ? null : status.get(repo);
            String readme = repo == null ? null : readmes.get(repo);
            if (refused != null || readme == null) {
                ex.sendResponseHeaders(refused != null ? refused : 404, -1);
                ex.close();
                return;
            }
            byte[] b = readme.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream out = ex.getResponseBody()) { out.write(b); }
        });
        hub.start();
        endpoint = URI.create("http://127.0.0.1:" + hub.getAddress().getPort());
    }

    @AfterEach void stop() { hub.stop(0); }

    private ModelAbout about() { return about(home); }

    private ModelAbout about(Path home) { return new ModelAbout(home, endpoint, false, () -> "hf_about_token", clock, err); }

    /** A clock a test moves on. */
    private static final class MutableClock extends Clock {
        private volatile Instant now;

        MutableClock(Instant now) { this.now = now; }

        void advance(long seconds) { now = now.plusSeconds(seconds); }

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }

        @Override public Clock withZone(ZoneId zone) { return this; }

        @Override public Instant instant() { return now; }
    }

    // ---- the summary ----

    static final String QWEN_CARD = """
            ---
            license: apache-2.0
            pipeline_tag: image-text-to-text
            tags:
            - multimodal
            ---

            <a href="https://chat.qwen.ai/" target="_blank" style="margin: 2px;">
                <img alt="Chat" src="https://img.shields.io/badge/%F0%9F%92%9C%EF%B8%8F%20Qwen%20Chat%20-536af5" style="display: inline-block;"/>
            </a>

            # Qwen3-VL-4B-Instruct

            [![Discord](https://img.shields.io/badge/Discord-Qwen-blue)](https://discord.gg/x) [![Paper](https://img.shields.io/badge/arXiv-2505-red)](https://arxiv.org/abs/2505)

            ![architecture](https://example.com/qwen3vl_arc.jpg)

            | Model | Size |
            |-------|------|
            | 4B    | 4 GB |

            ```python
            print("not prose at all, however long this line of code would be")
            ```

            Meet **Qwen3-VL**, the most powerful vision-language model in the [Qwen series](https://huggingface.co/Qwen) to date.
            This generation delivers _comprehensive_ upgrades across the board: superior text understanding and generation, deeper `visual` perception.

            A second paragraph that is never the summary.
            """;

    @Test void theSummaryIsTheFirstParagraphOfProseInPlainText() {
        assertEquals("Meet Qwen3-VL, the most powerful vision-language model in the Qwen series to date. This generation"
                + " delivers comprehensive upgrades across the board: superior text understanding and generation, deeper"
                + " visual perception.", ModelCards.summary(QWEN_CARD));
    }

    @Test void htmlBlocksCommentsHeadingsListsAndQuotesArePassedOver() {
        String card = """
                <div align="center">
                <img src="logo.png" width="200"/>

                Some words inside a centred block that are a caption and not the summary of anything.
                </div>

                <!-- a comment

                that spans a blank line and holds words enough to be taken for a paragraph of prose -->

                Model Summary
                =============

                > [!NOTE]
                > A note in a quote, with enough words in it to be a paragraph if it were one.

                - a list item with enough words to be a paragraph if it were one
                - another

                **Model creator:** [Someone](https://example.com)

                [Website](https://a.example) | [Paper](https://b.example) | [Code](https://c.example)

                This is the description of the model, with a [link](https://example.com "title") and *emphasis* kept as words.
                """;
        assertEquals("This is the description of the model, with a link and emphasis kept as words.", ModelCards.summary(card));
    }

    @Test void aLongParagraphIsCutAtASentence() {
        String sentence = "This model is trained on a great deal of text and answers questions about it quite well. ";
        String summary = ModelCards.summary("# Title\n\n" + sentence.repeat(20));
        assertTrue(summary.length() <= ModelCards.MAX_SUMMARY, summary.length() + "");
        assertTrue(summary.length() > ModelCards.MAX_SUMMARY - sentence.length(), summary.length() + "");
        assertTrue(summary.endsWith("quite well."), summary);
        // one sentence longer than the summary is cut at a word, said as cut
        String endless = ModelCards.summary("word ".repeat(400));
        assertTrue(endless.endsWith("word…") && endless.length() <= ModelCards.MAX_SUMMARY + 1, endless);
    }

    @Test void aCardWithNoProseHasNoSummary() {
        assertNull(ModelCards.summary("---\nlicense: mit\n---\n# Model\n\n![img](x.png)\n\n| a | b |\n|---|---|\n"));
        assertNull(ModelCards.summary(""));
        assertNull(ModelCards.summary("---\nlicense: mit\n---\n"));
    }

    @Test void aBinaryOrEndlessReadmeIsReadQuickly() {
        assertNull(ModelCards.summary("GGUF\0\0\0 binary bytes that happen to hold words enough for a paragraph"), "not text");
        // one line the Markdown patterns would take minutes over, were it read whole
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), () -> ModelCards.summary("[".repeat(ModelCards.MAX_README_BYTES)));
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(10), () -> ModelCards.summary(" _x".repeat(ModelCards.MAX_README_BYTES / 3)));
        // a long line of badges is cut between them, and still passed over
        String badges = "[![Badge](https://img.shields.io/badge/a-b-blue)](https://example.com) ".repeat(40);
        assertTrue(badges.length() > ModelCards.MAX_LINE);
        assertEquals("The prose after the badges, in a sentence of several words.",
                ModelCards.summary(badges + "\n\nThe prose after the badges, in a sentence of several words."));
    }

    // ---- the repo ----

    @Test void theRepoForEachShapeOfId() {
        assertEquals("Qwen/Qwen3-0.6B-GGUF", ModelAbout.repo("chat:Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf"), "in the cache");
        assertEquals("unsloth/Qwen3-4B-GGUF", ModelAbout.repo("chat:unsloth/Qwen3-4B-GGUF/sub/dir/Qwen3-4B-Q4_K_M.gguf"));
        assertEquals("unsloth/Qwen3-4B-GGUF", ModelAbout.repo("chat:unsloth/Qwen3-4B-GGUF:Q4_K_M"), "a server's reference");
        assertEquals("acme/tiny", ModelAbout.repo("chat:acme/tiny"));
        assertEquals("acme/tiny", ModelAbout.repo("chat:acme/tiny@main:Q8_0"));
        var vl = ModelCatalog.byName("qwen3-vl-4b").orElseThrow();
        String vlRepo = vl.part("gguf").orElseThrow().primary().repo();
        assertEquals(vlRepo, ModelAbout.repo("vision:qwen3-vl-4b"), "a catalogue id, by its alias");
        assertEquals(vlRepo, ModelAbout.repo("chat:qwen3-vl-4b"), "the same model as chat");
        assertEquals(ModelCatalog.byName("qwen3-0.6b").orElseThrow().part("gguf").orElseThrow().primary().repo(),
                ModelAbout.repo("chat:qwen3-0.6b"));
        assertEquals("black-forest-labs/FLUX.2-klein-base-4b-fp8", ModelAbout.repo("image:flux2-klein"), "its diffusion model's");
        assertEquals("Serveurperso/ACE-Step-1.5-GGUF", ModelAbout.repo("song:acestep-turbo"));
        assertNull(ModelAbout.repo("chat:no-such-model"));
        assertNull(ModelAbout.repo("chat:../../etc/passwd"));
        assertNull(ModelAbout.repo("chat:a/b c/file.gguf"));
    }

    @Test void theKeyIsWhatFollowsTheKindLowerCased() {
        assertEquals("qwen3-vl-4b", ModelAbout.key("vision:qwen3-vl-4b"));
        assertEquals("qwen3-vl-4b", ModelAbout.key("chat:Qwen3-VL-4B"));
        assertEquals("org/repo-gguf:q8_0", ModelAbout.key("chat:org/repo-GGUF:Q8_0"));
    }

    // ---- the description ----

    @Test void aDescriptionIsReadOnceAndKeptSoItShowsOffline() throws Exception {
        readmes.put("Qwen/Qwen3-0.6B-GGUF", QWEN_CARD);
        var a = about().about("chat:Qwen/Qwen3-0.6B-GGUF/Qwen3-0.6B-Q8_0.gguf");
        assertEquals("qwen/qwen3-0.6b-gguf/qwen3-0.6b-q8_0.gguf", a.get("key"));
        assertNull(a.get("descriptionProblem"), a.toString());
        var d = (Map<?, ?>) a.get("description");
        assertTrue(((String) d.get("text")).startsWith("Meet Qwen3-VL"), d.toString());
        assertEquals("Qwen/Qwen3-0.6B-GGUF", d.get("repo"));
        assertEquals(endpoint + "/Qwen/Qwen3-0.6B-GGUF", d.get("url"));
        assertEquals(List.of("Bearer hf_about_token"), authorizations, "the person's token, to the Hub");
        assertEquals("", a.get("notes"));
        assertNull(a.get("usage"));

        hub.stop(0);   // offline: a new start reads what was kept
        var offline = about().about("chat:qwen/qwen3-0.6b-gguf/Qwen3-0.6B-Q8_0.gguf");
        assertEquals(d.get("text"), ((Map<?, ?>) offline.get("description")).get("text"));
        assertEquals(1, asked.size(), "read once");
    }

    @Test void aCardWithNoProseIsKeptAsNone() {
        readmes.put("acme/tiny", "---\nlicense: mit\n---\n# Tiny\n\n![x](x.png)\n");
        var about = about();
        for (int i = 0; i < 2; i++) {
            var a = about.about("chat:acme/tiny");
            assertNull(a.get("description"));
            assertNull(a.get("descriptionProblem"), "none, not a failure");
        }
        assertNull(about().about("chat:acme/tiny").get("description"), "kept across starts");
        assertEquals(1, asked.size(), "not read again");
    }

    @Test void aReadThatFailsIsntKeptAndIsTriedAgain() {
        status.put("acme/gated", 401);
        var about = about();
        var refused = about.about("chat:acme/gated");
        assertNull(refused.get("description"));
        assertTrue(((String) refused.get("descriptionProblem")).contains("refused acme/gated's card (HTTP 401)"), refused.toString());
        assertTrue(((String) about.about("chat:acme/missing").get("descriptionProblem")).contains("no card for acme/missing (HTTP 404)"));

        status.remove("acme/gated");
        readmes.put("acme/gated", "A gated model with a description of more than a few words in it.");
        var read = about.about("chat:acme/gated");
        assertTrue(((String) read.get("descriptionProblem")).contains("HTTP 401"), "not tried again so soon: " + read);
        assertEquals(List.of("acme/gated", "acme/missing"), asked);
        clock.advance(ModelCards.RETRY_AFTER.toSeconds());
        read = about.about("chat:acme/gated");
        assertEquals("A gated model with a description of more than a few words in it.", ((Map<?, ?>) read.get("description")).get("text"));
        assertEquals(List.of("acme/gated", "acme/missing", "acme/gated"), asked);

        hub.stop(0);
        var offline = about.about("chat:acme/other");
        assertTrue(((String) offline.get("descriptionProblem")).contains("can't be reached"), offline.toString());
    }

    @Test void anotherAnswerAndEndlessRedirectsSaySo() {
        status.put("acme/broken", 500);
        var broken = about().about("chat:acme/broken");
        assertTrue(((String) broken.get("descriptionProblem")).contains("answered HTTP 500"), broken.toString());
        redirects.put("acme/loop", "/acme/loop/resolve/main/README.md");
        var loop = about().about("chat:acme/loop");
        assertTrue(((String) loop.get("descriptionProblem")).contains("redirected acme/loop's card too many times"), loop.toString());
    }

    @Test void aCorruptDescriptionsFileIsWarnedAboutAndReadAgain() throws Exception {
        Files.writeString(home.resolve(ModelCards.FILE), "{ not json");
        readmes.put("acme/tiny", "A tiny model, described in a sentence of more than a few words.");
        var a = about().about("chat:acme/tiny");
        assertTrue(warned.toString(StandardCharsets.UTF_8).contains("read again"), warned.toString(StandardCharsets.UTF_8));
        assertEquals("A tiny model, described in a sentence of more than a few words.", ((Map<?, ?>) a.get("description")).get("text"));
        assertTrue(Json.object(Files.readString(home.resolve(ModelCards.FILE))).containsKey("acme/tiny"), "and kept afresh");
    }

    @Test void anIdWhoseRepoCantBeToldSaysSo() {
        var a = about().about("chat:no-such-model");
        assertNull(a.get("description"));
        assertTrue(((String) a.get("descriptionProblem")).contains("can't tell which Hugging Face repo"), a.toString());
        assertTrue(asked.isEmpty());
        var noHub = new ModelAbout(home, null, false, () -> null, clock, err).about("chat:acme/tiny");
        assertTrue(((String) noHub.get("descriptionProblem")).contains("HF_ENDPOINT"), noHub.toString());
    }

    @Test void aCompletedPullReadsTheDescriptionOffItsThread() throws Exception {
        var set = ModelCatalog.byName("qwen3-vl-4b").orElseThrow();
        String repo = ModelAbout.repo(set);
        readmes.put(repo, "The model a pull just downloaded, described in a sentence of several words.");
        var about = about();
        about.pulled(set);
        for (int i = 0; i < 200 && asked.isEmpty(); i++) Thread.sleep(25);
        for (int i = 0; i < 200 && !Files.exists(home.resolve(ModelCards.FILE)); i++) Thread.sleep(25);
        hub.stop(0);
        assertEquals("The model a pull just downloaded, described in a sentence of several words.",
                ((Map<?, ?>) about.about("vision:qwen3-vl-4b").get("description")).get("text"));
        about.pulled(set);   // kept: not read again
        assertEquals(1, asked.size());
    }

    @Test void aPullWhoseCardCantBeReadSaysSoAndFailsNothing() throws Exception {
        var set = ModelCatalog.byName("qwen3-vl-4b").orElseThrow();
        about().pulled(set);
        for (int i = 0; i < 200 && !warned.toString(StandardCharsets.UTF_8).contains("HTTP 404"); i++) Thread.sleep(25);
        assertTrue(warned.toString(StandardCharsets.UTF_8).contains("after its download"), warned.toString(StandardCharsets.UTF_8));
        assertFalse(Files.exists(home.resolve(ModelCards.FILE)), "a failed read isn't kept");
    }

    @Test void offlineTheHubIsntAskedAndWhatWasKeptStillShows() throws Exception {
        readmes.put("acme/tiny", "A tiny model, described in a sentence of more than a few words.");
        about().about("chat:acme/tiny");
        var offline = new ModelAbout(home, endpoint, true, () -> "hf_about_token", clock, err);
        assertEquals("A tiny model, described in a sentence of more than a few words.",
                ((Map<?, ?>) offline.about("chat:acme/tiny").get("description")).get("text"), "kept: shown offline");
        var a = offline.about("chat:acme/other");
        assertNull(a.get("description"));
        assertTrue(((String) a.get("descriptionProblem")).contains("HF_HUB_OFFLINE"), a.toString());
        offline.pulled(ModelCatalog.byName("qwen3-vl-4b").orElseThrow());
        for (int i = 0; i < 200 && !warned.toString(StandardCharsets.UTF_8).contains("HF_HUB_OFFLINE"); i++) Thread.sleep(25);
        assertTrue(warned.toString(StandardCharsets.UTF_8).contains("HF_HUB_OFFLINE"), warned.toString(StandardCharsets.UTF_8));
        assertEquals(List.of("acme/tiny"), asked, "nothing asked of the Hub offline");
    }

    @Test void theTokenGoesToTheHubAloneAcrossRedirects() throws Exception {
        var cdn = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        List<String> cdnAuthorizations = new CopyOnWriteArrayList<>();
        cdn.createContext("/", ex -> {
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            cdnAuthorizations.add(auth == null ? "none" : auth);
            byte[] b = "A model whose card is served from somewhere else, in several words.".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream out = ex.getResponseBody()) { out.write(b); }
        });
        cdn.start();
        try {
            redirects.put("acme/renamed", "/acme/moved/resolve/main/README.md");   // on the Hub: the token goes too
            redirects.put("acme/moved", "http://127.0.0.1:" + cdn.getAddress().getPort() + "/readme");
            var a = about().about("chat:acme/renamed");
            assertEquals("A model whose card is served from somewhere else, in several words.",
                    ((Map<?, ?>) a.get("description")).get("text"), a.toString());
            assertEquals(List.of("Bearer hf_about_token", "Bearer hf_about_token"), authorizations);
            assertEquals(List.of("none"), cdnAuthorizations, "never to another address");
        } finally {
            cdn.stop(0);
        }
    }

    @Test void aHubThatStallsInTheBodyIsGivenUpOnInTime() throws Exception {
        var stalled = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        var release = new java.util.concurrent.CountDownLatch(1);
        stalled.createContext("/", ex -> {
            ex.sendResponseHeaders(200, 0);   // chunked: a few bytes, then nothing
            try (OutputStream out = ex.getResponseBody()) {
                out.write("A model whose".getBytes(StandardCharsets.UTF_8));
                out.flush();
                release.await();
            } catch (Exception gone) { /* the client gave up */ }
        });
        stalled.start();
        try {
            var cards = new ModelCards(URI.create("http://127.0.0.1:" + stalled.getAddress().getPort()), false, () -> null,
                    null, clock, err, java.time.Duration.ofMillis(300));
            long t0 = System.nanoTime();
            var d = cards.describe("acme/slow", false);
            assertTrue(System.nanoTime() - t0 < java.util.concurrent.TimeUnit.SECONDS.toNanos(3), "given up on at its timeout");
            assertNull(d.text());
            assertTrue(d.problem().contains("didn't answer"), d.problem());
        } finally {
            release.countDown();
            stalled.stop(0);
        }
    }

    // ---- notes ----

    @Test void notesAreSavedReadAndRemovedKeepingWhatElseSettingsHolds() throws Exception {
        Files.writeString(home.resolve(MemorySetting.FILE), "{\"budgetGb\": 24, \"other\": \"kept\"}");
        var about = about();
        var saved = about.saveNotes("chat:qwen3-vl-4b", "Good at receipts.");
        assertEquals("Good at receipts.", saved.get("notes"));
        assertEquals("Good at receipts.", about.about("vision:qwen3-vl-4b").get("notes"), "one model, one key");
        about.saveNotes("image:flux2-klein", "Fast.");
        var file = Json.object(Files.readString(home.resolve(MemorySetting.FILE)));
        assertEquals(24L, file.get("budgetGb"));
        assertEquals("kept", file.get("other"));
        assertEquals(Map.of("qwen3-vl-4b", "Good at receipts.", "flux2-klein", "Fast."), file.get(ModelAbout.NOTES));

        assertEquals("", about.saveNotes("vision:qwen3-vl-4b", "").get("notes"));
        assertEquals(Map.of("flux2-klein", "Fast."), Json.object(Files.readString(home.resolve(MemorySetting.FILE))).get(ModelAbout.NOTES));
        about.saveNotes("image:flux2-klein", null);
        file = Json.object(Files.readString(home.resolve(MemorySetting.FILE)));
        assertFalse(file.containsKey(ModelAbout.NOTES), file.toString());
        assertEquals(24L, file.get("budgetGb"));
        assertEquals(24.0, MemorySetting.saved(home.resolve(MemorySetting.FILE), err), "the budget still reads");
    }

    @Test void notesAreCappedAndNeedAHome() throws Exception {
        var about = about();
        about.saveNotes("chat:acme/tiny", "x".repeat(ModelAbout.MAX_NOTES));
        var e = assertThrows(IllegalArgumentException.class, () -> about.saveNotes("chat:acme/tiny", "x".repeat(ModelAbout.MAX_NOTES + 1)));
        assertEquals("Notes can be at most 10,000 characters; these are 10,001.", e.getMessage());
        assertEquals(ModelAbout.MAX_NOTES, ((String) about.about("chat:acme/tiny").get("notes")).length(), "the longer ones weren't saved");
        assertThrows(IllegalArgumentException.class, () -> about.saveNotes(" ", "x"));
        var homeless = new ModelAbout(null, null, false, () -> null, clock, err);
        assertThrows(IllegalStateException.class, () -> homeless.saveNotes("chat:acme/tiny", "x"), "nowhere to save");
        assertEquals("", homeless.about("chat:acme/tiny").get("notes"));
    }

    // ---- usage ----

    @Test void usageCountsAndAveragesSpeedsAndIsKept() throws Exception {
        var about = about();
        about.used("chat:qwen3-vl-4b", 40.0, 0.5);
        clock.advance(60);
        about.used("vision:qwen3-vl-4b", 50.0, 1.5);
        clock.advance(60);
        about.used("vision:qwen3-vl-4b", null, null);   // a reply with nothing timed counts, and moves no average
        var usage = (Map<?, ?>) about.about("chat:qwen3-vl-4b").get("usage");
        assertEquals(3L, usage.get("uses"));
        assertEquals("2026-12-10T09:02:00Z", usage.get("lastUsed"));
        assertEquals(40 + ModelUsage.WEIGHT * 10, (Double) usage.get("tokensPerSecond"), 1e-9);
        assertEquals(0.5 + ModelUsage.WEIGHT * 1.0, (Double) usage.get("firstTokenSeconds"), 1e-9);

        about.used("image:flux2-klein", null, null);
        var image = (Map<?, ?>) about().about("image:flux2-klein").get("usage");   // read again from the home
        assertEquals(1L, image.get("uses"));
        assertNull(image.get("tokensPerSecond"));
        assertNull(image.get("firstTokenSeconds"));
        assertEquals(usage, about().about("vision:qwen3-vl-4b").get("usage"));
        assertFalse(Files.exists(home.resolve(ModelUsage.FILE + ".part")));
    }

    @Test void usageWithoutAHomeIsKeptInMemory() {
        var about = new ModelAbout(null, null, false, () -> null, clock, err);
        about.used("chat:acme/tiny", 10.0, 0.2);
        assertEquals(1L, ((Map<?, ?>) about.about("chat:acme/tiny").get("usage")).get("uses"));
        about.used("chat:acme/zero", 0.0, Double.NaN);   // speeds that aren't a number above 0 are none
        var zero = (Map<?, ?>) about.about("chat:acme/zero").get("usage");
        assertNull(zero.get("tokensPerSecond"));
        assertNull(zero.get("firstTokenSeconds"));
    }

    @Test void aCorruptUsageFileIsWarnedAboutAndStartedAfresh() throws Exception {
        Files.writeString(home.resolve(ModelUsage.FILE), "{ not json");
        var about = about();
        assertTrue(warned.toString(StandardCharsets.UTF_8).contains("WARN") && warned.toString(StandardCharsets.UTF_8)
                .contains("starts afresh"), warned.toString(StandardCharsets.UTF_8));
        assertNull(about.about("chat:acme/tiny").get("usage"));
        about.used("chat:acme/tiny", null, null);
        assertEquals(1L, ((Map<?, ?>) Json.object(Files.readString(home.resolve(ModelUsage.FILE))).get("acme/tiny")).get("uses"));

        Files.writeString(home.resolve(ModelUsage.FILE), "{\"acme/tiny\": {\"uses\": \"many\"}, \"acme/when\": {\"uses\": 1,"
                + " \"lastUsed\": \"yesterday\"}, \"acme/other\": {\"uses\": 2,"
                + " \"lastUsed\": \"2026-01-01T00:00:00Z\", \"tokensPerSecond\": 12.5, \"firstTokenSeconds\": null}}");
        var partly = about();
        assertNull(partly.about("chat:acme/tiny").get("usage"), "an entry that can't be read is passed over");
        assertNull(partly.about("chat:acme/when").get("usage"), "nor is one whose time can't be read");
        assertEquals(12.5, ((Map<?, ?>) partly.about("chat:acme/other").get("usage")).get("tokensPerSecond"));

        partly.used("chat:acme/tiny", null, null);   // a bad entry is replaced at its own next use, the others kept raw
        var kept = Json.object(Files.readString(home.resolve(ModelUsage.FILE)));
        assertEquals(1L, ((Map<?, ?>) kept.get("acme/tiny")).get("uses"));
        assertEquals("yesterday", ((Map<?, ?>) kept.get("acme/when")).get("lastUsed"));
        assertEquals(12.5, ((Map<?, ?>) kept.get("acme/other")).get("tokensPerSecond"));
    }

    /**
     * A usage file that can't be read (here a directory where it should be) isn't said to start afresh, as it isn't
     * saved over; a use then is warned about once while saves fail, and again when they fail after one worked.
     */
    @Test void aUsageFileThatCantBeReadIsWarnedAboutOnceEachTimeSavesStartFailing() throws Exception {
        Path file = home.resolve(ModelUsage.FILE);
        Files.createDirectory(file);
        var about = about();
        assertFalse(warned.toString(StandardCharsets.UTF_8).contains("starts afresh"), warned.toString(StandardCharsets.UTF_8));
        about.used("chat:acme/tiny", null, null);
        about.used("chat:acme/tiny", null, null);
        Files.delete(file);
        about.used("chat:acme/tiny", null, null);
        assertEquals(1L, ((Map<?, ?>) about.about("chat:acme/tiny").get("usage")).get("uses"));
        Files.delete(file);
        Files.createDirectory(file);
        about.used("chat:acme/tiny", null, null);
        String warning = warned.toString(StandardCharsets.UTF_8);
        assertEquals(2, warning.split("isn't counted", -1).length - 1, warning);
    }
    /** A usage file that is there but can't be read isn't saved over: the counts in it would be lost. */
    @Test void aUsageFileThatCantBeReadIsntSavedOver() throws Exception {
        Path file = home.resolve(ModelUsage.FILE);
        String held = "{\"acme/tiny\": {\"uses\": 7, \"lastUsed\": \"2026-01-01T00:00:00Z\"}}";
        Files.writeString(file, held);
        Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("-w-------"));
        try {
            org.junit.jupiter.api.Assumptions.assumeFalse(Files.isReadable(file), "this user reads a file whatever its permissions (root)");
            var about = about();
            about.used("chat:acme/tiny", null, null);
            about.used("chat:acme/tiny", null, null);
            String warning = warned.toString(StandardCharsets.UTF_8);
            assertTrue(warning.contains("isn't counted") && warning.contains("isn't saved over"), warning);
            assertEquals(1, warning.split("isn't counted", -1).length - 1, "warned about once, not at every use");
        } finally { Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")); }
        assertEquals(held, Files.readString(file));
    }

    /** A usage file that couldn't be read but can be again (a permission put right) is added to, not started afresh. */
    @Test void aUsageFileReadableAgainIsAddedTo() throws Exception {
        Path file = home.resolve(ModelUsage.FILE);
        Files.writeString(file, "{\"acme/tiny\": {\"uses\": 7, \"lastUsed\": \"2026-01-01T00:00:00Z\", \"tokensPerSecond\": 30.0},"
                + " \"acme/other\": {\"uses\": 2, \"lastUsed\": \"2026-01-02T00:00:00Z\"}}");
        Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("-w-------"));
        ModelAbout about;
        try {
            org.junit.jupiter.api.Assumptions.assumeFalse(Files.isReadable(file), "this user reads a file whatever its permissions (root)");
            about = about();
            about.used("chat:acme/tiny", null, null);   // uncounted: the file can't be read, so it isn't saved over
        } finally { Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")); }
        clock.advance(60);
        about.used("chat:acme/tiny", null, null);
        var tiny = (Map<?, ?>) Json.object(Files.readString(file)).get("acme/tiny");
        assertEquals(8L, tiny.get("uses"), "the 7 kept, and the use since it could be read");
        assertEquals("2026-12-10T09:01:00Z", tiny.get("lastUsed"));
        assertEquals(30.0, tiny.get("tokensPerSecond"), "a speed kept, where none was timed since");
        assertEquals(2L, ((Map<?, ?>) Json.object(Files.readString(file)).get("acme/other")).get("uses"));
        assertEquals(8L, ((Map<?, ?>) about.about("chat:acme/tiny").get("usage")).get("uses"));
    }

    /**
     * Two keepers of one home's usage (two servers in one process) add to each other's counts: each use is read, added
     * and written on the file in one step, so none writes over another's, and none fails on the other's part file.
     */
    @Test void usageSavesOnOneFileAtOnceEachLandWhole() throws Exception {
        Path file = home.resolve(ModelUsage.FILE);
        var a = new ModelUsage(file, clock, err);
        var b = new ModelUsage(file, clock, err);
        a.used("acme/x", 10.0, 0.1);
        var writers = List.of(Thread.ofPlatform().start(() -> { for (int i = 0; i < 300; i++) a.used("acme/x", 10.0, 0.1); }),
                Thread.ofPlatform().start(() -> { for (int i = 0; i < 299; i++) b.used("acme/x", 10.0, 0.1); }));
        // a GET reads the file as it is saved, without the lock, and never sees half of one: no use lost, none undone
        var seen = new CopyOnWriteArrayList<Object>();
        var reader = Thread.ofPlatform().start(() -> {
            long last = 0;
            while (writers.stream().anyMatch(Thread::isAlive)) {
                var u = b.of("acme/x");
                long uses = u == null ? -1 : (Long) u.get("uses");
                if (uses < last) seen.add(u);
                last = uses;
            }
        });
        for (Thread t : writers) t.join();
        reader.join();
        assertEquals(List.of(), seen);
        assertEquals("", warned.toString(StandardCharsets.UTF_8));
        assertEquals(600L, ((Map<?, ?>) Json.object(Files.readString(file)).get("acme/x")).get("uses"));
        assertEquals(600L, a.of("acme/x").get("uses"));
        assertFalse(Files.exists(home.resolve(ModelUsage.FILE + ".part")));
    }
}
