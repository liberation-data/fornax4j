// Why llama.cpp couldn't load a model, in plain words, for the llama and tts shims: a model of an architecture or a
// tokenizer newer than the pinned llama.cpp fails with only "unable to load model: <path>", while llama.cpp has logged the
// reason (llama_model_load's "error loading model: ..."). Each shim's log callback notes this thread's error lines while
// a load runs, and the load's error then says what the model needs. Header-only, compiled into each; nothing exported.
#pragma once
#include "fornax_log.h"

#include <string>

namespace fornax_load {

// Internal (an unnamed namespace), so each library has its own: an inline function or variable is a weak definition
// that a macOS dylib exports, and dyld coalesces weak definitions across images (as in fornax_failed.h).
namespace {
thread_local bool t_noting = false;
thread_local std::string t_errors;   // this thread's error lines since the load began

// A shim's log callback hands each line here: kept while a load runs on this thread, and only errors.
inline void note(bool error, const char * text) noexcept {
    if (!t_noting || !error || !text) return;
    try {
        if (t_errors.size() < 4096) t_errors += text;
    } catch (...) {}
}

// For one load: noting starts with it and ends with it, on its thread.
struct scope {
    scope() noexcept { t_errors.clear(); t_noting = true; }
    ~scope() { t_noting = false; }
    scope(const scope &) = delete;
    scope & operator=(const scope &) = delete;
    const std::string & errors() const noexcept { return t_errors; }
};

// The name quoted after what in llama.cpp's error lines (what 'name'), made printable, or empty when it isn't there.
inline std::string quoted(const std::string & errors, const std::string & what) {
    const size_t at = errors.find(what + " '");
    if (at == std::string::npos) return {};
    const size_t start = at + what.size() + 2, end = errors.find("'\n", start);
    if (end == std::string::npos) return {};
    std::string name = fornax_log::printable(errors.substr(start, end - start).c_str());
    if (name.size() > 64) name = name.substr(0, 64) + "...";
    return name;
}

// Why the model at path couldn't be loaded, from llama.cpp's error lines during the load: in plain words when the pinned
// llama.cpp doesn't know the model's architecture, its tokenizer or its pre-tokenizer (a model newer than this engine),
// else "unable to load model" as before. The name the model gives, and llama.cpp's own words, are kept.
inline std::string refusal(const std::string & errors, const char * path) {
    const char * newer = "this model needs a newer Fornax4j engine: ";
    struct known { const char * llama; const char * plain; };
    // llama.cpp's messages (llama_model_create, llama_vocab::impl::load), and what each means to whoever loads the model
    static const known kinds[] = {
        {"unknown model architecture:", "its architecture"},
        {"unknown pre-tokenizer type:", "its tokenizer"},
        {"unknown tokenizer:", "its tokenizer model"},
    };
    for (const known & k : kinds) {
        std::string name = quoted(errors, k.llama);
        if (name.empty()) continue;
        return std::string(newer) + k.plain + " '" + name + "' is unknown to this version (llama.cpp: " + k.llama + " '"
               + name + "'): " + path;
    }
    return std::string("unable to load model: ") + path;
}

}  // namespace
}  // namespace fornax_load
