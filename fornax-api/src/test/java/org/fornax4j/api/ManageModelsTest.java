package org.fornax4j.api;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link Fornax#load}, {@link Fornax#unload}, {@link Fornax#pin}, {@link Fornax#unpin} and the listing's state against
 * a stand-in Fornax4j Server, which answers each request with the reply a test set for it (its model routes' shapes),
 * and in-process through a stand-in local provider ({@link FakeProvider}). The contract both sides keep alike, on the
 * real server and pool, is fornax-server's {@code ModelsContract}.
 */
class ManageModelsTest {

    HttpServer server;
    URI url;
    /** Each request: "METHOD raw-path auth". */
    final List<String> requests = new CopyOnWriteArrayList<>();
    /** Each request's body, by "METHOD raw-path", where it had one. */
    final Map<String, String> bodies = new ConcurrentHashMap<>();
    /** The status and body to answer a request with, by "METHOD decoded-path". */
    final Map<String, String[]> replies = new ConcurrentHashMap<>();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // its handlers off the dispatcher thread, which stop joins with no timeout (#1290)
        server.setExecutor(Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory()));
        server.createContext("/", this::handle);
        server.start();
        url = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        reply("GET /health", 200, HEALTH);
    }

    /** A server's health that says it takes context sizes, and its idle timeout, as FornaxServer's does. */
    static final String HEALTH = "{\"status\":\"ok\",\"load\":\"on-request\",\"downloads\":true,\"context_sizes\":true,"
            + "\"idle_minutes\":15}";

    @AfterEach
    void stop() { server.stop(0); ((ExecutorService) server.getExecutor()).shutdownNow(); }

    private void handle(HttpExchange ex) throws IOException {
        byte[] body = ex.getRequestBody().readAllBytes();
        String method = ex.getRequestMethod();
        if (body.length > 0)
            bodies.put(method + " " + ex.getRequestURI().getRawPath(), new String(body, StandardCharsets.UTF_8));
        requests.add(method + " " + ex.getRequestURI().getRawPath() + " " + ex.getRequestHeaders().getFirst("Authorization"));
        String[] reply = replies.getOrDefault(method + " " + ex.getRequestURI().getPath(),
                new String[] {"404", "{\"error\":{\"message\":\"no such endpoint\",\"code\":\"not_found\"}}"});
        byte[] b = reply[1].getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(Integer.parseInt(reply[0]), b.length);
        try (var out = ex.getResponseBody()) { out.write(b); }
    }

    private void reply(String request, int status, String body) { replies.put(request, new String[] {"" + status, body}); }

    /** A model as the server's 200 gives it (FornaxServer.modelJson), of 300 bytes in the budget and 200 on disk. */
    static String model(String id, String status, long resident, boolean pinned) {
        return model(id, status, resident, 300, 200, pinned);
    }

    /** {@link #model(String, String, long, boolean)} with these sizes, a negative one left out as the server leaves it. */
    static String model(String id, String status, long resident, long size, long disk, boolean pinned) {
        return "{\"id\":\"" + id + "\",\"object\":\"model\",\"created\":0,\"owned_by\":\"fornax\",\"kind\":\"chat\","
                + "\"loaded\":" + status.equals("loaded") + ",\"state\":{\"status\":\"" + status + "\"},"
                + "\"resident_bytes\":" + resident + (size >= 0 ? ",\"size_bytes\":" + size : "")
                + (disk >= 0 ? ",\"disk_bytes\":" + disk : "") + ",\"pinned\":" + pinned
                + ",\"capabilities\":[\"chat\",\"tools\"]}";
    }

    private Fornax remote() { return Fornax.open(FornaxConfig.builder().server(url, "k1").build()); }

    /**
     * Each action is its model route, with the key, the id encoded whole (a reference's slash and colon too), which the
     * server decodes before it reads the id; the answer is the model as the server lists it.
     */
    @Test
    void eachActionIsItsModelRouteWithTheKey() {
        String id = "org/name:TAG", path = "/v1/models/org/name:TAG";
        reply("POST " + path + "/load", 200, model(id, "loaded", 300, false));
        reply("POST " + path + "/pin", 200, model(id, "loaded", 300, true));
        reply("DELETE " + path + "/pin", 200, model(id, "loaded", 300, false));
        reply("POST " + path + "/unload", 200, model(id, "not_loaded", 0, false));
        try (Fornax fornax = remote()) {
            var tools = Set.of(Capability.CHAT, Capability.TOOLS);
            assertEquals(new ModelInfo(id, tools, ModelInfo.State.LOADED, 300, 300, 200, false, null, -1, -1, "chat"), fornax.load(id));
            assertEquals(new ModelInfo(id, tools, ModelInfo.State.LOADED, 300, 300, 200, true, null, -1, -1, "chat"), fornax.pin(id));
            assertEquals(new ModelInfo(id, tools, ModelInfo.State.LOADED, 300, 300, 200, false, null, -1, -1, "chat"), fornax.unpin(id));
            assertEquals(new ModelInfo(id, tools, ModelInfo.State.NOT_LOADED, 0, 300, 200, false, null, -1, -1, "chat"), fornax.unload(id));
        }
        String raw = "/v1/models/org%2Fname%3ATAG";
        assertEquals(List.of("POST " + raw + "/load Bearer k1", "POST " + raw + "/pin Bearer k1",
                "DELETE " + raw + "/pin Bearer k1", "POST " + raw + "/unload Bearer k1"), requests);
    }

    /**
     * The listing gives a speech model's {@code voices} in the server's order, each with its language and gender where
     * the server gives them (left out, null or blank: the model doesn't say); an entry without an id isn't a voice. A
     * server from before voices were listed gives none, as does one that sends something else: not known.
     */
    @Test
    void theListingGivesASpeechModelsVoices() {
        reply("GET /v1/models", 200, "{\"object\":\"list\",\"data\":["
                + "{\"id\":\"kokoro\",\"kind\":\"speech\",\"capabilities\":[\"speech\"],\"voices\":["
                + "{\"id\":\"af_heart\",\"language\":\"en-US\",\"gender\":\"female\"},"
                + "{\"id\":\"bm_george\",\"language\":\"en-GB\",\"gender\":\"male\"},"
                + "{\"id\":\"plain\"},{\"id\":\"nulls\",\"language\":null,\"gender\":\" \"},{\"id\":\"odd\",\"gender\":7},"
                + "{\"language\":\"en-US\"},{\"id\":\" \"},\"bare\",{\"id\":3}]},"
                + "{\"id\":\"older\",\"kind\":\"speech\",\"capabilities\":[\"speech\"]},"
                + "{\"id\":\"other\",\"voices\":{\"id\":\"af_heart\"}}]}");
        try (Fornax fornax = remote()) {
            Map<String, ModelInfo> byId = new java.util.HashMap<>();
            for (ModelInfo m : fornax.models()) byId.put(m.id(), m);
            assertEquals(List.of(new Voice("af_heart", "en-US", "female"), new Voice("bm_george", "en-GB", "male"),
                    new Voice("plain", null, null), new Voice("nulls", null, null), new Voice("odd", null, null)),
                    byId.get("kokoro").voices());
            assertEquals(List.of(), byId.get("older").voices(), "a server from before voices: none known");
            assertEquals(List.of(), byId.get("other").voices());
        }
    }

    /** A {@code ModelInfo} given no voices has none, and its voices can't be changed through the list it was given. */
    @Test
    void aModelsVoicesAreNeverNullAndCopied() {
        assertEquals(List.of(), new ModelInfo("m", Set.of()).voices());
        assertEquals(List.of(), new ModelInfo("m", Set.of(), ModelInfo.State.NOT_LOADED, 0, -1, -1, false, null, -1, -1,
                "speech", null, null).voices());
        var given = new java.util.ArrayList<>(List.of(new Voice("af_heart", "en-US", "female")));
        var m = new ModelInfo("m", Set.of(), ModelInfo.State.NOT_LOADED, 0, -1, -1, false, null, -1, -1, "speech", null, given);
        given.clear();
        assertEquals(List.of(new Voice("af_heart", "en-US", "female")), m.voices());
        assertThrows(NullPointerException.class, () -> new Voice(null, "en-US", "female"));
    }

    /**
     * The listing gives each model's kind, state, resident bytes, sizes and pin, and an older server's {@code loaded} alone
     * (and no kind: null). A
     * size the server leaves out (a model being downloaded, or a server from before sizes) is -1, not known; so is one
     * that isn't a count of bytes.
     */
    @Test
    void theListingSaysWhatEachModelHolds() {
        reply("GET /v1/models", 200, "{\"object\":\"list\",\"data\":[" + model("a", "loaded", 300, true) + ","
                + model("b", "loading", 200, false) + "," + model("c", "not_loaded", 0, 2600, 2400, false) + ","
                + model("d", "downloading", 0, -1, -1, false) + ","
                + "{\"id\":\"e\",\"size_bytes\":\"big\",\"disk_bytes\":-5},"
                + "{\"id\":\"old\",\"loaded\":true,\"capabilities\":[\"chat\"]},{\"id\":\"older\"},"
                + "{\"id\":\"bge-m3\",\"title\":\" BGE M3 \"},{\"id\":\"blank\",\"title\":\" \"},{\"id\":\"odd\",\"title\":7},"
                + "{\"id\":\"esc\",\"title\":\"BGE\\u001b]0;x\\u0007\"},{\"id\":\"long\",\"title\":\"" + "x".repeat(257) + "\"}]}");
        try (Fornax fornax = remote()) {
            var tools = Set.of(Capability.CHAT, Capability.TOOLS);
            assertEquals(List.of(new ModelInfo("a", tools, ModelInfo.State.LOADED, 300, 300, 200, true, null, -1, -1, "chat"),
                    new ModelInfo("b", tools, ModelInfo.State.LOADING, 200, 300, 200, false, null, -1, -1, "chat"),
                    new ModelInfo("c", tools, ModelInfo.State.NOT_LOADED, 0, 2600, 2400, false, null, -1, -1, "chat"),
                    new ModelInfo("d", tools, ModelInfo.State.DOWNLOADING, 0, -1, -1, false, null, -1, -1, "chat"),
                    new ModelInfo("e", Set.of()),
                    new ModelInfo("old", Set.of(Capability.CHAT), ModelInfo.State.LOADED, 0, -1, -1, false),
                    new ModelInfo("older", Set.of()),
                    new ModelInfo("bge-m3", Set.of(), ModelInfo.State.NOT_LOADED, 0, -1, -1, false, null, -1, -1, null, "BGE M3"),
                    new ModelInfo("blank", Set.of()), new ModelInfo("odd", Set.of()),
                    new ModelInfo("esc", Set.of()), new ModelInfo("long", Set.of())), fornax.models());
            assertEquals(List.of("a", "b", "c", "d", "e", "old", "older", "BGE M3", "blank", "odd", "esc", "long"),
                    fornax.models().stream().map(ModelInfo::title).toList(),
                    "the server's title, else the id: also for one not fit to show (an escape, too long)");
        }
    }

    /**
     * The listing says where each loaded model runs ({@code runs_on}, #1436): a plain string, as {@code kind} is; null
     * where the server leaves it out (a model not loaded, or a server from before it was listed) or gives a blank.
     */
    @Test
    void theListingSaysWhereEachModelRuns() {
        reply("GET /v1/models", 200, "{\"object\":\"list\",\"data\":["
                + "{\"id\":\"bge-m3\",\"kind\":\"embedding\",\"state\":{\"status\":\"loaded\"},\"runs_on\":\"cpu\"},"
                + "{\"id\":\"qwen3-4b\",\"kind\":\"chat\",\"state\":{\"status\":\"loaded\"},\"runs_on\":\"gpu\"},"
                + "{\"id\":\"older\",\"state\":{\"status\":\"loaded\"}},{\"id\":\"blank\",\"runs_on\":\" \"},"
                + "{\"id\":\"odd\",\"runs_on\":7}]}");
        try (Fornax fornax = remote()) {
            Map<String, String> runsOn = new java.util.HashMap<>();
            for (ModelInfo m : fornax.models()) runsOn.put(m.id(), m.runsOn());
            assertEquals(ModelInfo.CPU, runsOn.get("bge-m3"));
            assertEquals(ModelInfo.GPU, runsOn.get("qwen3-4b"));
            assertNull(runsOn.get("older"));
            assertNull(runsOn.get("blank"));
            assertNull(runsOn.get("odd"));
        }
        assertNull(new ModelInfo("m", Set.of(), ModelInfo.State.LOADED, 0, -1, -1, false, null, -1, -1, "chat", null,
                List.of()).runsOn(), "a ModelInfo made as before: not known");
    }

    /** A reply to a model route that isn't a model is the server's fault, not a model of no name. */
    @Test
    void anAnswerThatIsntAModelIsTheServersFault() {
        reply("POST /v1/models/a/load", 200, "{\"status\":\"ok\"}");
        try (Fornax fornax = remote()) {
            var e = assertThrows(UnexpectedReplyException.class, () -> fornax.load("a"));
            assertEquals(url + "/v1 answered with something that isn't a model", e.getMessage());
            assertEquals(url + "/v1", e.server());
        }
    }

    /**
     * The server's errors are typed by their status and code, never by their words: a model not there is unknown, one
     * no route runs refused, a load that doesn't fit names the holders from the body's figures, and a request for a
     * model not loaded says its size. Any other 404 or 400 is a plain bad request.
     */
    @Test
    void theServersErrorsAreTypedByTheirCodes() {
        reply("POST /v1/models/gone/load", 404, "{\"error\":{\"message\":\"gone isn't downloaded\",\"type\":\"invalid_request_error\","
                + "\"param\":\"model\",\"code\":\"model_not_found\"},\"id\":\"gone\",\"pinned\":false}");
        reply("POST /v1/models/scorer/pin", 400, "{\"error\":{\"message\":\"scorer is a reranker, and this server doesn't rerank\","
                + "\"type\":\"invalid_request_error\",\"param\":\"model\",\"code\":null},\"id\":\"scorer\",\"pinned\":false}");
        reply("POST /v1/models/big/load", 409, "{\"error\":{\"message\":\"big needs 9 GB; 1 GB of the 24 GB budget is free: a "
                + "(pinned, 20 GB), b (in use, 3 GB) hold it\",\"type\":\"invalid_request_error\",\"param\":\"model\","
                + "\"code\":\"insufficient_memory\"},\"id\":\"big\",\"pinned\":false,\"needed_bytes\":9663676416,"
                + "\"available_bytes\":1073741824,\"budget_bytes\":25769803776,\"max_context_length\":32768,\"holders\":[{\"id\":\"a\",\"resident_bytes\":21474836480,\"pinned\":true,"
                + "\"in_use\":false},{\"id\":\"b\",\"resident_bytes\":3221225472,\"pinned\":false,\"in_use\":true}]}");
        reply("POST /v1/models/bare/pin", 409, "{\"error\":{\"message\":\"no room\",\"code\":\"insufficient_memory\"}}");
        reply("POST /v1/models/capped/pin", 409, "{\"error\":{\"message\":\"capped can't be pinned\","
                + "\"code\":\"insufficient_memory\"},\"needed_bytes\":600,\"available_bytes\":512,\"budget_bytes\":1024,"
                + "\"pin_cap_bytes\":512}");
        reply("POST /v1/models/oddcap/pin", 409, "{\"error\":{\"message\":\"no room\",\"code\":\"insufficient_memory\"},"
                + "\"pin_cap_bytes\":\"512\"}");
        reply("POST /v1/models/negcap/pin", 409, "{\"error\":{\"message\":\"no room\",\"code\":\"insufficient_memory\"},"
                + "\"pin_cap_bytes\":-5}");
        reply("POST /v1/models/unseen/pin", 409, "{\"error\":{\"message\":\"the model can't be pinned\","
                + "\"code\":\"insufficient_memory\"},\"needed_bytes\":600,\"holders\":[],\"limit\":\"pin_cap\","
                + "\"visible_holders_bytes\":0}");
        reply("POST /v1/models/full/load", 409, "{\"error\":{\"message\":\"no room\",\"code\":\"insufficient_memory\"},"
                + "\"needed_bytes\":600,\"available_bytes\":0,\"budget_bytes\":1024,\"limit\":\"budget\"}");
        reply("POST /v1/models/later/load", 409, "{\"error\":{\"message\":\"no room\",\"code\":\"insufficient_memory\"},"
                + "\"pin_cap_bytes\":512,\"limit\":\"something_newer\"}");
        reply("POST /v1/models/odd/load", 404, "{\"error\":{\"message\":\"no such endpoint\",\"code\":\"not_found\"}}");
        reply("POST /v1/chat/completions", 409, "{\"error\":{\"message\":\"qwen3-4b is not loaded; load it first (it needs 2.5 GB)\","
                + "\"type\":\"invalid_request_error\",\"param\":\"model\",\"code\":\"model_not_loaded\"},\"id\":\"qwen3-4b\","
                + "\"pinned\":false,\"size_bytes\":2684354560}");
        reply("GET /v1/models/qwen3-4b", 200, "{\"id\":\"qwen3-4b\",\"capabilities\":[\"chat\"]}");
        try (Fornax fornax = remote()) {
            assertEquals("gone isn't downloaded", assertThrows(UnknownModelException.class, () -> fornax.load("gone")).getMessage());
            var refused = assertThrows(ModelRefusedException.class, () -> fornax.pin("scorer"));
            assertEquals("scorer is a reranker, and this server doesn't rerank", refused.getMessage());

            var noRoom = assertThrows(NoRoomException.class, () -> fornax.load("big"));
            assertTrue(noRoom.getMessage().startsWith("big needs 9 GB"), noRoom.getMessage());
            assertEquals("big", noRoom.model());
            assertEquals(9L << 30, noRoom.needed());
            assertEquals(1L << 30, noRoom.available());
            assertEquals(24L << 30, noRoom.budgetBytes());
            assertEquals(32768, noRoom.maxContextLength());
            assertEquals(List.of(new NoRoomException.Holder("a", 20L << 30, true, false),
                    new NoRoomException.Holder("b", 3L << 30, false, true)), noRoom.holders());
            var bare = assertThrows(NoRoomException.class, () -> fornax.pin("bare"));
            assertEquals("no room", bare.getMessage());
            assertNull(bare.model());
            assertEquals(List.of(), bare.holders());
            assertEquals(-1, bare.budgetBytes(), "a server that doesn't say");
            assertEquals(-1, bare.maxContextLength());
            assertEquals(-1, bare.pinCapBytes(), "not the pin cap's, or a server that doesn't say");
            assertEquals(-1, noRoom.pinCapBytes(), "the budget's refusal");
            var capped = assertThrows(NoRoomException.class, () -> fornax.pin("capped"));
            assertEquals(512, capped.pinCapBytes(), "the pin cap's refusal");
            assertEquals(512, capped.available(), "what is left of the cap");
            // limit: read where the server says it; from a server from before it, worked out from pin_cap_bytes
            assertEquals(NoRoomException.BUDGET, noRoom.limit(), "an old server's budget refusal");
            assertEquals(NoRoomException.PIN_CAP, capped.limit(), "an old server's pin-cap refusal, by its pin_cap_bytes");
            assertEquals(NoRoomException.BUDGET, bare.limit());
            var unseen = assertThrows(NoRoomException.class, () -> fornax.pin("unseen"));
            assertEquals(NoRoomException.PIN_CAP, unseen.limit(), "said, with the totals left out");
            assertEquals(-1, unseen.pinCapBytes());
            assertEquals(-1, unseen.available(), "left out: not said, not 0 free");
            assertEquals(-1, bare.available(), "a server that doesn't say");
            assertEquals(600, unseen.needed());
            assertEquals(0, assertThrows(NoRoomException.class, () -> fornax.load("full")).available(),
                    "said as 0: nothing free, not left out");
            assertEquals("something_newer", assertThrows(NoRoomException.class, () -> fornax.load("later")).limit(),
                    "a later server's value, kept");
            assertEquals(-1, assertThrows(NoRoomException.class, () -> fornax.pin("oddcap")).pinCapBytes(),
                    "a pin cap that isn't a number isn't one");
            assertEquals(-1, assertThrows(NoRoomException.class, () -> fornax.pin("negcap")).pinCapBytes(),
                    "nor is a negative one");

            var odd = assertThrows(IllegalArgumentException.class, () -> fornax.load("odd"));
            assertFalse(odd instanceof UnknownModelException, "a 404 without model_not_found isn't a model's");

            var notLoaded = assertThrows(NotLoadedException.class, () -> fornax.chat("qwen3-4b").chat(List.of(Message.user("hi"))));
            assertEquals("qwen3-4b", notLoaded.model());
            assertEquals(2684354560L, notLoaded.sizeBytes());
            assertTrue(notLoaded.getMessage().startsWith("qwen3-4b is not loaded"), notLoaded.getMessage());
        }
    }

    /**
     * In-process, an action goes to the first provider that runs the model, and one none runs is unknown; a model the
     * config puts on a server goes there, whatever runs here.
     */
    @Test
    void inProcessAnActionGoesToTheProviderThatRunsTheModel() {
        FakeProvider.managed.clear();
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            assertEquals(new ModelInfo("echo", Set.of(Capability.CHAT), ModelInfo.State.LOADED, 42, 42, 40, true), fornax.pin("echo"));
            assertEquals(new ModelInfo("echo", Set.of(Capability.CHAT), ModelInfo.State.NOT_LOADED, 0, 42, 40, false),
                    fornax.unload("echo"));
            var e = assertThrows(UnknownModelException.class, () -> fornax.load("nope"));
            assertEquals("no model nope here (models() lists them)", e.getMessage());
        }
        assertEquals(List.of("PIN echo", "UNLOAD echo"), FakeProvider.managed);
        reply("POST /v1/models/echo/load", 200, model("echo", "loaded", 7, false));
        try (Fornax fornax = Fornax.open(FornaxConfig.builder().model("echo", url, "k1").build())) {
            assertEquals(7, fornax.load("echo").residentBytes());
        }
        assertEquals(List.of("PIN echo", "UNLOAD echo"), FakeProvider.managed, "not in-process");
    }

    /**
     * An estimate's answer is read only as one entry for each size, in the order asked, each saying whether it fits:
     * and whether a pin of it would (#539): anything else is the server's fault, not an estimate to show. A reason
     * this client doesn't know is null, as is one beside an estimate that fits, which has none; the pin's alike.
     */
    @Test
    void anEstimateThatIsntOneForEachSizeIsTheServersFault() {
        String fits = "{\"context_length\":4096,\"memory_bytes\":10,\"fits\":true,\"budget_bytes\":100,"
                + "\"available_bytes\":50,\"pin_fits\":true,\"pin_cap_bytes\":50,\"pinned_bytes\":20}";
        reply("GET /v1/models/a/estimate", 200, "[" + fits + "]");
        reply("GET /v1/models/odd/estimate", 200, "[{\"context_length\":4096,\"memory_bytes\":10,\"fits\":false,"
                + "\"budget_bytes\":100,\"available_bytes\":5,\"reason\":\"something_new\",\"pin_fits\":false,"
                + "\"pin_reason\":\"something_newer\",\"pin_cap_bytes\":50,\"pinned_bytes\":20}]");
        reply("GET /v1/models/capped/estimate", 200, "[" + fits.replace("\"pin_fits\":true",
                "\"pin_fits\":false,\"pin_reason\":\"pin_cap_exceeded\"").replace("\"pinned_bytes\":20",
                "\"pinned_bytes\":45") + "]");
        reply("GET /v1/models/nopinfits/estimate", 200, "[" + fits.replace("\"pin_fits\":true,", "") + "]");
        reply("GET /v1/models/pinfitswhy/estimate", 200,
                "[" + fits.replace("}", ",\"pin_reason\":\"pin_cap_exceeded\"}") + "]");
        reply("GET /v1/models/stringpinfits/estimate", 200,
                "[" + fits.replace("\"pin_fits\":true", "\"pin_fits\":\"true\"") + "]");
        reply("GET /v1/models/nopinreason/estimate", 200, "[" + fits.replace("\"pin_fits\":true", "\"pin_fits\":false")
                .replace("\"fits\":true", "\"fits\":false,\"reason\":7") + "]");
        reply("GET /v1/models/short/estimate", 200, "[" + fits + "]");
        reply("GET /v1/models/reordered/estimate", 200, "[" + fits.replace("4096", "8192") + "," + fits + "]");
        reply("GET /v1/models/nofits/estimate", 200, "[" + fits.replace("\"fits\":true,", "") + "]");
        reply("GET /v1/models/object/estimate", 200, fits);
        reply("GET /v1/models/fitswhy/estimate", 200,
                "[" + fits.replace("}", ",\"reason\":\"insufficient_memory\"}") + "]");
        reply("GET /v1/models/nothingfree/estimate", 200, "[" + fits.replace("\"available_bytes\":50", "\"available_bytes\":0")
                .replace("\"pinned_bytes\":20", "\"pinned_bytes\":0") + "]");
        // as told to a caller its access policy doesn't let see the server's memory: the totals left out read as -1, not 0
        reply("GET /v1/models/reduced/estimate", 200,
                "[{\"context_length\":4096,\"memory_bytes\":10,\"fits\":true,\"pin_fits\":true}]");
        try (Fornax fornax = remote()) {
            assertEquals(List.of(new ContextEstimate(4096, 10, true, 100, 50, null, true, null, 50, 20)),
                    fornax.estimate("a", 4096));
            assertEquals(List.of(new ContextEstimate(4096, 10, false, 100, 5, null, false, null, 50, 20)),
                    fornax.estimate("odd", 4096));
            assertEquals(List.of(new ContextEstimate(4096, 10, true, 100, 50, null, false,
                    ContextEstimate.Reason.PIN_CAP_EXCEEDED, 50, 45)), fornax.estimate("capped", 4096));
            assertThrows(IllegalStateException.class, () -> fornax.estimate("nopinfits", 4096));
            assertEquals(List.of(new ContextEstimate(4096, 10, true, 100, 50, null, true, null, 50, 20)),
                    fornax.estimate("pinfitswhy", 4096));
            assertThrows(IllegalStateException.class, () -> fornax.estimate("stringpinfits", 4096));
            assertEquals(List.of(new ContextEstimate(4096, 10, false, 100, 50, null, false, null, 50, 20)),
                    fornax.estimate("nopinreason", 4096), "no pin reason, and a reason that isn't a code: null");
            assertThrows(IllegalStateException.class, () -> fornax.estimate("short", 4096, 8192));
            assertThrows(IllegalStateException.class, () -> fornax.estimate("reordered", 4096, 8192));
            assertThrows(IllegalStateException.class, () -> fornax.estimate("nofits", 4096));
            assertThrows(IllegalStateException.class, () -> fornax.estimate("object", 4096));
            assertEquals(List.of(new ContextEstimate(4096, 10, true, 100, 50, null, true, null, 50, 20)),
                    fornax.estimate("fitswhy", 4096));
            assertEquals(List.of(new ContextEstimate(4096, 10, true, 100, 0, null, true, null, 50, 0)),
                    fornax.estimate("nothingfree", 4096), "a total said as 0 is 0, not left out");
            assertEquals(List.of(new ContextEstimate(4096, 10, true, -1, -1, null, true, null, -1, -1)),
                    fornax.estimate("reduced", 4096), "without the server-wide totals, not said (#1222)");
        }
        assertThrows(IllegalArgumentException.class, () -> new ContextEstimate(4096, 10, true, 100, 50,
                ContextEstimate.Reason.INSUFFICIENT_MEMORY, true, null, 50, 20));
        assertThrows(IllegalArgumentException.class, () -> new ContextEstimate(4096, 10, true, 100, 50, null, true,
                ContextEstimate.Reason.PIN_CAP_EXCEEDED, 50, 20));
        assertEquals("pin_cap_exceeded", ContextEstimate.Reason.PIN_CAP_EXCEEDED.code());
        assertEquals(ContextEstimate.Reason.PIN_CAP_EXCEEDED, ContextEstimate.Reason.of("pin_cap_exceeded"));
        assertTrue(requests.contains("GET /v1/models/short/estimate Bearer k1"), requests.toString());
    }

    /**
     * An estimate says how it was sized and what the model's download takes of the disk (#1408): a catalogue model not
     * downloaded is sized from the catalogue, with what its download needs, the bytes free and whether they hold it. A
     * way of sizing this client doesn't know is null; the free bytes a server left out (a caller its policy doesn't let
     * observe it) are -1; a server from before the fields says none, for a model on disk, sized from its files.
     */
    @Test
    void anEstimateSaysHowItWasSizedAndWhatTheDiskHas() {
        String base = "{\"context_length\":4096,\"memory_bytes\":5000,\"fits\":false,\"budget_bytes\":100,"
                + "\"available_bytes\":50,\"reason\":\"insufficient_memory\",\"pin_fits\":false,"
                + "\"pin_reason\":\"pin_cap_exceeded\",\"pin_cap_bytes\":50,\"pinned_bytes\":20";
        reply("GET /v1/models/measured/estimate", 200, "[" + base + ",\"sized\":\"measured\",\"download_bytes\":3000,"
                + "\"disk_free_bytes\":2000,\"disk_fits\":false}]");
        reply("GET /v1/models/estimated/estimate", 200, "[" + base + ",\"sized\":\"estimated\",\"download_bytes\":3000,"
                + "\"disk_fits\":true}]");
        reply("GET /v1/models/novel/estimate", 200, "[" + base + ",\"sized\":\"guessed\",\"download_bytes\":0,"
                + "\"disk_free_bytes\":9000,\"disk_fits\":true}]");
        try (Fornax fornax = remote()) {
            var notFits = ContextEstimate.Reason.INSUFFICIENT_MEMORY;
            var pinCap = ContextEstimate.Reason.PIN_CAP_EXCEEDED;
            assertEquals(List.of(new ContextEstimate(4096, 5000, false, 100, 50, notFits, false, pinCap, 50, 20,
                    ContextEstimate.Sizing.MEASURED, 3000, 2000, false)), fornax.estimate("measured", 4096));
            assertEquals(List.of(new ContextEstimate(4096, 5000, false, 100, 50, notFits, false, pinCap, 50, 20,
                    ContextEstimate.Sizing.ESTIMATED, 3000, -1, true)), fornax.estimate("estimated", 4096),
                    "the free bytes left out: not known");
            assertNull(fornax.estimate("novel", 4096).getFirst().sized(), "a way this client doesn't know");
        }
        assertEquals("measured", ContextEstimate.Sizing.MEASURED.code());
        assertEquals(ContextEstimate.Sizing.FILES, ContextEstimate.Sizing.of("files"));
        assertNull(ContextEstimate.Sizing.of("guessed"));
        var old = new ContextEstimate(4096, 10, true, 100, 50, null, true, null, 50, 20);
        assertEquals(List.of(ContextEstimate.Sizing.FILES, 0L, -1L, true),
                List.of(old.sized(), old.downloadBytes(), old.diskFreeBytes(), old.diskFits()), "as a model on disk");
    }

    /**
     * A refused size is typed by the server's code, whatever comes beside it (#532): a {@code context_too_large}
     * without its {@code max_context_length} (a model whose header gives no window, or a proxy that drops fields) is
     * still too large, its window -1, not a model that takes no size; a {@code context_length_unsupported} is that,
     * with or without its {@code param}; a {@code context_mismatch} without its fields has no model and -1. A load,
     * pin and estimate alike, as they share the mapping.
     */
    @Test
    void aRefusedSizeIsTypedByItsCodeWithOrWithoutItsFields() {
        reply("POST /v1/models/a/load", 400, "{\"error\":{\"message\":\"a was trained for at most 32768\",\"type\":"
                + "\"invalid_request_error\",\"param\":\"context_length\",\"code\":\"context_too_large\"},"
                + "\"max_context_length\":32768}");
        reply("POST /v1/models/b/load", 400, "{\"error\":{\"message\":\"too large\",\"code\":\"context_too_large\"}}");
        reply("POST /v1/models/c/pin", 400, "{\"error\":{\"message\":\"c takes no context size\",\"type\":"
                + "\"invalid_request_error\",\"param\":\"context_length\",\"code\":\"context_length_unsupported\"}}");
        String bare = "{\"error\":{\"message\":\"no size\",\"code\":\"context_length_unsupported\"}}";
        reply("POST /v1/models/d/pin", 400, bare);
        reply("GET /v1/models/e/estimate", 400, bare);
        reply("POST /v1/models/f/load", 409, "{\"error\":{\"message\":\"f is loaded with 8192\",\"type\":"
                + "\"invalid_request_error\",\"param\":\"context_length\",\"code\":\"context_mismatch\"},\"id\":\"f\","
                + "\"context_length\":8192}");
        reply("POST /v1/models/g/pin", 409, "{\"error\":{\"message\":\"mismatch\",\"code\":\"context_mismatch\"}}");
        try (Fornax fornax = remote()) {
            var a = assertThrows(ContextLengthException.class, () -> fornax.load("a", 65536));
            assertEquals(ContextLengthException.Reason.CONTEXT_TOO_LARGE, a.reason());
            assertEquals(32768, a.maxContextLength());
            assertEquals("a was trained for at most 32768", a.getMessage());
            var b = assertThrows(ContextLengthException.class, () -> fornax.load("b", 65536));
            assertEquals(ContextLengthException.Reason.CONTEXT_TOO_LARGE, b.reason(), "by its code, not its fields");
            assertEquals(-1, b.maxContextLength());
            for (String id : List.of("c", "d")) {
                var c = assertThrows(ContextLengthException.class, () -> fornax.pin(id, 4096), id);
                assertEquals(ContextLengthException.Reason.CONTEXT_LENGTH_UNSUPPORTED, c.reason(), id);
                assertEquals(-1, c.maxContextLength(), id);
            }
            assertEquals(ContextLengthException.Reason.CONTEXT_LENGTH_UNSUPPORTED,
                    assertThrows(ContextLengthException.class, () -> fornax.estimate("e", 4096)).reason());
            var f = assertThrows(ContextMismatchException.class, () -> fornax.load("f", 4096));
            assertEquals("f", f.model());
            assertEquals(8192, f.contextLength());
            var g = assertThrows(ContextMismatchException.class, () -> fornax.pin("g", 4096));
            assertNull(g.model());
            assertEquals(-1, g.contextLength());
        }
        assertEquals("context_too_large", ContextLengthException.Reason.CONTEXT_TOO_LARGE.code());
        assertEquals(ContextLengthException.Reason.CONTEXT_LENGTH_UNSUPPORTED,
                ContextLengthException.Reason.of("context_length_unsupported"));
        assertNull(ContextLengthException.Reason.of("context_mismatch"));
    }

    /**
     * Against a server whose health says it takes sizes, a sized load and pin send it as the body's
     * {@code context_length}, and an estimate asks; the health is asked once, however many calls follow, and only by
     * a call with a size.
     */
    @Test
    void aServerThatSaysItTakesSizesIsSentThem() {
        reply("POST /v1/models/a/load", 200, model("a", "loaded", 300, false));
        reply("POST /v1/models/a/pin", 200, model("a", "loaded", 300, true));
        reply("GET /v1/models/a/estimate", 200, "[{\"context_length\":4096,\"memory_bytes\":10,\"fits\":true,"
                + "\"budget_bytes\":100,\"available_bytes\":50,\"pin_fits\":true,\"pin_cap_bytes\":50,\"pinned_bytes\":0}]");
        try (Fornax fornax = remote()) {
            fornax.load("a");
            assertFalse(requests.stream().anyMatch(r -> r.startsWith("GET /health")),
                    "an unsized load asks nothing first");
            assertTrue(fornax.takesContextSizes("a"));
            fornax.load("a", 4096);
            fornax.pin("a", 4096);
            assertEquals(1, fornax.estimate("a", 4096).size());
        }
        assertEquals(List.of("POST /v1/models/a/load Bearer k1", "GET /health Bearer k1",
                "POST /v1/models/a/load Bearer k1", "POST /v1/models/a/pin Bearer k1",
                "GET /v1/models/a/estimate Bearer k1"), requests);
        assertEquals("{\"context_length\":4096}", bodies.get("POST /v1/models/a/pin"));
    }

    /**
     * A server from before sizes (its health without {@code context_sizes}, or no health at all) would drop a size and
     * load the model at its own (#533): a sized load, pin and estimate are refused before anything is sent, typed,
     * naming the server and the missing flag; an unsized load goes through as before. The answer is kept.
     */
    @Test
    void aServerThatDoesntSayItTakesSizesIsSentNone() {
        reply("GET /health", 200, "{\"status\":\"ok\",\"load\":\"on-request\",\"downloads\":true}");
        reply("POST /v1/models/a/load", 200, model("a", "loaded", 300, false));
        try (Fornax fornax = remote()) {
            assertFalse(fornax.takesContextSizes("a"));
            for (var call : List.<org.junit.jupiter.api.function.Executable>of(() -> fornax.load("a", 4096),
                    () -> fornax.pin("a", 4096), () -> fornax.estimate("a", 4096))) {
                var e = assertThrows(UnsupportedByServerException.class, call);
                assertEquals(url + "/v1", e.server());
                assertEquals("context_sizes", e.feature());
                assertTrue(e.getMessage().startsWith(url + "/v1 takes no context size"), e.getMessage());
            }
            assertEquals(300, fornax.load("a").residentBytes());
        }
        assertEquals(List.of("GET /health Bearer k1", "POST /v1/models/a/load Bearer k1"), requests,
                "the health asked once, and nothing sized sent");
        assertTrue(bodies.isEmpty(), bodies.toString());

        requests.clear();
        replies.remove("GET /health");   // a server older than its health route: a 404
        try (Fornax fornax = remote()) {
            assertThrows(UnsupportedByServerException.class, () -> fornax.load("a", 4096));
            assertFalse(fornax.takesContextSizes("a"));
        }
        assertEquals(List.of("GET /health Bearer k1"), requests);
    }

    /**
     * Whether sizes are taken is asked of the server the config puts the model on; in-process they always are. A
     * health refused for the key is that refusal, not kept as an answer.
     */
    @Test
    void whetherSizesAreTakenIsWhereTheModelRuns() {
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            assertTrue(fornax.takesContextSizes("echo"));
        }
        assertTrue(requests.isEmpty());
        reply("GET /health", 401, "{\"error\":{\"message\":\"no key\",\"code\":\"invalid_api_key\"}}");
        try (Fornax fornax = remote()) {
            assertEquals(401, assertThrows(ServerRefusedException.class, () -> fornax.takesContextSizes("a")).status());
            reply("GET /health", 200, HEALTH);
            assertTrue(fornax.takesContextSizes("a"), "a refusal isn't kept: asked again");
        }
    }

    /**
     * A health that fails (a 5xx, or a 200 that isn't JSON, as a proxy's page) is the server's failure, an
     * {@link IllegalStateException} that isn't an {@link UnsupportedByServerException}, and isn't kept: a sized load
     * isn't refused as if the server were old, and the next call asks again. A closed Fornax answers nothing,
     * in-process as through a server.
     */
    @Test
    void aHealthThatFailsIsntKeptAndAClosedFornaxAnswersNothing() {
        reply("POST /v1/models/a/load", 200, model("a", "loaded", 300, false));
        try (Fornax fornax = remote()) {
            for (String[] failed : List.of(new String[] {"500", "{\"error\":{\"message\":\"boom\"}}"},
                    new String[] {"200", "<html>proxy</html>"})) {
                replies.put("GET /health", failed);
                var e = assertThrows(IllegalStateException.class, () -> fornax.load("a", 4096), failed[1]);
                assertFalse(e instanceof UnsupportedByServerException, e.toString());
                assertThrows(IllegalStateException.class, () -> fornax.takesContextSizes("a"), failed[1]);
            }
            reply("GET /health", 200, HEALTH);
            assertTrue(fornax.takesContextSizes("a"), "a failure isn't kept: asked again");
            assertEquals(300, fornax.load("a", 4096).residentBytes());
        }
        String health = "GET /health Bearer k1";
        assertEquals(List.of(health, health, health, health, health, "POST /v1/models/a/load Bearer k1"), requests,
                "each failure asked again, and nothing sized sent before the health said so");
        Fornax local = Fornax.open(FornaxConfig.local());
        local.close();
        assertThrows(IllegalStateException.class, () -> local.takesContextSizes("echo"));
        Fornax remote = remote();
        remote.close();
        assertThrows(IllegalStateException.class, () -> remote.takesContextSizes("a"));
    }

    /**
     * A server's idle timeout is its health's {@code idle_minutes}: a number of minutes (a fraction too), or null for a
     * server that never unloads an idle model. The health is asked once for that and for sizes alike.
     */
    @Test
    void theIdleTimeoutIsTheServersHealthSays() {
        try (Fornax fornax = remote()) {
            assertTrue(fornax.reportsIdleTimeout("a"));
            assertEquals(java.util.Optional.of(java.time.Duration.ofMinutes(15)), fornax.idleTimeout("a"));
            assertTrue(fornax.takesContextSizes("a"));
        }
        assertEquals(List.of("GET /health Bearer k1"), requests, "asked once, for both");
        reply("GET /health", 200, "{\"status\":\"ok\",\"context_sizes\":true,\"idle_minutes\":null}");
        try (Fornax fornax = remote()) {
            assertTrue(fornax.reportsIdleTimeout("a"), "null says never: it is said");
            assertEquals(java.util.Optional.empty(), fornax.idleTimeout("a"));
        }
        reply("GET /health", 200, "{\"status\":\"ok\",\"idle_minutes\":0.5}");
        try (Fornax fornax = remote()) {
            assertEquals(java.util.Optional.of(java.time.Duration.ofSeconds(30)), fornax.idleTimeout("a"));
        }
        for (String bad : List.of("\"15\"", "0", "-1", "true", "{}")) {
            reply("GET /health", 200, "{\"status\":\"ok\",\"idle_minutes\":" + bad + "}");
            try (Fornax fornax = remote()) {
                assertTrue(fornax.reportsIdleTimeout("a"), bad);
                assertThrows(UnexpectedReplyException.class, () -> fornax.idleTimeout("a"), bad);
            }
        }
    }

    /**
     * A server from before idle timeouts were said (its health without {@code idle_minutes}, or no health at all)
     * doesn't report one: {@code idleTimeout} is {@link UnsupportedByServerException}, naming the server and the
     * missing field, and the answer is kept.
     */
    @Test
    void aServerThatDoesntSayItsIdleTimeoutDoesntReportOne() {
        reply("GET /health", 200, "{\"status\":\"ok\",\"load\":\"on-request\",\"downloads\":true,\"context_sizes\":true}");
        try (Fornax fornax = remote()) {
            assertFalse(fornax.reportsIdleTimeout("a"));
            var e = assertThrows(UnsupportedByServerException.class, () -> fornax.idleTimeout("a"));
            assertEquals(url + "/v1", e.server());
            assertEquals("idle_minutes", e.feature());
            assertTrue(e.getMessage().startsWith(url + "/v1 doesn't say how long it keeps an idle model loaded"), e.getMessage());
            assertTrue(fornax.takesContextSizes("a"), "the rest of its health stands");
        }
        assertEquals(List.of("GET /health Bearer k1"), requests);
        replies.remove("GET /health");   // older than its health route: a 404
        try (Fornax fornax = remote()) {
            assertFalse(fornax.reportsIdleTimeout("a"));
            assertEquals("idle_minutes", assertThrows(UnsupportedByServerException.class, () -> fornax.idleTimeout("a")).feature());
        }
    }

    /**
     * In-process the idle timeout is always reported, and is the providers' pool's; a health refused for the key, or
     * one that fails, is that, not kept; a closed Fornax answers nothing.
     */
    @Test
    void theIdleTimeoutInProcessIsThePoolsAndFailuresArentKept() {
        try (Fornax fornax = Fornax.open(FornaxConfig.local())) {
            assertTrue(fornax.reportsIdleTimeout("echo"));
            assertEquals(java.util.Optional.of(java.time.Duration.ofMinutes(7)), fornax.idleTimeout("echo"));
        }
        assertTrue(requests.isEmpty());
        reply("GET /health", 401, "{\"error\":{\"message\":\"no key\",\"code\":\"invalid_api_key\"}}");
        try (Fornax fornax = remote()) {
            assertEquals(401, assertThrows(ServerRefusedException.class, () -> fornax.idleTimeout("a")).status());
            reply("GET /health", 500, "{\"error\":{\"message\":\"boom\"}}");
            var e = assertThrows(IllegalStateException.class, () -> fornax.reportsIdleTimeout("a"));
            assertFalse(e instanceof UnsupportedByServerException, e.toString());
            reply("GET /health", 200, HEALTH);
            assertTrue(fornax.reportsIdleTimeout("a"), "a failure isn't kept: asked again");
        }
        // a health that is JSON but not an object is the server's fault, for sizes too, and isn't kept either
        reply("GET /health", 200, "[\"ok\"]");
        try (Fornax fornax = remote()) {
            assertThrows(UnexpectedReplyException.class, () -> fornax.takesContextSizes("a"));
            assertThrows(UnexpectedReplyException.class, () -> fornax.reportsIdleTimeout("a"));
            reply("GET /health", 200, HEALTH);
            assertTrue(fornax.takesContextSizes("a"), "asked again");
        }
        // as many minutes as a JSON number holds is as long a timeout as a Duration of milliseconds holds, not a failure
        reply("GET /health", 200, "{\"idle_minutes\":1e300}");
        try (Fornax fornax = remote()) {
            assertEquals(java.util.Optional.of(java.time.Duration.ofMillis(Long.MAX_VALUE)), fornax.idleTimeout("a"));
        }
        Fornax local = Fornax.open(FornaxConfig.local());
        local.close();
        assertThrows(IllegalStateException.class, () -> local.reportsIdleTimeout("echo"));
        assertThrows(IllegalStateException.class, () -> local.idleTimeout("echo"));
    }
}
