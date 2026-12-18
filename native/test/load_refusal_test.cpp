// fornax_load::refusal on made-up llama.cpp error lines: a model newer than the pinned llama.cpp (an architecture, a
// tokenizer or a pre-tokenizer it doesn't know) is named in plain words, anything else stays "unable to load model"; and
// fornax_load::note keeps only a load's errors, on its own thread. No engine. Run by novocab.sh.
#include "fornax_llama_load.h"
#include <cstdio>
#include <string>
#include <thread>
static int failed = 0, ran = 0;
static void expect(const char * what, const std::string & got, const std::string & want) {
    ran++;
    if (got != want) { failed++; printf("FAILED %s:\n  got  \"%s\"\n  want \"%s\"\n", what, got.c_str(), want.c_str()); }
}
int main() {
    const char * path = "/m/model.gguf";
    // llama_model_load's line, as llama.cpp logs it at the pin
    expect("an unknown pre-tokenizer (Qwen4's, before ggml-org/llama.cpp#33626)",
           fornax_load::refusal("llama_model_load: error loading model: error loading model vocabulary: unknown pre-tokenizer "
                                "type: 'qwen4'\nllama_model_load_from_file_impl: failed to load model\n", path),
           "this model needs a newer Fornax4j engine: its tokenizer 'qwen4' is unknown to this version (llama.cpp: unknown "
           "pre-tokenizer type: 'qwen4'): /m/model.gguf");
    expect("an unknown architecture",
           fornax_load::refusal("llama_model_load: error loading model: unknown model architecture: 'qwen9'\n", path),
           "this model needs a newer Fornax4j engine: its architecture 'qwen9' is unknown to this version (llama.cpp: unknown "
           "model architecture: 'qwen9'): /m/model.gguf");
    expect("an unknown tokenizer model",
           fornax_load::refusal("llama_model_load: error loading model: error loading model vocabulary: unknown tokenizer: "
                                "'sentencepiece9'\n", path),
           "this model needs a newer Fornax4j engine: its tokenizer model 'sentencepiece9' is unknown to this version "
           "(llama.cpp: unknown tokenizer: 'sentencepiece9'): /m/model.gguf");
    // anything else: as before
    expect("another error", fornax_load::refusal("llama_model_load: error loading model: tensor 'x' has wrong shape\n", path),
           "unable to load model: /m/model.gguf");
    expect("no error logged", fornax_load::refusal("", path), "unable to load model: /m/model.gguf");
    expect("a quote never closed", fornax_load::refusal("unknown model architecture: 'qwen9", path),
           "unable to load model: /m/model.gguf");
    // a name from a file a stranger made: printable, and kept short
    expect("escape sequences in the name",
           fornax_load::refusal("unknown model architecture: '\x1b[2Jqwen\x07'\n", path),
           "this model needs a newer Fornax4j engine: its architecture '?[2Jqwen?' is unknown to this version (llama.cpp: "
           "unknown model architecture: '?[2Jqwen?'): /m/model.gguf");
    const std::string longname(100, 'a');
    expect("a long name",
           fornax_load::refusal("unknown model architecture: '" + longname + "'\n", path),
           "this model needs a newer Fornax4j engine: its architecture '" + std::string(64, 'a') + "...' is unknown to this "
           "version (llama.cpp: unknown model architecture: '" + std::string(64, 'a') + "...'): /m/model.gguf");
    // note: only errors, only during a load, only this thread's
    fornax_load::note(true, "before the load\n");
    {
        fornax_load::scope noting;
        fornax_load::note(false, "an info line\n");
        fornax_load::note(true, "llama_model_load: error loading model: unknown model architecture: 'x'\n");
        std::thread([] { fornax_load::note(true, "another thread's error\n"); }).join();
        expect("what a load noted", noting.errors(), "llama_model_load: error loading model: unknown model architecture: 'x'\n");
    }
    fornax_load::note(true, "after the load\n");
    expect("nothing noted after the load", fornax_load::t_errors,
           "llama_model_load: error loading model: unknown model architecture: 'x'\n");
    {
        fornax_load::scope noting;
        expect("a new load starts with nothing", noting.errors(), "");
    }
    printf("load refusal: %d of %d ok\n", ran - failed, ran);
    return failed ? 1 : 0;
}
