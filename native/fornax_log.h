// An engine's log line, made printable before it reaches the terminal: what an engine logs may carry a file's path or
// text from a model file (an architecture's or a tensor's name), which a stranger may have filled with escape sequences.
// Every shim's log callback prints through here, with FORNAX_VERBOSE as without. C++, header-only, nothing exported.
#pragma once

#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>

namespace fornax_log {

/** Whether FORNAX_VERBOSE is set: an engine's every log line is shown, not only its errors. */
inline bool verbose() {
    static const bool v = getenv("FORNAX_VERBOSE") != nullptr;
    return v;
}

/** Control characters (C0 and C1), bidi controls and the line and paragraph separators: they move, recolour or
 *  clear what a terminal shows, or turn the order of what follows. Fornax's CLI leaves out the same (Fmt). */
inline bool unprinted(uint32_t cp) {
    return cp < 0x20 || (cp >= 0x7f && cp <= 0x9f) || cp == 0x061c || cp == 0x200e || cp == 0x200f
        || (cp >= 0x2028 && cp <= 0x202e) || (cp >= 0x2066 && cp <= 0x2069);
}

/** text with '?' for each such character and each byte that isn't part of valid UTF-8, but a tab and a line break
 *  stay; and a message of several lines with each later line indented, unless it is already (two spaces or a tab) or is
 *  empty, so that none passes for a line of its own. As the CLI's Fmt.message. */
inline std::string printable(const char * text) {
    std::string out;
    if (!text) return out;
    const unsigned char * s = (const unsigned char *) text;
    const size_t n = strlen(text);
    out.reserve(n);
    for (size_t i = 0; i < n;) {
        const unsigned char c = s[i];
        if (c < 0x80) {
            out += c == '\t' || c == '\n' || !unprinted(c) ? (char) c : '?';
            if (c == '\n' && i + 1 < n && s[i + 1] != '\n' && s[i + 1] != '\t' && strncmp(text + i + 1, "  ", 2) != 0)
                out += "  ";
            i++;
            continue;
        }
        const size_t len = c >= 0xc2 && c <= 0xdf ? 2 : c >= 0xe0 && c <= 0xef ? 3 : c >= 0xf0 && c <= 0xf4 ? 4 : 0;
        uint32_t cp = c & (0x7f >> len);
        size_t k = 1;
        for (; k < len && i + k < n && (s[i + k] & 0xc0) == 0x80; k++) cp = cp << 6 | (s[i + k] & 0x3f);
        const bool valid = len && k == len && !(len == 3 && (cp < 0x800 || (cp >= 0xd800 && cp <= 0xdfff)))
                        && !(len == 4 && (cp < 0x10000 || cp > 0x10ffff));
        if (!valid) { out += '?'; i++; continue; }  // the bytes after it are looked at again on their own
        if (unprinted(cp)) out += '?';
        else out.append(text + i, len);
        i += len;
    }
    return out;
}

/** A log line on stderr, made printable. From an engine's C callback, so nothing is thrown: a line that can't be
 *  copied isn't printed. */
inline void print(const char * text) noexcept {
    try {
        fputs(printable(text).c_str(), stderr);
        fflush(stderr);
    } catch (...) {}
}

}  // namespace fornax_log
