// Gemma 4's grammar for a json_schema request with thinking off, from llama.cpp's own chat code, with no model: patch
// 0035 (#1392). Gemma 4's template only turns thinking on: off, E4B's generation prompt (<|turn>model\n) leaves the
// thought channel unopened but not closed, and its grammar was optional(thought) + response_format whatever
// enable_thinking said, so E4B opened <|channel>thought by itself and thought before the JSON. With thinking off the
// grammar now allows only an empty thought there, as the 31B template writes in its generation prompt, and the empty
// one still parses to the answer as content; with thinking on, a thought is allowed as before.
// On llama.cpp's copy of the 31B template (models/templates), as it is and without the empty thought it writes for
// thinking off, which is E4B's case; and on E4B's own, read from its GGUF (native/test/templates). Given Gemma 4's GGUF too, its vocabulary alone is loaded (no weights, no backend),
// and the grammar and reply are its own template's and tokens, as a loaded model's are.
#include "chat.h"
#include "common.h"
#include "llama.h"
#include "../src/llama-grammar.h"
#include <cstdio>
#include <fstream>
#include <memory>
#include <sstream>
#include <string>
#include <utility>
#include <vector>

#define CHECK(c) do { if (!(c)) { printf("FAILED line %d: %s\n", __LINE__, #c); return 1; } } while (0)

static const llama_vocab * vocab = nullptr;   // the GGUF's, when given

static std::string read(const char * path) {
    std::ifstream f(path);
    std::stringstream s;
    s << f.rdbuf();
    return s.str();
}

static void replace_all(std::string & s, const std::string & what, const std::string & with) {
    for (size_t at = s.find(what); at != std::string::npos; at = s.find(what, at + with.size())) s.replace(at, what.size(), with);
}

// The text as a model's tokens, each a piece and its id: the GGUF's tokens, or one text token per UTF-8 character (a
// template loaded without a model has no special tokens: its grammar spells them as text)
static std::vector<std::pair<std::string, llama_token>> pieces(const std::string & text) {
    std::vector<std::pair<std::string, llama_token>> out;
    if (vocab) {
        for (llama_token tok : common_tokenize(vocab, text, false, true)) out.emplace_back(common_token_to_piece(vocab, tok, true), tok);
        return out;
    }
    for (size_t pos = 0; pos < text.size();) {
        size_t len = 1;
        while (pos + len < text.size() && (static_cast<unsigned char>(text[pos + len]) & 0xC0) == 0x80) len++;
        out.emplace_back(text.substr(pos, len), 0);
        pos += len;
    }
    return out;
}

static common_chat_input tokenize(const std::string & text) {
    common_chat_input in;
    for (const auto & [piece, id] : pieces(text)) in.append(piece, id);
    return in;
}

// A json_schema request asked by the user alone, with thinking as given, as fornax_llama.cpp makes its session
static std::unique_ptr<common_chat_session> session(const common_chat_templates * t, bool thinking) {
    common_chat_templates_inputs in;
    common_chat_msg user;
    user.role = "user";
    user.content = "Summarise this email thread.";
    in.messages = {user};
    in.json_schema = R"({"type": "object", "properties": {"summary": {"type": "string"}}, "required": ["summary"]})";
    in.reasoning_format = COMMON_REASONING_FORMAT_DEEPSEEK;   // as fornax_llama.cpp asks: thinking to reasoning_content
    in.enable_thinking = thinking;
    common_chat_session_params sp;
    if (!vocab) sp.tokenize = tokenize;
    return std::make_unique<common_chat_session>(t, vocab, in, sp);
}

// Whether the session's grammar takes the whole reply, after the generation prompt, a token at a time
static bool accepts(const common_chat_session & s, const std::string & reply) {
    std::unique_ptr<llama_grammar> g(llama_grammar_init_impl(vocab, s.grammar().c_str(), "root", false, nullptr, 0, nullptr, 0));
    if (!g) { printf("grammar didn't parse\n"); return false; }
    try {
        for (const auto & [piece, tok] : pieces(s.generation_prompt() + reply)) llama_grammar_accept_token(*g, tok, piece);
    } catch (const std::exception &) {
        return false;
    }
    for (const auto & stack : llama_grammar_get_stacks(g.get())) if (stack.empty()) return true;
    return false;
}

// The whole reply as the session reads it, fed a token at a time and finished, as fornax_llama.cpp's chat_feed does
static common_chat_msg parse(common_chat_session & s, const std::string & reply) {
    for (const auto & [piece, tok] : pieces(reply)) {
        common_chat_input chunk;
        chunk.append(piece, tok);
        s.feed(chunk);
    }
    return s.finish();
}

static const std::string answer  = "```json\n{\"summary\": \"Leeds is booked.\"}\n```";
static const std::string thought = "<|channel>thought\nThe thread is about a venue.<channel|>";
static const std::string empty   = "<|channel>thought\n<channel|>";

// With thinking off, the answer alone and after an empty thought, never after a thought; with it on, after one too.
// `closes`: the template writes the empty thought in its generation prompt itself.
static int check(const common_chat_templates * t, bool closes) {
    auto off = session(t, false), on = session(t, true);
    CHECK(!off->grammar().empty());
    CHECK(accepts(*off, answer));
    CHECK(!accepts(*off, thought + answer));
    CHECK(accepts(*on, answer));
    CHECK(accepts(*on, thought + answer));
    if (!closes) {
        CHECK(accepts(*off, empty + answer));   // a model may still write the empty thought itself
        auto msg = parse(*off, empty + answer);
        CHECK(msg.reasoning_content.empty());
        CHECK(msg.content == "{\"summary\": \"Leeds is booked.\"}");
    }
    return 0;
}

// gemma4_no_thought <llama.cpp's Gemma 4 31B template, or E4B's> [Gemma 4's GGUF]
int main(int argc, char ** argv) {
    if (argc != 2 && argc != 3) { printf("usage: gemma4_no_thought <template.jinja> [model.gguf]\n"); return 2; }
    if (argc == 3) {
        llama_log_set([](ggml_log_level, const char *, void *) {}, nullptr);
        llama_model_params mp = llama_model_default_params();
        mp.vocab_only = true;
        llama_model * model = llama_model_load_from_file(argv[2], mp);
        CHECK(model != nullptr);
        vocab = llama_model_get_vocab(model);
        auto t = common_chat_templates_init(model, "");
        // the GGUF's own template, which writes nothing in its generation prompt for thinking off (E4B's)
        int rc = check(t.get(), session(t.get(), false)->generation_prompt().find("<channel|>") != std::string::npos);
        t.reset();
        llama_model_free(model);
        if (rc == 0) printf("ok\n");
        return rc;
    }
    const std::string closed = read(argv[1]);
    CHECK(!closed.empty());
    if (closed.find(R"({{- '<|channel>thought\n<channel|>' -}})") == std::string::npos) {
        // a template that writes no empty thought for thinking off, E4B's own (native/test/templates)
        auto t = common_chat_templates_init(nullptr, closed);
        CHECK(session(t.get(), false)->generation_prompt().find("<channel|>") == std::string::npos);
        if (check(t.get(), false) != 0) return 1;
        printf("ok\n");
        return 0;
    }
    std::string open = closed;
    replace_all(open, R"({{- '<|channel>thought\n<channel|>' -}})", "");
    CHECK(open != closed);   // the 31B template writes the empty thought for thinking off: taken out, it is E4B's case
    auto closed_t = common_chat_templates_init(nullptr, closed), open_t = common_chat_templates_init(nullptr, open);
    CHECK(session(closed_t.get(), false)->generation_prompt().find("<channel|>") != std::string::npos);
    CHECK(session(open_t.get(), false)->generation_prompt().find("<channel|>") == std::string::npos);
    if (check(closed_t.get(), true) != 0 || check(open_t.get(), false) != 0) return 1;
    printf("ok\n");
    return 0;
}
