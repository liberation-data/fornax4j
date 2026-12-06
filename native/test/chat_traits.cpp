// What a GGUF's chat template can do, read from its header by fornax_llama_chat_traits, without loading the model or
// starting a backend. Through the built library, on made-up files of a header and a template only.
#include <dlfcn.h>
#include <cstdio>
#include <cstdlib>
#include <string>

// chat_traits <library> <model.gguf> <the bitmask wanted: 1 tools, 2 no tool format, 4 thinking; -1 unreadable>
int main(int argc, char ** argv) {
    if (argc != 4) { printf("usage: see chat_traits.cpp\n"); return 2; }
    void * lib = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL);
    if (!lib) { printf("dlopen: %s\n", dlerror()); return 2; }
    auto traits = (int (*)(const char *)) dlsym(lib, "fornax_llama_chat_traits");
    auto started = (int (*)()) dlsym(lib, "fornax_llama_backend_started");
    auto last = (const char * (*)()) dlsym(lib, "fornax_llama_last_error");
    if (!traits || !started || !last) { printf("missing a function\n"); return 2; }
    const int want = atoi(argv[3]), got = traits(argv[2]);
    printf("%d%s%s\n", got, got < 0 ? ": " : "", got < 0 ? last() : "");
    if (got != want) { printf("FAILED: wanted %d\n", want); return 1; }
    if (got < 0 && std::string(last()).empty()) { printf("FAILED: -1 without saying why\n"); return 1; }
    if (started()) { printf("FAILED: reading the template started the backends\n"); return 1; }
    return 0;
}
