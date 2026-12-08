package org.liberationdata.fornax.server;

import org.liberationdata.fornax.api.internal.Requests;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * A streamed reply's tool calls as OpenAI streams them (#392): a call's index, id, type and name, with no arguments yet,
 * then its {@code arguments} in pieces, each a delta. The engine's pieces ({@code JsonChat.TOOL_CALL_MARK}) come one
 * call at a time, and so do these: a call's deltas all go before the next call's first, as LangChain4j's reader needs
 * (it refuses a stream that goes back to an earlier index). Then the whole reply's calls ({@link #rest}): the rest of
 * the last call's arguments, if it has more than were streamed, and each call that wasn't streamed (an engine that
 * doesn't stream them, such as jitllm) whole, in one delta, as before.
 */
final class StreamedCalls {
    private final Consumer<Map<String, Object>> delta;
    private final List<String> ids = new ArrayList<>(), arguments = new ArrayList<>();   // by index: as streamed

    StreamedCalls(Consumer<Map<String, Object>> delta) { this.delta = delta; }

    /**
     * An engine's piece: {@code {"index", "name", "arguments"}} for a call's first, {@code {"index", "arguments"}} for
     * more of its arguments. A piece for a call before the one under way, which the engine doesn't send, is dropped
     * rather than sent out of turn.
     */
    void piece(String json) {
        Object p = org.liberationdata.fornax.Json.parse(json);
        int index = org.liberationdata.fornax.Json.get(p, "index") instanceof Number n ? n.intValue() : -1;
        String args = org.liberationdata.fornax.Json.get(p, "arguments") instanceof String s ? s : "";
        if (index == ids.size() && org.liberationdata.fornax.Json.get(p, "name") instanceof String name && !name.isEmpty()) {
            String id = Requests.toolCallId(null);
            ids.add(id);
            arguments.add("");
            send(Json.obj("index", index, "id", id, "type", "function", "function", Json.obj("name", name, "arguments", "")));
            more(index, args);
        } else if (index >= 0 && index == ids.size() - 1) {
            more(index, args);
        }
    }

    /**
     * The whole reply's calls (its {@code tool_calls}, their ids made unique), after the pieces: what they haven't sent.
     * A streamed call keeps its streamed id; only the last can still have more of its arguments, as the engine ends
     * each call before the next begins.
     */
    void rest(List<Object> calls) {
        if (calls == null) return;
        for (int i = 0; i < calls.size(); i++) {
            Map<String, Object> call = Json.map(calls.get(i));
            if (call == null) continue;
            if (i < ids.size()) {
                if (i == ids.size() - 1
                        && org.liberationdata.fornax.Json.get(call, "function", "arguments") instanceof String whole
                        && whole.startsWith(arguments.get(i)))
                    more(i, whole.substring(arguments.get(i).length()));
                continue;
            }
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("index", i);
            c.putAll(call);
            send(c);
        }
    }

    private void more(int index, String args) {
        if (args.isEmpty()) return;
        arguments.set(index, arguments.get(index) + args);
        send(Json.obj("index", index, "function", Json.obj("arguments", args)));
    }

    private void send(Map<String, Object> call) { delta.accept(Json.obj("tool_calls", List.of(call))); }
}
