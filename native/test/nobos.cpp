// A Chatterbox backbone with no BOS (its start of speech) is refused with an error by fornax_tts_create; one with a BOS
// still loads, and with "speak" a multilingual one that doesn't match its mmproj fails each of two requests (nobos.sh
// reads why from the log). Through the built tts library, on the CPU, on made-up files. Run on fixed builds only.
#include <dlfcn.h>
#include <cstdint>
#include <cstdio>
#include <cstring>
// nobos <libfornax_tts.so> <backbone.gguf> <mmproj.gguf> <the error, or - to load> [speak]
int main(int argc, char ** argv) {
    if (argc != 5 && !(argc == 6 && !strcmp(argv[5], "speak"))) { printf("usage: see nobos.cpp\n"); return 2; }
    void * tt = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL);
    if (!tt) { printf("dlopen: %s\n", dlerror()); return 2; }
    auto create = (void * (*)(const char *, const char *, int, int)) dlsym(tt, "fornax_tts_create");
    auto destroy = (void (*)(void *)) dlsym(tt, "fornax_tts_destroy");
    auto err = (const char * (*)()) dlsym(tt, "fornax_tts_last_error");
    auto speak = (int (*)(void *, const char *, const char *, const char *, float, uint32_t, float, int32_t, void *,
                          void *, float **, int64_t *, int32_t *)) dlsym(tt, "fornax_tts_speak");
    if (!create || !destroy || !err || !speak) { printf("a symbol is missing\n"); return 2; }
    const char * refused = strcmp(argv[4], "-") ? argv[4] : nullptr;
    void * h = create(argv[2], argv[3], 0, 64);
    const char * e = err();
    bool ok_speak = true;
    const bool ok = refused ? (!h && e && strstr(e, refused)) : h != nullptr;
    printf("%s tts create: %s\n", ok ? "ok    " : "FAILED", h ? "loaded" : (e ? e : "(no error)"));
    for (int i = 0; h && argc == 6 && i < 2; i++) {  // the second request finds what the first one left
        float * pcm = nullptr;
        int64_t n = 0;
        const int r = speak(h, "a", nullptr, nullptr, -1, 0, 0, 0, nullptr, nullptr, &pcm, &n, nullptr);
        printf("%s tts speak: %s\n", r ? "ok    " : "FAILED", r ? err() : "made speech");
        if (!r) ok_speak = false;
    }
    if (h) destroy(h);
    return ok && ok_speak ? 0 : 1;
}
