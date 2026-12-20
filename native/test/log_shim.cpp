// Opens a model through a built shim, as Java would, for log.sh: the file is made up, so the engine fails to load it and
// logs why, naming what the file holds. No model is loaded.
//   log_shim <library> <kind> <path or config JSON> [request [replacement file]]
// For tts, the path may be "<model>|<mmproj>". Kind llama_kv reads a GGUF's header as the server does before it loads
// the model (fornax_llama_kv_bytes). With a request, the model opens (a made-up one that does) and the request is run: chat_json for llama, else P_run. With a
// replacement, it is moved over the file once the model is open, so what the run reads of the file again is it. With
// --reopen, the model opens (one that does), the request (if any) is run on it, and the second config is opened twice
// (one that is refused, each time logging the same line through ggml): the engine's logger, set when the engine first
// set up its backend (at the open, or in the run), should still be the one that sees the second line, and collapse it.
#include <dlfcn.h>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include "fornax_engine.h"
int main(int argc, char ** argv) {
    const bool reopen = argc >= 6 && !strcmp(argv[4], "--reopen");
    if (argc != 4 && argc != 5 && argc != 7 && !(reopen && argc <= 7)) {
        fprintf(stderr, "usage: log_shim <library> llama|llama_kv|tts|whisper|<engine> <path or config> [request [replacement file]]\n"
                        "       log_shim <library> <engine> <config> --reopen <config> [request]\n");
        return 2;
    }
    void * lib = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL);
    if (!lib) { printf("dlopen: %s\n", dlerror()); return 2; }
    const char * kind = argv[2], * arg = argv[3], * request = reopen ? (argc == 7 ? argv[6] : nullptr) : argc >= 5 ? argv[4] : nullptr;
    if (!strcmp(kind, "llama_kv")) {
        void * f = dlsym(lib, "fornax_llama_kv_bytes");
        if (!f) { printf("no fornax_llama_kv_bytes\n"); return 2; }
        int64_t n = ((int64_t (*)(const char *, int, int, int)) f)(arg, 512, 1, 1);
        printf("fornax_llama_kv_bytes: %s\n", n < 0 ? "refused" : "read (unexpected)");
        return n < 0 ? 0 : 1;
    }
    char name[64];
    snprintf(name, sizeof name, "fornax_%s_%s", kind,
             !strcmp(kind, "llama") || !strcmp(kind, "tts") || !strcmp(kind, "whisper") ? "create" : "open");
    void * f = dlsym(lib, name);
    if (!f) { printf("no %s\n", name); return 2; }
    void * h;
    if (!strcmp(kind, "llama")) h = ((void * (*)(const char *, int, int)) f)(arg, 0, 0);
    else if (!strcmp(kind, "tts")) {   // "model|mmproj", or one path for both
        std::string model = arg, mmproj = arg;
        if (const char * bar = strchr(arg, '|')) { model.assign(arg, bar); mmproj = bar + 1; }
        h = ((void * (*)(const char *, const char *, int, int)) f)(model.c_str(), mmproj.c_str(), 0, 0);
    }
    else if (!strcmp(kind, "whisper")) h = ((void * (*)(const char *, int32_t, int32_t, int32_t, int32_t)) f)(arg, 0, 0, 0, 0);
    else h = ((void * (*)(const char *)) f)(arg);
    if (reopen) {
        if (!h) { printf("%s: refused (unexpected)\n", name); return 1; }
        if (request) {   // whether it runs doesn't matter: the backend it sets up on the way does
            fornax_engine_output out{};
            char run[64];
            snprintf(run, sizeof run, "fornax_%s_run", kind);
            ((int (*)(void *, const char *, const fornax_engine_input *, fornax_engine_output *, void *, void *))
                 dlsym(lib, run))(h, request, nullptr, &out, nullptr, nullptr);
        }
        void * again = ((void * (*)(const char *)) f)(argv[5]);
        void * third = again ? nullptr : ((void * (*)(const char *)) f)(argv[5]);
        printf("%s: %s\n", name, again || third ? "opened again (unexpected)" : "reopened, refused twice");
        return again || third ? 1 : 0;
    }
    if (!request) {
        printf("%s: %s\n", name, h ? "opened (unexpected)" : "refused");
        return h ? 1 : 0;
    }
    if (!h) { printf("%s: refused (unexpected)\n", name); return 1; }
    if (argc == 7 && rename(argv[5], argv[6]) != 0) { printf("rename: failed\n"); return 2; }
    int rc;
    if (!strcmp(kind, "llama")) {
        snprintf(name, sizeof name, "fornax_llama_chat_json");
        char * response = nullptr;
        rc = ((int (*)(void *, const char *, void *, void *, char **, uint64_t)) dlsym(lib, name))(h, request, nullptr, nullptr, &response, 0);
    } else {
        snprintf(name, sizeof name, "fornax_%s_run", kind);
        fornax_engine_output out{};
        rc = ((int (*)(void *, const char *, const fornax_engine_input *, fornax_engine_output *, void *, void *))
                  dlsym(lib, name))(h, request, nullptr, &out, nullptr, nullptr);
    }
    printf("%s: %s\n", name, rc ? "refused" : "ran");   // either: what it logged on the way is what's looked at
    return 0;
}
