// ACE-Step's audio codes and its decode (patch 0030): parse_csv reads no further than one value past its bound,
// ops_count_audio_codes counts as ops_resolve_params reads (the cases AceStepModelTest counts too), ops_resolve_params
// refuses more codes than the longest song's, ops_resolve_T refuses a T past the silence latent however the count, the
// duration or the source would have wrapped it, the decoders refuse a latent whose samples an int can't count before
// any tile, and each tile's span is counted in int64_t: contiguous, positive, ending at the output's end, and the old
// int math's own for every latent of 1 to 15000 frames. Under AddressSanitizer with undefined behaviour trapping, CPU
// only; no model is loaded and nothing large is allocated (the refusals come before any buffer is sized or weight read;
// the spans are arithmetic alone).
#include <climits>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <string>
#include <vector>
#include "pipeline-synth-ops.cpp"
#define CHECK(c) do { if (!(c)) { printf("FAILED line %d: %s\n", __LINE__, #c); return 1; } } while (0)
static std::string csv(int n, const char * sep) {   // n codes, as the LM writes them
    std::string s;
    for (int i = 0; i < n; i++) s += (i ? sep : "") + std::to_string(i % 64000);
    return s;
}
struct Case { std::string csv; int codes; };
int main() {
    // parse_csv reads at most one value past its bound, however long the list
    CHECK(parse_csv<int>(csv(ACE_MAX_AUDIO_CODES, ","), ACE_MAX_AUDIO_CODES).size() == (size_t) ACE_MAX_AUDIO_CODES);
    CHECK(parse_csv<int>(csv(ACE_MAX_AUDIO_CODES + 1, ","), ACE_MAX_AUDIO_CODES).size() == (size_t) ACE_MAX_AUDIO_CODES + 1);
    CHECK(parse_csv<int>(csv(200000, ", "), ACE_MAX_AUDIO_CODES).size() == (size_t) ACE_MAX_AUDIO_CODES + 1);
    CHECK(parse_csv<int>(csv(5000, ",")).size() == 5000);   // no bound given: every value, as before
    CHECK(parse_csv<float>("0.97,0.5,0").size() == 3);      // custom_timesteps, as before

    // ops_count_audio_codes: the codes ops_resolve_params reads. Only ',' and ' ' separate; a value is an optional '-'
    // and digits that fit an int; the first that isn't one ends the list. AceStepModelTest counts the same cases.
    const Case cases[] = {
        {"", 0}, {"1,2,3", 3}, {" 1 , 2 ,3 ", 3}, {"1,,2", 2}, {",,, ,", 0}, {"1 2 3", 3}, {"1-2", 2}, {"-1,-2", 2},
        {"+1", 0}, {"1,+2", 1}, {"1\t2", 1}, {"1\n2", 1}, {"1,x,2", 1}, {"12abc,3", 1}, {"1.5,2", 1}, {"-", 0}, {"--1", 0},
        {"2147483647,1", 2}, {"2147483648,1", 0}, {"-2147483648", 1}, {"-2147483649", 0}, {"00000000000000000001", 1},
        {"-0-0", 2}, {std::string("1\0" "2,3", 5), 1}, {"\xef\xbc\x91", 0}, {"7\xc2\xa0" "8", 1},
        {"0000000000000000000002147483648", 0}, {"-0000000000002147483648,1", 2}, {"99999999999999999999,1", 0},
    };
    for (const Case & c : cases) {
        CHECK(ops_count_audio_codes(c.csv, ACE_MAX_AUDIO_CODES) == c.codes);
        CHECK(parse_csv<int>(c.csv).size() == (size_t) c.codes);
    }
    CHECK(ops_count_audio_codes(csv(ACE_MAX_AUDIO_CODES + 50, ","), ACE_MAX_AUDIO_CODES) == ACE_MAX_AUDIO_CODES + 1);
    CHECK(ops_count_audio_codes("1,2,3", 1) == 2 && ops_count_audio_codes("1,2,3", -5) == 1);

    // ops_resolve_params takes the longest song's codes and refuses one more, in any batch item
    DiTMeta meta{};
    meta.cfg.patch_size = 2;
    meta.is_turbo       = true;
    AceSynth ctx{};
    ctx.meta = &meta;
    AceRequest reqs[2];
    request_init(&reqs[0]);
    request_init(&reqs[1]);
    reqs[0].audio_codes = csv(ACE_MAX_AUDIO_CODES, ",");
    SynthState s{};
    s.rr = reqs[0];
    CHECK(ops_resolve_params(&ctx, reqs, 1, s) == 0 && s.have_codes && s.max_codes_len == ACE_MAX_AUDIO_CODES);
    CHECK(ops_resolve_T(&ctx, s) == 0 && s.T == ACE_MAX_LATENT_FRAMES && s.S == ACE_MAX_LATENT_FRAMES / 2);
    for (int over : {ACE_MAX_AUDIO_CODES + 1, 224000}) {
        reqs[0].audio_codes = csv(over, ",");
        CHECK(ops_resolve_params(&ctx, reqs, 1, s) == -1 && s.per_codes.empty());
    }
    reqs[0].audio_codes = "1,2";
    reqs[1].audio_codes = csv(ACE_MAX_AUDIO_CODES + 1, " ");
    CHECK(ops_resolve_params(&ctx, reqs, 2, s) == -1);
    reqs[1].audio_codes = csv(ACE_MAX_AUDIO_CODES, " ");
    CHECK(ops_resolve_params(&ctx, reqs, 2, s) == 0 && s.max_codes_len == ACE_MAX_AUDIO_CODES);

    // ops_resolve_T refuses a T past the silence latent from any count of codes: in int, 858993460 codes made a T of 4
    // and 429496730 a negative one, both under the old check
    s.use_source_context = false;
    s.have_cover         = false;
    s.have_codes         = true;
    for (int n : {ACE_MAX_AUDIO_CODES + 1, 214748365, 429496730, 858993460, INT_MAX}) {
        s.max_codes_len = n;
        s.T             = -7;
        CHECK(ops_resolve_T(&ctx, s) == -1 && s.T == -7);
    }
    s.max_codes_len = 1;
    CHECK(ops_resolve_T(&ctx, s) == 0 && s.T == 6);   // 5 frames, rounded up to the patch
    // ... from the duration, however large, or not a number
    s.have_codes = false;
    s.duration   = 600.0f;
    CHECK(ops_resolve_T(&ctx, s) == 0 && s.T == ACE_MAX_LATENT_FRAMES);
    for (float d : {600.1f, 1e10f, 1e30f, INFINITY, NAN}) {
        s.duration = d;
        s.T        = -7;
        CHECK(ops_resolve_T(&ctx, s) == -1 && s.T == -7);
    }
    // ... from the source, and with no patch size to round to
    s.use_source_context = s.have_cover = true;
    s.T_cover                           = ACE_MAX_LATENT_FRAMES;
    CHECK(ops_resolve_T(&ctx, s) == 0 && s.T == ACE_MAX_LATENT_FRAMES);
    for (int t : {ACE_MAX_LATENT_FRAMES + 1, INT_MAX}) {
        s.T_cover = t;
        CHECK(ops_resolve_T(&ctx, s) == -1);
    }
    s.T_cover           = 100;
    meta.cfg.patch_size = 0;
    CHECK(ops_resolve_T(&ctx, s) == -1);
    meta.cfg.patch_size = 2;

    // The samples a latent decodes to, counted in int64_t and refused past an int
    const int most = INT_MAX / 1920;   // 1118481 frames: the most whose samples an int counts
    int samples = -7;
    CHECK(vae_audio_samples(ACE_MAX_LATENT_FRAMES, &samples) && samples == ACE_MAX_LATENT_FRAMES * 1920);
    CHECK(vae_audio_samples(most, &samples) && samples == most * 1920);
    samples = -7;
    for (int64_t t : {(int64_t) most + 1, (int64_t) 1200000, (int64_t) INT_MAX, (int64_t) 0, (int64_t) -1, INT64_MAX / 1000})
        CHECK(!vae_audio_samples(t, &samples) && samples == -7);

    // The decoders refuse a latent whose samples pass max_T_audio before any tile, however many: in int, 1200000 frames
    // wrapped to a negative count under any max_T_audio
    VAEGGML vae = {};
    float latent[64] = {};
    for (int T_latent : {most + 1, 1200000, 2237000, INT_MAX, 0, -1, ACE_MAX_LATENT_FRAMES})
        for (int max_T_audio : {1000, INT_MAX}) {
            if (T_latent == ACE_MAX_LATENT_FRAMES && max_T_audio == INT_MAX) continue;   // that one fits: it would decode
            CHECK(vae_ggml_decode_tiled(&vae, latent, T_latent, nullptr, max_T_audio, 512, 64) == -1);
            CHECK(vae_ggml_decode(&vae, latent, T_latent, nullptr, max_T_audio) == -1);
        }
    // The detokenizer refuses codes whose frames' values an int can't count, before sizing anything by them
    DetokGGML detok = {};
    int code = 0;
    for (int n : {0, -1, INT_MAX / 320 + 1, INT_MAX})
        CHECK(detok_ggml_decode(&detok, &code, n, nullptr) == -1);

    // Every tile's span, in the tiled decoder's own loop, with tiles of the VAE's 1920 samples a frame (its upsampling
    // strides are all even, each kernel twice its stride: a window of n frames decodes to exactly n x 1920), for every
    // latent a song has, 1 to ACE_MAX_LATENT_FRAMES frames, so no core is ever empty there, and for some longer ones
    std::vector<int64_t> lengths;
    for (int64_t t = 1; t <= ACE_MAX_LATENT_FRAMES; t++) lengths.push_back(t);
    for (int64_t t : {(int64_t) most, (int64_t) 1200000, (int64_t) 3000000}) lengths.push_back(t);
    for (int64_t T_latent : lengths) {
        const int64_t total = T_latent * 1920;
        for (int chunk : {256, 512, 1024, 100})
            for (int overlap0 : {64, 16, 0}) {
                int overlap = overlap0;
                while (chunk - 2 * overlap <= 0 && overlap > 0) overlap /= 2;
                const int64_t stride = chunk - 2 * overlap, steps = (T_latent + stride - 1) / stride;
                float factor = 0.0f;
                int64_t pos = 0;
                for (int64_t i = 0; i < steps; i++) {
                    int64_t core_start = i * stride, core_end = core_start + stride > T_latent ? T_latent : core_start + stride;
                    int64_t win_start = core_start - overlap < 0 ? 0 : core_start - overlap;
                    int64_t win_end = core_end + overlap > T_latent ? T_latent : core_end + overlap;
                    int64_t tile_T = (win_end - win_start) * 1920;
                    if (i == 0) factor = (float) tile_T / (float) (win_end - win_start);
                    VAETileSpan span;
                    CHECK(vae_tile_span(core_start, core_end, win_start, win_end, tile_T, factor, pos, total, &span));
                    CHECK(span.trim_start == (core_start - win_start) * 1920);   // the left overlap skipped
                    CHECK(span.core_len > 0 && span.core_len == (core_end - core_start) * 1920);
                    CHECK(span.trim_start + span.core_len <= tile_T);
                    if (total <= INT_MAX) {   // the old int math, where an int counts the samples: the same span
                        int added_start = (int) (core_start - win_start), added_end = (int) (win_end - core_end);
                        int trim_start = (int) roundf((float) added_start * factor), trim_end = (int) roundf((float) added_end * factor);
                        int end_idx = trim_end > 0 ? (int) tile_T - trim_end : (int) tile_T;
                        CHECK(span.trim_start == trim_start && span.core_len == end_idx - trim_start);
                    }
                    pos += span.core_len;   // each core where the last ended
                }
                CHECK(pos == total);   // the cores fill the output, and stop at its end
            }
    }
    VAETileSpan span;
    CHECK(!vae_tile_span(512, 512, 448, 576, 128 * 1920, 1920.0f, 0, 2000000, &span));                 // an empty core
    CHECK(!vae_tile_span(2000, 2384, 1936, 2448, 512 * 1920, 1920.0f, 2000 * 1920, 2100 * 1920, &span));   // past the end
    CHECK(!vae_tile_span(64, 448, 0, 512, 100 * 1920, 1920.0f, 0, INT64_MAX / 2, &span));               // a tile too short
    CHECK(!vae_tile_span(64, 448, 128, 512, 384 * 1920, 1920.0f, 0, INT64_MAX / 2, &span));             // a window after its core
    CHECK(!vae_tile_span(64, 448, 0, 512, 512 * 1920, 1920.0f, -1, INT64_MAX / 2, &span));              // before the output
    CHECK(vae_tile_span(1200000, 1200384, 1199936, 1200448, 512 * 1920, 1920.0f, 1200000LL * 1920, 1200448LL * 1920, &span)
          && span.trim_start == 64 * 1920 && span.core_len == 384 * 1920);
    printf("ok\n");
    return 0;
}
