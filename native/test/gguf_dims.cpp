// A model file whose tensor sizes can't be represented is refused with an error by each engine's create; a well-formed one
// still gets past the GGUF reader. Through the built libraries, on the CPU, on made-up files. Run on fixed builds only:
// without the fix the process ends.
#include <dlfcn.h>
#include <cstdio>
#include <cstring>
#include <string>

// gguf_dims <engine> <library> <model.gguf> <refuse | load | open>
//   refuse: create returns NULL with an error (sd: reading the model for its version fails); load: create returns a
//   handle; open: either (the GGUF reader isn't the engine's last check, so a file of no real model is refused later).
int main(int argc, char ** argv) {
    if (argc != 5) { printf("usage: see gguf_dims.cpp\n"); return 2; }
    const std::string engine = argv[1], want = argv[4];
    const char * model = argv[3];
    void * lib = dlopen(argv[2], RTLD_NOW | RTLD_LOCAL);
    if (!lib) { printf("dlopen: %s\n", dlerror()); return 2; }
    auto sym = [&](const char * name) { void * f = dlsym(lib, name); if (!f) printf("missing %s\n", name); return f; };
    void * h = nullptr;
    std::string err;
    if (engine == "llama") {
        auto create = (void * (*)(const char *, int, int, int)) sym("fornax_llama_create");
        auto destroy = (void (*)(void *)) sym("fornax_llama_destroy");
        auto last = (const char * (*)()) sym("fornax_llama_last_error");
        if (!create || !destroy || !last) return 2;
        h = create(model, 0, 64, 1); err = last(); if (h) destroy(h);
    } else if (engine == "tts") {
        auto create = (void * (*)(const char *, const char *, int, int)) sym("fornax_tts_create");
        auto destroy = (void (*)(void *)) sym("fornax_tts_destroy");
        auto last = (const char * (*)()) sym("fornax_tts_last_error");
        if (!create || !destroy || !last) return 2;
        h = create(model, model, 0, 64); err = last(); if (h) destroy(h);
    } else if (engine == "whisper") {
        auto create = (void * (*)(const char *, int, int, int, int)) sym("fornax_whisper_create");
        auto destroy = (void (*)(void *)) sym("fornax_whisper_destroy");
        auto last = (const char * (*)()) sym("fornax_whisper_last_error");
        if (!create || !destroy || !last) return 2;
        h = create(model, 0, 0, 0, 0); err = last(); if (h) destroy(h);
    } else if (engine == "sd") {
        // sd_ctx_create reads no file: the model is read when it's first needed, here for its version (as
        // DiffusionModel.modelVersion() does), which is "Unknown" for a file it can't read
        auto opt_create = (void * (*)()) sym("sd_ctx_opt_create");
        auto opt_set = (int (*)(void *, const char *, const char *)) sym("sd_opt_set_string");
        auto opt_free = (void (*)(void *)) sym("sd_opt_free");
        auto create = (int (*)(void *, void **)) sym("sd_ctx_create");
        auto version = (const char * (*)(void *)) sym("sd_get_model_version_name");
        auto destroy = (void (*)(void *)) sym("sd_ctx_free");
        auto last = (const char * (*)()) sym("sd_get_last_error");
        if (!opt_create || !opt_set || !opt_free || !create || !version || !destroy || !last) return 2;
        void * opt = opt_create();
        if (opt_set(opt, "model_path", model) != 0) { printf("sd_opt_set_string failed\n"); return 2; }
        if (create(opt, &h) != 0) h = nullptr;
        if (h && strcmp(version(h), "Unknown") == 0) { destroy(h); h = nullptr; }
        err = last() ? last() : ""; opt_free(opt); if (h) destroy(h);
    } else {  // a single-model engine (native/fornax_engine.h): acestep, yue2, demucs
        const std::string p = "fornax_" + engine;
        auto open = (void * (*)(const char *)) sym((p + "_open").c_str());
        auto close = (void (*)(void *)) sym((p + "_close").c_str());
        auto last = (const char * (*)()) sym((p + "_last_error").c_str());
        if (!open || !close || !last) return 2;
        const std::string m = model;
        const std::string config = engine == "acestep"
            ? "{\"text_encoder\": \"" + m + "\", \"dit\": \"" + m + "\", \"vae\": \"" + m + "\", \"lm\": \"" + m + "\"}"
            : engine == "yue2" ? "{\"model\": \"" + m + "\", \"vae\": \"" + m + "\"}" : "{\"model\": \"" + m + "\"}";
        h = open(config.c_str()); err = last(); if (h) close(h);
    }
    const bool ok = want == "refuse" ? (!h && !err.empty()) : want == "load" ? h != nullptr : true;
    printf("%s %s create: %s\n", ok ? "ok    " : "FAILED", engine.c_str(), h ? "loaded" : (err.empty() ? "(no error)" : err.c_str()));
    return ok ? 0 : 1;
}
