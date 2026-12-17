// What an engine prints to stderr itself, not through a logger, made printable as its log lines are (fornax_log.h): the
// paths it names (a model folder's, from FORNAX_MODEL_DIRS), text from a model file and its environment's values, any of
// which may carry escape sequences. acestep.cpp, yue2.cpp and stems.cpp print so with fprintf(stderr, ...) in hundreds of
// places; build.sh compiles their sources with this header forced in first (-include), so each such call comes here, and
// a call added by a later engine version does too, with no patch to it. What goes to any other file is written as before.
// C++, header-only, nothing exported. Not for the shims' own code, which prints through fornax_log directly.
#pragma once

#include "fornax_log.h"

#include <cstdarg>
#include <cstdio>
#include <string>

namespace fornax_log {

/** fprintf, with what goes to stderr printed through print(); the count is of what the engine asked to print. */
inline int engine_fprintf(FILE * f, const char * fmt, ...) __attribute__((format(printf, 2, 3)));
inline int engine_fprintf(FILE * f, const char * fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    if (f != stderr) {
        const int n = vfprintf(f, fmt, ap);
        va_end(ap);
        return n;
    }
    va_list again;
    va_copy(again, ap);
    char line[1024];
    const int n = vsnprintf(line, sizeof line, fmt, ap);
    va_end(ap);
    if (n >= 0 && (size_t) n < sizeof line) print(line);
    else if (n >= 0) {
        try {
            std::string longer((size_t) n + 1, '\0');
            vsnprintf(&longer[0], longer.size(), fmt, again);
            print(longer.c_str());
        } catch (...) {}   // a line that can't be copied isn't printed, as in print()
    }
    va_end(again);
    return n;
}

/** fputs, with what goes to stderr printed through print(). */
inline int engine_fputs(const char * text, FILE * f) {
    if (f != stderr) return fputs(text, f);
    print(text);
    return 0;
}

}  // namespace fornax_log

// After every declaration above, so that they and the C library's own call the real functions. <cstdio> is in, so a
// later include of it adds nothing.
#undef fprintf
#undef fputs
#define fprintf(...) fornax_log::engine_fprintf(__VA_ARGS__)
#define fputs(text, f) fornax_log::engine_fputs(text, f)
