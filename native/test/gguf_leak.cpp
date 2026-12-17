// Each model file given is refused by llama.cpp's loader, from its path and from an open FILE*, and what the GGUF reader
// made for it is freed (LeakSanitizer says otherwise at exit). Built with AddressSanitizer by gguf_leak.sh.
#include "llama.h"

#include <cstdio>

int main(int argc, char ** argv) {
    llama_log_set([](ggml_log_level, const char *, void *) {}, nullptr);
    llama_backend_init();
    int bad = 0;
    for (int i = 1; i < argc; i++) {
        llama_model_params mp = llama_model_default_params();
        mp.vocab_only = true;
        mp.load_mode = LLAMA_LOAD_MODE_NONE;  // so the FILE* is refused for its contents, not its data's alignment
        for (int ptr = 0; ptr < 2; ptr++) {
            FILE * f = ptr ? fopen(argv[i], "rb") : nullptr;
            if (ptr && !f) { printf("FAILED %s: can't open\n", argv[i]); bad = 1; continue; }
            llama_model * m = ptr ? llama_model_load_from_file_ptr(f, mp) : llama_model_load_from_file(argv[i], mp);
            printf("%s %s%s: %s\n", m ? "FAILED" : "ok    ", argv[i], ptr ? " (FILE*)" : "", m ? "loaded" : "refused");
            if (m) { llama_model_free(m); bad = 1; }
            if (f) fclose(f);
        }
    }
    llama_backend_free();
    return bad;
}
