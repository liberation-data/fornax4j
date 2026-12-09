package org.liberationdata.fornax.studio;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A model's description, as the Models window shows it (fornax4j#678): its card's summary, the first paragraph of prose
 * in the repo's {@code README.md} on the Hub ({@link #summary}), read once and kept in Studio's home, so it shows
 * offline after that.
 *
 * <p>What is kept is by repo, in one file ({@link #FILE}): a summary, or none for a card with no prose, which isn't read
 * again. A read that fails (the Hub can't be reached or doesn't answer in {@link #TIMEOUT}, refuses the token, or has no
 * card) is not kept, so it is tried again at an ask after {@link #RETRY_AFTER}, and {@link Described#problem} says why:
 * an ask before then is told the same at once, so a card that keeps failing doesn't hold up every look at the model.
 * Under {@code HF_HUB_OFFLINE}, as a download would be, nothing is read: the Hub isn't asked, and the problem says so.
 * Without a home the summaries are kept in memory, for as long as the server runs.
 *
 * <p>The card is read from the Hub's address as {@link Pulls#endpoint} has it, with the person's token (the one the app
 * gave, else the Hub's own, as a download would send it): a gated repo's README needs one. The token goes to that
 * address alone: a redirect elsewhere (a CDN) is followed without it, as {@code RepoIndex} follows one.
 */
final class ModelCards {
    /** The file in Studio's home that keeps the summaries read, by repo. */
    static final String FILE = "descriptions.json";

    /** About how long a summary may be: it is cut at the last sentence that ends within it. */
    static final int MAX_SUMMARY = 600;

    /**
     * The most of a README read: 512 KiB. The summary is near its start, so a longer one is read that far and no
     * further, and a Hub that sends an endless body costs this much memory at most.
     */
    static final int MAX_README_BYTES = 512 << 10;

    /**
     * How long reading a card may take: the first ask waits for it on the request's thread, so a Hub that is slow or
     * can't be reached holds up the Models window's detail no longer than this.
     */
    static final Duration TIMEOUT = Duration.ofSeconds(5);

    /**
     * How long a read that failed is not tried again: an ask before then gives the same problem without the Hub, so a
     * Hub that can't be reached costs the Models window one wait of {@link #TIMEOUT}, not one per look at a model.
     */
    static final Duration RETRY_AFTER = Duration.ofMinutes(1);

    /**
     * The longest line of a README read for prose: a longer one is cut at its last space within this. A summary needs
     * no more, and the Markdown patterns that make a line plain text take time that grows with the square of its length,
     * which a README of one endless line would otherwise spend for minutes.
     */
    static final int MAX_LINE = 1_000;

    /** The most redirects followed to a card (a renamed repo's address, then a CDN's). */
    private static final int MAX_REDIRECTS = 3;

    private final URI endpoint;
    private final boolean offline;
    private final Supplier<String> token;
    private final Path file;
    private final Clock clock;
    private final Duration timeout;
    private final PrintStream err;
    /** Redirects followed by hand, so the token goes to the Hub's address alone. */
    private final HttpClient http;
    /** The summaries kept, by repo lower-cased (the Hub's names ignore case): the text, or null for a card with none. */
    private final Map<String, String> kept = new LinkedHashMap<>();
    /** The reads that failed, by repo lower-cased: why, and when, so they aren't tried again until {@link #RETRY_AFTER}. */
    private final Map<String, Failed> failed = new LinkedHashMap<>();
    private final Object lock = new Object();

    /**
     * @param endpoint the Hub's address ({@link Pulls#endpoint}), or null when it isn't usable: every read then fails,
     *                 saying so
     * @param offline  whether the Hub may not be asked ({@code HF_HUB_OFFLINE}): every read then fails, saying so
     * @param token    the token to send the Hub, or null for none; asked at each read, so a token the app gives later is
     *                 used
     * @param file     where summaries are kept ({@link #FILE} in Studio's home), or null to keep them in memory only
     * @param clock    what {@link #RETRY_AFTER} is counted by
     * @param err      where a file that can't be read or written is warned about
     */
    ModelCards(URI endpoint, boolean offline, Supplier<String> token, Path file, Clock clock, PrintStream err) {
        this(endpoint, offline, token, file, clock, err, TIMEOUT);
    }

    /** {@code timeout} in place of {@link #TIMEOUT}: a test's, shorter. */
    ModelCards(URI endpoint, boolean offline, Supplier<String> token, Path file, Clock clock, PrintStream err, Duration timeout) {
        this.endpoint = endpoint;
        this.offline = offline;
        this.token = token;
        this.file = file;
        this.clock = clock;
        this.err = err;
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(timeout).build();
        load();
    }

    /**
     * A repo's description as the page shows it: {@code text} (null for a card with no prose, or one not read) and,
     * when it couldn't be read, {@code problem}, in words.
     */
    record Described(String text, String problem) {}

    /**
     * {@code repo}'s summary, kept or read now (and kept, unless the read failed); a read that failed less than
     * {@link #RETRY_AFTER} ago isn't tried again, unless {@code again} (a download of the model just completed, so the
     * Hub can be reached).
     */
    Described describe(String repo, boolean again) {
        String k = repo.toLowerCase(Locale.ROOT);
        synchronized (lock) {
            if (kept.containsKey(k)) return new Described(kept.get(k), null);
            Failed f = failed.get(k);
            if (!again && f != null && clock.instant().isBefore(f.at().plus(RETRY_AFTER))) return new Described(null, f.problem());
        }
        Read read = read(repo);
        if (read.problem() != null) {
            synchronized (lock) { failed.put(k, new Failed(read.problem(), clock.instant())); }
            return new Described(null, read.problem());
        }
        keep(k, read.summary());
        return new Described(read.summary(), null);
    }

    /** A read that failed: why, and when. */
    private record Failed(String problem, Instant at) {}

    /** Whether {@code repo}'s summary, or that its card has none, is kept. */
    boolean kept(String repo) {
        synchronized (lock) { return kept.containsKey(repo.toLowerCase(Locale.ROOT)); }
    }

    /** The repo's page on the Hub, which the description links to: at the Hub's address, else huggingface.co's. */
    String url(String repo) { return (endpoint != null ? endpoint : URI.create("https://huggingface.co")) + "/" + repo; }

    /** A card as read: its summary (null for none), or why it couldn't be read. */
    private record Read(String summary, String problem) {}

    /**
     * {@code repo}'s card, read on a thread of its own and waited for at most {@link #TIMEOUT} in all: each request's
     * timeout bounds its wait for an answer, but not a body that arrives a byte at a time, nor the redirects together.
     * One given up on is interrupted, which stops its read.
     */
    private Read read(String repo) {
        if (offline) return new Read(null, "HF_HUB_OFFLINE is set, so Studio doesn't ask Hugging Face for " + repo + "'s card.");
        if (endpoint == null) return new Read(null, "the Hub's address (HF_ENDPOINT) isn't usable, so " + repo + "'s card can't be read");
        var reading = new FutureTask<>(() -> fetch(repo));
        Thread.ofVirtual().name("fornax-studio-card-read").start(reading);
        try {
            return reading.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            reading.cancel(true);
            return timedOut(repo);
        } catch (InterruptedException e) {
            reading.cancel(true);
            Thread.currentThread().interrupt();
            return new Read(null, repo + "'s card couldn't be read: Studio stopped waiting for Hugging Face.");
        } catch (ExecutionException e) {   // fetch answers every failure it expects: this one, it names
            return new Read(null, repo + "'s card couldn't be read: " + e.getCause());
        }
    }

    private Read timedOut(String repo) {
        return new Read(null, repo + "'s card couldn't be read: Hugging Face didn't answer within " + timeout.toSeconds()
                + " seconds.");
    }

    private Read fetch(String repo) {
        URI at = URI.create(endpoint + "/" + repo + "/resolve/main/README.md");
        try {
            for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                var b = HttpRequest.newBuilder(at).header("User-Agent", "fornax").timeout(timeout).GET();
                String t = token.get();
                if (t != null && sameOrigin(at, endpoint)) b.header("Authorization", "Bearer " + t);
                HttpResponse<InputStream> r = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
                try (InputStream in = r.body()) {   // closing it unread, or read to the cap, drops the rest
                    int status = r.statusCode();
                    if (status == 200)
                        return new Read(summary(new String(in.readNBytes(MAX_README_BYTES), StandardCharsets.UTF_8)), null);
                    var location = r.headers().firstValue("Location");
                    if (status / 100 == 3 && location.isPresent()) {
                        at = at.resolve(location.get());
                        continue;
                    }
                    return new Read(null, refused(repo, status));
                }
            }
            return new Read(null, "Hugging Face redirected " + repo + "'s card too many times for Studio to read it.");
        } catch (HttpTimeoutException e) {
            return timedOut(repo);
        } catch (IOException | IllegalArgumentException e) {
            return new Read(null, repo + "'s card couldn't be read: Hugging Face can't be reached (offline?).");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Read(null, repo + "'s card couldn't be read: Studio stopped waiting for Hugging Face.");
        }
    }

    /** The Hub's refusal of a card, in words. */
    private static String refused(String repo, int status) {
        return switch (status) {
            case 401, 403 -> "Hugging Face refused " + repo + "'s card (HTTP " + status + "): a gated or private repo needs"
                    + " a token that can read it.";
            case 404 -> "Hugging Face has no card for " + repo + " (HTTP 404).";
            default -> repo + "'s card couldn't be read: Hugging Face answered HTTP " + status + ".";
        };
    }

    private static boolean sameOrigin(URI a, URI b) {
        return a.getScheme().equalsIgnoreCase(b.getScheme()) && a.getHost() != null && a.getHost().equalsIgnoreCase(b.getHost())
                && a.getPort() == b.getPort();
    }

    // ---- what is kept ----

    private void keep(String repo, String summary) {
        synchronized (lock) {
            kept.put(repo, summary);
            if (file == null) return;
            Map<String, Object> all = new LinkedHashMap<>();
            kept.forEach((r, text) -> all.put(r, Json.obj("text", text)));
            try { MemorySetting.writeWhole(file, all); }
            catch (IOException e) {
                err.println("[fornax-studio] WARN: " + file + " can't be written, so " + repo + "'s description is kept until"
                        + " Studio stops: " + e.getMessage());
            }
        }
    }

    /** What the file keeps; one that can't be read is warned about and started afresh, never fatal. */
    private void load() {
        if (file == null || !Files.exists(file)) return;
        try {
            Json.object(Files.readString(file)).forEach((repo, v) -> {
                if (v instanceof Map<?, ?> m && (m.get("text") == null || m.get("text") instanceof String))
                    kept.put(repo.toLowerCase(Locale.ROOT), (String) m.get("text"));
            });
        } catch (IOException | RuntimeException e) {
            err.println("[fornax-studio] WARN: " + file + " can't be read, so the model descriptions are read again: " + e.getMessage());
        }
    }

    // ---- a card's summary ----

    private static final Pattern FENCE = Pattern.compile("^\\s{0,3}(```|~~~).*");
    private static final Pattern HTML_OPEN = Pattern.compile("^\\s*<([A-Za-z][A-Za-z0-9-]*)\\b.*");
    private static final Pattern IMAGE = Pattern.compile("!\\[[^\\]]*]\\([^)]*\\)");
    private static final Pattern LINKED_IMAGE = Pattern.compile("\\[\\s*!\\[[^\\]]*]\\([^)]*\\)\\s*]\\([^)]*\\)");
    private static final Pattern LINK = Pattern.compile("\\[([^\\]]*)]\\([^)]*\\)");
    private static final Pattern REF_LINK = Pattern.compile("\\[([^\\]]+)]\\[[^\\]]*]");
    private static final Pattern AUTOLINK = Pattern.compile("<(https?://[^>\\s]+)>");
    private static final Pattern TAG = Pattern.compile("</?[A-Za-z][^>]*>");
    private static final Pattern STRONG = Pattern.compile("(\\*\\*|__)(.+?)\\1");
    private static final Pattern EM = Pattern.compile("(?<![\\w*])([*_])(?!\\s)(.+?)(?<!\\s)\\1(?![\\w*])");
    private static final Pattern CODE = Pattern.compile("`([^`]*)`");
    private static final Pattern LIST = Pattern.compile("^\\s*([-*+]|\\d+[.)])\\s+.*");
    private static final Pattern RULE = Pattern.compile("^\\s*([-*_=]\\s*){3,}$");
    private static final Pattern SENTENCE_END = Pattern.compile("[.!?][\"')\\]]*(?=\\s|$)");
    /** A paragraph is prose with at least this many words: a short line is a label, a caption or a pseudo-heading. */
    private static final int MIN_WORDS = 6;

    /**
     * The card's summary: the first paragraph of prose in {@code readme} after its YAML front matter, in plain text, cut
     * at a sentence boundary to about {@link #MAX_SUMMARY} characters; null for a card with none. Headings, images,
     * badges, HTML blocks, tables, code, lists, quotes and lines of links alone are passed over; emphasis and links are
     * made plain text, a link keeping its words.
     */
    static String summary(String readme) {
        if (readme.indexOf('\0') >= 0) return null;   // not text: a binary file named README.md
        List<String> lines = frontMatterRemoved(readme.replace("\r\n", "\n").replace('\r', '\n').replace("﻿", ""));
        List<String> paragraph = new ArrayList<>();
        String fence = null, html = null;
        boolean comment = false;
        for (int i = 0; i <= lines.size(); i++) {
            String line = i < lines.size() ? lines.get(i) : "";
            if (fence != null) {   // inside a code fence, to its close
                if (line.strip().startsWith(fence)) fence = null;
                continue;
            }
            if (comment) {
                if (line.contains("-->")) comment = false;
                continue;
            }
            if (html != null) {   // inside an HTML block, to its closing tag
                if (line.toLowerCase(Locale.ROOT).contains("</" + html + ">")) html = null;
                continue;
            }
            if (line.isBlank() || FENCE.matcher(line).matches()) {
                String prose = prose(paragraph);
                if (prose != null) return cut(prose);
                paragraph.clear();
                if (!line.isBlank()) fence = line.strip().substring(0, 3);
                continue;
            }
            if (paragraph.isEmpty()) {   // what starts a block decides whether it is prose
                if (line.strip().startsWith("<!--")) {
                    comment = !line.contains("-->");
                    continue;
                }
                Matcher open = HTML_OPEN.matcher(line);
                if (open.matches() && !open.group(1).equalsIgnoreCase("a") && !open.group(1).equalsIgnoreCase("img")) {
                    String tag = open.group(1).toLowerCase(Locale.ROOT);
                    if (!line.toLowerCase(Locale.ROOT).contains("</" + tag + ">") && !line.strip().endsWith("/>")) html = tag;
                    paragraph.add("<");   // marks the block as HTML, passed over at its end
                    continue;
                }
            }
            paragraph.add(line.length() <= MAX_LINE ? line : cutLine(line));
        }
        return null;
    }

    /** A line longer than {@link #MAX_LINE} cut at its last space within it, so a line of badges stays whole ones. */
    private static String cutLine(String line) {
        int space = line.lastIndexOf(' ', MAX_LINE);
        return line.substring(0, space > 0 ? space : MAX_LINE);
    }

    /** The lines after the YAML front matter ({@code ---} to {@code ---} or {@code ...}), or all of them where it has none. */
    private static List<String> frontMatterRemoved(String text) {
        List<String> lines = List.of(text.split("\n", -1));
        int first = 0;
        while (first < lines.size() && lines.get(first).isBlank()) first++;
        if (first < lines.size() && lines.get(first).strip().equals("---")) {
            for (int i = first + 1; i < lines.size(); i++) {
                String l = lines.get(i).strip();
                if (l.equals("---") || l.equals("...")) return lines.subList(i + 1, lines.size());
            }
        }
        return lines;
    }

    /** A paragraph's prose in plain text, or null where it is no prose: a heading, a table, a list, badges, links. */
    private static String prose(List<String> paragraph) {
        if (paragraph.isEmpty()) return null;
        String start = paragraph.getFirst().strip();
        if (start.equals("<") || start.startsWith("#") || start.startsWith(">") || start.startsWith("|")
                || LIST.matcher(start).matches() || RULE.matcher(start).matches()) return null;
        if (paragraph.size() > 1 && RULE.matcher(paragraph.getLast()).matches()) return null;   // a setext heading
        if (paragraph.stream().anyMatch(l -> l.strip().startsWith("|") || l.matches("^\\s*\\|?\\s*:?-{3,}:?\\s*\\|.*")))
            return null;   // a table
        List<String> kept = new ArrayList<>();
        for (String line : paragraph) {
            String plain = plain(line);
            if (plain.isEmpty() || onlyLinks(line)) continue;   // a line of badges, images or links alone
            kept.add(plain);
        }
        String text = String.join(" ", kept).replaceAll("\\s+", " ").strip();
        return text.split(" ").length >= MIN_WORDS ? text : null;
    }

    /** Whether a line is links and images alone, with nothing between them but separators. */
    private static boolean onlyLinks(String line) {
        String rest = LINK.matcher(IMAGE.matcher(LINKED_IMAGE.matcher(line).replaceAll("")).replaceAll("")).replaceAll("");
        rest = AUTOLINK.matcher(TAG.matcher(rest).replaceAll("")).replaceAll("");
        return rest.replaceAll("[\\s|•·,;:/\\-–—*_]", "").isEmpty();
    }

    /** A line of Markdown as plain text: no images or tags, links as their words, no emphasis or code marks. */
    static String plain(String line) {
        String s = LINKED_IMAGE.matcher(line).replaceAll("");
        s = IMAGE.matcher(s).replaceAll("");
        s = LINK.matcher(s).replaceAll("$1");
        s = REF_LINK.matcher(s).replaceAll("$1");
        s = AUTOLINK.matcher(s).replaceAll("$1");
        s = TAG.matcher(s).replaceAll("");
        s = CODE.matcher(s).replaceAll("$1");
        s = STRONG.matcher(s).replaceAll("$2");
        s = EM.matcher(s).replaceAll("$2");
        s = s.replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
                .replace("&amp;", "&");
        return s.replaceAll("\\s+", " ").strip();
    }

    /**
     * {@code text} cut to about {@link #MAX_SUMMARY} characters: at the end of the last sentence within it, else (a
     * sentence longer than that) at the last word, with an ellipsis.
     */
    static String cut(String text) {
        if (text.length() <= MAX_SUMMARY) return text;
        int end = -1;
        Matcher m = SENTENCE_END.matcher(text);
        while (m.find() && m.end() <= MAX_SUMMARY) end = m.end();
        if (end > 0) return text.substring(0, end);
        int space = text.lastIndexOf(' ', MAX_SUMMARY);
        return text.substring(0, space > 0 ? space : MAX_SUMMARY).stripTrailing() + "…";
    }
}
