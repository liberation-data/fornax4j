package org.fornax4j.server;

import org.fornax4j.GateRefusedException;
import org.fornax4j.NoRoomException;
import org.fornax4j.NotLoadedException;
import org.fornax4j.api.ContextLengthException;
import org.fornax4j.api.ContextMismatchException;
import org.fornax4j.api.ModelFailedException;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * A failed request, as OpenAI's API reports one: an HTTP status and
 * {@code {"error": {"message": ..., "type": ..., "param": ..., "code": ...}}}.
 */
final class ApiError extends RuntimeException {
    private static final long serialVersionUID = 1L;

    final int status;
    final String type, param, code;
    /**
     * For a model route's error ({@link #about}), or a request's for a model not loaded ({@link #notLoaded}), the
     * model's id and whether it is pinned; else null.
     */
    final String model;
    final Boolean pinned;
    /** For a request's error for a model not loaded ({@link #notLoaded}), the bytes loading it takes; else null. */
    final Long sizeBytes;
    /** What else its body has beside the error, in order ({@link #insufficientMemory}'s figures); else null. */
    final transient Map<String, Object> extra;
    /** For a 429 ({@link #busy}), the seconds its {@code Retry-After} says to wait; else null. */
    final Long retryAfter;
    /** For a 401 an {@code Identifier} refused with, its {@code WWW-Authenticate} challenge; else null. */
    String challenge;

    /** The longest message an error carries: one that quotes what was sent (a model's name, a bad number) is cut short. */
    static final int MAX_MESSAGE = 1000;

    ApiError(int status, String type, String message, String param, String code) {
        this(status, type, message, param, code, null, null, null, null, null);
    }

    private ApiError(int status, String type, String message, String param, String code, String model, Boolean pinned,
                     Long sizeBytes, Map<String, Object> extra, Long retryAfter) {
        super(shorten(message));
        this.status = status;
        this.type = type;
        this.param = param;
        this.code = code;
        this.model = model;
        this.pinned = pinned;
        this.sizeBytes = sizeBytes;
        this.extra = extra;
        this.retryAfter = retryAfter;
    }

    /**
     * This error, about a model a model route was asked to load, unload, pin or unpin: its body says the model's
     * {@code id} and whether it is {@code pinned}, beside the error, as the route's 200 does, so that a client can tell
     * whether the model is pinned whatever the answer.
     */
    ApiError about(String id, boolean pinned) {
        ApiError e = new ApiError(status, type, getMessage(), param, code, id, pinned, sizeBytes, extra, retryAfter);
        e.setStackTrace(getStackTrace());
        return e;
    }

    private static String shorten(String m) {
        if (m == null || m.length() <= MAX_MESSAGE) return m;
        int end = Character.isHighSurrogate(m.charAt(MAX_MESSAGE - 1)) ? MAX_MESSAGE - 1 : MAX_MESSAGE;   // never half a pair
        return m.substring(0, end) + "...";
    }

    static ApiError badRequest(String message, String param) {
        return new ApiError(400, "invalid_request_error", message, param, null);
    }

    /**
     * A chat whose reply the model wrote in a form the engine can't read (a tool call its chat format's parser doesn't
     * know, say): a 500, {@code server_error} with the code {@code model_reply_unreadable}, as the engine's other
     * failures are 500s. The model failed, not the request, which may well succeed when sent again: a 400 would tell
     * the client to drop it (#1059).
     */
    static ApiError replyUnreadable(String message) {
        return new ApiError(500, "server_error", message, null, "model_reply_unreadable");
    }

    /**
     * A prompt longer than the model's context, chat's or a song's LM's: a 400 with OpenAI's
     * {@code context_length_exceeded}, which clients check to trim what they send.
     */
    static ApiError contextLengthExceeded(String message, String param) {
        return new ApiError(400, "invalid_request_error", message, param, "context_length_exceeded");
    }

    /**
     * A 400 on {@code context_length}: a load or pin asked for a context the model can't have
     * ({@link ContextLengthException}). Past its trained window, {@code context_too_large}, with the window beside the
     * error as {@code max_context_length}, for a client to offer instead; for a model that takes no context size at all,
     * {@code context_length_unsupported}. The code is the exception's {@link ContextLengthException#reason}, not
     * worked out from whether the window is known, so a size too large for a model whose window isn't known is still
     * {@code context_too_large}, without the field. fornax-api's client reads either back as the exception, by its code.
     */
    static ApiError contextLength(ContextLengthException e) {
        return new ApiError(400, "invalid_request_error", e.getMessage(), "context_length", e.reason().code(), null,
                null, null, e.maxContextLength() > 0 ? Json.obj("max_context_length", e.maxContextLength()) : null, null);
    }

    /**
     * A 409: a load or pin asked for a context size other than the one the model is loaded (or loading) with
     * ({@link ContextMismatchException}), which it keeps: a conflict with the server's state that goes away once the
     * model is unloaded. Its body says the {@code context_length} it has beside the error.
     */
    static ApiError contextMismatch(ContextMismatchException e) {
        return new ApiError(409, "invalid_request_error", e.getMessage(), "context_length", "context_mismatch", null,
                null, null, Json.obj("context_length", e.contextLength()), null);
    }

    static ApiError noSuchModel(String message) { return noSuchModel(message, "model"); }

    /**
     * A 500 on {@code upsample} ({@code upsampled_prompt_too_long}): the prompt upsampler wrote a caption longer than an
     * image prompt may be. The request was valid, and the model's answer is at fault, as for any model that fails a
     * request, so it is a server error rather than a 400; but its own code, as the upsampler decodes greedily, and
     * the same request would get the same caption again: the message says to leave {@code upsample} out.
     */
    static ApiError upsampledTooLong(String message) {
        return new ApiError(500, "server_error", message + "; leave upsample out", "upsample",
                "upsampled_prompt_too_long");
    }

    /**
     * {@link #noSuchModel(String)} for a model a request names in another field than {@code model}: an image request's
     * {@code text_encoder}.
     */
    static ApiError noSuchModel(String message, String param) {
        return new ApiError(404, "invalid_request_error", message, param, "model_not_found");
    }

    /**
     * A 409: the model won't load in the memory the server has now ({@link NoRoomException}), which names what it needs
     * and the models holding the rest. The request is fine, and goes through once a model is unloaded or unpinned, so it
     * is a conflict with the server's state, not a 4xx of the request's or a 5xx of the server's. The models are named
     * by id, as fornax-api's in-process side names them ({@link NoRoomException#told}), not by pool key
     * ({@code CHAT:qwen3-4b}, {@code CHAT:/models/m.gguf}), a path cut to its file name as a 500's are: the caller has
     * no business knowing the directories. Its body has the figures beside the error, for a client that shows them its
     * own way: {@code needed_bytes}, {@code available_bytes} and the {@code holders}, each with its {@code id},
     * {@code resident_bytes}, {@code pinned} and {@code in_use} (fornax-api's {@code NoRoomException} reads them),
     * each {@code id} whole, as {@code GET /v1/models} lists it (a path too; a variant's its set's,
     * {@link #unloadedAs}), so that a client can unload or unpin it;
     * and the {@code budget_bytes} it was refused within; and for a language model's load or pin, the
     * {@code max_context_length} it was trained for ({@code NoRoomException.maxContextLength}), for a client to offer a
     * smaller size. A pin refused for the pin cap has the {@code pin_cap_bytes} too ({@code NoRoomException.pinCapBytes}),
     * its {@code available_bytes} then what is left of the cap: the code stays {@code insufficient_memory}, which
     * clients match on. {@code limit}, always last, says what refused it ({@link NoRoomException#limit}: {@code budget}
     * or {@code pin_cap}), which is how a client tells the two apart, as the totals may be left out
     * ({@link #withoutTotals}).
     * <p>
     * With rules about models, it names only those its caller may know of ({@link Access#knowing}): a model its
     * listing leaves out ({@code GET /v1/models}), which {@code GET /v1/models/{id}} says isn't there, isn't in its
     * {@code holders} or named in its message ({@link #named}). Every figure stays as the pool gives it. Where none is
     * hidden from it, it is as it is without rules, byte for byte.
     */
    static ApiError insufficientMemory(NoRoomException refused) {
        return insufficientMemory(refused, Access.knowing());
    }

    /**
     * {@link #insufficientMemory(NoRoomException)}, the holders weighed by {@code mayKnow}, by their pool keys: null
     * where the caller may know of every model.
     */
    static ApiError insufficientMemory(NoRoomException refused, Predicate<String> mayKnow) {
        return insufficientMemory(refused.told(), poolKeys(refused), mayKnow);
    }

    /**
     * {@link #insufficientMemory(NoRoomException, Predicate)} of a refusal told by id, with its holders' pool keys in
     * its order ({@link #poolKeys}): with {@code mayKnow}, no key for each holder (null, or not one each) hides every
     * holder, as what can't be weighed isn't told.
     */
    static ApiError insufficientMemory(NoRoomException e, List<String> keys, Predicate<String> mayKnow) {
        boolean[] known = new boolean[e.holders().size()];
        java.util.Arrays.fill(known, true);
        if (mayKnow != null) {
            for (int i = 0; i < known.length; i++)
                known[i] = keys != null && keys.size() == known.length && mayKnow.test(keys.get(i));
        }
        List<NoRoomException.Holder> shown = new ArrayList<>();
        for (int i = 0; i < known.length; i++) if (known[i]) shown.add(e.holders().get(i));
        List<String> ids = new ArrayList<>();
        ids.add(e.model());
        for (var h : shown) ids.add(h.id());
        ids.sort(Comparator.comparingInt(String::length).reversed());   // an id inside a longer one is replaced after it
        String message = named(e.model(), e.getMessage(), e.pinCapBytes() >= 0, e.holders(), shown);
        for (String id : ids) message = message.replace(id, withoutPaths(id));
        List<Object> holders = new ArrayList<>();
        for (var h : shown)
            holders.add(Json.obj("id", unloadedAs(h.id()), "resident_bytes", h.bytes(), "pinned", h.pinned(),
                    "in_use", h.inUse()));
        Map<String, Object> extra = Json.obj("needed_bytes", e.needed(), "available_bytes", e.available(),
                "budget_bytes", e.budget(), "holders", holders);
        if (e.maxContextLength() > 0) extra.put("max_context_length", e.maxContextLength());
        if (e.pinCapBytes() >= 0) extra.put("pin_cap_bytes", e.pinCapBytes());
        extra.put("limit", e.limit());
        return new ApiError(409, "invalid_request_error", message, "model", "insufficient_memory", null, null, null, extra,
                null);
    }

    /**
     * The fields of an {@code insufficient_memory} 409 ({@link #insufficientMemory}) beside the error that it keeps for a
     * caller that may not {@code observe} the server ({@link #withoutTotals}), in their order: the model's own figures,
     * what holds the memory, and what refused it. Any other, such as the server-wide totals ({@code budget_bytes},
     * {@code available_bytes}, {@code pin_cap_bytes}, {@code pinned_bytes}) or one a later change adds, is left out.
     */
    static final List<String> KEPT_WITHOUT_TOTALS = List.of("needed_bytes", "holders", "max_context_length", "limit");

    /** What each holder listed keeps there ({@link #KEPT_WITHOUT_TOTALS}): what a caller acts on, and no more. */
    static final List<String> HOLDER_KEPT_WITHOUT_TOTALS = List.of("id", "resident_bytes", "pinned", "in_use");

    /**
     * {@code e} as told to a caller the access policy doesn't let {@code observe} the server
     * ({@link Access#observes}), for an {@code insufficient_memory} 409 ({@link #insufficientMemory}); any other error
     * as it is. It keeps only the fields it lists ({@link #KEPT_WITHOUT_TOTALS}), each holder's too, so the server-wide
     * totals, which with the model's own figures would tell how much memory the server's other callers hold, are left
     * out, as is any field added later until it is listed; its message, which quotes the totals, is said again without
     * them. The model's {@code id} and {@code pinned} stay too. So the caller can still act, it adds
     * {@code visible_holders_bytes}: the sum of the {@code resident_bytes} of the holders the 409 lists (for the pin
     * cap, of the pinned ones alone), which the message quotes too. It is a sum of the list, nothing more: the list has
     * only the holders the caller may know of ({@link Access#knowing}), so a hidden one's size isn't in it, and for the
     * budget it counts holders in use too, so it isn't strictly what unloading them would free. The message names no
     * holder, so none hidden is named there either.
     */
    static ApiError withoutTotals(ApiError e) {
        if (!"insufficient_memory".equals(e.code) || e.extra == null) return e;
        Map<String, Object> extra = new java.util.LinkedHashMap<>();
        for (String k : KEPT_WITHOUT_TOTALS) {
            Object v = e.extra.get(k);
            if (v == null) continue;
            if (k.equals("holders") && v instanceof List<?> listed)
                v = listed.stream().map(o -> o instanceof Map<?, ?> h ? kept(h, HOLDER_KEPT_WITHOUT_TOTALS) : o)
                        .toList();
            extra.put(k, v);
        }
        boolean pinCap = NoRoomException.PIN_CAP.equals(extra.get("limit"));
        long visible = 0;
        if (extra.get("holders") instanceof List<?> holders)
            for (Object o : holders)
                if (o instanceof Map<?, ?> h && (!pinCap || Boolean.TRUE.equals(h.get("pinned")))
                        && h.get("resident_bytes") instanceof Number n) visible += n.longValue();
        extra.put("visible_holders_bytes", visible);
        String needs = NoRoomException.gb(extra.get("needed_bytes") instanceof Number n ? n.longValue() : 0);
        String message = pinCap
                ? "the model can't be pinned: it needs " + needs + ", more than the pin cap leaves free now"
                        + (visible > 0 ? "; the pinned models listed hold " + NoRoomException.gb(visible)
                        + ". Unpin a model first" : "")
                : "the model needs " + needs + ", more than is free for it now"
                        + (visible > 0 ? "; the models listed hold " + NoRoomException.gb(visible)
                        + ". Unload or unpin one first" : "");
        ApiError told = new ApiError(e.status, e.type, message, e.param, e.code, e.model, e.pinned, null, extra,
                e.retryAfter);
        told.setStackTrace(e.getStackTrace());
        return told;
    }

    /** {@code m} with only the keys in {@code keep}, in that order. */
    private static Map<String, Object> kept(Map<?, ?> m, List<String> keep) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        for (String k : keep) if (m.containsKey(k)) out.put(k, m.get(k));
        return out;
    }

    /**
     * The pool keys of a refusal's holders, in its order, from the refusal as the pool threw it: one told by id
     * ({@link NoRoomException#told}) has it for its cause. Null where none in its chain is the pool's.
     */
    private static List<String> poolKeys(NoRoomException refused) {
        for (Throwable t = refused; t != null; t = t.getCause())
            if (t instanceof NoRoomException n && n.key().equals(n.model()))   // not told: its holders are by key
                return n.holders().stream().map(org.fornax4j.api.NoRoomException.Holder::id).toList();
        return null;
    }

    /**
     * The refusal's {@code message} as the pool words it, its reason and its figures as they are, naming only the
     * holders {@code shown} of {@code all}: the part that names them ({@link NoRoomException#held}; for the pin cap's
     * refusal, only the pinned ones) said again with those alone, so that a hidden holder's name and its own size go.
     * With every holder shown, the message as it is. Where that part isn't in it (a message worded otherwise), one that
     * names no holder, rather than risk naming one hidden.
     */
    static String named(String model, String message, boolean pinCap, List<NoRoomException.Holder> all,
                        List<NoRoomException.Holder> shown) {
        if (shown.size() == all.size()) return message;
        String held = NoRoomException.held(all.stream().filter(h -> !pinCap || h.pinned()).toList());
        if (held.isEmpty()) return message;   // it names none (a pin cap's refusal with none pinned)
        int at = message.indexOf(held);
        if (at < 0) return model + " doesn't fit in memory just now";
        String told = NoRoomException.held(shown.stream().filter(h -> !pinCap || h.pinned()).toList());
        String rest = message.substring(at + held.length());
        // naming none, what requests hold is said as the pool says it when no model holds any (ModelPool#noRoomFor)
        if (told.isEmpty() && rest.startsWith(", and ")) rest = ": " + rest.substring(", and ".length());
        return message.substring(0, at) + told + rest;
    }

    /**
     * The id a body names a model by, for a client to load, unload or unpin it by: a variant's
     * ({@link org.fornax4j.LocalModels#VARIANT}: an image set with another text encoder, its encoder's
     * path on this server's disk after it) is its set's, whose unload unloads it too; any other id is its own.
     */
    static String unloadedAs(String id) {
        return org.fornax4j.LocalModels.variantOf(id);
    }

    /**
     * A 409: a request named a model that isn't loaded, on a server that loads models only when told to
     * ({@code --load explicit}), so nothing was loaded for it. Like {@link #insufficientMemory}, a conflict with the
     * server's state that goes away once the model is loaded ({@code POST /v1/models/{id}/load} or {@code /pin}). Its
     * body says the model's {@code id}, that it isn't {@code pinned} (unless the server has it saved as pinned; a model
     * route's error says both), and the {@code size_bytes} loading it takes, for a host weighing whether to load it;
     * the message names it by id, not by pool key, a path cut to its file name. A variant of a model (an image set with
     * another text encoder: {@link org.fornax4j.LocalModels#VARIANT}), which no request loads here, is
     * named so in the message, which says so, and by its model's id in the body.
     */
    static ApiError notLoaded(NotLoadedException e) {
        var told = e.told();   // by id, as the provider tells it: the same whether it did or not
        String id = told.model();
        boolean variant = id.contains(org.fornax4j.LocalModels.VARIANT);
        String message = told.getMessage().replace(id, withoutPaths(id)) + (!variant
                ? ". This server loads a model only when told to: POST /v1/models/{id}/load or /pin"
                : ". This server loads a model only when told to, and a model with another text encoder can't be: leave"
                + " text_encoder out");
        id = unloadedAs(id);
        return new ApiError(409, "invalid_request_error", message, "model", "model_not_loaded", id, false, e.sizeBytes(), null,
                null);
    }

    /**
     * A 429: the server has no room for the work now, though the request is fine, with a {@code Retry-After} of
     * {@code seconds} (at least 1): {@code code} says what is full ({@code video_queue_full},
     * {@code video_storage_full}, {@code video_jobs_full}). fornax-api's client reads it as {@code ServerBusyException}, its wait with it.
     */
    static ApiError busy(String message, String code, long seconds) {
        return new ApiError(429, "rate_limit_error", message, null, code, null, null, null, null, Math.max(1, seconds));
    }

    /**
     * What stopped a download ({@code POST /v1/models/{id}/download}), before it started (its answer) or after (the
     * listing's {@code state.error}, by the same code): the disk without room a 409 ({@code insufficient_disk}), as a
     * model that doesn't fit memory is, a conflict that goes away once space is freed; a file the Hub hasn't a 404
     * ({@code model_not_found}); the Hub refusing or failing a 502 ({@code hub_access_denied} for a gated repo the
     * server's token can't read, {@code hub_rate_limited}, {@code checksum_mismatch}, {@code hub_unreachable},
     * {@code hub_error}); a server whose hub is offline ({@code HF_HUB_OFFLINE}, the shared server's
     * {@code offline = true}, or its hub's {@code offline(true)}) a 503 ({@code hub_offline}); and a cache it
     * can't write, or anything else, a 500 ({@code cache_not_writable}, {@code download_failed}). The codes are
     * {@link org.fornax4j.Downloads#code}'s. Each message without its local paths: they name the server's
     * cache.
     */
    static ApiError download(Throwable e) {
        String m = withoutPaths(e.getMessage() != null ? e.getMessage() : e.toString());
        String code = org.fornax4j.Downloads.code(e);
        return switch (code) {
            case "insufficient_disk" -> new ApiError(409, "invalid_request_error", m, "model", code);
            case "model_not_found" -> noSuchModel(m);
            case "hub_offline" -> new ApiError(503, "server_error", m, null, code);
            case "cache_not_writable", "download_failed" -> new ApiError(500, "server_error", m, null, code);
            default -> new ApiError(502, "server_error", m, null, code);   // the Hub refused, failed or wasn't reached
        };
    }

    /**
     * A 500. Its {@link #body} cuts each local path in the message to its file name ({@link #withoutPaths}); its
     * message keeps them, for whoever runs the server ({@link FornaxServer#start} fails with it; a request's is logged).
     */
    static ApiError server(String message) { return new ApiError(500, "server_error", message, null, null); }

    /**
     * A 500 for an unexpected exception: its message (or its class, without one), whose body has each local path cut
     * to its file name, since engine errors name model and cache files and a caller has no business knowing the
     * directories. Three aren't 500s: a failed model's 503, and the pool's refusals for want of memory (also as the
     * cause of another) and of a model not loaded, 409s ({@link #insufficientMemory}, {@link #notLoaded}), which reach
     * here from any route, streaming or not; nor are a load's refusals of a context size ({@link #contextLength},
     * {@link #contextMismatch}).
     */
    static ApiError server(Throwable e) {
        // the runtime's gate refused it: the server's own refusal where it gave one (Access#check), else one of the
        // runtime's (a file changed since it was decided on), whose detail names the server's paths, for the log alone
        for (Throwable t = e; t != null; t = t.getCause())
            if (t instanceof GateRefusedException g) return g.getCause() instanceof ApiError a ? a
                    : new ApiError(503, "server_error", "the model changed while it was decided on: try again", null, null);
        // a model that can't be used any more: the request may be sent again, and then the model is loaded anew, or it
        // says why not. The caller is told the short fixed message the in-process side gives (ModelFailedException.of),
        // never the engine's, which may name a pool key (a path), a worker's pid or the backend: the log has that.
        if (e instanceof ModelFailedException)
            return new ApiError(503, "server_error", ModelFailedException.of(e).getMessage(), null, "model_failed");
        // a refusal for want of memory, also wrapped (a load run on another thread): the 409 it is, so a caller that
        // may not observe the server is told it without the totals (Access#toldTo), never as a 500 that quotes them
        NoRoomException noRoom = noRoom(e);
        if (noRoom != null) return insufficientMemory(noRoom);
        if (e instanceof NotLoadedException n) return notLoaded(n);
        if (e instanceof ContextLengthException c) return contextLength(c);
        if (e instanceof ContextMismatchException c) return contextMismatch(c);
        return server(e.getMessage() != null ? e.getMessage() : e.toString());
    }

    /**
     * The refusal for want of memory in {@code e}'s cause chain, {@code e} itself first (a load run on another thread
     * wraps it), which {@link #server(Throwable)} answers with its 409; else null.
     */
    static NoRoomException noRoom(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause())
            if (t instanceof NoRoomException n) return n;
        return null;
    }

    /**
     * Unix (/a/b/file) and Windows (C:\a\file, C:/a/file) paths with a directory, as their last segment. A directory
     * may have spaces in it (C:\Users\John Smith, Application Support), as long as no word of it has a colon, comma
     * or semicolon, so prose after a file name ("model.gguf: bad tensor a/b") isn't taken for one. The quantifiers are
     * possessive (nothing needs to backtrack: a directory ends at a slash, a word at a space) so that a long message
     * doesn't overflow the stack, as a greedy group repeated once per word or directory does.
     */
    static String withoutPaths(String message) {
        return PATH.matcher(message).replaceAll("$1");
    }

    private static final java.util.regex.Pattern PATH = java.util.regex.Pattern.compile(
            "(?:(?<![\\w.:/])/|\\b[A-Za-z]:[/\\\\])"
            + "(?:(?:[^\\s/\\\\'\"()]++|[^\\s/\\\\'\"():,;]++(?: [^\\s/\\\\'\"():,;]++)++)[/\\\\])++"
            + "([^\\s/\\\\'\"()]*+)");

    /** What the caller is sent: a 500's or a 503's message has its local paths cut ({@link #withoutPaths}). */
    Map<String, Object> body() {
        String message = status >= 500 && getMessage() != null ? withoutPaths(getMessage()) : getMessage();
        Map<String, Object> body = Json.obj("error", Json.obj("message", message, "type", type, "param", param, "code", code));
        if (model != null) {   // beside the error, as the route's 200 has them
            body.put("id", model);
            body.put("pinned", pinned);
        }
        if (sizeBytes != null) body.put("size_bytes", sizeBytes);
        if (extra != null) body.putAll(extra);
        return body;
    }
}
