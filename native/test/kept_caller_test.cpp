// A chat's kept prompt start belongs to its caller (#1130): through the built llama library, on the CPU, on a made-up
// model that chats. The same long prompt from one caller twice keeps its start the second time (cached_tokens above 0);
// from another caller it is read whole (0), on a serial handle and on a batched one, where a chat is never given the
// slot of another caller's start. Run by kept_caller.sh.
//   kept_caller_test <libfornax_llama.so> <model.gguf>
#include <dlfcn.h>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>

typedef int (*piece_cb)(int, const char *, size_t, void *);
typedef void (*done_cb)(int, int, const char *, void *);
static void * (*create)(const char *, int, int, int);
static void * (*batched)(const char *, int, int, int, int);
static int (*chat)(void *, const char *, void *, void *, char **, uint64_t);
static int (*add)(void *, const char *, int *, uint64_t);
static int (*step)(void *, piece_cb, done_cb, void *);
static void (*release)(void *);
static int (*destroy)(void *);
static const char * (*last_error)();
static int bad = 0;
static std::string request;

static long cached_of(const char * response) {
    const char * c = response ? strstr(response, "\"cached_tokens\":") : nullptr;
    return c ? strtol(c + strlen("\"cached_tokens\":"), nullptr, 10) : -1;
}

static void expect(const char * what, long cached, bool kept) {
    bool ok = kept ? cached > 0 : cached == 0;
    printf("%s %s: cached_tokens %ld\n", ok ? "ok    " : "FAILED", what, cached);
    if (!ok) bad = 1;
}

static long serial(void * h, uint64_t caller) {
    char * out = nullptr;
    if (chat(h, request.c_str(), nullptr, nullptr, &out, caller) != 0) { printf("chat failed: %s\n", last_error()); exit(2); }
    long n = cached_of(out);
    release(out);
    return n;
}

struct done_t { bool done = false; long cached = -1; };
static void on_done(int, int rc, const char * response, void * user) {
    auto * d = (done_t *) user;
    d->done = true;
    d->cached = rc == 0 ? cached_of(response) : -1;
    if (rc != 0) printf("slot failed: %s\n", response);
}

// A chat in a free slot, run to its end: its slot and cached_tokens.
static long slotted(void * h, uint64_t caller, int * seq) {
    if (add(h, request.c_str(), seq, caller) != 0) { printf("add failed: %s\n", last_error()); exit(2); }
    done_t d;
    while (!d.done) if (step(h, nullptr, on_done, &d) < 0) { printf("step failed: %s\n", last_error()); exit(2); }
    return d.cached;
}

int main(int argc, char ** argv) {
    if (argc != 3) { printf("usage: kept_caller_test <libfornax_llama.so> <model.gguf>\n"); return 2; }
    void * lib = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL);
    if (!lib) { printf("dlopen: %s\n", dlerror()); return 2; }
    create = (decltype(create)) dlsym(lib, "fornax_llama_create");
    batched = (decltype(batched)) dlsym(lib, "fornax_llama_create_batched");
    chat = (decltype(chat)) dlsym(lib, "fornax_llama_chat_json");
    add = (decltype(add)) dlsym(lib, "fornax_llama_batch_add_json");
    step = (decltype(step)) dlsym(lib, "fornax_llama_batch_step");
    release = (decltype(release)) dlsym(lib, "fornax_llama_free");
    destroy = (decltype(destroy)) dlsym(lib, "fornax_llama_destroy");
    last_error = (decltype(last_error)) dlsym(lib, "fornax_llama_last_error");
    if (!create || !batched || !chat || !add || !step || !release || !destroy || !last_error) { printf("a symbol is missing\n"); return 2; }
    std::string words;
    for (int i = 0; i < 1100; i++) words += "a ";   // about 1,100 tokens: two whole ubatches to keep
    request = "{\"messages\": [{\"role\": \"user\", \"content\": \"" + words + "\"}], \"max_tokens\": 1, \"temperature\": 0}";

    void * h = create(argv[2], 0, 2048, 1);
    if (!h) { printf("create: %s\n", last_error()); return 2; }
    expect("serial, caller 1's first", serial(h, 1), false);
    expect("serial, caller 1's again: kept", serial(h, 1), true);
    expect("serial, caller 2's: read whole", serial(h, 2), false);
    expect("serial, caller 2's again: kept", serial(h, 2), true);
    expect("serial, caller 1's after caller 2's: read whole", serial(h, 1), false);
    expect("serial, no caller's (0): read whole", serial(h, 0), false);
    expect("serial, no caller's again: kept", serial(h, 0), true);
    destroy(h);

    h = batched(argv[2], 0, 2048, 2, 1);
    if (!h) { printf("batched create: %s\n", last_error()); return 2; }
    int s1 = -1, s2 = -1, s = -1;
    expect("slots, caller 1's first", slotted(h, 1, &s1), false);
    expect("slots, caller 2's: read whole", slotted(h, 2, &s2), false);
    bool apart = s1 != s2;
    printf("%s slots, caller 2's chat not given caller 1's slot (%d, %d)\n", apart ? "ok    " : "FAILED", s1, s2);
    if (!apart) bad = 1;
    long c = slotted(h, 1, &s);
    expect("slots, caller 1's again: kept", c, true);
    if (s != s1) { printf("FAILED slots, caller 1's again in slot %d, not its own %d\n", s, s1); bad = 1; }
    c = slotted(h, 2, &s);
    expect("slots, caller 2's again: kept", c, true);
    if (s != s2) { printf("FAILED slots, caller 2's again in slot %d, not its own %d\n", s, s2); bad = 1; }
    expect("slots, caller 3's: read whole, though both slots share its start", slotted(h, 3, &s), false);
    destroy(h);
    return bad;
}
