package org.fornax4j.studio;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.fornax4j.api.internal.ChatAssembly;
import org.fornax4j.http.TestHttpServers;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A Fornax4j Server's routes as fornax-api's client calls them, answered from what a test sets: {@code /health},
 * {@code /v1/models} (and one model's), {@code /v1/chat/completions} streamed, with the server's load comments
 * ({@link ChatAssembly}'s, so the wire is the client's own), and the download route ({@code POST} and {@code DELETE
 * /v1/models/{id}/download}), whose downloads the test moves on ({@link #downloading}), and the model routes ({@code POST
 * /v1/models/{id}/load}, {@code /unload}, {@code /pin}, {@code DELETE .../pin}), which move a model in {@link #loaded} and
 * {@link #pinned}; and the routes fornax-api's typed calls take for images, songs and transcription
 * ({@code POST /v1/images/generations}, {@code /v1/images/edits}, {@code /v1/audio/songs} and
 * {@code /v1/audio/transcriptions}), answered in fornax-server's shapes ({@link #work}); and a video job's routes
 * ({@code POST /v1/videos}, its {@code GET}, {@code DELETE} and {@code /content}: {@link #video}), polled through the
 * replies a test queues. It records the chats, model routes and that work it was asked, and counts every request.
 */
final class StubFornaxServer implements AutoCloseable {
    /** What it serves: each model's name and traits, as {@code /v1/models} lists them. */
    volatile Map<String, List<String>> served = Map.of("qwen3-0.6b", List.of("chat"));
    /** A model's {@code kind}, as {@code /v1/models} lists it, by its name; none listed for one absent (an older server). */
    volatile Map<String, String> kinds = Map.of();
    /** The key every request needs, or null for none; a wrong one is a 401, with this error message. */
    volatile String key;
    static final String REFUSAL = "a valid API key is required (Authorization: Bearer <key>) SERVER-SAID";
    /** Whether a chat is refused (a 401) though the model list isn't: a key revoked mid-session. */
    volatile boolean refuseChats;
    /** Whether a chat, or the model list, fails (a 500), with this message. */
    volatile boolean failChats, failList;
    static final String FAILURE = "the server ran out of memory";
    /** A chat's answer in place of the model's, with {@link #chatBody}: its status, or 0 for the model's answer. */
    volatile int chatStatus;
    volatile String chatBody;
    /** Whether the model list hangs, until the stub is closed: a server that took the connection and answers nothing. */
    volatile boolean hangList;
    /**
     * Whether the model list's answer (with {@link #listStatus}) begins at once and then trickles, a byte at a time,
     * until the stub is closed or the client hangs up, which counts {@link #hungUpOn} down.
     */
    volatile boolean trickleList;
    final CountDownLatch hungUpOn = new CountDownLatch(1);
    /** The model list's body (a 200) in place of {@link #served}'s, for a server that answers with something else. */
    volatile String listBody;
    /** The model list's status with {@link #listBody} (or no body), and its {@code Location}, or null for none. */
    volatile int listStatus = 200;
    volatile String listLocation;
    private final CountDownLatch closing = new CountDownLatch(1);
    /** The next chat loads its model first, taking this long, as the server's comments say. */
    volatile Duration coldLoad;
    volatile List<String> pieces = List.of("Hel", "lo", "!");
    /** The first chat's tool calls (the round that calls them), as OpenAI's stream has them, or null for none. */
    volatile String toolCalls;
    final List<Map<String, Object>> chats = new CopyOnWriteArrayList<>();
    final AtomicInteger requests = new AtomicInteger();
    /** Every request's path, as sent (not decoded), in order. */
    final List<String> paths = new CopyOnWriteArrayList<>();
    /** Every request's {@code Authorization}, or null for none, in the same order. */
    final List<String> auths = new CopyOnWriteArrayList<>();
    /** {@code /health}'s body, or null for a server without one (a 404). */
    volatile String health = "{\"status\": \"ok\", \"load\": \"on-request\", \"downloads\": true, \"context_sizes\": true}";
    /** Downloads under way, by model: the bytes it has and needs. A test moves them on, or ends them ({@link #finish}). */
    final Map<String, long[]> downloading = new java.util.concurrent.ConcurrentHashMap<>();
    /** A model's last download failure, as its listing gives it: {@code {"code", "message"}}. */
    final Map<String, Map<String, Object>> downloadErrors = new java.util.concurrent.ConcurrentHashMap<>();
    /** The download route's refusal in place of a download: its status, and {@link #downloadBody}; 0 for none. */
    volatile int downloadStatus;
    volatile String downloadBody;
    /** The ids of each download route's request, as decoded, in order: "POST id" or "DELETE id". */
    final List<String> downloads = new CopyOnWriteArrayList<>();
    /**
     * Held until counted down before the next download {@code POST} answers, when set, once the download has started
     * here (or once it is refused, with {@link #downloadStatus}): a server that has acted on the request but whose
     * answer is slow (#1217). Only that one {@code POST} waits.
     */
    final AtomicReference<CountDownLatch> downloadGate = new AtomicReference<>();
    /** Held, as {@link #downloadGate} is, before the next download {@code DELETE} is acted on and answered. */
    final AtomicReference<CountDownLatch> cancelGate = new AtomicReference<>();
    /** The download route's refusal of a {@code DELETE} in place of stopping the download: its status; 0 for none. */
    volatile int cancelStatus;
    /** Counted down as each download route's request arrives, after it is recorded in {@link #downloads}. */
    volatile CountDownLatch downloadAsked = new CountDownLatch(0);
    /** The models loaded, and those pinned, as the listing gives them; the model routes change them. */
    final java.util.Set<String> loaded = java.util.concurrent.ConcurrentHashMap.newKeySet();
    final java.util.Set<String> pinned = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** What a model holds of the server's memory while loaded, listed as {@code resident_bytes}; none listed for one absent. */
    final Map<String, Long> resident = new java.util.concurrent.ConcurrentHashMap<>();
    /** Where a model runs while loaded, listed as {@code runs_on}; none listed for one absent, or not loaded. */
    final Map<String, String> runsOn = new java.util.concurrent.ConcurrentHashMap<>();
    /** The model routes' refusal in place of the action, and the estimate's: its status, and {@link #manageBody}; 0 for none. */
    volatile int manageStatus;
    volatile String manageBody;
    /** Held until counted down before a model route answers, when set: a load that takes its time. */
    volatile CountDownLatch manageGate;
    /** Whether the model routes hang up without an answer, once they have the request: a server lost mid-load. */
    volatile boolean dropManage;
    /** Each model route's request, as decoded, in order: "load id", "unload id", "pin id" or "unpin id". */
    final List<String> manages = new CopyOnWriteArrayList<>();
    /** Each model route's {@code context_length}, in order, 0 where it gave none. */
    final List<Integer> manageContexts = new CopyOnWriteArrayList<>();
    /** A chat model's trained window, as the listing gives it; a load past it is a 400 {@code context_too_large}. */
    volatile int window = 40960;
    /** What a load without a size gives a chat model, as the listing gives it while it isn't loaded. */
    volatile int defaultContext = 8192;
    /** The context each loaded model was loaded with. */
    final Map<String, Integer> contexts = new java.util.concurrent.ConcurrentHashMap<>();
    /** The budget, and what of it is free, as an estimate gives them: a size whose memory is past it won't fit. */
    volatile long budgetBytes = 24L << 30, availableBytes = 6L << 30;
    /** The pin cap, and what the other pinned models hold of it, as an estimate gives them: a pin past it won't be let in. */
    volatile long pinCapBytes = 12L << 30, pinnedBytes = 0;
    /** Each estimate asked, its sizes. */
    final List<List<Integer>> estimates = new CopyOnWriteArrayList<>();

    /**
     * Each image, edit, song and transcription request, in order, as the server reads it: the route's path under
     * {@code "path"}, a JSON body's fields, or a form's fields with {@code "images"} (an edit's image files, each
     * {@code "WIDTHxHEIGHT"}) or {@code "file"} (a transcription's WAV: {@code {"sampleRate", "frames"}}).
     */
    final List<Map<String, Object>> work = new CopyOnWriteArrayList<>();
    /** Those routes' refusal in place of the work: its status, and {@link #workBody}; 0 for none. */
    volatile int workStatus;
    volatile String workBody;
    /** Whether those routes' answer trickles ({@link #trickle}): work that takes its time, which a client may hang up on. */
    volatile boolean trickleWork;
    /** Whether those routes hang up without an answer: a server lost mid-request. */
    volatile boolean dropWork;
    /** A transcription's text, as the model heard it (the server strips it). */
    volatile String heard = " Hello there.";
    /** Whether a transcription's model times what it hears (Whisper's), or gives text alone (Qwen3-ASR's). */
    volatile boolean timesWords = true;
    /** The stems a stems request is answered with, by name, in order: HTDemucs' by default. */
    volatile List<String> stemNames = List.of("drums", "bass", "other", "vocals");

    /** A video job's id, as fornax-server makes them. */
    static final String VIDEO_ID = "video_0123456789abcdef01234567";
    /**
     * Each GET of the video job's answer, in turn, as the fields of the job besides its clip's ({@link #videoJob}); the
     * last again once they run out. The POST answers {@code queued} first, at the line's second place.
     */
    final java.util.concurrent.ConcurrentLinkedQueue<String> videoPolls = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private volatile String lastVideoPoll = "\"status\":\"in_progress\",\"phase\":\"generating\",\"progress\":0,\"step\":0,\"steps\":8,\"stage\":1";
    /** The POST's refusal in place of a job: its status, its body, and its {@code Retry-After} (or null); 0 for none. */
    volatile int videoStatus;
    volatile String videoBody, videoRetryAfter;
    /** The video job's routes asked, in order, as "METHOD path". */
    final List<String> videoAsks = new CopyOnWriteArrayList<>();
    /** The clip the job's content is: an mp4's first box and a little more. */
    static final byte[] MP4 = {0, 0, 0, 12, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm', 1, 2, 3};

    /** An estimate's memory for {@code n} tokens: the weights, a GB, and 64 KB a token of KV cache. */
    static long memory(int n) { return (1L << 30) + 65536L * n; }
    private final HttpServer http;

    StubFornaxServer() throws IOException { this(false); }

    /**
     * {@code concurrent}: each request answered on a thread of its own, so that one held doesn't hold the others; else one
     * at a time. Either way off the server's dispatcher thread, which {@link #close} joins with no timeout (#1290).
     */
    StubFornaxServer(boolean concurrent) throws IOException {
        http = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        http.createContext("/", this::handle);   // every path, so that a request anywhere is counted
        http.setExecutor(concurrent ? java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()
                : java.util.concurrent.Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().factory()));
        http.start();
    }

    String url() { return "http://127.0.0.1:" + http.getAddress().getPort(); }

    /**
     * The token it proves it holds, as a run of the shared server does: each challenge made with it
     * ({@code X-Desk-Challenge}, as discovery's stale check and fornax-api's follow-ups send) is answered on whatever
     * reply ({@code X-Desk-Attestation}). Null for none, as a server not shared. {@link #shareAs} sets it.
     */
    volatile String attests;

    /** How long discovery's challenge waits for its answer: a join that takes its time, as a start does. */
    volatile Duration challengeDelay = Duration.ZERO;

    /**
     * This stub as the shared server of the data directory {@code data}, with {@code token}: its key, and the token it
     * attests, written to the discovery file there as {@code fornax server} writes it, in folders only this user may
     * read, so that {@code SharedServer.connect} finds it and its challenge passes.
     */
    StubFornaxServer shareAs(java.nio.file.Path data, String token) throws IOException {
        key = token;
        attests = token;
        java.nio.file.Path file = org.fornax4j.api.ServerDiscovery.file(data);
        var ownerOnly = java.nio.file.attribute.PosixFilePermissions.fromString("rwx------");
        for (java.nio.file.Path d = file.getParent(); d != null && !d.equals(data.getParent()); d = d.getParent()) {
            java.nio.file.Files.createDirectories(d);
            java.nio.file.Files.setPosixFilePermissions(d, ownerOnly);
        }
        java.nio.file.Path tmp = file.resolveSibling("server.json.tmp");
        java.nio.file.Files.writeString(tmp, "{\"format\": 1, \"url\": \"" + url() + "\", \"port\": "
                + http.getAddress().getPort() + ", \"pid\": " + ProcessHandle.current().pid() + ", \"version\": "
                + "\"0.4.9\", \"token\": \"" + token + "\", \"started\": \"2026-12-24T00:00:00Z\"}");
        java.nio.file.Files.setPosixFilePermissions(tmp, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        java.nio.file.Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        return this;
    }

    /** {@code base64url(HMAC-SHA256(SHA-256(token), label + nonce))}, unpadded: discovery's challenge and answer. */
    private static String mac(String token, String label, String nonce) {
        try {
            byte[] k = java.security.MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            var hmac = javax.crypto.Mac.getInstance("HmacSHA256");
            hmac.init(new javax.crypto.spec.SecretKeySpec(k, "HmacSHA256"));
            return java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(hmac.doFinal((label + nonce).getBytes(StandardCharsets.US_ASCII)));
        } catch (java.security.GeneralSecurityException e) {
            throw new AssertionError(e);
        }
    }

    /** Answers a challenge made with {@link #attests} on this reply, as a shared server answers on every reply. */
    private void attest(HttpExchange ex) {
        String token = attests, challenge = ex.getRequestHeaders().getFirst("X-Desk-Challenge");
        if (token == null || challenge == null) return;
        int dot = challenge.indexOf('.');
        if (dot < 0) return;
        String nonce = challenge.substring(0, dot);
        if (mac(token, "fornax-challenge.v1.", nonce).equals(challenge.substring(dot + 1)))
            ex.getResponseHeaders().set("X-Desk-Attestation", mac(token, "fornax-attest.v1.", nonce));
    }

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            requests.incrementAndGet();
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            auths.add(auth);
            paths.add(ex.getRequestURI().getRawPath());
            if (auth == null && ex.getRequestHeaders().getFirst("X-Desk-Challenge") != null
                    && !challengeDelay.isZero()) {
                try { Thread.sleep(challengeDelay); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
            attest(ex);
            String path = ex.getRequestURI().getPath();
            boolean chat = path.equals("/v1/chat/completions");
            if (key != null && !("Bearer " + key).equals(auth) || chat && refuseChats) {
                send(ex, 401, "{\"error\": {\"message\": \"" + REFUSAL + "\", \"type\": \"invalid_request_error\"}}");
                return;
            }
            if (path.equals("/health")) {
                if (health == null) send(ex, 404, "{\"error\": {\"message\": \"no route\"}}");
                else send(ex, 200, health);
                return;
            }
            String raw = ex.getRequestURI().getRawPath();
            if (raw.startsWith("/v1/models/") && raw.endsWith("/estimate") && ex.getRequestMethod().equals("GET")) {
                estimate(ex, java.net.URLDecoder.decode(raw.substring("/v1/models/".length(), raw.length() - "/estimate".length()),
                        StandardCharsets.UTF_8));
                return;
            }
            if (raw.startsWith("/v1/models/") && raw.endsWith("/download")) {
                download(ex, java.net.URLDecoder.decode(raw.substring("/v1/models/".length(), raw.length() - "/download".length()),
                        StandardCharsets.UTF_8));
                return;
            }
            String action = action(ex.getRequestMethod(), raw);
            if (action != null) {
                manage(ex, action, java.net.URLDecoder.decode(raw.substring("/v1/models/".length(), raw.lastIndexOf('/')),
                        StandardCharsets.UTF_8));
                return;
            }
            if (path.equals("/v1/videos") || path.startsWith("/v1/videos/")) {
                video(ex, path);
                return;
            }
            if (WORK.contains(path) && ex.getRequestMethod().equals("POST")) {
                work(ex, path);
                return;
            }
            if (chat && chatStatus != 0) {
                send(ex, chatStatus, chatBody);
                return;
            }
            if (chat && failChats || path.equals("/v1/models") && failList) {
                send(ex, 500, "{\"error\": {\"message\": \"" + FAILURE + "\", \"type\": \"server_error\"}}");
                return;
            }
            if (path.equals("/v1/models") && trickleList) {
                trickle(ex, listStatus, "{\"data\": [");
            } else if (path.equals("/v1/models") && hangList) {
                try { closing.await(30, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            } else if (path.equals("/v1/models") && (listBody != null || listStatus != 200)) {
                if (listLocation != null) ex.getResponseHeaders().set("Location", listLocation);
                send(ex, listStatus, listBody == null ? "" : listBody);
            } else if (path.equals("/v1/models")) {
                List<Object> data = new ArrayList<>();
                served.forEach((id, caps) -> { if (!downloading.containsKey(id)) data.add(listed(id)); });
                downloading.keySet().forEach(id -> data.add(listed(id)));
                // a failed download stays listed, with its error, until its next one, as the server lists it
                downloadErrors.keySet().forEach(id -> { if (!served.containsKey(id) && !downloading.containsKey(id)) data.add(listed(id)); });
                send(ex, 200, Json.write(Json.obj("object", "list", "data", data)));
            } else if (path.startsWith("/v1/models/")) {
                String id = java.net.URLDecoder.decode(raw.substring("/v1/models/".length()), StandardCharsets.UTF_8);
                if (served.get(id) == null && !downloading.containsKey(id) && !downloadErrors.containsKey(id))
                    send(ex, 404, "{\"error\": {\"message\": \"no model " + id + "\", \"code\": \"model_not_found\"}}");
                else send(ex, 200, Json.write(listed(id)));
            } else if (chat) {
                chat(ex, Json.object(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            } else {
                send(ex, 404, "{\"error\": {\"message\": \"no route\"}}");
            }
        }
    }

    /** A model as the listing gives it: downloading with its bytes, or with its last download's error, or served. */
    private Map<String, Object> listed(String id) {
        long[] d = downloading.get(id);
        Map<String, Object> state = d != null
                ? Json.obj("status", "downloading", "progress", d[1] > 0 ? (double) d[0] / d[1] : 0.0, "downloaded_bytes", d[0], "total_bytes", d[1])
                : downloadErrors.containsKey(id) ? Json.obj("status", "not_loaded", "error", downloadErrors.get(id))
                : Json.obj("status", loaded.contains(id) ? "loaded" : "not_loaded");
        var out = Json.obj("id", id, "object", "model", "capabilities", served.getOrDefault(id, List.of("chat")), "state", state,
                "pinned", pinned.contains(id));
        if (served.getOrDefault(id, List.of("chat")).contains("chat")) {
            out.put("context_length", contexts.getOrDefault(id, Math.min(defaultContext, window)));
            out.put("max_context_length", window);
        }
        if (resident.containsKey(id)) out.put("resident_bytes", loaded.contains(id) ? resident.get(id) : 0L);
        if (kinds.containsKey(id)) out.put("kind", kinds.get(id));
        if (runsOn.containsKey(id) && loaded.contains(id)) out.put("runs_on", runsOn.get(id));
        return out;
    }

    /** The model route a request is, or null: "load", "unload", "pin" (POST) or "unpin" (DELETE .../pin). */
    private static String action(String method, String raw) {
        if (!raw.startsWith("/v1/models/")) return null;
        String last = raw.substring(raw.lastIndexOf('/') + 1);
        return switch (method + " " + last) {
            case "POST load" -> "load";
            case "POST unload" -> "unload";
            case "POST pin" -> "pin";
            case "DELETE pin" -> "unpin";
            default -> null;
        };
    }

    /** A model route: a refusal the test set, a 404 for a model not served, else the action, answered with the model. */
    private void manage(HttpExchange ex, String action, String id) throws IOException {
        manages.add(action + " " + id);
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        int asked = body.isBlank() ? 0 : (int) Json.num(Json.object(body), "context_length", 0);
        manageContexts.add(asked);
        CountDownLatch gate = manageGate;
        if (gate != null) {
            try { gate.await(30, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        if (dropManage) {
            ex.close();
            return;
        }
        if (manageStatus != 0) {
            send(ex, manageStatus, manageBody);
            return;
        }
        if (!served.containsKey(id)) {
            send(ex, 404, "{\"error\": {\"message\": \"no model " + id + "\", \"code\": \"model_not_found\"}}");
            return;
        }
        if (asked > 0 && !served.get(id).contains("chat")) {
            send(ex, 400, Json.write(Json.obj("error", Json.obj("message", id + " takes no context size", "code",
                    "context_length_unsupported", "param", "context_length"))));
            return;
        }
        if (asked > window) {
            send(ex, 400, Json.write(Json.obj("error", Json.obj("message", id + " was trained for at most " + window + " tokens",
                    "code", "context_too_large", "param", "context_length"), "max_context_length", window)));
            return;
        }
        if (asked > 0 && loaded.contains(id) && contexts.getOrDefault(id, defaultContext) != asked) {
            send(ex, 409, Json.write(Json.obj("error", Json.obj("message", id + " is loaded with " + contexts.getOrDefault(id, defaultContext)
                    + " tokens: unload it first", "code", "context_mismatch"), "id", id, "context_length", contexts.getOrDefault(id, defaultContext))));
            return;
        }
        if ((action.equals("load") || action.equals("pin")) && !loaded.contains(id) && memory(asked > 0 ? asked : defaultContext) > availableBytes) {
            send(ex, 409, Json.write(Json.obj("error", Json.obj("message", "no room for " + id, "code", "insufficient_memory"),
                    "needed_bytes", memory(asked > 0 ? asked : defaultContext), "available_bytes", availableBytes,
                    "budget_bytes", budgetBytes, "max_context_length", window)));
            return;
        }
        switch (action) {
            case "load" -> { if (loaded.add(id)) contexts.put(id, asked > 0 ? asked : defaultContext); }
            case "unload" -> { loaded.remove(id); pinned.remove(id); contexts.remove(id); }
            case "pin" -> { if (loaded.add(id)) contexts.put(id, asked > 0 ? asked : defaultContext); pinned.add(id); }
            default -> pinned.remove(id);
        }
        send(ex, 200, Json.write(listed(id)));
    }

    /** The estimate route: each {@code context_length} asked, its memory ({@link #memory}) weighed against what is free. */
    private void estimate(HttpExchange ex, String id) throws IOException {
        List<Integer> sizes = new ArrayList<>();
        String query = ex.getRequestURI().getRawQuery();
        for (String pair : query == null ? new String[0] : query.split("&"))
            if (pair.startsWith("context_length=")) sizes.add(Integer.parseInt(pair.substring("context_length=".length())));
        estimates.add(List.copyOf(sizes));
        if (manageStatus != 0) {
            send(ex, manageStatus, manageBody);
            return;
        }
        if (!served.containsKey(id)) {
            send(ex, 404, "{\"error\": {\"message\": \"no model " + id + "\", \"code\": \"model_not_found\"}}");
            return;
        }
        if (!served.get(id).contains("chat")) {
            send(ex, 400, Json.write(Json.obj("error", Json.obj("message", id + " takes no context size", "code",
                    "context_length_unsupported", "param", "context_length"))));
            return;
        }
        List<Object> out = new ArrayList<>();
        for (int n : sizes) {
            boolean tooLarge = n > window, fits = !tooLarge && memory(n) <= availableBytes;
            var e = Json.obj("context_length", n, "memory_bytes", memory(n), "fits", fits, "budget_bytes", budgetBytes,
                    "available_bytes", availableBytes);
            if (!fits) e.put("reason", tooLarge ? "context_too_large" : "insufficient_memory");
            // a pin checks the window, then the cap, then the budget, as a real one does
            boolean overCap = !tooLarge && pinnedBytes + memory(n) > pinCapBytes;
            e.put("pin_fits", fits && !overCap);
            if (tooLarge || overCap || !fits) e.put("pin_reason", tooLarge ? "context_too_large" : overCap ? "pin_cap_exceeded" : "insufficient_memory");
            e.put("pin_cap_bytes", pinCapBytes);
            e.put("pinned_bytes", pinnedBytes);
            out.add(e);
        }
        send(ex, 200, Json.write(out));
    }

    /** The download route: a refusal the test set, else a download started (or joined), or stopped. */
    private void download(HttpExchange ex, String id) throws IOException {
        String method = ex.getRequestMethod();
        downloads.add(method + " " + id);
        downloadAsked.countDown();
        if (method.equals("DELETE")) held(cancelGate);
        if (method.equals("DELETE") && cancelStatus != 0) {
            send(ex, cancelStatus, "{\"error\": {\"message\": \"the disk is busy\", \"type\": \"server_error\"}}");
        } else if (method.equals("DELETE")) {
            downloading.remove(id);
            send(ex, 200, Json.write(listed(id)));
        } else if (downloadStatus != 0) {
            held(downloadGate);
            send(ex, downloadStatus, downloadBody);
        } else if (served.containsKey(id) && !downloading.containsKey(id)) {
            send(ex, 200, Json.write(listed(id)));   // on disk already
        } else {
            downloadErrors.remove(id);
            downloading.putIfAbsent(id, new long[] {0, 1000});
            held(downloadGate);
            send(ex, 202, Json.write(listed(id)));
        }
    }

    /** Waits for {@code gate} ({@link #downloadGate} or {@link #cancelGate}), when set, and clears it. */
    private static void held(AtomicReference<CountDownLatch> held) {
        CountDownLatch gate = held.getAndSet(null);
        if (gate == null) return;
        try { gate.await(30, TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    /** Ends {@code id}'s download: done (served after), or failed with {@code code} and {@code message}. */
    void finish(String id, String code, String message) {
        if (code == null) {
            var s = new java.util.LinkedHashMap<>(served);
            s.put(id, List.of("chat"));
            served = s;
        } else {
            downloadErrors.put(id, Json.obj("code", code, "message", message));
        }
        downloading.remove(id);
    }

    /** What an upsampled image's {@code revised_prompt} starts with, before the request's prompt. */
    static final String REVISED = "(the server's upsampler) ";

    /** The routes {@link #work} answers. */
    private static final java.util.Set<String> WORK = java.util.Set.of("/v1/images/generations", "/v1/images/edits",
            "/v1/audio/songs", "/v1/audio/transcriptions", "/v1/audio/stems");

    /**
     * An image, edit, song, transcription or stems, answered as fornax-server's handlers answer (FornaxServer's
     * {@code images}, {@code edits}, {@code songs} and {@code transcriptions}): images as {@code {"created", "data":
     * [{"b64_json"}], "output_format": "png", "size"}}, black PNGs of the size asked (an edit's, by default, its first
     * image's); a song as {@code {"model", "response_format": "wav", "sample_rate", "channels": 2, "duration", "seed",
     * "audio"}}, a silent base64 WAV at 48 kHz of the duration asked, its seed the one asked or 42; a transcription,
     * asked as {@code verbose_json}, as {@code {"task", "language" (its English name), "duration", "text", "segments",
     * "words"}}, with no segments or words where it doesn't time them ({@link #timesWords}). Or the refusal a test set ({@link #workStatus}).
     */
    private void work(HttpExchange ex, String path) throws IOException {
        byte[] body = ex.getRequestBody().readAllBytes();
        boolean form = path.equals("/v1/images/edits") || path.equals("/v1/audio/transcriptions") || path.equals("/v1/audio/stems");
        Map<String, Object> req = form ? form(ex.getRequestHeaders().getFirst("Content-Type"), body)
                : Json.object(new String(body, StandardCharsets.UTF_8));
        req.put("path", path);
        work.add(req);
        if (workStatus != 0) {
            send(ex, workStatus, workBody);
            return;
        }
        if (trickleWork) {
            trickle(ex, 200, "{");
            return;
        }
        if (dropWork) {
            ex.close();
            return;
        }
        switch (path) {
            case "/v1/audio/songs" -> {
                int seconds = (int) Json.num(req, "duration", 30);
                long seed = Json.num(req, "seed", 42);
                var track = new org.fornax4j.api.Track(new float[seconds * 48000], new float[seconds * 48000], 48000);
                send(ex, 200, Json.write(Json.obj("model", req.get("model"), "response_format", "wav", "sample_rate", 48000L,
                        "channels", 2L, "duration", (double) seconds, "seed", seed,
                        "audio", java.util.Base64.getEncoder().encodeToString(track.wav()))));
            }
            case "/v1/audio/stems" -> {
                // fornax-server's stems answer: each stem, in the model's order, a silent base64 WAV at the song's rate and length
                @SuppressWarnings("unchecked") var file = (Map<String, Object>) req.get("file");
                int rate = (int) Json.num(file, "sampleRate", 44100), frames = (int) Json.num(file, "frames", 0);
                var stem = new org.fornax4j.api.Track(new float[frames], new float[frames], rate);
                String b64 = java.util.Base64.getEncoder().encodeToString(stem.wav());
                var stems = new java.util.LinkedHashMap<String, Object>();
                for (String name : stemNames) stems.put(name, b64);
                send(ex, 200, Json.write(Json.obj("model", req.get("model"), "sample_rate", (long) rate, "channels", 2L,
                        "stems", stems)));
            }
            case "/v1/audio/transcriptions" -> {
                @SuppressWarnings("unchecked") var file = (Map<String, Object>) req.get("file");
                double seconds = (double) Json.num(file, "frames", 0) / Json.num(file, "sampleRate", 16000);
                String text = heard.strip();
                var reply = Json.obj("task", "transcribe", "language", "english", "duration", seconds, "text", text);
                if (timesWords) {   // text alone has no segments or words, as fornax-server answers for Qwen3-ASR
                    reply.put("segments", List.of(Json.obj("id", 0L, "start", 0.0, "end", seconds, "text", text)));
                    reply.put("words", List.of(Json.obj("word", "Hello", "start", 0.0, "end", 0.5)));
                }
                send(ex, 200, Json.write(reply));
            }
            default -> {
                String size = (String) req.get("size");
                if (size == null) size = (String) Json.list(req, "images").getFirst();   // an edit's: its first image's
                int w = Integer.parseInt(size.substring(0, size.indexOf('x'))), h = Integer.parseInt(size.substring(size.indexOf('x') + 1));
                var png = new java.io.ByteArrayOutputStream();
                javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", png);
                List<Object> data = new ArrayList<>();
                // an upsampled request's images carry the caption drawn from, as fornax-server's do: the stub's own
                boolean upsampled = Boolean.TRUE.equals(req.get("upsample")) || "true".equals(req.get("upsample"));
                for (long i = 0; i < Json.num(req, "n", 1); i++) {
                    var image = Json.obj("b64_json", java.util.Base64.getEncoder().encodeToString(png.toByteArray()));
                    if (upsampled) image.put("revised_prompt", REVISED + req.get("prompt"));
                    data.add(image);
                }
                send(ex, 200, Json.write(Json.obj("created", 0L, "data", data, "output_format", "png", "size", w + "x" + h)));
            }
        }
    }

    /**
     * A video job's routes, as fornax-server's: the POST recorded in {@link #work} (its JSON fields, under its path) and
     * answered with the job queued, or the refusal a test set ({@link #videoStatus}); the job's GET with the next of
     * {@link #videoPolls}; its content with {@link #MP4}; and its DELETE as deleted. Every one recorded in
     * {@link #videoAsks}.
     */
    private void video(HttpExchange ex, String path) throws IOException {
        String method = ex.getRequestMethod();
        videoAsks.add(method + " " + path);
        String job = "/v1/videos/" + VIDEO_ID;
        if (method.equals("POST") && path.equals("/v1/videos")) {
            Map<String, Object> req = Json.object(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            req.put("path", path);
            work.add(req);
            if (videoStatus != 0) {
                if (videoRetryAfter != null) ex.getResponseHeaders().set("Retry-After", videoRetryAfter);
                send(ex, videoStatus, videoBody);
            } else {
                send(ex, 200, videoJob("\"status\":\"queued\",\"queue_position\":2"));
            }
        } else if (method.equals("GET") && path.equals(job)) {
            String next = videoPolls.poll();
            if (next != null) lastVideoPoll = next;
            send(ex, 200, videoJob(lastVideoPoll));
        } else if (method.equals("GET") && path.equals(job + "/content")) {
            ex.getResponseHeaders().set("Content-Type", "video/mp4");
            ex.sendResponseHeaders(200, MP4.length);
            ex.getResponseBody().write(MP4);
        } else if (method.equals("DELETE") && path.equals(job)) {
            send(ex, 200, "{\"id\":\"" + VIDEO_ID + "\",\"object\":\"video.deleted\",\"deleted\":true}");
        } else {
            send(ex, 404, "{\"error\": {\"message\": \"no video here\", \"code\": \"video_not_found\"}}");
        }
    }

    /** The job, as fornax-server gives it: the distilled set's, its clip 1344x896 of 9 frames, with {@code fields} besides. */
    static String videoJob(String fields) {
        return "{\"id\":\"" + VIDEO_ID + "\",\"object\":\"video\",\"model\":\"ltx-2.5-distilled\",\"size\":\"1344x896\","
                + "\"draft_size\":\"672x448\",\"frames\":9,\"fps\":24,\"seconds\":0.375,\"seed\":7,\"audio\":true,"
                + "\"stages\":2," + fields + "}";
    }

    /**
     * A {@code multipart/form-data} body's fields as strings (a number field as a number, as the server reads it), its
     * {@code image} files under {@code "images"} as each one's size, and its {@code file} under {@code "file"}: what
     * the test checks of them.
     */
    private static Map<String, Object> form(String contentType, byte[] body) throws IOException {
        String boundary = "--" + contentType.substring(contentType.indexOf("boundary=") + "boundary=".length());
        String all = new String(body, StandardCharsets.ISO_8859_1);   // one char a byte, so a file's bytes survive
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        List<Object> images = new ArrayList<>();
        for (String part : all.split(java.util.regex.Pattern.quote(boundary))) {
            int split = part.indexOf("\r\n\r\n");
            if (split < 0) continue;
            String head = part.substring(0, split);
            byte[] bytes = part.substring(split + 4, part.length() - 2).getBytes(StandardCharsets.ISO_8859_1);   // less its CRLF
            var name = java.util.regex.Pattern.compile("name=\"([^\"]*)\"").matcher(head);
            if (!name.find()) continue;
            if (name.group(1).equals("image")) {
                var img = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(bytes));
                images.add(img.getWidth() + "x" + img.getHeight());
            } else if (name.group(1).equals("file")) {
                var track = org.fornax4j.api.Track.of(bytes);
                out.put("file", Json.obj("sampleRate", (long) track.sampleRate(), "frames", (long) track.left().length));
            } else {
                String text = new String(bytes, StandardCharsets.UTF_8);
                out.put(name.group(1), text.matches("-?[0-9]+") ? (Object) Long.parseLong(text) : text);
            }
        }
        if (!images.isEmpty()) out.put("images", images);
        return out;
    }

    private void chat(HttpExchange ex, Map<String, Object> req) throws IOException {
        chats.add(req);
        ex.getResponseHeaders().set("Content-Type", "text/event-stream");
        ex.sendResponseHeaders(200, 0);
        try (OutputStream out = ex.getResponseBody()) {
            Duration load = coldLoad;
            coldLoad = null;
            if (load != null) {
                write(out, ": " + ChatAssembly.LOADING_COMMENT + "\n\n");
                write(out, ": " + ChatAssembly.loadedComment(load) + "\n\n");
            }
            String calls = toolCalls;
            toolCalls = null;
            if (calls != null) {
                write(out, "data: {\"choices\": [{\"index\": 0, \"delta\": {\"tool_calls\": " + calls + "}}]}\n\n");
                write(out, "data: {\"choices\": [{\"index\": 0, \"delta\": {}, \"finish_reason\": \"tool_calls\"}]}\n\n");
            } else {
                for (String p : pieces)
                    write(out, "data: " + Json.write(Json.obj("choices", List.of(Json.obj("index", 0L, "delta", Json.obj("content", p))))) + "\n\n");
                write(out, "data: {\"choices\": [{\"index\": 0, \"delta\": {}, \"finish_reason\": \"stop\"}]}\n\n");
            }
            write(out, "data: {\"choices\": [], \"usage\": {\"prompt_tokens\": 7, \"completion_tokens\": " + pieces.size() + "}}\n\n");
            write(out, "data: [DONE]\n\n");
        }
    }

    /**
     * An answer that begins at once ({@code start}) and then trickles, a byte at a time, until the stub is closed or the
     * client hangs up, which counts {@link #hungUpOn} down.
     */
    private void trickle(HttpExchange ex, int status, String start) throws IOException {
        ex.sendResponseHeaders(status, 0);
        try {
            OutputStream out = ex.getResponseBody();
            write(out, start);
            while (!closing.await(50, TimeUnit.MILLISECONDS)) write(out, " ");
        } catch (IOException hungUp) {
            hungUpOn.countDown();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void write(OutputStream out, String s) throws IOException {
        out.write(s.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, b.length);
        ex.getResponseBody().write(b);
    }

    @Override public void close() {
        closing.countDown();
        TestHttpServers.stop(http);
    }
}
