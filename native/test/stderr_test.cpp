// native/fornax_stderr.h on made-up lines: an engine's own fprintf and fputs to stderr reach it made printable (as
// fornax_log::printable), while what it writes to any other file is written as it was. Compiled as the engines' sources
// are, with -include fornax_stderr.h, so these calls are the engines' calls. No engine.
#include <cstdio>
#include <cstring>
#include <string>
#include <unistd.h>

static int failed = 0, ran = 0;
static void expect(const char * what, const std::string & got, const std::string & want) {
    ran++;
    if (got != want) { failed++; printf("FAILED %s: got %zu bytes \"%s\", want \"%s\"\n", what, got.size(), fornax_log::printable(got.c_str()).c_str(), want.c_str()); }
}
static std::string slurp(const char * path) {
    std::string s; FILE * f = fopen(path, "rb"); if (!f) return s;
    char buf[4096]; size_t n; while ((n = fread(buf, 1, sizeof buf, f)) > 0) s.append(buf, n);
    fclose(f); return s;
}

int main(int argc, char ** argv) {
    if (argc != 3) { printf("usage: stderr_test <stderr file> <other file>\n"); return 2; }
    const char * BAD = "\x1b[2J\x1b]8;;https://x.example/\x07" "fornaxprobe\x1b]8;;\x1b\\";
    const char * SHOWN = "?[2J?]8;;https://x.example/?fornaxprobe?]8;;?\\";
    // stderr, to a file, as the terminal would be
    fflush(stderr);
    if (!freopen(argv[1], "w", stderr)) { printf("can't redirect stderr\n"); return 2; }
    int n1 = fprintf(stderr, "[GGUF] Failed to parse %s\n", BAD);
    int n2 = fprintf(stderr, "[stems] threads: %d, %s\n", 4, "\xe2\x80\xae" "fuggu");
    int n3 = fputs(BAD, stderr);
    fputs("\n", stderr);
    std::string longer(70000, 'x'); longer += BAD;   // longer than any buffer on the stack
    fprintf(stderr, "%s\n", longer.c_str());
    fprintf(stderr, "two\nlines\n");
    const char * volatile huge = "%2147483648d";   // a width past INT_MAX: the C library prints nothing and returns -1
    int n5 = fprintf(stderr, huge, 1);
    fclose(stderr);
    // another file: the bytes as given, escapes and all
    FILE * f = fopen(argv[2], "wb");
    int n4 = fprintf(f, "%s|%d", BAD, 7);
    fputs(BAD, f);
    fclose(f);

    std::string err = slurp(argv[1]), other = slurp(argv[2]);
    std::string want = std::string("[GGUF] Failed to parse ") + SHOWN + "\n[stems] threads: 4, ?fuggu\n" + SHOWN + "\n"
                     + std::string(70000, 'x') + SHOWN + "\ntwo\n  lines\n";
    expect("stderr, made printable", err, want);
    expect("another file, as given", other, std::string(BAD) + "|7" + BAD);
    expect("fprintf to stderr returns what it was given to print", std::to_string(n1), std::to_string(23 + strlen(BAD) + 1));
    expect("fprintf to stderr, a second", std::to_string(n2), std::to_string(strlen("[stems] threads: 4, \xe2\x80\xae" "fuggu\n")));
    expect("fprintf to stderr that can't be printed fails, printing nothing", std::to_string(n5 < 0), "1");
    expect("fputs to stderr succeeds", std::to_string(n3 >= 0), "1");
    expect("fprintf to another file returns its count", std::to_string(n4), std::to_string(strlen(BAD) + 2));
    printf("%d of %d passed\n", ran - failed, ran);
    return failed ? 1 : 0;
}
