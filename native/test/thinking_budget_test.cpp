// The reasoning budget chat_sampling sets for thinking off (#1392), built with fornax_llama.cpp itself (SHIM), with no
// model: each template's vocabulary alone loaded, from llama.cpp's own vocab GGUFs (models/ggml-vocab-*.gguf), and its
// template from models/templates. With thinking off, a template that names thinking tags gets a budget of 0: its start
// tag, its end tags, and its first end tag forced (Gemma 4's <channel|>, never <|tool_call>, with tools too). The
// sampler is fed the generation prompt first, as common_sampler_init feeds it: a prompt that closes its own block
// (Qwen3's empty <think></think>, Gemma 4 31B's empty thought) leaves it done, a prompt with none (Gemma 4 E4B's)
// leaves it waiting, so nothing is forced until the model opens a thought, which is then closed at once. With thinking
// on, and for a template with no thinking tags (Llama 3.1), the sampling has no budget, as before.
// Qwen3's vocab is llama.cpp's Qwen2 one (ggml-vocab-qwen35.gguf) with Qwen3's added tokens put in at their ids, as
// thinking_budget.sh writes it, so that <think> and </think> are a token each, as a Qwen3 GGUF's are.
//   thinking_budget_test <llama.cpp's models> <Qwen3's vocab>
#include SHIM
#include "reasoning-budget.h"
#include <climits>
#include <fstream>
#include <sstream>

#define CHECK(c) do { if (!(c)) { printf("FAILED line %d: %s\n", __LINE__, #c); return 1; } } while (0)

static std::string read_file(const std::string & path) {
    std::ifstream f(path);
    std::stringstream s;
    s << f.rdbuf();
    return s.str();
}

static const char * TOOLS = R"(, "tools": [{"type": "function", "function": {"name": "get_time", "description": "The time now",
                                 "parameters": {"type": "object", "properties": {}}}}])";

// A request's sampling, as a chat makes it: chat_inputs, the session, then chat_sampling. `extra`: more of the
// request, after its messages.
static common_params_sampling sampling(const common_chat_templates * t, const llama_vocab * vocab, const std::string & extra) {
    common_json req = common_json::parse(R"({"messages": [{"role": "user", "content": "What time is it?"}])" + extra + "}");
    common_chat_session session(t, vocab, chat_inputs(req));
    return chat_sampling(req, session, vocab);
}

static bool no_budget(const common_params_sampling & sp) {
    return sp.reasoning_budget_tokens == -1 && sp.reasoning_budget_start.empty() && sp.reasoning_budget_end.empty()
        && sp.reasoning_budget_forced.empty();
}

// The reasoning budget sampler as common_sampler_init makes it, fed the generation prompt
struct budget {
    llama_sampler * s = nullptr;
    explicit budget(const llama_vocab * vocab, const common_params_sampling & sp) {
        s = common_reasoning_budget_init(vocab, {sp.reasoning_budget_start}, sp.reasoning_budget_end, sp.reasoning_budget_forced,
                                         sp.reasoning_budget_tokens < 0 ? INT_MAX : sp.reasoning_budget_tokens);
        auto prompt = common_tokenize(vocab, sp.generation_prompt, false, true);
        for (size_t i = 0; i < prompt.size(); i++) {
            const std::string piece = common_token_to_piece(vocab, prompt[i], true);
            if (i == 0 && std::isspace((unsigned char) piece[0]) && !std::isspace((unsigned char) sp.generation_prompt[0])) continue;
            llama_sampler_accept(s, prompt[i]);
        }
    }
    ~budget() { llama_sampler_free(s); }
    common_reasoning_budget_state state() const { return common_reasoning_budget_get_state(s); }
    void accept(const llama_tokens & toks) { for (llama_token t : toks) llama_sampler_accept(s, t); }
    // The one token the sampler leaves a model, or LLAMA_TOKEN_NULL when it leaves them all
    llama_token forced(const llama_vocab * vocab) const {
        std::vector<llama_token_data> data;
        for (llama_token id = 0; id < llama_vocab_n_tokens(vocab); id++) data.push_back({id, 0.0f, 0.0f});
        llama_token_data_array cur = {data.data(), data.size(), -1, false};
        llama_sampler_apply(s, &cur);
        llama_token left = LLAMA_TOKEN_NULL;
        size_t n = 0;
        for (const auto & d : data) if (d.logit != -INFINITY) { left = d.id; n++; }
        return n == 1 ? left : LLAMA_TOKEN_NULL;
    }
};

struct vocab_model {
    llama_model * m = nullptr;
    explicit vocab_model(const std::string & path) {
        llama_model_params mp = llama_model_default_params();
        mp.vocab_only = true;
        m = llama_model_load_from_file(path.c_str(), mp);
    }
    ~vocab_model() { if (m) llama_model_free(m); }
};

static void replace_all(std::string & s, const std::string & what, const std::string & with) {
    for (size_t at = s.find(what); at != std::string::npos; at = s.find(what, at + with.size())) s.replace(at, what.size(), with);
}

// Gemma 4: the 31B template as it is (`closes`: an empty thought in its generation prompt for thinking off), or
// without it, which is E4B's case
static int gemma4(const vocab_model & vm, const std::string & src, bool closes) {
    const llama_vocab * v = llama_model_get_vocab(vm.m);
    auto t = common_chat_templates_init(vm.m, src);
    const llama_tokens start = common_tokenize(v, "<|channel>thought", false, true), close = common_tokenize(v, "<channel|>", false, true),
                       call = common_tokenize(v, "<|tool_call>", false, true);
    for (const char * extra : {"", TOOLS}) {
        auto sp = sampling(t.get(), v, std::string(", \"enable_thinking\": false") + extra);
        CHECK(sp.reasoning_budget_tokens == 0);
        CHECK(sp.reasoning_budget_start == start);
        CHECK(sp.reasoning_budget_end.size() == 2 && sp.reasoning_budget_end[0] == close && sp.reasoning_budget_end[1] == call);
        CHECK(sp.reasoning_budget_forced == close);   // the thought's end, never a tool call's start
        CHECK(close.size() == 1);
        budget b(v, sp);
        CHECK(b.state() == (closes ? REASONING_BUDGET_DONE : REASONING_BUDGET_IDLE));
        CHECK(b.forced(v) == LLAMA_TOKEN_NULL);   // the prompt forces nothing
        b.accept(start);                          // the model opens a thought anyway: closed at once
        CHECK(b.state() == REASONING_BUDGET_FORCING);
        CHECK(b.forced(v) == close[0]);
        // chat_template_kwargs' switch is read the same
        auto kw = sampling(t.get(), v, std::string(R"(, "chat_template_kwargs": {"enable_thinking": false})") + extra);
        CHECK(kw.reasoning_budget_tokens == 0 && kw.reasoning_budget_forced == close);
        // thinking on: no budget, as before
        CHECK(no_budget(sampling(t.get(), v, extra)));
        CHECK(no_budget(sampling(t.get(), v, std::string(R"(, "enable_thinking": true, "chat_template_kwargs": {"enable_thinking": false})") + extra)));
    }
    return 0;
}

int main(int argc, char ** argv) {
    if (argc != 3) { printf("usage: thinking_budget_test <llama.cpp's models> <Qwen3's vocab>\n"); return 2; }
    const std::string dir = argv[1], qwen3_vocab = argv[2];
    llama_log_set([](ggml_log_level, const char *, void *) {}, nullptr);

    vocab_model gemma(dir + "/ggml-vocab-gemma-4.gguf");
    CHECK(gemma.m != nullptr);
    const std::string closed = read_file(dir + "/templates/google-gemma-4-31B-it.jinja");
    std::string open = closed;
    replace_all(open, R"({{- '<|channel>thought\n<channel|>' -}})", "");
    CHECK(open != closed);
    printf("== %-28s ", "gemma-4-31B-it"); if (gemma4(gemma, closed, true) != 0) return 1; printf("ok\n");
    printf("== %-28s ", "gemma-4 without its thought"); if (gemma4(gemma, open, false) != 0) return 1; printf("ok\n");

    // Qwen3 and Qwen3.5: thinking off closes its own block in the generation prompt, which leaves the budget done, so
    // nothing is forced after it (no stray </think>), and a <think> the model writes is closed at once
    vocab_model qwen(qwen3_vocab);
    CHECK(qwen.m != nullptr);
    const llama_vocab * qv = llama_model_get_vocab(qwen.m);
    CHECK(common_tokenize(qv, "<think>", false, true).size() == 1 && common_tokenize(qv, "</think>", false, true).size() == 1);
    for (const char * name : {"Qwen-Qwen3-0.6B", "Qwen3.5-4B"}) {
        auto t = common_chat_templates_init(qwen.m, read_file(dir + "/templates/" + name + ".jinja"));
        printf("== %-28s ", name);
        auto sp = sampling(t.get(), qv, ", \"enable_thinking\": false");
        CHECK(sp.reasoning_budget_tokens == 0 && sp.reasoning_budget_start == common_tokenize(qv, "<think>", false, true));
        CHECK(sp.generation_prompt.find("<think>") != std::string::npos && sp.generation_prompt.find("</think>") != std::string::npos);
        budget b(qv, sp);
        CHECK(b.state() == REASONING_BUDGET_DONE);
        CHECK(b.forced(qv) == LLAMA_TOKEN_NULL);
        b.accept(sp.reasoning_budget_start);
        CHECK(b.state() == REASONING_BUDGET_FORCING);
        CHECK(b.forced(qv) == sp.reasoning_budget_forced[0]);
        CHECK(no_budget(sampling(t.get(), qv, "")));
        printf("ok\n");
    }

    // Llama 3.1: no thinking tags, so thinking off sets no budget
    {
        vocab_model llama3(dir + "/ggml-vocab-llama-bpe.gguf");
        CHECK(llama3.m != nullptr);
        const llama_vocab * v = llama_model_get_vocab(llama3.m);
        auto t = common_chat_templates_init(llama3.m, read_file(dir + "/templates/meta-llama-Llama-3.1-8B-Instruct.jinja"));
        printf("== %-28s ", "Llama-3.1-8B-Instruct");
        CHECK(no_budget(sampling(t.get(), v, ", \"enable_thinking\": false")));
        CHECK(no_budget(sampling(t.get(), v, std::string(", \"enable_thinking\": false") + TOOLS)));
        CHECK(no_budget(sampling(t.get(), v, "")));
        printf("ok\n");
    }
    return 0;
}
