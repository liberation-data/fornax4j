// gpt-oss tool calls whose recipient has no functions. namespace, from llama.cpp's own chat code, with no model: patch
// 0034 (#1046). gpt-oss-20b sometimes writes "commentary to=web_search <|constrain|>json" for a declared tool where the
// harmony format says "to=functions.web_search"; the parser now reads that as the call (after a preamble too, and in
// the "comment" channel), and the namespaced form as before. A bare name that isn't one of the request's tools, and
// "to=assistant", are no call, not even part way through the reply. The reply is fed a token at a time, then finished,
// as fornax_llama.cpp's chat_feed does, the template's special tokens as tokens of their own.
// Given gpt-oss's GGUF too, its vocabulary alone is loaded (no weights, no backend), and the reply is its tokens and
// the template its own, as a loaded model's are.
#include "chat.h"
#include "common.h"
#include "llama.h"
#include <nlohmann/json.hpp>
#include "peg-parser.h"
#include <cstdio>
#include <fstream>
#include <sstream>
#include <string>
#include <utility>
#include <vector>

#define CHECK(c) do { if (!(c)) { printf("FAILED line %d: %s\n", __LINE__, #c); return 1; } } while (0)

static common_peg_tokens specials;
static const llama_vocab * vocab = nullptr;   // the GGUF's, when given

static std::string read(const char * path) {
    std::ifstream f(path);
    std::stringstream s;
    s << f.rdbuf();
    return s.str();
}

// The text as a model's tokens, each a piece and its id: the GGUF's tokens, or each special token one token and the rest
// a byte each
static std::vector<std::pair<std::string, llama_token>> pieces(const std::string & text) {
    std::vector<std::pair<std::string, llama_token>> out;
    if (vocab) {
        for (llama_token tok : common_tokenize(vocab, text, false, true)) out.emplace_back(common_token_to_piece(vocab, tok, true), tok);
        return out;
    }
    for (size_t pos = 0; pos < text.size();) {
        llama_token best = LLAMA_TOKEN_NULL;
        size_t best_len = 0;
        for (const auto & [piece, id] : specials.ids)
            if (piece.size() > best_len && text.compare(pos, piece.size(), piece) == 0) { best = id; best_len = piece.size(); }
        if (best == LLAMA_TOKEN_NULL) best_len = 1;
        out.emplace_back(text.substr(pos, best_len), best == LLAMA_TOKEN_NULL ? 0 : best);
        pos += best_len;
    }
    return out;
}

static common_chat_input tokenize(const std::string & text) {
    common_chat_input in;
    for (const auto & [piece, id] : pieces(text)) in.append(piece, id);
    return in;
}

struct parsed {
    bool threw = false;
    bool streamed_call = false;   // a feed's message had a named tool call, which a stream would have sent on
    common_chat_msg msg;
};

// A reply to a request offering web_search and get_time, fed a token at a time and finished. `raw` is the output as the
// server logs it, the generation prompt (<|start|>assistant) first.
static parsed parse(const common_chat_templates * t, const std::string & raw,
                    common_chat_tool_choice choice = COMMON_CHAT_TOOL_CHOICE_AUTO) {
    common_chat_templates_inputs in;
    common_chat_msg user;
    user.role = "user";
    user.content = "Tell me about the history of the printing press.";
    in.messages = {user};
    in.tools = {{"web_search", "Search the web",
                 R"({"type": "object", "properties": {"query": {"type": "string"}, "limit": {"type": "integer"},)"
                 R"( "source": {"type": "string", "enum": ["web", "news"]}}, "required": ["query"]})"},
                {"get_time", "The local time now", R"({"type": "object", "properties": {}})"}};
    in.tool_choice = choice;
    in.reasoning_format = COMMON_REASONING_FORMAT_DEEPSEEK;   // as fornax_llama.cpp asks: thinking to reasoning_content
    common_chat_session_params sp;
    if (!vocab) sp.tokenize = tokenize;
    parsed out;
    try {
        common_chat_session s(t, vocab, in, sp);
        const std::string & prompt = s.generation_prompt();
        if (raw.compare(0, prompt.size(), prompt) != 0) { printf("generation prompt '%s' isn't the output's start\n", prompt.c_str()); out.threw = true; return out; }
        for (const auto & [piece, tok] : pieces(raw.substr(prompt.size()))) {
            common_chat_input chunk;
            chunk.append(piece, tok);
            for (const auto & c : s.feed(chunk).tool_calls) out.streamed_call |= !c.name.empty();
        }
        out.msg = s.finish();
    } catch (const std::exception &) {
        out.threw = true;
    }
    return out;
}

static bool one_call(const parsed & p, const std::string & name, const std::string & args) {
    return !p.threw && p.msg.tool_calls.size() == 1 && p.msg.tool_calls[0].name == name
        && nlohmann::ordered_json::parse(p.msg.tool_calls[0].arguments) == nlohmann::ordered_json::parse(args);
}

// gptoss_recipient <gpt-oss's template> [gpt-oss's GGUF]
int main(int argc, char ** argv) {
    if (argc != 2 && argc != 3) { printf("usage: gptoss_recipient <template.jinja> [model.gguf]\n"); return 2; }
    common_chat_templates_ptr t;
    llama_model * model = nullptr;
    if (argc == 3) {
        llama_log_set([](ggml_log_level, const char *, void *) {}, nullptr);
        llama_model_params mp = llama_model_default_params();
        mp.vocab_only = true;
        model = llama_model_load_from_file(argv[2], mp);
        CHECK(model != nullptr);
        vocab = llama_model_get_vocab(model);
        t = common_chat_templates_init(model, "");
    } else {
        t = common_chat_templates_init(nullptr, read(argv[1]));
        llama_token id = 1;
        for (std::string p : {"<|start|>", "<|end|>", "<|message|>", "<|channel|>", "<|constrain|>", "<|return|>", "<|call|>"}) {
            specials.ids.emplace(p, id);
            specials.tokens.emplace(id, common_peg_token{p, LLAMA_TOKEN_ATTR_CONTROL});
            id++;
        }
        common_chat_templates_set_specials(t.get(), specials);
    }

    const std::string args = R"({"query":"history of the printing press","limit":5,"source":"news"})";
    // #1046's output, as the server logged it: the recipient bare, a space, then the constraint
    const std::string bare = "<|start|>assistant<|channel|>commentary to=web_search <|constrain|>json<|message|>" + args;
    CHECK(one_call(parse(t.get(), bare), "web_search", args));
    CHECK(parse(t.get(), bare).msg.content.empty());
    CHECK(one_call(parse(t.get(), bare + "<|call|>"), "web_search", args));
    CHECK(one_call(parse(t.get(), bare, COMMON_CHAT_TOOL_CHOICE_REQUIRED), "web_search", args));
    // after reasoning, and with no constraint
    CHECK(one_call(parse(t.get(), "<|start|>assistant<|channel|>analysis<|message|>Search it.<|end|>"
                                  "<|start|>assistant<|channel|>commentary to=web_search<|message|>" + args), "web_search", args));
    // the namespaced form, as before
    CHECK(one_call(parse(t.get(), "<|start|>assistant<|channel|>commentary to=functions.web_search <|constrain|>json<|message|>" + args),
                   "web_search", args));
    // to=assistant is no call: the final message is the content
    auto assistant = parse(t.get(), "<|start|>assistant<|channel|>commentary to=assistant<|channel|>analysis<|message|>Thinking.<|end|>"
                                    "<|start|>assistant<|channel|>final<|message|>Hello.");
    CHECK(!assistant.threw && assistant.msg.tool_calls.empty() && assistant.msg.content == "Hello." && !assistant.streamed_call);
    // a bare name that isn't one of the request's tools is no call (the reply is refused as unparsed, as before)
    auto unknown = parse(t.get(), "<|start|>assistant<|channel|>commentary to=web_fetch <|constrain|>json<|message|>" + args);
    CHECK((unknown.threw || unknown.msg.tool_calls.empty()) && !unknown.streamed_call);
    // after a preamble, whose text names the tool as " to=web_search": the text is the content, not a call
    auto preamble = parse(t.get(), "<|start|>assistant<|channel|>commentary<|message|>I'll send it to=web_search now.<|end|>"
                                   "<|start|>assistant<|channel|>commentary to=web_search<|message|>" + args);
    CHECK(one_call(preamble, "web_search", args) && preamble.msg.content == "I'll send it to=web_search now.");
    // "comment" for "commentary", as gpt-oss-120b writes it sometimes
    CHECK(one_call(parse(t.get(), "<|start|>assistant<|channel|>comment to=web_search <|constrain|>json<|message|>" + args),
                   "web_search", args));
    t.reset();
    if (model) llama_model_free(model);
    printf("ok\n");
    return 0;
}
