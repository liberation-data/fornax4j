// libfornax_av: see fornax_av.h. Apache-2.0. Built by native/ffmpeg/build.sh against the ffmpeg it built, and linked to
// those libraries dynamically (never statically: the LGPL's relinking promise, native/ffmpeg/NOTICE).
//
// Built with -DFORNAX_AV_TEST (build.sh's test copy only, never the one in the jars), it crashes on an input that
// starts with FORNAX-AV-CRASH, and spins for good on one that starts with FORNAX-AV-HANG: how fornax-av's tests show
// that a decoder crash fails only that input, and that a decoder that ignores its time limit is killed with its worker.
#if defined(__linux__)
#define _GNU_SOURCE
#endif
#include "fornax_av.h"

#include <errno.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/avstring.h>
#include <libavutil/avutil.h>
#include <libavutil/channel_layout.h>
#include <libavutil/mem.h>
#include <libswresample/swresample.h>

#if defined(__linux__)
#include <sys/resource.h>
#endif

#define IO_BUFFER (64 << 10)

static _Thread_local char last_error[512];

static void fail(const char * fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(last_error, sizeof last_error, fmt, ap);
    va_end(ap);
}

FORNAX_AV_API int fornax_av_abi(void) { return FORNAX_AV_ABI; }

FORNAX_AV_API const char * fornax_av_last_error(void) { return last_error; }

FORNAX_AV_API int fornax_av_check_versions(void) {
    struct { const char * name; unsigned runtime; int built; } libs[] = {
        { "libavutil", avutil_version(), LIBAVUTIL_VERSION_MAJOR },
        { "libavcodec", avcodec_version(), LIBAVCODEC_VERSION_MAJOR },
        { "libavformat", avformat_version(), LIBAVFORMAT_VERSION_MAJOR },
        { "libswresample", swresample_version(), LIBSWRESAMPLE_VERSION_MAJOR },
    };
    for (size_t i = 0; i < sizeof libs / sizeof libs[0]; i++) {
        if ((int) AV_VERSION_MAJOR(libs[i].runtime) != libs[i].built) {
            fail("%s is major version %u, but libfornax_av was built against major version %d: use ffmpeg libraries of "
                 "the major versions it was built for, or build libfornax_av against yours (native/ffmpeg/build.sh)",
                 libs[i].name, AV_VERSION_MAJOR(libs[i].runtime), libs[i].built);
            return -1;
        }
    }
    av_log_set_level(AV_LOG_QUIET);   // ffmpeg's log could quote what it reads (tags, titles): nothing goes out
    return 0;
}

// ---- the process's limits ----

#if defined(__linux__)
/** A "Name:   1234 kB" line of /proc/self/status, in bytes, or 0. */
static uint64_t status_bytes(const char * name) {
    FILE * f = fopen("/proc/self/status", "re");
    if (!f) return 0;
    char line[256];
    uint64_t kb = 0;
    size_t n = strlen(name);
    while (fgets(line, sizeof line, f)) {
        if (strncmp(line, name, n) == 0 && line[n] == ':') { kb = strtoull(line + n + 1, NULL, 10); break; }
    }
    fclose(f);
    return kb * 1024;
}

static int lower_limit(int resource, const char * name, uint64_t value) {
    struct rlimit now;
    if (getrlimit(resource, &now) != 0) { fail("getrlimit(%s): %s", name, strerror(errno)); return -1; }
    rlim_t v = (rlim_t) value;
    if (now.rlim_max != RLIM_INFINITY && now.rlim_max < v) v = now.rlim_max;   // never raised: lowered, or kept
    struct rlimit set = { v, v };
    if (setrlimit(resource, &set) != 0) { fail("setrlimit(%s, %llu): %s", name, (unsigned long long) v, strerror(errno)); return -1; }
    return 0;
}
#endif

FORNAX_AV_API int fornax_av_limit_memory(uint64_t max_alloc, uint64_t extra_bytes) {
    if (max_alloc > 0) av_max_alloc((size_t) max_alloc);
#if defined(__linux__)
    if (extra_bytes == 0) return 0;
    uint64_t as = status_bytes("VmSize"), data = status_bytes("VmData");
    if (as == 0 || data == 0) { fail("could not read this process's memory use from /proc/self/status"); return -1; }
    if (lower_limit(RLIMIT_AS, "RLIMIT_AS", as + extra_bytes) != 0) return -1;
    if (lower_limit(RLIMIT_DATA, "RLIMIT_DATA", data + extra_bytes) != 0) return -1;
    return 0;
#else
    (void) extra_bytes;
    return 1;   // macOS doesn't enforce RLIMIT_AS or RLIMIT_DATA on mapped memory (fornax-av decodes on Linux only, for now)
#endif
}

// ---- decoding ----

struct fornax_av {
    fornax_av_read_fn read;
    fornax_av_seek_fn seek;
    fornax_av_interrupt_fn interrupt;
    void * opaque;
    AVIOContext * io;
    AVFormatContext * fmt;
    AVCodecContext * dec;
    SwrContext * swr;
    AVPacket * pkt;
    AVFrame * frame;
    int stream;
    int out_rate, out_channels;          // 0 until fornax_av_output
    int swr_rate, swr_format;            // what swr was set up for
    AVChannelLayout swr_layout;
    float * buf;
    int buf_frames;
    int eof_sent, finished, interrupted, input_failed, read_any;
    char container[64], codec[64];
};

static int interrupted(fornax_av * av) {
    if (!av->interrupted && av->interrupt && av->interrupt(av->opaque)) av->interrupted = 1;
    return av->interrupted;
}

static int interrupt_cb(void * opaque) { return interrupted(opaque); }

static int io_read(void * opaque, uint8_t * buf, int size) {
    fornax_av * av = opaque;
    if (interrupted(av)) return AVERROR_EXIT;
    int n = av->read(av->opaque, buf, size);
#ifdef FORNAX_AV_TEST
    if (!av->read_any && n >= 15 && memcmp(buf, "FORNAX-AV-CRASH", 15) == 0) {
        volatile int * nowhere = NULL;
        *nowhere = 1;   // a segfault, as a decoder bug would make
    }
    if (!av->read_any && n >= 14 && memcmp(buf, "FORNAX-AV-HANG", 14) == 0) {
        for (volatile int spin = 1; spin;) {}   // a loop that never asks the interrupt callback, as a stuck decoder would
    }
#endif
    if (n > 0) av->read_any = 1;
    if (n == 0) return AVERROR_EOF;
    if (n < 0 || n > size) { av->input_failed = 1; return AVERROR(EIO); }
    return n;
}

static int64_t io_seek(void * opaque, int64_t offset, int whence) {
    fornax_av * av = opaque;
    if (interrupted(av)) return -1;
    return av->seek(av->opaque, offset, whence & ~AVSEEK_FORCE);
}

/** Whether one of name's comma-separated names is in list (comma-separated). */
static int allowed(const char * name, const char * list) {
    return name && list && *list && av_match_list(name, list, ',') > 0;
}

/** A FORNAX_AV_E_* code for ffmpeg's error, the flags first: they say what the error really was. */
static int code_of(fornax_av * av, int err, const char * where) {
    if (av->input_failed) { fail("the input could not be read further"); return FORNAX_AV_E_INPUT; }
    if (av->interrupted || err == AVERROR_EXIT) { fail("decoding was stopped (its time limit)"); return FORNAX_AV_E_INTERRUPTED; }
    if (err == AVERROR(ENOMEM)) { fail("%s needed more memory than the decoder is allowed", where); return FORNAX_AV_E_NOMEM; }
    if (err == AVERROR_PATCHWELCOME || err == AVERROR(ENOSYS)) {
        fail("%s met a feature of the format this build doesn't implement", where);
        return FORNAX_AV_E_UNSUPPORTED;
    }
    char text[AV_ERROR_MAX_STRING_SIZE];
    av_strerror(err, text, sizeof text);
    fail("%s failed: %s", where, text);
    return FORNAX_AV_E_CORRUPT;
}

FORNAX_AV_API fornax_av * fornax_av_open(fornax_av_read_fn read, fornax_av_seek_fn seek, fornax_av_interrupt_fn interrupt,
                                         void * opaque, const char * demuxers, const char * decoders, int * error) {
    int dummy;
    if (!error) error = &dummy;
    *error = FORNAX_AV_E_ARGUMENT;
    if (!read) { fail("no read callback"); return NULL; }
    fornax_av * av = av_mallocz(sizeof *av);
    if (!av) { fail("out of memory"); *error = FORNAX_AV_E_NOMEM; return NULL; }
    av->read = read; av->seek = seek; av->interrupt = interrupt; av->opaque = opaque;
    av->stream = -1;

    unsigned char * iobuf = av_malloc(IO_BUFFER);
    av->io = iobuf ? avio_alloc_context(iobuf, IO_BUFFER, 0, av, io_read, NULL, seek ? io_seek : NULL) : NULL;
    av->pkt = av_packet_alloc();
    av->frame = av_frame_alloc();
    if (!av->io || !av->pkt || !av->frame) {
        if (!av->io) av_free(iobuf);
        fail("out of memory");
        *error = FORNAX_AV_E_NOMEM;
        goto failed;
    }

    // Which demuxer: probed from the bytes, among the build's (it has only the allowlist's), then held to the caller's
    const AVInputFormat * ifmt = NULL;
    // A guess below AVPROBE_SCORE_RETRY is what ffmpeg settles for when nothing really matched (a few bytes that look
    // like an MP3 frame header in noise): no demuxer recognises it.
    int r = av_probe_input_buffer2(av->io, &ifmt, "", NULL, 0, 1 << 20);
    if (r >= 0 && r < AVPROBE_SCORE_RETRY) ifmt = NULL;
    if (r < 0 || !ifmt) {
        if (av->input_failed || av->interrupted || r == AVERROR(ENOMEM)) { *error = code_of(av, r, "probing"); goto failed; }
        fail(av->read_any ? "no demuxer of this build recognises the input" : "the input is empty");
        *error = av->read_any ? FORNAX_AV_E_UNSUPPORTED : FORNAX_AV_E_CORRUPT;
        goto failed;
    }
    snprintf(av->container, sizeof av->container, "%s", ifmt->name);
    char * comma = strchr(av->container, ',');   // "matroska,webm": configure's name is the first
    if (comma) *comma = 0;
    if (!allowed(ifmt->name, demuxers)) {
        fail("its container is %s, which isn't one of those allowed", av->container);
        *error = FORNAX_AV_E_UNSUPPORTED;
        goto failed;
    }

    av->fmt = avformat_alloc_context();
    if (!av->fmt) { fail("out of memory"); *error = FORNAX_AV_E_NOMEM; goto failed; }
    av->fmt->pb = av->io;
    av->fmt->flags |= AVFMT_FLAG_CUSTOM_IO;
    av->fmt->interrupt_callback.callback = interrupt_cb;
    av->fmt->interrupt_callback.opaque = av;
    // a live stream's first block arrives as soon as the codec's parameters are known, not after seconds of reading
    av->fmt->probesize = 64 << 10;
    av->fmt->max_analyze_duration = AV_TIME_BASE / 2;
    // strict: invalid data anywhere fails the input (CORRUPT), rather than being skipped, checksums included
    av->fmt->error_recognition = AV_EF_CRCCHECK | AV_EF_BITSTREAM | AV_EF_EXPLODE;
    AVDictionary * options = NULL;
    av_dict_set(&options, "format_whitelist", demuxers, 0);
    r = avformat_open_input(&av->fmt, "", ifmt, &options);   // frees fmt on failure
    av_dict_free(&options);
    if (r < 0) { *error = code_of(av, r, "reading the container's header"); goto failed; }
    r = avformat_find_stream_info(av->fmt, NULL);
    if (r < 0) { *error = code_of(av, r, "reading the streams"); goto failed; }

    const AVCodec * codec = NULL;
    av->stream = av_find_best_stream(av->fmt, AVMEDIA_TYPE_AUDIO, -1, -1, &codec, 0);
    if (av->stream < 0) {
        if (av->stream == AVERROR_DECODER_NOT_FOUND) {
            int s = av_find_best_stream(av->fmt, AVMEDIA_TYPE_AUDIO, -1, -1, NULL, 0);
            snprintf(av->codec, sizeof av->codec, "%s", s >= 0 ? avcodec_get_name(av->fmt->streams[s]->codecpar->codec_id) : "unknown");
            fail("its codec is %s, which this build doesn't decode", av->codec);
            *error = FORNAX_AV_E_UNSUPPORTED;
        } else if (av->stream == AVERROR_STREAM_NOT_FOUND) {
            fail("it has no audio stream");
            *error = FORNAX_AV_E_UNSUPPORTED;
        } else {
            *error = code_of(av, av->stream, "finding the audio stream");
        }
        goto failed;
    }
    AVCodecParameters * par = av->fmt->streams[av->stream]->codecpar;
    snprintf(av->codec, sizeof av->codec, "%s", avcodec_get_name(par->codec_id));
    if (!allowed(codec->name, decoders) && !allowed(av->codec, decoders)) {
        fail("its codec is %s, which isn't one of those allowed", av->codec);
        *error = FORNAX_AV_E_UNSUPPORTED;
        goto failed;
    }
    for (unsigned i = 0; i < av->fmt->nb_streams; i++)   // nothing but the one stream is read into packets
        if ((int) i != av->stream) av->fmt->streams[i]->discard = AVDISCARD_ALL;

    av->dec = avcodec_alloc_context3(codec);
    if (!av->dec) { fail("out of memory"); *error = FORNAX_AV_E_NOMEM; goto failed; }
    r = avcodec_parameters_to_context(av->dec, par);
    if (r < 0) { *error = code_of(av, r, "setting up the decoder"); goto failed; }
    av->dec->err_recognition = AV_EF_CRCCHECK | AV_EF_BITSTREAM | AV_EF_EXPLODE;
    av_dict_set(&options, "codec_whitelist", decoders, 0);
    r = avcodec_open2(av->dec, codec, &options);
    av_dict_free(&options);
    if (r < 0) { *error = code_of(av, r, "opening the decoder"); goto failed; }
    *error = 0;
    return av;

failed:
    fornax_av_close(av);
    return NULL;
}

FORNAX_AV_API const char * fornax_av_container(const fornax_av * av) { return av->container; }
FORNAX_AV_API const char * fornax_av_codec(const fornax_av * av) { return av->codec; }
FORNAX_AV_API int fornax_av_channels(const fornax_av * av) { return av->dec->ch_layout.nb_channels; }
FORNAX_AV_API int fornax_av_sample_rate(const fornax_av * av) { return av->dec->sample_rate; }

FORNAX_AV_API int64_t fornax_av_duration_us(const fornax_av * av) {
    const AVStream * st = av->fmt->streams[av->stream];
    if (st->duration != AV_NOPTS_VALUE && st->duration > 0) return av_rescale_q(st->duration, st->time_base, AV_TIME_BASE_Q);
    if (av->fmt->duration != AV_NOPTS_VALUE && av->fmt->duration > 0) return av->fmt->duration;
    return -1;
}

FORNAX_AV_API int fornax_av_output(fornax_av * av, int rate, int channels) {
    if (rate < 0 || rate > 768000 || channels < 0 || channels > 2) { fail("bad output: %d Hz, %d channels", rate, channels); return FORNAX_AV_E_ARGUMENT; }
    int source_channels = av->dec->ch_layout.nb_channels;
    if (av->dec->sample_rate <= 0 || source_channels <= 0) {
        fail("the stream gives no sample rate or channel count");
        return FORNAX_AV_E_CORRUPT;
    }
    av->out_rate = rate ? rate : av->dec->sample_rate;
    av->out_channels = channels ? channels : source_channels >= 2 ? 2 : 1;
    return 0;
}

FORNAX_AV_API int fornax_av_output_rate(const fornax_av * av) { return av->out_rate; }
FORNAX_AV_API int fornax_av_output_channels(const fornax_av * av) { return av->out_channels; }

/** swr for this frame's format, rate and layout: set up on the first frame, and again should a later one differ. */
static int resampler(fornax_av * av, const AVFrame * f) {
    AVChannelLayout in;
    int r;
    if (f->ch_layout.order == AV_CHANNEL_ORDER_UNSPEC || f->ch_layout.nb_channels <= 0) {
        if (f->ch_layout.nb_channels <= 0) { fail("a decoded frame has no channels"); return FORNAX_AV_E_CORRUPT; }
        av_channel_layout_default(&in, f->ch_layout.nb_channels);
    } else if ((r = av_channel_layout_copy(&in, &f->ch_layout)) < 0) {
        return code_of(av, r, "reading the channel layout");
    }
    if (av->swr && av->swr_rate == f->sample_rate && av->swr_format == f->format && !av_channel_layout_compare(&av->swr_layout, &in)) {
        av_channel_layout_uninit(&in);
        return 0;
    }
    swr_free(&av->swr);
    av_channel_layout_uninit(&av->swr_layout);
    AVChannelLayout out;
    av_channel_layout_default(&out, av->out_channels);
    r = swr_alloc_set_opts2(&av->swr, &out, AV_SAMPLE_FMT_FLT, av->out_rate, &in, f->format, f->sample_rate, 0, NULL);
    av_channel_layout_uninit(&out);
    // Between one and two channels as Fornax's Audio does it (Audio.ofMono, Audio.mono): mono goes to both sides as it
    // is, and two are averaged, rather than swr's -3 dB pan law. More than two: swr's own downmix.
    static const double up[2] = { 1.0, 1.0 }, down[2] = { 0.5, 0.5 };
    if (r >= 0 && in.nb_channels == 1 && av->out_channels == 2) r = swr_set_matrix(av->swr, up, 1);
    if (r >= 0 && in.nb_channels == 2 && av->out_channels == 1) r = swr_set_matrix(av->swr, down, 2);
    if (r >= 0) r = swr_init(av->swr);
    if (r < 0) { av_channel_layout_uninit(&in); return code_of(av, r, "setting up the resampler"); }
    av->swr_rate = f->sample_rate;
    av->swr_format = f->format;
    av->swr_layout = in;
    return 0;
}

/** Room for frames output frames in buf. */
static int room(fornax_av * av, int frames) {
    if (frames <= av->buf_frames) return 0;
    if (frames > (1 << 24)) { fail("a decoded block of %d frames is more than the decoder allows", frames); return FORNAX_AV_E_NOMEM; }
    float * b = av_realloc_array(av->buf, (size_t) frames, sizeof(float) * (size_t) av->out_channels);
    if (!b) { fail("a decoded block needed more memory than the decoder is allowed"); return FORNAX_AV_E_NOMEM; }
    av->buf = b;
    av->buf_frames = frames;
    return 0;
}

/** Converts frame (or, NULL, what swr still holds) into buf: the frame count, which may be 0. */
static int convert(fornax_av * av, const AVFrame * f) {
    int r;
    if (f && (r = resampler(av, f)) < 0) return r;
    if (!av->swr) return 0;   // the end, with no frame ever decoded
    int cap = swr_get_out_samples(av->swr, f ? f->nb_samples : 0);
    if (cap < 0) return code_of(av, cap, "resampling");
    if (cap == 0) return 0;
    if ((r = room(av, cap)) < 0) return r;
    uint8_t * out[1] = { (uint8_t *) av->buf };
    int n = swr_convert(av->swr, out, cap, f ? (const uint8_t * const *) f->extended_data : NULL, f ? f->nb_samples : 0);
    return n < 0 ? code_of(av, n, "resampling") : n;
}

FORNAX_AV_API int fornax_av_next(fornax_av * av, const float ** pcm) {
    if (!av || !pcm || av->out_rate == 0) { fail("fornax_av_output comes first"); return FORNAX_AV_E_ARGUMENT; }
    *pcm = NULL;
    while (!av->finished) {
        if (interrupted(av)) return code_of(av, AVERROR_EXIT, "decoding");
        int r = avcodec_receive_frame(av->dec, av->frame);
        if (r == 0) {
            int n = convert(av, av->frame);
            av_frame_unref(av->frame);
            if (n < 0) return n;
            if (n > 0) { *pcm = av->buf; return n; }
            continue;
        }
        if (r == AVERROR_EOF) {
            int n = convert(av, NULL);   // what the resampler holds back
            av->finished = 1;
            if (n < 0) return n;
            if (n > 0) { *pcm = av->buf; return n; }
            break;
        }
        if (r != AVERROR(EAGAIN)) return code_of(av, r, "decoding");
        if (av->eof_sent) { fail("the decoder wants more input after its end"); return FORNAX_AV_E_INTERNAL; }
        r = av_read_frame(av->fmt, av->pkt);
        if (av->input_failed || av->interrupted) { av_packet_unref(av->pkt); return code_of(av, r, "reading"); }
        if (r == AVERROR_EOF) {
            r = avcodec_send_packet(av->dec, NULL);
            av->eof_sent = 1;
            if (r < 0 && r != AVERROR_EOF) return code_of(av, r, "decoding");
            continue;
        }
        if (r < 0) return code_of(av, r, "demuxing");
        if (av->pkt->stream_index != av->stream) { av_packet_unref(av->pkt); continue; }
        r = avcodec_send_packet(av->dec, av->pkt);
        av_packet_unref(av->pkt);
        if (r < 0 && r != AVERROR(EAGAIN)) return code_of(av, r, "decoding");
    }
    return 0;
}

FORNAX_AV_API void fornax_av_close(fornax_av * av) {
    if (!av) return;
    swr_free(&av->swr);
    av_channel_layout_uninit(&av->swr_layout);
    avcodec_free_context(&av->dec);
    if (av->fmt) avformat_close_input(&av->fmt);   // leaves the custom pb alone
    if (av->io) {
        av_freep(&av->io->buffer);
        avio_context_free(&av->io);
    }
    av_packet_free(&av->pkt);
    av_frame_free(&av->frame);
    av_free(av->buf);
    av_free(av);
}
