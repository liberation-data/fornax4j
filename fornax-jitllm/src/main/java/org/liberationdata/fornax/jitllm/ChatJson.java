package org.liberationdata.fornax.jitllm;

import org.liberationdata.fornax.Json;
import org.liberationdata.fornax.llama.ChatThinking;
import org.liberationdata.fornax.llama.LlamaModel.Message;
import org.liberationdata.fornax.llama.LlamaModel.Options;
import org.liberationdata.fornax.llama.LlamaModel.Result;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * {@link JitLlmModel#chatJson}'s request and response, in the shape {@code LlamaModel.chatJson} takes and gives, so
 * fornax-server serves either engine. Needs no jitllm classes.
 */
final class ChatJson {
    private ChatJson() {}

    /** Return code 7 is what fornax-server reports as a 400 (bad input), as it does for llama.cpp's. */
    static IllegalStateException badRequest(String message) {
        return new IllegalStateException("jitllm (rc=7): " + message);
    }

    /**
     * A chat: the whole conversation and its sampling. maxTokens {@link Integer#MAX_VALUE} for no limit but the
     * context; seed below 0 for a random one; topP 0 for the engine's own; thinking null for the model's default.
     */
    record Request(List<Message> messages, int maxTokens, float temperature, float topP, long seed, List<String> stop,
                   Boolean thinking) {
        Request {
            messages = List.copyOf(messages);
            stop = List.copyOf(stop);
            if (messages.isEmpty()) throw badRequest("messages is empty");
            if (maxTokens < 1) throw badRequest("max_tokens must be at least 1");
        }

        /**
         * maxTokens 0 (or less) generates until the model stops or the context fills, as LlamaModel does; thinking
         * false turns reasoning off where the model's template can, as {@code enable_thinking: false} does.
         */
        static Request of(List<Message> messages, Options o) {
            return new Request(messages, o.maxTokens() > 0 ? o.maxTokens() : Integer.MAX_VALUE, o.temperature(), o.topP(),
                    o.seed(), List.of(), o.thinking() ? null : Boolean.FALSE);
        }
    }

    /** What the engine gave. finishReason: OpenAI's "stop" or "length". opensInside: see {@link #splitThinking}. */
    record Reply(String text, int promptTokens, int generatedTokens, String finishReason, boolean opensInside) {
        Result result() { return new Result(text, promptTokens, generatedTokens); }
    }

    private static final Set<String> ROLES = Set.of("system", "developer", "user", "assistant");

    /**
     * An OpenAI chat completions request's messages and sampling, as fornax-server passes it on; what jitllm can't do
     * is refused, {@code frequency_penalty} and {@code presence_penalty} other than 0, a {@code logit_bias} and
     * {@code logprobs: true} among it.
     * {@code min_p} and {@code top_k} are ignored: jitllm samples with temperature and top-p only. Of
     * {@code chat_template_kwargs} only {@code enable_thinking} is read (the request's own {@code enable_thinking}
     * wins); its other variables are ignored. {@code reasoning_effort} "none" or "minimal" turns thinking off when
     * neither gives {@code enable_thinking}, for an OpenAI client that can't send it; its other values are ignored. Without
     * {@code max_tokens} (or with 0 or less) a reply runs to the end of its turn or a full context, as with llama.cpp.
     */
    static Request parse(String json) {
        Object doc;
        try { doc = Json.parse(json); }
        catch (RuntimeException e) { throw badRequest("the request isn't JSON: " + e.getMessage()); }
        if (!(doc instanceof Map<?, ?> req)) throw badRequest("the request isn't a JSON object");
        for (String unsupported : List.of("json_schema", "grammar"))
            if (req.get(unsupported) != null) throw badRequest(unsupported + " isn't supported by the jitllm engine");
        boolean noTools = "none".equals(req.get("tool_choice"));   // tools sent along, but none may be called
        if (!noTools && req.get("tools") instanceof List<?> tools && !tools.isEmpty())
            throw badRequest("tools aren't supported by the jitllm engine");
        if (req.get("response_format") instanceof Map<?, ?> rf && !"text".equals(rf.get("type")))
            throw badRequest("response_format " + rf.get("type") + " isn't supported by the jitllm engine");
        // jitllm samples with temperature and top-p alone: a reply made without these would pass for one made with them
        for (String penalty : List.of("frequency_penalty", "presence_penalty"))
            if (req.get(penalty) instanceof Number n && n.doubleValue() != 0)
                throw badRequest(penalty + " isn't supported by the jitllm engine");
        if (req.get("logit_bias") instanceof Map<?, ?> bias && !bias.isEmpty())
            throw badRequest("logit_bias isn't supported by the jitllm engine");
        // nor does it keep the probabilities it samples from: a reply without logprobs would pass for one with none to give
        if (Boolean.TRUE.equals(req.get("logprobs"))) throw badRequest("logprobs isn't supported by the jitllm engine");
        if (!(req.get("messages") instanceof List<?> list)) throw badRequest("messages must be an array");
        List<Message> messages = new ArrayList<>(list.size());
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m) || !(m.get("role") instanceof String role))
                throw badRequest("each message needs a role");
            if (!ROLES.contains(role.toLowerCase(Locale.ROOT)))
                throw badRequest("the jitllm engine takes system, developer, user and assistant messages, not " + role);
            if (m.get("tool_calls") instanceof List<?> calls && !calls.isEmpty())
                throw badRequest("tool calls aren't supported by the jitllm engine");
            messages.add(new Message(role, content(m.get("content"))));
        }
        Object max = req.get("max_completion_tokens") != null ? req.get("max_completion_tokens") : req.get("max_tokens");
        return new Request(messages,
                max == null ? Integer.MAX_VALUE : clamp(number(max, "max_tokens")),   // 0 or less: none, as llama.cpp
                req.get("temperature") == null ? Options.DEFAULT.temperature() : number(req.get("temperature"), "temperature").floatValue(),
                req.get("top_p") == null ? 0f : number(req.get("top_p"), "top_p").floatValue(),
                req.get("seed") == null ? -1 : number(req.get("seed"), "seed").longValue(),
                stops(req.get("stop")),
                ChatThinking.of(req));
    }

    /**
     * The response, as LlamaModel.chatJson gives it. A reply's reasoning, a leading {@code <think>} block (or, for a
     * model whose prompt opens it, the text before its {@code </think>}), is {@code reasoning_content}, as llama.cpp's
     * parser gives it.
     */
    static String response(Reply r) {
        String[] parts = splitThinking(r.text(), r.opensInside());
        StringBuilder b = new StringBuilder("{\"message\": {\"role\": \"assistant\", \"content\": ").append(Json.quote(parts[1]));
        if (parts[0] != null) b.append(", \"reasoning_content\": ").append(Json.quote(parts[0]));
        return b.append("}, \"finish_reason\": ").append(Json.quote(r.finishReason()))
                .append(", \"usage\": {\"prompt_tokens\": ").append(r.promptTokens())
                .append(", \"completion_tokens\": ").append(r.generatedTokens()).append("}}").toString();
    }

    private static final String OPEN = "<think>", CLOSE = "</think>";

    /**
     * {reasoning or null, content}. A reply that starts with {@code <think>} has its block as reasoning. With
     * {@code opensInside} (DeepSeek-R1 distills, whose prompt has the opening {@code <think>}) the reply starts inside
     * the reasoning, which ends at its {@code </think>}. Any other {@code </think>} is just text.
     */
    static String[] splitThinking(String text, boolean opensInside) {
        String t = text.stripLeading();
        boolean opened = t.startsWith(OPEN);
        if (!opened && !opensInside) return new String[]{null, text};
        int from = opened ? OPEN.length() : 0;
        int end = t.indexOf(CLOSE, from);
        if (end < 0) return new String[]{t.substring(from).strip(), ""};
        return new String[]{t.substring(from, end).strip(), t.substring(end + CLOSE.length()).stripLeading()};
    }

    /**
     * A chat's {@link Result} as {@code LlamaModel}'s chat gives it: {@code text()} the answer alone, {@code reasoning()}
     * the reasoning (see {@link #splitThinking}), empty when there is none.
     */
    static Result result(Result raw, boolean opensInside) {
        String[] parts = splitThinking(raw.text(), opensInside);
        return new Result(parts[1], raw.promptTokens(), raw.generatedTokens(), parts[0] == null ? "" : parts[0]);
    }

    /**
     * Splits a reply as it is generated as {@link #splitThinking} splits it complete: the reasoning (a leading
     * {@code <think>} block, or with {@code opensInside} everything up to the first {@code </think>}) to
     * {@code reasoning}, or dropped when that is null, as llama.cpp streams only the content; the rest to {@code out}
     * as it comes. The first characters of a reply wait until they show whether it starts with {@code <think>}, which
     * is dropped even for a model whose prompt opened the reasoning. In the reasoning, what could be the start of its
     * {@code </think>} waits, and trailing whitespace waits apart from it until something else follows: the reasoning
     * comes out stripped, as {@link #splitThinking} gives it. {@link #finish} lets out what is still waiting once the
     * reply is complete.
     */
    static final class Content implements Consumer<String> {
        private enum State { START, THINKING, CONTENT }

        private final Consumer<String> out;         // the content, or null
        private final Consumer<String> reasoning;   // the reasoning, or null
        private final StringBuilder held = new StringBuilder();
        private final StringBuilder pending = new StringBuilder();   // reasoning whitespace, passed on if more follows
        private final StringBuilder lead = new StringBuilder();      // a reply's leading whitespace, content if no <think>
        private final boolean opensInside;          // the prompt opened the reasoning: the reply starts inside it
        private State state;
        private boolean trim;                       // after a </think>: whitespace before the content is dropped
        private boolean trimReasoning = true;       // whitespace before the reasoning is dropped

        Content(Consumer<String> out, boolean opensInside) { this(out, null, opensInside); }

        Content(Consumer<String> out, Consumer<String> reasoning, boolean opensInside) {
            this.out = out;
            this.reasoning = reasoning;
            this.opensInside = opensInside;
            this.state = State.START;
        }

        @Override public void accept(String piece) {
            switch (state) {
                case CONTENT -> emit(piece);
                case START -> {
                    if (held.isEmpty()) {
                        // Leading whitespace waits apart, so the look for <think> below only ever sees a few
                        // characters. It is dropped when the reply opens the reasoning, so it is only kept when it
                        // may turn out to be content.
                        String rest = piece.stripLeading();
                        if (!opensInside) lead.append(piece, 0, piece.length() - rest.length());
                        piece = rest;
                    }
                    held.append(piece);
                    String t = held.toString();                  // short: at most <think> and one piece wait here
                    if (t.isEmpty() || OPEN.startsWith(t)) return;
                    if (t.startsWith(OPEN)) {
                        lead.setLength(0);                       // whitespace before <think> is dropped
                        held.setLength(0);
                        held.append(t, OPEN.length(), t.length());
                        state = State.THINKING;
                        scanThinking();
                    } else if (opensInside) {
                        state = State.THINKING;                  // no <think>: the reply is already reasoning
                        scanThinking();
                    } else release();
                }
                case THINKING -> {
                    held.append(piece);
                    scanThinking();
                }
            }
        }

        /**
         * The reply is complete: a start still waiting was content after all, or reasoning for a model whose prompt
         * opened it, unless it is a bare {@code <think>}, an empty reasoning; reasoning never closed ends with what was
         * held back of it, less its trailing whitespace.
         */
        void finish() {
            if (state == State.START && !opensInside && !OPEN.contentEquals(held)) release();
            else if (state != State.CONTENT) {
                String rest = held.toString().stripTrailing();
                if (state == State.START && rest.strip().equals(OPEN)) rest = "";   // a bare <think>: no reasoning
                think(rest.isBlank() ? rest : pending + rest);
                held.setLength(0);
                pending.setLength(0);
            }
        }

        /**
         * Passes on the reasoning up to a </think>, less the whitespace just before it. Until one comes, what could be
         * the start of one waits in held, and trailing whitespace waits in pending, as it may turn out to be the
         * reasoning's last. Keeping the whitespace out of held keeps each scan short however long a run of it gets.
         */
        private void scanThinking() {
            int end = held.indexOf(CLOSE);
            if (end < 0) {
                int ready = held.length() - partialClose();
                String body = held.substring(0, ready).stripTrailing();
                if (!body.isEmpty()) {
                    think(pending + body);
                    pending.setLength(0);
                }
                hold(held, body.length(), ready);
                held.delete(0, ready);
                return;
            }
            String before = held.substring(0, end).stripTrailing();
            think(before.isBlank() ? before : pending + before);
            pending.setLength(0);
            String rest = held.substring(end + CLOSE.length());
            held.setLength(0);
            state = State.CONTENT;
            trim = true;
            emit(rest);
        }

        /** For tests: how many characters are waiting. */
        int heldBack() { return held.length() + pending.length(); }

        /**
         * Keeps whitespace that may be followed by more reasoning. With nobody taking the reasoning, or before any has
         * been passed on (where it would be dropped as leading whitespace anyway), there is nothing to keep it for.
         */
        private void hold(CharSequence text, int from, int to) {
            if (reasoning != null && !trimReasoning) pending.append(text, from, to);
        }

        /** How much of the end of held could be the start of a </think>. */
        private int partialClose() {
            for (int k = Math.min(held.length(), CLOSE.length() - 1); k > 0; k--)
                if (CLOSE.startsWith(held.substring(held.length() - k))) return k;
            return 0;
        }

        private void think(String piece) {
            if (reasoning == null) return;
            if (trimReasoning) {
                piece = piece.stripLeading();
                if (piece.isEmpty()) return;
                trimReasoning = false;
            }
            if (!piece.isEmpty()) reasoning.accept(piece);
        }

        private void emit(String piece) {
            if (trim) {
                piece = piece.stripLeading();
                if (piece.isEmpty()) return;
                trim = false;
            }
            if (out != null && !piece.isEmpty()) out.accept(piece);
        }

        private void release() {
            state = State.CONTENT;
            String text = lead.append(held).toString();   // the reply's leading whitespace, then what followed it
            lead.setLength(0);
            held.setLength(0);
            if (!text.isEmpty() && out != null) out.accept(text);
        }
    }

    /**
     * A request's {@code stop} sequences on the reply as it is generated. jitllm cuts its text at the first one only
     * once the reply is complete, so without this the generation would run on past it and the stream would show what
     * follows. Text passes on (to {@code out}, if any) held back only as far as it could be the start of a stop
     * sequence; at the first one, {@code stop} ends the generation and nothing more passes. As fornax-server's
     * {@code Stops}.
     */
    static final class Stops implements Consumer<String> {
        private final List<String> stops;
        private final int hold;   // the longest stop, less one: what may be the start of one
        private final Consumer<String> out;
        private final Runnable stop;
        private final StringBuilder pending = new StringBuilder();
        private boolean stopped;

        Stops(List<String> stops, Consumer<String> out, Runnable stop) {
            this.stops = stops.stream().filter(s -> !s.isEmpty()).toList();
            this.hold = this.stops.stream().mapToInt(String::length).max().orElse(1) - 1;
            this.out = out;
            this.stop = stop;
        }

        @Override public void accept(String piece) {
            if (stopped) return;
            pending.append(piece);
            int at = -1;
            for (String s : stops) {
                int i = pending.indexOf(s);
                if (i >= 0 && (at < 0 || i < at)) at = i;
            }
            if (at >= 0) {
                emit(pending.substring(0, at));
                pending.setLength(0);
                stopped = true;
                stop.run();
                return;
            }
            int safe = pending.length() - hold;
            if (safe > 0 && Character.isHighSurrogate(pending.charAt(safe - 1))) safe--;   // never split a pair
            if (safe > 0) {
                emit(pending.substring(0, safe));
                pending.delete(0, safe);
            }
        }

        /** The reply is complete: what was held back goes out, unless a stop sequence was reached. */
        void finish() {
            if (!stopped) emit(pending.toString());
            pending.setLength(0);
        }

        private void emit(String s) {
            if (out != null && !s.isEmpty()) out.accept(s);
        }
    }

    /** A message's content: a string, or OpenAI's array of parts, of which only text is taken. */
    private static String content(Object c) {
        if (c == null) return "";
        if (c instanceof String s) return s;
        if (c instanceof List<?> parts) {
            StringBuilder b = new StringBuilder();
            for (Object p : parts) {
                if (!(p instanceof Map<?, ?> part)) throw badRequest("a content part must be an object");
                Object type = part.get("type");
                if ("text".equals(type)) b.append(part.get("text") instanceof String s ? s : "");
                else throw badRequest("content of type " + type + " isn't supported by the jitllm engine (it takes text only)");
            }
            return b.toString();
        }
        throw badRequest("content must be a string or an array of parts");
    }

    private static List<String> stops(Object stop) {
        if (stop == null) return List.of();
        if (stop instanceof String s) return List.of(s);
        if (stop instanceof List<?> l) {
            List<String> out = new ArrayList<>();
            for (Object o : l) if (o instanceof String s && !s.isEmpty()) out.add(s);
            return out;
        }
        throw badRequest("stop must be a string or an array of strings");
    }

    /** A token count from JSON: a huge one, or 0 or less, is no limit at all rather than one that wraps around. */
    private static int clamp(Number n) {
        double d = n.doubleValue();
        return d >= Integer.MAX_VALUE || d < 1 ? Integer.MAX_VALUE : (int) d;
    }

    private static Number number(Object v, String name) {
        if (v instanceof Number n) return n;
        throw badRequest(name + " must be a number");
    }
}
