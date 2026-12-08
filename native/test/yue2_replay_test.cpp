// YuE2's replayed stream and its decode (patch 0029): a stream longer than the context is refused as it is parsed, a
// stream whose samples an int can't count is refused before its buffer is sized, the tiled decoder refuses a latent whose
// samples pass max_T_audio however many there are, and each tile's span is counted in int64_t, at and past an int's
// samples. Under AddressSanitizer, CPU only; no model is loaded and nothing large is allocated (the refusals come before
// any buffer is sized or weight read; the spans are arithmetic alone).
#include <climits>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <unistd.h>
#include <vector>
#include "pipeline.h"
#include "model-store.cpp"
#include "request.cpp"
#define CHECK(c) do { if (!(c)) { printf("FAILED line %d: %s\n", __LINE__, #c); return 1; } } while (0)
static std::string csv(int n, const char * sep) {   // n codec values, as yue2.cpp writes a stream
    std::string s;
    for (int i = 0; i < n; i++) s += (i ? sep : "") + std::to_string(i % YUE2_CODEC_SIZE);
    return s;
}
static std::string refusal(const std::string & list, size_t max_frames) {   // what the parser prints, refusing list
    std::vector<int> v;
    fflush(stderr);
    int saved = dup(2);
    FILE * f  = tmpfile();
    dup2(fileno(f), 2);
    pipeline_parse_tokens(list, &v, max_frames);
    fflush(stderr);
    dup2(saved, 2);
    close(saved);
    char text[256] = {};
    rewind(f);
    size_t n = fread(text, 1, sizeof text - 1, f);
    fclose(f);
    return std::string(text, n);
}
// What yue2_generate's check throws for these prefixes, a budget and a context (0030): it throws before the LM is touched
static std::string too_long(size_t prefix, size_t negative, int budget, int context) {
    Qw3lmKvCache kv{};
    kv.cfg.max_seq_len = context;
    Yue2Sampling s{};
    s.max_tokens = budget;
    std::vector<std::vector<int>> prefixes{std::vector<int>(prefix, 1)}, negatives{std::vector<int>(negative, 1)};
    std::vector<Yue2Generation> out;
    try {
        yue2_generate(nullptr, &kv, prefixes, negatives, negative ? 3.0f : 1.0f, s, 1, Yue2Phase{}, &out);
    } catch (const lm_context_full & e) {
        return e.what();
    }
    return "";
}

int main() {
    // The replay and continuation size check: at most max_frames values, refused as the next is parsed
    std::vector<int> v;
    CHECK(pipeline_parse_tokens(csv(YUE2_CONTEXT, ","), &v, YUE2_CONTEXT) && v.size() == (size_t) YUE2_CONTEXT);
    CHECK(!pipeline_parse_tokens(csv(YUE2_CONTEXT + 1, ","), &v, YUE2_CONTEXT) && v.size() == (size_t) YUE2_CONTEXT);
    CHECK(!pipeline_parse_tokens(csv(YUE2_CONTEXT + 1, " \n"), &v, YUE2_CONTEXT));
    CHECK(pipeline_parse_tokens(" 1,\t2\r\n3, ", &v, 3) && v.size() == 3);
    CHECK(!pipeline_parse_tokens("1,2,3,4", &v, 3) && v.size() == 3);
    CHECK(pipeline_parse_tokens(csv(YUE2_CONTEXT + 1, ","), &v) && v.size() == (size_t) YUE2_CONTEXT + 1);   // no bound given
    CHECK(!pipeline_parse_tokens("1,-2", &v, 3));   // a value out of range, as before
    // A bad value just past max_frames is named as one; a good one there, as a list too long
    for (const char * bad : {"1,2,3,x", "1,2,3,-1", "1,2,3,4096000"})
        CHECK(refusal(bad, 3).find("semantic token outside") != std::string::npos);
    CHECK(refusal("1,2,3,4", 3).find("longer than 3 frames") != std::string::npos);
    // The shim's too_long, for a context of 3, parses with a bound of 4 and reads more than 3 values as too long: 4 values,
    // or more, are; 3 values and then one refused (x, -1) aren't, nor fewer, nor exactly 3
    CHECK(pipeline_parse_tokens("1,2,3,4", &v, 4) && v.size() == 4);
    CHECK(!pipeline_parse_tokens("1,2,3,4,5", &v, 4) && v.size() == 4);
    CHECK(!pipeline_parse_tokens("1,2,3,4,x", &v, 4) && v.size() == 4);
    CHECK(!pipeline_parse_tokens("1,2,3,x", &v, 4) && v.size() == 3);
    CHECK(!pipeline_parse_tokens("1,2,3,-1", &v, 4) && v.size() == 3);
    CHECK(!pipeline_parse_tokens("1,2,x", &v, 4) && v.size() == 2);
    CHECK(pipeline_parse_tokens("1,2,3", &v, 4) && v.size() == 3);
    CHECK(!pipeline_parse_tokens("", &v, 4) && v.empty());
    // Never more values than runs of digits, which Yue2Model.frames counts: a sign starts a value, strtol
    // skips a vertical tab or form feed, leading zeros are one value, and a NUL ends the list
    CHECK(pipeline_parse_tokens("+1+2", &v, 2) && v.size() == 2);
    CHECK(pipeline_parse_tokens("1\v2\f3", &v, 3) && v.size() == 3);
    CHECK(pipeline_parse_tokens("-0-0", &v, 2) && v.size() == 2);
    CHECK(pipeline_parse_tokens("000000000000000000001", &v, 1) && v.size() == 1);
    CHECK(pipeline_parse_tokens(std::string("1\0" "2,3", 5), &v, 1) && v.size() == 1);
    CHECK(!pipeline_parse_tokens("1-2x3", &v, 3));

    // Each stage's budget at most the context
    Yue2Sampling s = YUE2_SEMANTIC_SAMPLING;
    s.max_tokens   = YUE2_CONTEXT;
    CHECK(yue2_sampling_valid(s, "test"));
    for (int over : {YUE2_CONTEXT + 1, INT_MAX}) {
        s.max_tokens = over;
        CHECK(!yue2_sampling_valid(s, "test"));
    }

    // A stream whose samples (frames times 1920) an int can't count is refused before its buffer is sized
    const int most = INT_MAX / YUE2_HOP;   // 1118481 frames: the most whose samples an int counts
    Yue2Pipeline p;
    VAEGGML vae; std::memset(&vae, 0, sizeof vae);
    float latent[YUE2_LATENT_DIM] = {};
    std::vector<float> audio;
    int T_audio = -7;
    for (int T_lat : {most + 1, 1200000, INT_MAX / 2, INT_MAX, 0, -1}) {
        CHECK(!pipeline_decode(&p, &vae, latent, T_lat, &audio, &T_audio, nullptr, nullptr));
        CHECK(audio.empty() && T_audio == -7);
    }

    // The tiled decoder refuses a latent whose samples pass max_T_audio, however many: in int, 1200000 frames wrapped
    // to a negative count, under any max_T_audio, and the tiles went on to be written
    for (int T_latent : {most + 1, 1200000, 2237000, INT_MAX / 1920 * 2, INT_MAX, 0})
        for (int max_T_audio : {1000, INT_MAX})
            CHECK(vae_ggml_decode_tiled(&vae, latent, T_latent, nullptr, max_T_audio, 512, 16) == -1);

    // Every tile's span, for the longest latent an int's samples hold and for ones past it, in the decoder's own loop
    for (int64_t T_latent : {(int64_t) 600, (int64_t) 15000, (int64_t) most, (int64_t) 1200000, (int64_t) 3000000}) {
        const int64_t total = T_latent * 1920 - 64;
        for (int core : {512, 1024, 7})
            for (int halo : {16, 0}) {
                int64_t next = 0;
                for (int64_t start = 0; start < T_latent; start += core) {
                    int64_t end = start + core > T_latent ? T_latent : start + core, left = start - halo < 0 ? 0 : start - halo;
                    VAETileSpan span;
                    CHECK(vae_tile_span(start, end, left, total, &span));
                    CHECK(span.out_start == next && span.out_start == start * 1920);   // each core where the last ended
                    CHECK(span.crop == (start - left) * 1920 && span.crop <= (int64_t) halo * 1920);
                    CHECK(span.core_len > 0 && span.core_len <= (int64_t) core * 1920);
                    next = span.out_start + span.core_len;
                }
                CHECK(next == total);   // the cores fill the output, and stop at its end
            }
    }
    VAETileSpan span;
    CHECK(!vae_tile_span(512, 512, 496, 2000000, &span));                      // an empty core
    CHECK(!vae_tile_span(2000, 2512, 1984, 1000 * 1920, &span));              // a core past the end
    CHECK(!vae_tile_span(1200000, 1200512, 1199984, 1200000LL * 1920 - 64, &span));
    CHECK(vae_tile_span(1200000, 1200512, 1199984, 1200512LL * 1920 - 64, &span) && span.out_start == 2304000000LL
          && span.core_len == 512 * 1920 - 64 && span.crop == 16 * 1920);
    // 0030: a prompt that leaves no room for its stage's budget and the end token is context-full, not a plain failure
    CHECK(too_long(5, 0, 5, 10).find("longer than the language model's context") != std::string::npos);   // 5 + 5 + 1 > 10
    CHECK(too_long(10, 0, 0, 10) != "");                                                                   // the end token
    CHECK(too_long(2, 10, 0, 10) != "");   // guided, the unconditional prefix is the longer one: 10 + 0 + 1 > 10
    CHECK(too_long(1, 0, 1 << 30, 1 << 30) != "");   // a budget as large as the context, in int64_t
    printf("ok\n");
    return 0;
}
