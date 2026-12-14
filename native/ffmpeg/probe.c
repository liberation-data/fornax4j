/*
 * What a build of ffmpeg's libraries holds, read from the libraries themselves: native/ffmpeg/build.sh compiles this
 * against the headers of the build it checks, links it to that build's libraries, runs it, and compares what it prints
 * with allowlist.properties. It is never shipped.
 *
 * One fact per line, as "<kind> <name> [more]":
 *   license <library> <its *_license()>
 *   configuration <library> <its *_configuration(): the configure line it was built with>
 *   version <library> <its *_version(), as major.minor.micro>
 *   decoder <codec name> <codec id's name>        encoder <codec name> <codec id's name>
 *   demuxer <name>                                muxer <name>
 *   parser <codec id's name>...                   (a parser has no name of its own: the codecs it parses)
 *   bsf <name>                                    protocol <input|output> <name>
 */
#include <stdio.h>
#include <libavcodec/avcodec.h>
#include <libavcodec/bsf.h>
#include <libavformat/avformat.h>
#include <libavutil/avutil.h>
#include <libswresample/swresample.h>

static void library(const char *name, const char *license, const char *configuration, unsigned version) {
    printf("license %s %s\n", name, license);
    printf("configuration %s %s\n", name, configuration);
    printf("version %s %u.%u.%u\n", name, AV_VERSION_MAJOR(version), AV_VERSION_MINOR(version), AV_VERSION_MICRO(version));
}

int main(void) {
    library("avutil", avutil_license(), avutil_configuration(), avutil_version());
    library("avcodec", avcodec_license(), avcodec_configuration(), avcodec_version());
    library("avformat", avformat_license(), avformat_configuration(), avformat_version());
    library("swresample", swresample_license(), swresample_configuration(), swresample_version());

    void *it = NULL;
    const AVCodec *codec;
    while ((codec = av_codec_iterate(&it))) {
        // a codec is a decoder or an encoder; either way each is reported, and both would be two lines
        if (av_codec_is_decoder(codec)) printf("decoder %s %s\n", codec->name, avcodec_get_name(codec->id));
        if (av_codec_is_encoder(codec)) printf("encoder %s %s\n", codec->name, avcodec_get_name(codec->id));
    }
    it = NULL;
    const AVInputFormat *demuxer;
    while ((demuxer = av_demuxer_iterate(&it))) printf("demuxer %s\n", demuxer->name);
    it = NULL;
    const AVOutputFormat *muxer;
    while ((muxer = av_muxer_iterate(&it))) printf("muxer %s\n", muxer->name);
    it = NULL;
    const AVCodecParser *parser;
    while ((parser = av_parser_iterate(&it))) {
        printf("parser");
        for (int i = 0; i < (int) (sizeof parser->codec_ids / sizeof parser->codec_ids[0]); i++) {
            if (parser->codec_ids[i] != AV_CODEC_ID_NONE) printf(" %s", avcodec_get_name(parser->codec_ids[i]));
        }
        printf("\n");
    }
    it = NULL;
    const AVBitStreamFilter *bsf;
    while ((bsf = av_bsf_iterate(&it))) printf("bsf %s\n", bsf->name);
    for (int output = 0; output <= 1; output++) {
        it = NULL;
        const char *protocol;
        while ((protocol = avio_enum_protocols(&it, output))) printf("protocol %s %s\n", output ? "output" : "input", protocol);
    }
    return 0;
}
