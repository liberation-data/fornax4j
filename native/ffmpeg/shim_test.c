/*
 * libfornax_av, end to end, as native/ffmpeg/build.sh builds it on each platform: linked to the shim (and through it
 * to the ffmpeg libraries beside it), it checks the ABI and the libraries' major versions, decodes a WAV it makes in
 * memory at another rate, and refuses it when WAV isn't allowed and when it's cut short. Never shipped. Argument:
 * "release" or "test" (the -DFORNAX_AV_TEST copy, which also crashes on FORNAX-AV-CRASH: not tried here).
 */
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "fornax_av.h"

#define RATE 8000
#define FRAMES 800

static unsigned char wav[44 + 2 * FRAMES];

struct input { const unsigned char * data; int size, at; };

static int read_cb(void * o, uint8_t * buf, int size) {
    struct input * in = o;
    int n = in->size - in->at < size ? in->size - in->at : size;
    memcpy(buf, in->data + in->at, (size_t) n);
    in->at += n;
    return n;
}

static int64_t seek_cb(void * o, int64_t offset, int whence) {
    struct input * in = o;
    if (whence == 0x10000) return in->size;
    int64_t to = whence == 0 ? offset : whence == 1 ? in->at + offset : in->size + offset;
    if (to < 0 || to > in->size) return -1;
    in->at = (int) to;
    return to;
}

static int never(void * o) { (void) o; return 0; }

static void put32(unsigned char * p, unsigned v) { p[0] = v; p[1] = v >> 8; p[2] = v >> 16; p[3] = v >> 24; }

static int fail(const char * what) {
    printf("shim check: FAILED: %s (%s)\n", what, fornax_av_last_error());
    return 1;
}

int main(int argc, char ** argv) {
    const char * which = argc > 1 ? argv[1] : "release";
    if (fornax_av_abi() != FORNAX_AV_ABI) return fail("the ABI");
    if (fornax_av_check_versions() != 0) return fail("the libraries' versions");

    memcpy(wav, "RIFF", 4); put32(wav + 4, 36 + 2 * FRAMES); memcpy(wav + 8, "WAVEfmt ", 8);
    put32(wav + 16, 16); wav[20] = 1; wav[22] = 1; put32(wav + 24, RATE); put32(wav + 28, 2 * RATE); wav[32] = 2; wav[34] = 16;
    memcpy(wav + 36, "data", 4); put32(wav + 40, 2 * FRAMES);
    for (int i = 0; i < FRAMES; i++) {
        short s = (short) (16000 * sin(2 * 3.14159265358979 * 440 * i / RATE));
        wav[44 + 2 * i] = (unsigned char) s; wav[45 + 2 * i] = (unsigned char) (s >> 8);
    }

    struct input in = { wav, sizeof wav, 0 };
    int err = 0;
    fornax_av * av = fornax_av_open(read_cb, seek_cb, never, &in, "wav,ogg", "pcm_s16le", &err);
    if (!av) return fail("opening a WAV");
    if (strcmp(fornax_av_container(av), "wav") || strcmp(fornax_av_codec(av), "pcm_s16le")
        || fornax_av_channels(av) != 1 || fornax_av_sample_rate(av) != RATE) return fail("what the WAV is");
    if (fornax_av_output(av, 2 * RATE, 2) != 0) return fail("the output");
    long frames = 0;
    double peak = 0;
    const float * pcm;
    int n;
    while ((n = fornax_av_next(av, &pcm)) > 0) {
        for (int i = 0; i < 2 * n; i++) if (fabs(pcm[i]) > peak) peak = fabs(pcm[i]);
        frames += n;
    }
    fornax_av_close(av);
    if (n < 0) return fail("decoding the WAV");
    if (labs(frames - 2 * FRAMES) > 64 || peak < 0.4 || peak > 0.6) {
        printf("shim check: FAILED: decoded %ld frames at peak %.3f, not about %d at 0.49\n", frames, peak, 2 * FRAMES);
        return 1;
    }

    in.at = 0;
    if (fornax_av_open(read_cb, seek_cb, never, &in, "ogg,flac", "pcm_s16le", &err) || err != FORNAX_AV_E_UNSUPPORTED)
        return fail("refusing a WAV when WAV isn't allowed");
    in.at = 0; in.size = 0;
    if (fornax_av_open(read_cb, NULL, never, &in, "wav", "pcm_s16le", &err) || err != FORNAX_AV_E_CORRUPT)
        return fail("refusing an empty input");
    printf("shim check: passed (%s): ABI %d, %ld frames decoded; Landlock ABI here %d\n", which, FORNAX_AV_ABI, frames,
           fornax_av_landlock_abi());
    return 0;
}
