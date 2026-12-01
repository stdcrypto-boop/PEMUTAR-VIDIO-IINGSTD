#define _FILE_OFFSET_BITS 64
#include "thumbnail_decode.h"
#include <errno.h>
#include <limits.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/display.h>
#include <libavutil/imgutils.h>
#include <libavutil/mem.h>
#include <libavutil/common.h>
#include <libswscale/swscale.h>

#define IO_BUDGET (24 * 1024 * 1024)
#define PIXEL_LIMIT 16000000
#define FRAME_BUDGET 54

typedef struct {
    int fd;
    int64_t start, size, position, bytes_read, deadline;
} Source;

static int64_t micros(void) {
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    return (int64_t)now.tv_sec * 1000000 + now.tv_nsec / 1000;
}

static int interrupted(void *context) {
    Source *source = context;
    return micros() >= source->deadline || source->bytes_read >= IO_BUDGET;
}

static int read_source(void *context, uint8_t *buffer, int count) {
    Source *source = context;
    if (interrupted(source)) return AVERROR_EXIT;
    int64_t remaining = source->size - source->position;
    if (remaining <= 0) return AVERROR_EOF;
    if (count > remaining) count = (int)remaining;
    if (count > IO_BUDGET - source->bytes_read) count = (int)(IO_BUDGET - source->bytes_read);
    ssize_t n = pread(source->fd, buffer, count, source->start + source->position);
    if (n < 0) return AVERROR(errno);
    if (n == 0) return AVERROR_EOF;
    source->position += n;
    source->bytes_read += n;
    return (int)n;
}

static int64_t seek_source(void *context, int64_t offset, int whence) {
    Source *source = context;
    if (whence & AVSEEK_SIZE) return source->size;
    int64_t base = 0;
    switch (whence & ~AVSEEK_FORCE) {
        case SEEK_SET: break;
        case SEEK_CUR: base = source->position; break;
        case SEEK_END: base = source->size; break;
        default: return AVERROR(EINVAL);
    }
    if (offset < -base || offset > source->size - base) return AVERROR(EINVAL);
    return source->position = base + offset;
}

static int score(const Thumbnail *thumb) {
    int visible = 0, sum = 0;
    for (int y = 0; y < 8; ++y) for (int x = 0; x < 8; ++x) {
        int row = (2 * y + 1) * thumb->height / 16;
        int col = (2 * x + 1) * thumb->width / 16;
        uint32_t pixel = thumb->pixels[row * thumb->width + col];
        int light = (77 * ((pixel >> 16) & 255) + 150 * ((pixel >> 8) & 255) + 29 * (pixel & 255)) >> 8;
        visible += light >= 24;
        sum += light;
    }
    return (visible >= 12 && sum >= 64 * 18 ? 10000 : 0) + sum;
}

static int scale_image(const AVFrame *frame, int rotation, Thumbnail *out) {
    if (frame->width <= 0 || frame->height <= 0 ||
        (int64_t)frame->width * frame->height > PIXEL_LIMIT) return 0;
    int max_width = rotation == 90 || rotation == 270 ? 192 : 256;
    int max_height = rotation == 90 || rotation == 270 ? 256 : 192;
    int width = max_width;
    int height = av_rescale(frame->height, width, frame->width);
    if (height > max_height) {
        height = max_height;
        width = av_rescale(frame->width, height, frame->height);
    }
    if (width < 1) width = 1;
    if (height < 1) height = 1;
    struct SwsContext *scale = sws_getContext(frame->width, frame->height, frame->format,
                                             width, height, AV_PIX_FMT_BGRA,
                                             SWS_BILINEAR, NULL, NULL, NULL);
    if (!scale) return 0;
    uint8_t *temp[4] = {0};
    int stride[4] = {0};
    int ok = av_image_alloc(temp, stride, width, height, AV_PIX_FMT_BGRA, 32) >= 0 &&
             sws_scale(scale, (const uint8_t *const *)frame->data, frame->linesize,
                       0, frame->height, temp, stride) == height;
    sws_freeContext(scale);
    if (!ok) { av_freep(&temp[0]); return 0; }
    out->width = rotation == 90 || rotation == 270 ? height : width;
    out->height = rotation == 90 || rotation == 270 ? width : height;
    out->pixels = av_malloc_array((size_t)width * height, sizeof(uint32_t));
    if (!out->pixels) { av_freep(&temp[0]); return 0; }
    for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
        int dx = x, dy = y;
        if (rotation == 90) { dx = height - 1 - y; dy = x; }
        if (rotation == 180) { dx = width - 1 - x; dy = height - 1 - y; }
        if (rotation == 270) { dx = y; dy = width - 1 - x; }
        uint8_t *pixel = temp[0] + y * stride[0] + x * 4;
        out->pixels[dy * out->width + dx] = 0xff000000u | ((uint32_t)pixel[2] << 16) |
                                         ((uint32_t)pixel[1] << 8) | pixel[0];
    }
    av_freep(&temp[0]);
    return 1;
}

void free_thumbnail(Thumbnail *thumbnail) { av_freep(&thumbnail->pixels); }

int decode_thumbnail(int fd, int64_t start, int64_t length, Thumbnail *result) {
    if (fd < 0 || start < 0) return 0;
    if (length < 0) {
        struct stat st;
        if (fstat(fd, &st) != 0 || st.st_size <= start) return 0;
        length = st.st_size - start;
    }
    if (length <= 0 || start > INT64_MAX - length) return 0;
    /* This FFmpeg build is private to the thumbnail library. */
    av_max_alloc(64 * 1024 * 1024);
    Source source = {fd, start, length, 0, 0, micros() + 2600000};
    AVIOContext *io = NULL;
    AVFormatContext *format = avformat_alloc_context();
    AVCodecContext *decode = NULL;
    AVPacket *packet = NULL;
    AVFrame *frame = NULL;
    if (!format) goto done;
    uint8_t *buffer = av_malloc(32768);
    if (!buffer) goto done;
    io = avio_alloc_context(buffer, 32768, 0, &source, read_source, NULL, seek_source);
    if (!io) { av_free(buffer); goto done; }
    format->pb = io;
    format->flags |= AVFMT_FLAG_CUSTOM_IO;
    format->interrupt_callback = (AVIOInterruptCB){interrupted, &source};
    format->probesize = 3 * 1024 * 1024;
    format->max_analyze_duration = 1500000;
    format->max_streams = 32;
    if (avformat_open_input(&format, NULL, NULL, NULL) < 0) goto done;
    int avi = format->iformat && strcmp(format->iformat->name, "avi") == 0;
    int avi_header_ready = 0;
    if (avi) for (unsigned i = 0; i < format->nb_streams; ++i) {
        AVCodecParameters *parameters = format->streams[i]->codecpar;
        if (parameters->codec_type == AVMEDIA_TYPE_VIDEO && parameters->width > 0 &&
            parameters->height > 0 && avcodec_find_decoder(parameters->codec_id)) {
            avi_header_ready = 1;
            break;
        }
    }
    if (!avi_header_ready) {
        format->max_probe_packets = 128;
        format->fps_probe_size = 0;
        unsigned streams = format->nb_streams;
        AVDictionary **probe = av_calloc(streams, sizeof(*probe));
        if (!probe && streams != 0) goto done;
        for (unsigned i = 0; i < streams; i++) {
            av_dict_set(&probe[i], "threads", "1", 0);
            av_dict_set(&probe[i], "max_pixels", "16000000", 0);
        }
        int probed = avformat_find_stream_info(format, probe);
        for (unsigned i = 0; i < streams; i++) av_dict_free(&probe[i]);
        av_free(probe);
        if (probed < 0) goto done;
    }
    const AVCodec *codec = NULL;
    int video = av_find_best_stream(format, AVMEDIA_TYPE_VIDEO, -1, -1, &codec, 0);
    if (video < 0 || !codec) goto done;
    AVStream *stream = format->streams[video];
    if (stream->disposition & AV_DISPOSITION_ATTACHED_PIC) goto done;
    decode = avcodec_alloc_context3(codec);
    if (!decode || avcodec_parameters_to_context(decode, stream->codecpar) < 0) goto done;
    decode->thread_count = 1;
    decode->max_pixels = PIXEL_LIMIT;
    if (avcodec_open2(decode, codec, NULL) < 0) goto done;
    frame = av_frame_alloc();
    packet = av_packet_alloc();
    if (!frame || !packet) goto done;

    int rotation = 0;
    const AVPacketSideData *matrix = av_packet_side_data_get(stream->codecpar->coded_side_data,
        stream->codecpar->nb_coded_side_data, AV_PKT_DATA_DISPLAYMATRIX);
    if (matrix && matrix->size >= 9 * sizeof(int32_t)) {
        double degrees = -av_display_rotation_get((const int32_t *)matrix->data);
        if (degrees >= -360 && degrees <= 360) rotation = ((int)(degrees + (degrees < 0 ? -0.5 : 0.5)) + 360) % 360;
    }
    int64_t duration = stream->duration;
    if (duration <= 0 && format->duration > 0)
        duration = av_rescale_q(format->duration, AV_TIME_BASE_Q, stream->time_base);
    int64_t origin = stream->start_time == AV_NOPTS_VALUE ? 0 : stream->start_time;
    const int fractions[] = {18, 50, 0};
    int best = -1, decoded_frames = 0;
    for (int attempt = 0; attempt < 3 && !interrupted(&source) && decoded_frames < FRAME_BUDGET; attempt++) {
        int fraction = avi && attempt == 0 ? 0 : fractions[attempt];
        int64_t target = duration > 0 ? av_sat_add64(origin, av_rescale(duration, fraction, 100)) : origin;
        if (!(avi && attempt == 0) &&
            av_seek_frame(format, video, target, AVSEEK_FLAG_BACKWARD) < 0 && attempt > 0) continue;
        avcodec_flush_buffers(decode);
        for (int packets = 0; packets < 220 && !interrupted(&source) && decoded_frames < FRAME_BUDGET; packets++) {
            int end = av_read_frame(format, packet) < 0;
            if (!end && packet->stream_index != video) { av_packet_unref(packet); continue; }
            avcodec_send_packet(decode, end ? NULL : packet);
            av_packet_unref(packet);
            int try_next = 0;
            while (decoded_frames < FRAME_BUDGET && !interrupted(&source) &&
                   avcodec_receive_frame(decode, frame) == 0) {
                decoded_frames++;
                int64_t stamp = frame->best_effort_timestamp;
                if (stamp != AV_NOPTS_VALUE && stamp < target && decoded_frames % 6 != 1) {
                    av_frame_unref(frame);
                    continue;
                }
                Thumbnail candidate = {0};
                if (scale_image(frame, rotation, &candidate)) {
                    int points = score(&candidate);
                    if (points > best) {
                        free_thumbnail(result);
                        *result = candidate;
                        best = points;
                    } else free_thumbnail(&candidate);
                    if (best >= 10000) goto done;
                    if (!(avi && attempt == 0 && decoded_frames < 32) &&
                        (stamp == AV_NOPTS_VALUE || stamp >= target)) try_next = 1;
                }
                av_frame_unref(frame);
                if (try_next) break;
            }
            if (end || try_next) break;
        }
    }
done:
    av_packet_free(&packet);
    av_frame_free(&frame);
    avcodec_free_context(&decode);
    avformat_close_input(&format);
    if (io) { av_freep(&io->buffer); avio_context_free(&io); }
    return result->pixels != NULL;
}
