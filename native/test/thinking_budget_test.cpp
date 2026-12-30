// The reasoning budget chat_sampling sets for thinking off (#1392), built with fornax_llama.cpp itself (SHIM), with no
// model: each template's vocabulary alone loaded, from llama.cpp's own vocab GGUFs (models/ggml-vocab-*.gguf). The
// templates are the models' own, tokenizer.chat_template read from their GGUFs, where llama.cpp's copy differs, in
// native/test/templates (Gemma 4 E4B, Qwen3, Qwen3.5, DeepSeek-R1-Distill-Qwen-32B: see its README); else llama.cpp's
// copies, models/templates (Gemma 4 31B, gpt-oss, whose 20b GGUF's is the same, Ministral 3 Reasoning,
// DeepSeek-R1-Distill-Llama-8B, Llama 3.1). Only Gemma 4, the chat format llama.cpp parses as Gemma 4's
// (COMMON_CHAT_FORMAT_PEG_GEMMA4), gets a budget with thinking off: 0, its start tag, its end tags, and its first end
// tag forced (<channel|>, never <|tool_call>, with tools or a response format too). The sampler is fed the generation
// prompt first, as common_sampler_init feeds it: 31B's closes its own empty thought, which leaves the budget done;
// E4B's has none and leaves it waiting, so nothing is forced until the model opens a thought, which is then closed at
// once. Every other template sets no budget, thinking on or off, as in 0.4.11: Qwen3's and Qwen3.5's write an empty
// thought themselves; DeepSeek-R1's distills always think, and their own templates (unlike llama.cpp's copy of the Qwen
// 32B's) neither open nor close the thought, so a budget of 0 would cut the model's thought at its first token;
// gpt-oss's and Ministral 3 Reasoning's ignore enable_thinking; Llama 3.1's has no thinking tags.
// Qwen3's vocab is llama.cpp's Qwen2 one (ggml-vocab-qwen35.gguf) with Qwen3's added tokens put in at their ids, as
// thinking_budget.sh writes it, so that <think> and </think> are a token each, as a Qwen3 GGUF's are.
//   thinking_budget_test <llama.cpp's models> <Qwen3's vocab> <native/test/templates>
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
// A response format, as fornax-llama sends a json_schema one (#1392's case)
static const char * SCHEMA = R"(, "json_schema": {"type": "object", "properties": {"time": {"type": "string"}},
                                  "required": ["time"]})";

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

// Gemma 4's template, `closes`: whether its generation prompt for thinking off has an empty thought (31B's) or none (E4B's)
static int gemma4(const vocab_model & vm, const std::string & src, bool closes) {
    const llama_vocab * v = llama_model_get_vocab(vm.m);
    auto t = common_chat_templates_init(vm.m, src);
    CHECK(common_chat_session(t.get(), v, chat_inputs(common_json::parse(R"({"messages": [{"role": "user", "content": "Hi"}]})"))).format()
          == COMMON_CHAT_FORMAT_PEG_GEMMA4);
    const llama_tokens start = common_tokenize(v, "<|channel>thought", false, true), close = common_tokenize(v, "<channel|>", false, true),
                       call = common_tokenize(v, "<|tool_call>", false, true);
    for (const char * extra : {"", TOOLS, SCHEMA}) {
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

// A template other than Gemma 4's: no budget, thinking on or off, with tools, a response format or neither
static int none(const llama_vocab * v, const common_chat_templates * t) {
    for (const char * extra : {"", TOOLS, SCHEMA}) {
        CHECK(no_budget(sampling(t, v, std::string(", \"enable_thinking\": false") + extra)));
        CHECK(no_budget(sampling(t, v, std::string(R"(, "chat_template_kwargs": {"enable_thinking": false})") + extra)));
        CHECK(no_budget(sampling(t, v, extra)));
    }
    return 0;
}

int main(int argc, char ** argv) {
    if (argc != 4) { printf("usage: thinking_budget_test <llama.cpp's models> <Qwen3's vocab> <native/test/templates>\n"); return 2; }
    const std::string dir = argv[1], qwen3_vocab = argv[2], own = argv[3];
    llama_log_set([](ggml_log_level, const char *, void *) {}, nullptr);
    int failed = 0;
    auto run = [&](const char * name, int rc) { printf("== %-41s %s\n", name, rc == 0 ? "ok" : "FAILED"); failed |= rc; };

    vocab_model gemma(dir + "/ggml-vocab-gemma-4.gguf");
    CHECK(gemma.m != nullptr);
    run("gemma-4-31B-it", gemma4(gemma, read_file(dir + "/templates/google-gemma-4-31B-it.jinja"), true));
    run("gemma-4-E4B-it (its GGUF's)", gemma4(gemma, read_file(own + "/ggml-org-gemma-4-E4B-it.jinja"), false));

    vocab_model qwen(qwen3_vocab);
    CHECK(qwen.m != nullptr);
    const llama_vocab * qv = llama_model_get_vocab(qwen.m);
    CHECK(common_tokenize(qv, "<think>", false, true).size() == 1 && common_tokenize(qv, "</think>", false, true).size() == 1);
    vocab_model llama3(dir + "/ggml-vocab-llama-bpe.gguf");
    CHECK(llama3.m != nullptr);
    const llama_vocab * lv = llama_model_get_vocab(llama3.m);
    // GPT-2's vocab stands in for gpt-oss's and Ministral's: a budget would be set from the template's tags, whatever
    // tokens they make
    vocab_model gpt2(dir + "/ggml-vocab-gpt-2.gguf");
    CHECK(gpt2.m != nullptr);
    const llama_vocab * gv = llama_model_get_vocab(gpt2.m);
    struct { const char * name; const llama_vocab * v; llama_model * m; std::string path; } others[] = {
        {"Qwen3-0.6B (its GGUF's)",                 qv, qwen.m,   own + "/Qwen-Qwen3-0.6B.jinja"},
        {"Qwen3.5-4B (its GGUF's)",                 qv, qwen.m,   own + "/unsloth-Qwen3.5-4B.jinja"},
        {"R1-Distill-Qwen-32B (its GGUF's)",        qv, qwen.m,   own + "/unsloth-DeepSeek-R1-Distill-Qwen-32B.jinja"},
        {"R1-Distill-Qwen-32B (llama.cpp's)",       qv, qwen.m,   dir + "/templates/deepseek-ai-DeepSeek-R1-Distill-Qwen-32B.jinja"},
        {"R1-Distill-Llama-8B (llama.cpp's)",       lv, llama3.m, dir + "/templates/deepseek-ai-DeepSeek-R1-Distill-Llama-8B.jinja"},
        {"gpt-oss (llama.cpp's, the 20b GGUF's)",   gv, gpt2.m,   dir + "/templates/openai-gpt-oss-120b.jinja"},
        {"Ministral-3-14B-Reasoning (llama.cpp's)", gv, gpt2.m,   dir + "/templates/mistralai-Ministral-3-14B-Reasoning-2512.jinja"},
        {"Llama-3.1-8B-Instruct (llama.cpp's)",     lv, llama3.m, dir + "/templates/meta-llama-Llama-3.1-8B-Instruct.jinja"},
    };
    for (const auto & o : others) {
        const std::string src = read_file(o.path);
        CHECK(!src.empty());
        auto t = common_chat_templates_init(o.m, src);
        run(o.name, none(o.v, t.get()));
    }
    return failed;
}
