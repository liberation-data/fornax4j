// A chat whose reply the chat parser can't read fails with REPLY_UNREADABLE (18), the model's failure, not 7, the
// request's, which a server answers with a 400 as if the client erred (#1059). Built with fornax_llama.cpp itself (SHIM),
// so that its own reading of a reply runs, on llama.cpp's own copies of gpt-oss's and Qwen3's templates, with no model.
// A reply, after its template's generation prompt, is fed
// a token at a time as chat_feed feeds the session (reading_reply around session.feed), then finished through
// chat_response, as a chat's last step is, all in a call as on_handle runs a chat (guarded):
//   - a call of a tool the request didn't declare, which the parser refuses as unparsed while it is fed
//     (gptoss_recipient_test), fails with 18, its message saying the reply couldn't be read;
//   - a Qwen3 call with text after it, which the parser takes while it is fed and refuses once it is finished
//     (chat_response's own reading), fails with 18 too;
//   - a reply the parser reads is no failure, and an exception of the request's own (its messages, say) is still 7.
//   reply_unreadable_test <llama.cpp's models/templates>
#include SHIM
#include "peg-parser.h"
#include <fstream>
#include <sstream>

#define CHECK(c) do { if (!(c)) { printf("FAILED line %d: %s\n", __LINE__, #c); return 1; } } while (0)

static common_peg_tokens specials;

static std::string read_file(const char * path) {
    std::ifstream f(path);
    std::stringstream s;
    s << f.rdbuf();
    return s.str();
}

// The text as a model's tokens, each a piece and its id: each special token one token, and the rest a byte each.
static std::vector<std::pair<std::string, llama_token>> pieces(const std::string & text) {
    std::vector<std::pair<std::string, llama_token>> out;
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

struct result {
    int rc = 0;
    bool fed = false;     // every piece was fed: a failure was the finish's
    std::string out;      // the response JSON, or the error
};

// A chat's reading of the reply `raw` (after the template's generation prompt), to a request offering web_search.
static result chat(const common_chat_templates * t, const std::string & reply) {
    common_chat_templates_inputs in;
    common_chat_msg user;
    user.role = "user";
    user.content = "Tell me about the history of the printing press.";
    in.messages = {user};
    in.tools = {{"web_search", "Search the web",
                 R"({"type": "object", "properties": {"query": {"type": "string"}}, "required": ["query"]})"}};
    in.reasoning_format = COMMON_REASONING_FORMAT_DEEPSEEK;
    common_chat_session_params sp;
    sp.tokenize = tokenize;
    common_chat_session session(t, nullptr, in, sp);
    result r;
    r.rc = guarded("chat", 7, [&]() -> int {
        for (const auto & [piece, id] : pieces(reply)) {
            common_chat_input chunk;
            chunk.append(piece, id);
            reading_reply([&]() -> const common_chat_msg & { return session.feed(chunk); });   // as chat_feed reads it
        }
        r.fed = true;
        request_times times;
        r.out = chat_response(session, "stop", 1, 0, 1, 1, nullptr, times);
        return 0;
    });
    if (r.rc != 0) r.out = g_err;
    printf("rc %d%s: %s\n", r.rc, r.fed ? " (at the finish)" : "", r.out.c_str());
    return r;
}

static bool unreadable(const result & r) {
    return r.rc == 18 && r.out.rfind("chat: the model's reply couldn't be read in its chat format (", 0) == 0
        && r.out.find("the request may succeed if sent again") != std::string::npos;
}

int main(int argc, char ** argv) {
    if (argc != 2) { printf("usage: reply_unreadable_test <llama.cpp's models/templates>\n"); return 2; }
    const std::string dir = argv[1];
    common_chat_templates_ptr t = common_chat_templates_init(nullptr, read_file((dir + "/openai-gpt-oss-120b.jinja").c_str()));
    common_chat_templates_ptr qwen3 = common_chat_templates_init(nullptr, read_file((dir + "/Qwen-Qwen3-0.6B.jinja").c_str()));
    llama_token id = 1;
    for (std::string p : {"<|start|>", "<|end|>", "<|message|>", "<|channel|>", "<|constrain|>", "<|return|>", "<|call|>"}) {
        specials.ids.emplace(p, id);
        specials.tokens.emplace(id, common_peg_token{p, LLAMA_TOKEN_ATTR_CONTROL});
        id++;
    }
    common_chat_templates_set_specials(t.get(), specials);

    const std::string args = R"({"query":"history of the printing press"})";
    // a gpt-oss call of a tool the request didn't declare: refused while it is fed
    auto undeclared = chat(t.get(), "<|channel|>commentary to=web_fetch <|constrain|>json<|message|>" + args);
    CHECK(unreadable(undeclared));
    CHECK(!undeclared.fed);
    // a Qwen3 call with text after it: refused once it is finished
    const std::string call = "<tool_call>\n{\"name\": \"web_search\", \"arguments\": " + args + "}\n</tool_call>";
    auto after = chat(qwen3.get(), call + "and more");
    CHECK(unreadable(after));
    CHECK(after.fed);
    // replies they read: no failure, the call in the response
    for (const auto & [tmpl, reply] : {std::pair{t.get(), "<|channel|>commentary to=functions.web_search <|constrain|>json<|message|>" + args},
                                       std::pair{qwen3.get(), call}}) {
        auto read = chat(tmpl, reply);
        CHECK(read.rc == 0);
        CHECK(read.out.find("\"web_search\"") != std::string::npos);
    }
    // the request's own failure stays 7, and out of memory isn't taken for the reply's
    CHECK(guarded("chat", 7, []() -> int { throw std::invalid_argument("Missing 'role' in message"); }) == 7);
    CHECK(chat_failure(unreadable_reply("x")) == 18);
    CHECK(chat_failure(std::invalid_argument("x")) == 7);
    bool rethrown = false;
    try { reading_reply([]() -> int { throw std::bad_alloc(); }); } catch (const std::bad_alloc &) { rethrown = true; }
    CHECK(rethrown);
    t.reset();
    qwen3.reset();
    printf("ok\n");
    return 0;
}
