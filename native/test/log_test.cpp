// fornax_log::printable on made-up engine lines: what would reach a terminal from a file a stranger made. No engine.
// With -DCOMMON_PRINTABLE="<file>" (the copy in native/patches/llama.cpp/0015, as log.sh takes it), also that the copy
// agrees with it, on these lines and on many made of the bytes that matter.
#include "fornax_log.h"
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#ifdef COMMON_PRINTABLE
#include COMMON_PRINTABLE
#endif
static int failed = 0, ran = 0;
static void expect(const char * what, const std::string & in, const std::string & want) {
    ran++;
    std::string got = fornax_log::printable(in.c_str());
    if (got != want) { failed++; printf("FAILED %s: got \"%s\", want \"%s\"\n", what, fornax_log::printable(got.c_str()).c_str(), want.c_str()); }
#ifdef COMMON_PRINTABLE
    if (fornax_common_log::printable(in.c_str()) != got) { failed++; printf("FAILED %s: common's copy differs\n", what); }
#endif
}
int main() {
    expect("ANSI clear screen", "unknown model architecture: '\x1b[2J\x1b[Hqwen'\n", "unknown model architecture: '?[2J?[Hqwen'\n");
    expect("OSC 8 hyperlink", "tensor '\x1b]8;;https://x.example/\x07name\x1b]8;;\x1b\\'", "tensor '?]8;;https://x.example/?name?]8;;?\\'");
    expect("C1 CSI as UTF-8", "a\xc2\x9b" "2Jb", "a?2Jb");
    expect("C1 NEL and APC", "a\xc2\x85" "b\xc2\x9f" "c", "a?b?c");
    expect("bidi override", "model\xe2\x80\xae" "fuggu.exe", "model?fuggu.exe");
    expect("bidi isolates and marks", "\xe2\x81\xa6" "a\xe2\x81\xa9" "b\xe2\x80\x8e" "c\xd8\x9c" "d", "?a?b?c?d");
    expect("line and paragraph separators", "a\xe2\x80\xa8" "b\xe2\x80\xa9" "c", "a?b?c");
    expect("a lone continuation byte", "a\x80" "b", "a?b");
    expect("a truncated sequence", "a\xe6\xa8" "b", "a??b");
    expect("overlong and surrogate", "\xc0\xaf\xed\xa0\x80" "x", "?????x");
    expect("beyond U+10FFFF", "\xf4\x90\x80\x80" "x", "????x");
    expect("DEL, CR, BS and BEL", "a\x7f" "b\rc\bd\x07" "e", "a?b?c?d?e");
    expect("a valid emoji", "loaded \xf0\x9f\x99\x82\n", "loaded \xf0\x9f\x99\x82\n");
    expect("a valid CJK name", "model '\xe6\xa8\xa1\xe5\x9e\x8b.gguf'", "model '\xe6\xa8\xa1\xe5\x9e\x8b.gguf'");
    expect("accented Latin", "Gr\xc3\xb6\xc3\x9f" "e", "Gr\xc3\xb6\xc3\x9f" "e");
    expect("the tab and the final newline kept", "a\tb\n", "a\tb\n");
    // A message of several lines: each break kept, each later line indented unless it is already (two spaces or a tab)
    // or empty, so none passes for a line of its own; as the CLI's Fmt.message.
    expect("an interior newline", "a\nfornax: done\n", "a\n  fornax: done\n");
    expect("an interior newline before two spaces", "a:\n  b\n", "a:\n  b\n");
    expect("an interior newline before a tab or one space", "a\n\tb\n c", "a\n\tb\n   c");
    expect("a caret line", "error: unexpected character: ;\n...{{ x ; }}...\n        ^\n",
           "error: unexpected character: ;\n  ...{{ x ; }}...\n        ^\n");
    expect("CRLF", "a\r\nb\r\n", "a?\n  b?\n");
    expect("empty lines", "a\n\nb\n\n", "a\n\n  b\n\n");
    expect("a later line that starts with an escape", "a\n\x1b[2Jb", "a\n  ?[2Jb");
    expect("empty", "", "");
    ran++; if (!fornax_log::printable(nullptr).empty()) { failed++; printf("FAILED null\n"); }
#ifdef COMMON_PRINTABLE
    ran++;
    const unsigned char bytes[] = {'\t', '\n', '\r', 0x1b, '[', 'a', 0x7f, 0x80, 0x85, 0x8e, 0x9b, 0x9c, 0x9f, 0xa0, 0xa6, 0xa8,
                                   0xa9, 0xae, 0xbf, 0xc0, 0xc2, 0xc3, 0xd8, 0xe2, 0xe6, 0xed, 0xef, 0xf0, 0xf4, 0xf5, 0x90, 0xff};
    uint32_t r = 1;
    for (int i = 0; i < 1000000; i++) {   // the same rule, so the same text, for any bytes
        char t[16]; int n = i % 15;
        for (int j = 0; j < n; j++) { r = r * 1664525u + 1013904223u; t[j] = (char) bytes[(r >> 24) % sizeof bytes]; }
        t[n] = 0;
        if (fornax_common_log::printable(t) != fornax_log::printable(t)) { failed++; printf("FAILED common's copy differs on random bytes\n"); break; }
    }
#endif
    printf("%d of %d passed\n", ran - failed, ran);
    return failed ? 1 : 0;
}
