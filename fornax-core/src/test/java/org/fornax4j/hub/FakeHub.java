package org.fornax4j.hub;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A small Hugging Face Hub on localhost that answers as the real one does where Fornax relies on it: a HEAD on
 * {@code /<repo>/resolve/<rev>/<path>} with {@code X-Repo-Commit}, {@code X-Linked-Etag} and {@code X-Linked-Size} on a
 * redirect (302 to the CDN for LFS files, 307 for git files), 307 for a renamed repo, 401 with {@code X-Error-Code} for
 * a gated repo without the token, and a CDN on another port that honours {@code Range}. It can corrupt a file, drop a
 * transfer part way, and slow transfers down, and it records what it was asked for.
 * Public for the other modules' tests of downloads (the server's download route).
 */
public final class FakeHub implements AutoCloseable {
    public record File(String repo, String path, byte[] content, boolean lfs) {
        String etag() { return lfs ? hex("SHA-256", content) : hex("SHA-1", gitBlob(content)); }
    }

    private final HttpServer hub, cdn;
    private final Map<String, File> files = new ConcurrentHashMap<>();
    private final Map<String, File> byEtag = new ConcurrentHashMap<>();
    private final Map<String, String> renamed = new ConcurrentHashMap<>();
    private final Set<String> gated = ConcurrentHashMap.newKeySet();
    /** Each repo's card's front matter, as the Hub's API gives it ({@code cardData}): JSON, by repo. */
    private final Map<String, String> cardData = new ConcurrentHashMap<>();
    private final Set<String> corrupt = ConcurrentHashMap.newKeySet();
    private final Set<String> unlisted = ConcurrentHashMap.newKeySet();
    public final String token = "hf_test_token";

    /** Every Range header the CDN saw, as "etag bytes=N-". */
    final List<String> ranges = new CopyOnWriteArrayList<>();
    /** GETs of file contents, by etag. */
    final Map<String, AtomicInteger> gets = new ConcurrentHashMap<>();
    final AtomicInteger heads = new AtomicInteger();
    final AtomicLong bytesServed = new AtomicLong();
    /** Authorization headers that reached the CDN (there should be none). */
    final List<String> cdnAuth = new CopyOnWriteArrayList<>();
    /** The next transfer stops after this many bytes (once); 0 for none. */
    final AtomicLong dropNextAfter = new AtomicLong();
    /** Every CDN response ends after this many bytes (0: never), so the file never arrives. */
    volatile long dropEveryAfter;
    /** The CDN never sends past this byte of a file (0: no limit): a transfer that stops getting anywhere. */
    public volatile long stallAt;
    /** Responses end after these many bytes in turn, round and round (null: off), when no other drop applies. */
    volatile long[] dropCycle;
    private final AtomicInteger dropTurn = new AtomicInteger();
    /** A pause after each 16 KB sent, to make transfers slow enough to overlap or cancel. */
    public volatile long pauseMillis;
    /**
     * While set, the CDN holds each transfer after its first 16 KB until this is counted down (as {@link #close} does):
     * a download under way that neither ends nor fails until the test says, whatever the Hub does meanwhile.
     */
    public volatile CountDownLatch hold;
    /** Counted down once the CDN holds a transfer ({@link #hold}): the download is under way, past the Hub. */
    public final CountDownLatch held = new CountDownLatch(1);
    /** The CDN answers a Range request with the whole file (200), as a server without range support does. */
    volatile boolean ignoreRange;
    /** Sent as X-Repo-Commit instead of the real commit, as a broken or hostile mirror might; null for the real one. */
    volatile String commitHeader;
    /**
     * The Hub answers for a git file itself, 200 with {@code ETag} and {@code Content-Length} and no {@code X-Linked-*},
     * as huggingface.co does for small files, instead of redirecting to the CDN.
     */
    volatile boolean gitFilesDirect;
    /** The CDN sends bodies chunked, without a Content-Length. */
    volatile boolean chunked;

    public FakeHub() throws IOException {
        InetSocketAddress any = new InetSocketAddress(InetAddress.getLoopbackAddress(), 0);
        hub = HttpServer.create(any, 0);
        cdn = HttpServer.create(any, 0);
        hub.createContext("/", this::hub);
        cdn.createContext("/", this::cdn);
        hub.setExecutor(Executors.newCachedThreadPool());
        cdn.setExecutor(Executors.newCachedThreadPool());
        hub.start();
        cdn.start();
    }

    public URI endpoint() { return URI.create("http://127.0.0.1:" + hub.getAddress().getPort()); }

    public File add(String repo, String path, int size, boolean lfs) {
        byte[] b = new byte[size];
        new Random(repo.hashCode() * 31L + path.hashCode()).nextBytes(b);
        return add(repo, path, b, lfs);
    }

    public File add(String repo, String path, byte[] content, boolean lfs) {
        File f = new File(repo, path, content, lfs);
        files.put(repo + "/" + path, f);
        byEtag.put(f.etag(), f);
        return f;
    }

    public void gate(String repo) { gated.add(repo); }

    /** The Hub stops answering, as when the network goes down; its CDN still serves the transfers under way. */
    public void stopHub() { hub.stop(0); }

    /** The repo's file list (and with it its card) fails with a server error; its files are still served. */
    public void unlist(String repo) { unlisted.add(repo); }

    /** The front matter of the repo's card, as JSON, which its file list's answer gives as {@code cardData}. */
    public void cardData(String repo, String json) { cardData.put(repo, json); }

    void rename(String from, String to) { renamed.put(from, to); }

    public void corrupt(File f) { corrupt.add(f.etag()); }

    /** The commit the Hub names for every revision of {@code repo}. */
    public static String commit(String repo) { return hex("SHA-1", ("commit of " + repo).getBytes(StandardCharsets.UTF_8)); }

    int gets(File f) { AtomicInteger n = gets.get(f.etag()); return n == null ? 0 : n.get(); }

    /**
     * Whether every request for a file's bytes was a header's: a Range with an end (a download asks for all of a file,
     * or from where it stopped to the end). For the other modules' tests that nothing was downloaded.
     */
    public boolean onlyHeadersRead() {
        int all = gets.values().stream().mapToInt(AtomicInteger::get).sum();
        return ranges.stream().allMatch(r -> r.matches("[0-9a-f]+ bytes=0-\\d+")) && all == ranges.size();
    }

    /** Every request the Hub and its CDN have had, of any kind: none, where nothing may ask the Hub. */
    private final AtomicInteger requests = new AtomicInteger();

    /** How many requests the Hub and its CDN have had, of any kind (a listing, a HEAD, a file's bytes). */
    public int requests() { return requests.get(); }

    /** How many requests for a file's bytes, headers' included, the CDN has had. */
    public int contentRequests() { return gets.values().stream().mapToInt(AtomicInteger::get).sum(); }

    /** The queries of the Hub's model searches asked (/api/models?…), decoded, in order. */
    public final List<String> searches = new CopyOnWriteArrayList<>();
    /** The search's answer: its status and body; 200 with no repos until set. */
    public volatile int searchStatus = 200;
    public volatile String searchAnswer = "[]";
    /** Each search's Authorization header, "null" for none, in order. */
    public final List<String> searchAuth = new CopyOnWriteArrayList<>();

    // /api/models?filter=…: the Hub's model search, answered as set
    private void search(HttpExchange x) throws IOException {
        searchAuth.add(String.valueOf(x.getRequestHeaders().getFirst("Authorization")));
        searches.add(java.net.URLDecoder.decode(x.getRequestURI().getRawQuery() == null ? "" : x.getRequestURI().getRawQuery(), StandardCharsets.UTF_8));
        send(x, searchStatus, searchAnswer);
    }

    /** Requests for a repo's file list (/api/models/<repo>/revision/<rev>), as "repo@rev". */
    final List<String> listings = new CopyOnWriteArrayList<>();

    // /api/models/<org>/<name>/revision/<rev>: the repo's files, as the Hub's API lists them
    private void list(HttpExchange x) throws IOException {
        String[] seg = x.getRequestURI().getPath().split("/", 7);
        if (seg.length < 7 || !seg[5].equals("revision")) { send(x, 404, null); return; }
        String repo = seg[3] + "/" + seg[4], rev = seg[6];
        listings.add(repo + "@" + rev);
        if (unlisted.contains(repo)) { send(x, 500, "unavailable"); return; }
        var mine = files.values().stream().filter(f -> f.repo().equals(repo)).sorted(java.util.Comparator.comparing(File::path)).toList();
        if (mine.isEmpty()) { send(x, 404, "Repository not found"); return; }
        if (gated.contains(repo) && !("Bearer " + token).equals(x.getRequestHeaders().getFirst("Authorization"))) { send(x, 401, "gated"); return; }
        if (!rev.equals("main") && !rev.equals(commit(repo))) { send(x, 404, "Revision not found"); return; }
        // as the Hub's model info: whether it is gated ("manual", or false), and its card's front matter where it has one
        StringBuilder b = new StringBuilder("{\"sha\":\"" + commit(repo) + "\",\"gated\":" + (gated.contains(repo) ? "\"manual\"" : "false")
                + (cardData.containsKey(repo) ? ",\"cardData\":" + cardData.get(repo) : "") + ",\"siblings\":[");
        for (int i = 0; i < mine.size(); i++)
            b.append(i == 0 ? "" : ",").append("{\"rfilename\":").append(org.fornax4j.Json.quote(mine.get(i).path())).append(",\"size\":").append(mine.get(i).content().length)
                    // an LFS file's sha256, as the Hub's list gives it with blobs=true
                    .append(mine.get(i).lfs() ? ",\"lfs\":{\"sha256\":\"" + mine.get(i).etag() + "\",\"size\":" + mine.get(i).content().length + "}" : "")
                    .append('}');
        send(x, 200, b.append("]}").toString());
    }

    // /<org>/<name>/resolve/<rev>/<path>
    private void hub(HttpExchange x) throws IOException {
        try (x) {
            requests.incrementAndGet();
            if (x.getRequestURI().getPath().equals("/api/models")) { search(x); return; }
            if (x.getRequestURI().getPath().startsWith("/api/models/")) { list(x); return; }
            String[] seg = x.getRequestURI().getPath().split("/", 6);
            if (seg.length < 6 || !seg[3].equals("resolve")) { send(x, 404, null); return; }
            String repo = seg[1] + "/" + seg[2], rev = seg[4], path = seg[5];
            if (x.getRequestMethod().equals("HEAD")) heads.incrementAndGet();
            if (renamed.containsKey(repo)) {
                x.getResponseHeaders().set("Location", "/" + renamed.get(repo) + "/resolve/" + rev + "/" + path);
                send(x, 307, null);
                return;
            }
            boolean known = files.keySet().stream().anyMatch(k -> k.startsWith(repo + "/"));
            if (!known) { x.getResponseHeaders().set("X-Error-Code", "RepoNotFound"); send(x, 401, "Repository not found"); return; }
            if (gated.contains(repo) && !("Bearer " + token).equals(x.getRequestHeaders().getFirst("Authorization"))) {
                x.getResponseHeaders().set("X-Error-Code", "GatedRepo");
                x.getResponseHeaders().set("X-Error-Message", "Access to model " + repo + " is restricted.");
                send(x, 401, "gated");
                return;
            }
            if (!rev.equals("main") && !rev.equals(commit(repo))) { x.getResponseHeaders().set("X-Error-Code", "RevisionNotFound"); send(x, 404, null); return; }
            File f = files.get(repo + "/" + path);
            if (f == null) { x.getResponseHeaders().set("X-Error-Code", "EntryNotFound"); send(x, 404, null); return; }
            var h = x.getResponseHeaders();
            h.set("X-Repo-Commit", commitHeader != null ? commitHeader : commit(repo));
            if (gitFilesDirect && !f.lfs()) {
                h.set("ETag", "\"" + f.etag() + "\"");
                if (x.getRequestMethod().equals("HEAD")) {
                    h.set("Content-Length", String.valueOf(f.content().length));
                    x.sendResponseHeaders(200, -1);
                } else {
                    gets.computeIfAbsent(f.etag(), k -> new AtomicInteger()).incrementAndGet();
                    x.sendResponseHeaders(200, f.content().length);
                    x.getResponseBody().write(f.content());
                }
                return;
            }
            h.set("X-Linked-Etag", "\"" + f.etag() + "\"");
            h.set("X-Linked-Size", String.valueOf(f.content().length));
            h.set("Location", "http://127.0.0.1:" + cdn.getAddress().getPort() + "/" + (f.lfs() ? "cdn" : "raw") + "/" + f.etag());
            send(x, f.lfs() ? 302 : 307, null);
        }
    }

    private void cdn(HttpExchange x) throws IOException {
        try (x) {
            requests.incrementAndGet();
            String auth = x.getRequestHeaders().getFirst("Authorization");
            if (auth != null) cdnAuth.add(auth);
            String etag = x.getRequestURI().getPath().replaceFirst("^/(cdn|raw)/", "");
            File f = byEtag.get(etag);
            if (f == null) { send(x, 404, null); return; }
            gets.computeIfAbsent(etag, k -> new AtomicInteger()).incrementAndGet();
            byte[] content = f.content().clone();
            if (corrupt.contains(etag)) content[content.length / 2] ^= 0x5a;
            long from = 0;
            String range = x.getRequestHeaders().getFirst("Range");
            if (range != null) ranges.add(etag + " " + range);
            if (range != null && !ignoreRange) {
                from = Long.parseLong(range.replaceAll("bytes=(\\d+)-.*", "$1"));
                if (from >= content.length) { send(x, 416, null); return; }
                x.getResponseHeaders().set("Content-Range", "bytes " + from + "-" + (content.length - 1) + "/" + content.length);
            }
            x.getResponseHeaders().set("Accept-Ranges", "bytes");
            long length = content.length - from;
            x.sendResponseHeaders(range != null && !ignoreRange ? 206 : 200, chunked ? 0 : length);
            long drop = dropNextAfter.getAndSet(0);
            if (drop == 0) drop = dropEveryAfter;
            long[] cycle = dropCycle;
            if (drop == 0 && cycle != null) drop = cycle[dropTurn.getAndIncrement() % cycle.length];
            OutputStream out = x.getResponseBody();
            int pos = (int) from;
            long sent = 0;
            if (stallAt > 0) drop = drop > 0 ? Math.min(drop, Math.max(0, stallAt - from)) : Math.max(0, stallAt - from);
            if (stallAt > 0 && drop == 0) throw new IOException("stalled on purpose");
            while (pos < content.length) {
                int n = Math.min(16 * 1024, content.length - pos);
                if (drop > 0 && sent + n > drop) n = (int) (drop - sent);
                if (n > 0) {
                    out.write(content, pos, n);
                    out.flush();
                    pos += n;
                    sent += n;
                    bytesServed.addAndGet(n);
                }
                if (drop > 0 && sent >= drop) throw new IOException("dropped on purpose");   // closes the connection short
                if (pauseMillis > 0) try { Thread.sleep(pauseMillis); } catch (InterruptedException e) { return; }
                CountDownLatch h = hold;
                if (h != null) {
                    held.countDown();
                    try { h.await(); } catch (InterruptedException e) { return; }
                }
            }
        } catch (IOException e) {
            // the client went away (a cancel), or the drop above: either way the exchange is over
        }
    }

    private static void send(HttpExchange x, int code, String body) throws IOException {
        if (body == null || x.getRequestMethod().equals("HEAD")) { x.sendResponseHeaders(code, -1); return; }
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        x.sendResponseHeaders(code, b.length);
        x.getResponseBody().write(b);
    }

    static byte[] gitBlob(byte[] content) {
        byte[] head = ("blob " + content.length + "\0").getBytes(StandardCharsets.US_ASCII);
        byte[] all = new byte[head.length + content.length];
        System.arraycopy(head, 0, all, 0, head.length);
        System.arraycopy(content, 0, all, head.length, content.length);
        return all;
    }

    static String hex(String algorithm, byte[] b) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(b)); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    @Override public void close() {
        CountDownLatch h = hold;
        if (h != null) h.countDown();   // a held transfer goes on, to end as its client has gone
        hub.stop(0);
        cdn.stop(0);
    }
}
