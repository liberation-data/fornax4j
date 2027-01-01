// A chat's response has llama-server's "timings" (#1086), measured in the engine, serial and in a batched handle's slots:
// every field, its counts the usage's (prompt_n the prompt's tokens less those kept, cache_n those kept, predicted_n the
// reply's), its prompt's read timed, and its generation timed once it has more than one token. A second chat with the
// same prompt keeps its start, and reads less. A read stopped part-way counts only the tokens it read, a request
// cancelled before its first step none, and a raw prompt in a slot has them too. Through the built library, on the
// CPU, on a made-up model that chats (log_gguf.py).
//   timings_test <libfornax_llama.so> <model.gguf>
#include <dlfcn.h>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

static int bad = 0;

static void check(bool ok, const std::string & what, const std::string & response) {
    printf("%s %s\n", ok ? "ok    " : "FAILED", what.c_str());
    if (!ok) { printf("       %s\n", response.c_str()); bad = 1; }
}

// The number after "key": in the JSON, the first one at or after `after` (the "timings" object's start); NAN for none.
static double number(const std::string & json, const char * key, size_t after = 0) {
    const std::string k = std::string("\"") + key + "\":";
    size_t at = json.find(k, after);
    return at == std::string::npos ? NAN : strtod(json.c_str() + at + k.size(), nullptr);
}

// Checks one response's timings against its usage; the cache_n it reported.
static double timings(const std::string & r, const std::string & what) {
    const size_t t = r.find("\"timings\":");
    check(t != std::string::npos, what + ": has timings", r);
    if (t == std::string::npos) return 0;
    for (const char * k : {"cache_n", "prompt_n", "prompt_ms", "prompt_per_token_ms", "prompt_per_second", "predicted_n",
                           "predicted_ms", "predicted_per_token_ms", "predicted_per_second"})
        check(number(r, k, t) == number(r, k, t), what + ": has " + k, r);   // not NAN
    const double prompt = number(r, "prompt_tokens"), cached = number(r, "cached_tokens"),
                 generated = number(r, "completion_tokens");
    check(number(r, "cache_n", t) == cached, what + ": cache_n is the tokens kept", r);
    check(number(r, "prompt_n", t) == prompt - cached && prompt - cached > 0, what + ": prompt_n is the tokens read", r);
    check(number(r, "predicted_n", t) == generated, what + ": predicted_n is the reply's tokens", r);
    check(number(r, "prompt_ms", t) > 0, what + ": the prompt's read timed", r);
    check(number(r, "prompt_per_second", t) > 0, what + ": and its rate", r);
    if (generated > 1) {
        check(number(r, "predicted_ms", t) > 0, what + ": the generation timed", r);
        check(number(r, "predicted_per_second", t) > 0, what + ": and its rate", r);
    } else {
        check(number(r, "predicted_per_second", t) == 0, what + ": a reply of one token has no generation steps", r);
    }
    return number(r, "cache_n", t);
}

struct done_t { std::vector<std::string> responses; int failed = 0; };

int main(int argc, char ** argv) {
    if (argc != 3) { printf("usage: timings_test <libfornax_llama.so> <model.gguf>\n"); return 2; }
    void * lib = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL);
    if (!lib) { printf("dlopen: %s\n", dlerror()); return 2; }
    auto create = (void * (*)(const char *, int, int, int)) dlsym(lib, "fornax_llama_create");
    auto batched = (void * (*)(const char *, int, int, int, int)) dlsym(lib, "fornax_llama_create_batched");
    auto chat = (int (*)(void *, const char *, void *, void *, char **, uint64_t)) dlsym(lib, "fornax_llama_chat_json");
    auto add = (int (*)(void *, const char *, int *, uint64_t)) dlsym(lib, "fornax_llama_batch_add_json");
    auto add_raw = (int (*)(void *, const char *, int, float, float, float, unsigned, int *))
            dlsym(lib, "fornax_llama_batch_add_raw");
    auto cancel = (void (*)(void *, int)) dlsym(lib, "fornax_llama_batch_cancel");
    using piece_cb = int (*)(int, const char *, size_t, void *);
    using done_cb = void (*)(int, int, const char *, void *);
    auto step = (int (*)(void *, piece_cb, done_cb, void *)) dlsym(lib, "fornax_llama_batch_step");
    auto destroy = (void (*)(void *)) dlsym(lib, "fornax_llama_destroy");
    auto release = (void (*)(void *)) dlsym(lib, "fornax_llama_free");
    auto err = (const char * (*)()) dlsym(lib, "fornax_llama_last_error");
    if (!create || !batched || !chat || !add || !add_raw || !cancel || !step || !destroy || !release || !err) { printf("a symbol is missing\n"); return 2; }
    // a prompt of more than a ubatch (512 tokens), so that a second chat keeps its first whole ubatch (#1043)
    const std::string req = "{\"messages\": [{\"role\": \"user\", \"content\": \"" + std::string(1100, 'a')
            + "\"}], \"max_tokens\": 4, \"seed\": 7}";
    const char * request = req.c_str();

    void * h = create(argv[2], 0, 2048, 1);
    if (!h) { printf("create: %s\n", err()); return 2; }
    double kept[2] = {0, 0};
    for (int i = 0; i < 2; i++) {
        char * out = nullptr;
        int rc = chat(h, request, nullptr, nullptr, &out, 0);
        if (rc != 0 || !out) { printf("chat: %d %s\n", rc, err()); return 2; }
        kept[i] = timings(out, std::string("serial, chat ") + std::to_string(i + 1));
        release(out);
    }
    check(kept[0] == 0 && kept[1] > 0, "serial: the second chat keeps the first's prompt start", "");
    {
        // stopped at its first chance, after its first ubatch: of another prompt, so none of it is kept
        const std::string other = "{\"messages\": [{\"role\": \"user\", \"content\": \"" + std::string(1100, 'b')
                + "\"}], \"max_tokens\": 4}";
        using token_cb = int (*)(const char *, size_t, void *);
        token_cb stop = [](const char *, size_t, void *) { return 1; };
        char * out = nullptr;
        int rc = chat(h, other.c_str(), (void *) stop, nullptr, &out, 0);
        if (rc != 0 || !out) { printf("chat: %d %s\n", rc, err()); return 2; }
        const std::string r = out;
        release(out);
        const size_t t = r.find("\"timings\":");
        check(t != std::string::npos && number(r, "cache_n", t) == 0 && number(r, "prompt_n", t) == 512
                      && number(r, "prompt_tokens") > 512 && number(r, "prompt_ms", t) > 0,
              "serial: a read stopped part-way counts the tokens it read", r);
    }
    destroy(h);

    h = batched(argv[2], 0, 2048, 2, 1);
    if (!h) { printf("create_batched: %s\n", err()); return 2; }
    done_t done;
    done_cb on_done = [](int, int rc, const char * response, void * user) {
        auto * d = (done_t *) user;
        if (rc == 0) d->responses.emplace_back(response); else d->failed++;
    };
    // one chat, then the same again (a prompt read alone in its steps is kept, #1043), then two at once
    for (int round : {1, 1, 2}) {
        int seq;
        for (int i = 0; i < round; i++)
            if (add(h, request, &seq, 0) != 0) { printf("batch_add_json: %s\n", err()); return 2; }
        for (int n = 0; n < 200 && step(h, nullptr, on_done, &done) > 0; n++) {}
    }
    check(done.failed == 0 && done.responses.size() == 4, "slots: four chats, two of them at once", "");
    double slot_kept[4] = {0, 0, 0, 0};
    for (size_t i = 0; i < done.responses.size() && i < 4; i++)
        slot_kept[i] = timings(done.responses[i], "slots, chat " + std::to_string(i + 1));
    check(slot_kept[0] == 0 && slot_kept[1] > 0, "slots: the second chat keeps the first's prompt start", "");

    // cancelled before its first step: nothing read, nothing timed
    done.responses.clear();
    int seq;
    if (add(h, request, &seq, 0) != 0) { printf("batch_add_json: %s\n", err()); return 2; }
    cancel(h, seq);
    for (int n = 0; n < 200 && step(h, nullptr, on_done, &done) > 0; n++) {}
    {
        const std::string r = done.responses.empty() ? "" : done.responses[0];
        const size_t t = r.find("\"timings\":");
        check(done.responses.size() == 1 && t != std::string::npos && number(r, "prompt_n", t) == 0
                      && number(r, "prompt_ms", t) == 0 && number(r, "predicted_n", t) == 0,
              "slots: a request cancelled before its first step read nothing", r);
    }

    // a raw prompt: its usage's counts, none kept
    done.responses.clear();
    if (add_raw(h, std::string(600, 'c').c_str(), 4, 0.0f, 1.0f, 0.0f, 7, &seq) != 0) { printf("batch_add_raw: %s\n", err()); return 2; }
    for (int n = 0; n < 200 && step(h, nullptr, on_done, &done) > 0; n++) {}
    {
        const std::string r = done.responses.empty() ? "" : done.responses[0];
        const size_t t = r.find("\"timings\":");
        check(done.responses.size() == 1 && t != std::string::npos && number(r, "cache_n", t) == 0
                      && number(r, "prompt_n", t) == number(r, "prompt_tokens")
                      && number(r, "predicted_n", t) == number(r, "completion_tokens") && number(r, "prompt_ms", t) > 0,
              "slots: a raw prompt's timings", r);
    }
    destroy(h);
    printf("%s\n", bad ? "FAILED" : "all ok");
    return bad;
}
