// See ltx_keyframe.sh. argv[1]: the patched video_helpers.dgl.
#include "stable-diffusion.h"

#include <algorithm>
#include <cstdint>
#include <cstdlib>
#include <cstdio>
#include <fstream>
#include <sstream>
#include <string>
#include <vector>

static int failures = 0;
#define CHECK(c)                                                                \
    do {                                                                        \
        if (!(c)) {                                                             \
            std::fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #c);   \
            failures++;                                                         \
        }                                                                       \
    } while (0)

// The template's helper, fitting a 3 x 32 x 16 checkerboard of one-pixel squares (U8 [C,W,H]) to 16 x 8, then
// whatever main adds.
static std::vector<uint8_t> fitted(const std::string & helpers, const char * call, int64_t out[3]) {
    std::string source = "# version: 0.0.0\n" + helpers + "\nfn main(image) {\n    return " + call + "\n}\n";
    const int64_t shape[] = {3, 32, 16};
    std::vector<uint8_t> board(3 * 32 * 16);
    for (int y = 0; y < 16; y++)
        for (int x = 0; x < 32; x++)
            for (int c = 0; c < 3; c++) board[(y * 32 + x) * 3 + c] = (x + y) % 2 ? 255 : 0;
    sd_tensor_t * image = sd_tensor_create(SD_TENSOR_U8, 3, shape, board.data(), board.size());
    CHECK(image != nullptr);
    sd_dgl_input_t input{};
    input.name = "image";
    input.kind = SD_DGL_INPUT_TENSOR;
    input.value.tensor = image;
    sd_dgl_ctx_t * ctx = sd_dgl_ctx_create();
    sd_dgl_result_t * result = nullptr;
    sd_status_t status = sd_dgl_run(ctx, source.c_str(), &input, 1, &result);
    if (status != SD_STATUS_OK) std::fprintf(stderr, "sd_dgl_run: %s\n", sd_dgl_error());
    CHECK(status == SD_STATUS_OK);
    std::vector<uint8_t> pixels;
    if (status == SD_STATUS_OK) {
        const sd_tensor_t * t = sd_dgl_value_tensor(sd_dgl_result_root(result));
        CHECK(t != nullptr && sd_tensor_type(t) == SD_TENSOR_U8 && sd_tensor_rank(t) == 3);
        if (t != nullptr) {
            for (size_t i = 0; i < 3; i++) out[i] = sd_tensor_dim(t, i);
            auto * p = static_cast<const uint8_t *>(sd_tensor_data(t));
            pixels.assign(p, p + sd_tensor_byte_size(t));
        }
        sd_dgl_result_free(result);
    }
    sd_dgl_ctx_free(ctx);
    sd_tensor_free(image);
    return pixels;
}

int main(int argc, char ** argv) {
    if (argc < 2) return 2;
    std::ifstream in(argv[1]);
    std::stringstream helpers;
    helpers << in.rdbuf();
    CHECK(!helpers.str().empty());

    // fit_keyframe averages the checkerboard to grey, everywhere.
    int64_t shape[3] = {0, 0, 0};
    std::vector<uint8_t> smooth = fitted(helpers.str(), "fit_keyframe(image, 16, 8)", shape);
    CHECK(shape[0] == 3 && shape[1] == 16 && shape[2] == 8);
    CHECK(smooth.size() == 3 * 16 * 8);
    int lo = 255, hi = 0;
    for (uint8_t v : smooth) { lo = v < lo ? v : lo; hi = v > hi ? v : hi; }
    std::printf("fit_keyframe: %d..%d\n", lo, hi);
    CHECK(lo >= 96 && hi <= 160);

    // What it replaced: nearest neighbour keeps black and white (the test can tell the two apart).
    std::vector<uint8_t> nearest = fitted(helpers.str(), "fit_canvas(image, 16, 8, mode = \"nearest\")", shape);
    lo = 255; hi = 0;
    for (uint8_t v : nearest) { lo = v < lo ? v : lo; hi = v > hi ? v : hi; }
    std::printf("fit_canvas nearest: %d..%d\n", lo, hi);
    CHECK(lo == 0 || hi == 255);

    // A frame already the clip's size is left as it is, apart from Lanczos' rounding.
    std::vector<uint8_t> same = fitted(helpers.str(), "fit_keyframe(image, 32, 16)", shape);
    CHECK(shape[1] == 32 && shape[2] == 16);
    int off = 0;
    for (size_t i = 0; i < same.size(); i++) {
        int x = static_cast<int>(i / 3 % 32), y = static_cast<int>(i / 3 / 32), want = (x + y) % 2 ? 255 : 0;
        off = std::max(off, std::abs(same[i] - want));
    }
    std::printf("fit_keyframe same size: off by at most %d\n", off);
    CHECK(off <= 2);

    // A narrower clip crops the frame about its centre first (crop_canvas): 17 x 16 keeps columns 7..23, an odd
    // offset, so a crop from the left edge would come out inverted.
    std::vector<uint8_t> narrow = fitted(helpers.str(), "fit_keyframe(image, 17, 16)", shape);
    CHECK(shape[1] == 17 && shape[2] == 16);
    CHECK(narrow.size() == 3 * 17 * 16);
    off = 0;
    for (size_t i = 0; i < narrow.size(); i++) {
        int x = static_cast<int>(i / 3 % 17) + 7, y = static_cast<int>(i / 3 / 17), want = (x + y) % 2 ? 255 : 0;
        off = std::max(off, std::abs(narrow[i] - want));
    }
    std::printf("fit_keyframe centre crop: off by at most %d\n", off);
    CHECK(off <= 2);

    if (failures) return 1;
    std::printf("ltx_keyframe: ok\n");
    return 0;
}
