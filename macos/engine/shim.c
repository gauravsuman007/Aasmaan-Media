// Small helpers compiled INTO the engine library, so they update with it.
#include <libavformat/avformat.h>
#include <libavcodec/avcodec.h>
#include <libswscale/swscale.h>
#include <stdio.h>
#include <string.h>

int aasmaan_engine_abi(void) { return 1; }

// Copies the streams of `in` into an MP4 at `out` without re-encoding. 0 = done.
int aasmaan_remux(const char *in, const char *out) {
    AVFormatContext *ic = NULL, *oc = NULL;
    AVPacket *pkt = NULL;
    int map[64], n = 0, rc = avformat_open_input(&ic, in, NULL, NULL);
    if (rc < 0) return rc;
    if ((rc = avformat_find_stream_info(ic, NULL)) < 0) goto end;
    if ((rc = avformat_alloc_output_context2(&oc, NULL, "mp4", out)) < 0) goto end;
    for (unsigned i = 0; i < ic->nb_streams && i < 64; i++) {
        enum AVMediaType t = ic->streams[i]->codecpar->codec_type;
        map[i] = -1;
        if (t != AVMEDIA_TYPE_VIDEO && t != AVMEDIA_TYPE_AUDIO) continue;
        AVStream *s = avformat_new_stream(oc, NULL);
        if (!s) { rc = AVERROR(ENOMEM); goto end; }
        if ((rc = avcodec_parameters_copy(s->codecpar, ic->streams[i]->codecpar)) < 0) goto end;
        s->codecpar->codec_tag = 0;
        s->time_base = ic->streams[i]->time_base;
        map[i] = n++;
    }
    if (!n) { rc = AVERROR_INVALIDDATA; goto end; }
    if ((rc = avio_open(&oc->pb, out, AVIO_FLAG_WRITE)) < 0) goto end;
    AVDictionary *opt = NULL;
    av_dict_set(&opt, "movflags", "+faststart", 0);
    rc = avformat_write_header(oc, &opt);
    av_dict_free(&opt);
    if (rc < 0) goto end;
    pkt = av_packet_alloc();
    while ((rc = av_read_frame(ic, pkt)) >= 0) {
        int i = pkt->stream_index;
        if (i >= 64 || i >= (int)ic->nb_streams || map[i] < 0) { av_packet_unref(pkt); continue; }
        pkt->stream_index = map[i];
        av_packet_rescale_ts(pkt, ic->streams[i]->time_base, oc->streams[map[i]]->time_base);
        pkt->pos = -1;
        rc = av_interleaved_write_frame(oc, pkt);
        if (rc < 0) goto end;
    }
    if (rc == AVERROR_EOF) rc = av_write_trailer(oc);
end:
    av_packet_free(&pkt);
    if (oc) { if (oc->pb) avio_closep(&oc->pb); avformat_free_context(oc); }
    avformat_close_input(&ic);
    return rc < 0 ? rc : 0;
}

// One frame at about `seconds`, scaled to `width`, written to `out` as packed RGB24.
// Returns the height, or a negative error.
int aasmaan_frame(const char *in, double seconds, int width, const char *out) {
    AVFormatContext *ic = NULL;
    AVCodecContext *dc = NULL;
    const AVCodec *codec = NULL;
    AVPacket *pkt = av_packet_alloc();
    AVFrame *frame = av_frame_alloc();
    struct SwsContext *sws = NULL;
    uint8_t *rgb = NULL;
    int rc = avformat_open_input(&ic, in, NULL, NULL), got = 0;
    if (rc < 0) goto end;
    if ((rc = avformat_find_stream_info(ic, NULL)) < 0) goto end;
    int v = av_find_best_stream(ic, AVMEDIA_TYPE_VIDEO, -1, -1, &codec, 0);
    if (v < 0) { rc = v; goto end; }
    dc = avcodec_alloc_context3(codec);
    if ((rc = avcodec_parameters_to_context(dc, ic->streams[v]->codecpar)) < 0) goto end;
    if ((rc = avcodec_open2(dc, codec, NULL)) < 0) goto end;
    if (seconds > 0) av_seek_frame(ic, -1, (int64_t)(seconds * AV_TIME_BASE), AVSEEK_FLAG_BACKWARD);
    for (int n = 0; !got && n < 4000 && av_read_frame(ic, pkt) >= 0; n++) {
        if (pkt->stream_index == v && avcodec_send_packet(dc, pkt) >= 0) got = avcodec_receive_frame(dc, frame) >= 0;
        av_packet_unref(pkt);
    }
    if (!got) { rc = AVERROR_INVALIDDATA; goto end; }
    int height = (int)((int64_t)frame->height * width / frame->width) & ~1;
    sws = sws_getContext(frame->width, frame->height, frame->format, width, height, AV_PIX_FMT_RGB24, SWS_BILINEAR, NULL, NULL, NULL);
    rgb = av_malloc((size_t)width * height * 3 + 64);
    if (!sws || !rgb || height < 2) { rc = AVERROR(ENOMEM); goto end; }
    uint8_t *planes[4] = { rgb };
    int strides[4] = { width * 3 };
    sws_scale(sws, (const uint8_t *const *)frame->data, frame->linesize, 0, frame->height, planes, strides);
    FILE *f = fopen(out, "wb");
    if (!f) { rc = AVERROR(EIO); goto end; }
    rc = fwrite(rgb, 3, (size_t)width * height, f) == (size_t)width * height ? height : AVERROR(EIO);
    fclose(f);
end:
    av_free(rgb); sws_freeContext(sws); av_frame_free(&frame); av_packet_free(&pkt);
    avcodec_free_context(&dc); avformat_close_input(&ic);
    return rc;
}
