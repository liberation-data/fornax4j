// A model whose vocabulary would end the process is refused with an error, by fornax_llama_create, the batched, pooled and
// mmproj creates and fornax_tts_create; one with a vocabulary still loads. Through the built libraries, on the CPU, on
// made-up files. Run on fixed builds only: without the fix the process ends.
#include <dlfcn.h>
#include <cstdio>
#include <cstring>
static int bad = 0;
// refused: the error must hold it; null: the model must load.
static void expect(const char * what, void * h, const char * err, const char * refused) {
    bool ok = refused ? (!h && err && strstr(err, refused)) : h != nullptr;
    printf("%s %s: %s\n", ok ? "ok    " : "FAILED", what, h ? "loaded" : (err ? err : "(no error)"));
    if (!ok) bad = 1;
}
// novocab <libfornax_llama.so> <libfornax_tts.so> <model.gguf> <llama's error, or - to load> <tts's error, or - to skip>
//         <a GGUF for the mmproj, never reached>
int main(int argc, char ** argv) {
    if (argc != 7) { printf("usage: see novocab.cpp\n"); return 2; }
    void * ll = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL), * tt = dlopen(argv[2], RTLD_NOW | RTLD_LOCAL);
    if (!ll || !tt) { printf("dlopen: %s\n", dlerror()); return 2; }
    auto create = (void * (*)(const char *, int, int, int)) dlsym(ll, "fornax_llama_create");
    auto batched = (void * (*)(const char *, int, int, int, int)) dlsym(ll, "fornax_llama_create_batched");
    auto pooled = (void * (*)(const char *, int, int, int)) dlsym(ll, "fornax_llama_create_pooled");
    auto mm = (void * (*)(const char *, const char *, int, int, int)) dlsym(ll, "fornax_llama_create_mm");
    auto destroy = (void (*)(void *)) dlsym(ll, "fornax_llama_destroy");
    auto lerr = (const char * (*)()) dlsym(ll, "fornax_llama_last_error");
    auto tcreate = (void * (*)(const char *, const char *, int, int)) dlsym(tt, "fornax_tts_create");
    auto tdestroy = (void (*)(void *)) dlsym(tt, "fornax_tts_destroy");
    auto terr = (const char * (*)()) dlsym(tt, "fornax_tts_last_error");
    if (!create || !batched || !pooled || !mm || !destroy || !lerr || !tcreate || !tdestroy || !terr) { printf("a symbol is missing\n"); return 2; }
    const char * model = argv[3], * mmproj = argv[6];
    const char * refused = strcmp(argv[4], "-") ? argv[4] : nullptr;
    void * h = create(model, 0, 64, 1); expect("llama create", h, lerr(), refused); if (h) destroy(h);
    if (!refused) return bad;   // the control: the others need a model of their kind
    h = batched(model, 0, 64, 2, 1); expect("llama batched create", h, lerr(), refused); if (h) destroy(h);
    h = mm(model, mmproj, 0, 64, 1); expect("llama create with an mmproj", h, lerr(), refused); if (h) destroy(h);
    h = pooled(model, 0, 256, 0); expect("llama pooled create (embeddings)", h, lerr(), refused); if (h) destroy(h);
    if (strcmp(argv[5], "-")) { h = tcreate(model, mmproj, 0, 64); expect("tts create", h, terr(), argv[5]); if (h) tdestroy(h); }
    return bad;
}
