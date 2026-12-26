#include <jni.h>
#include <dlfcn.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <android/log.h>

#include <libavcodec/avcodec.h>
#include <libavutil/avutil.h>
#include <libavutil/channel_layout.h>
#include <libavutil/error.h>
#include <libavutil/mem.h>
#include <libavutil/samplefmt.h>
#include <libswresample/swresample.h>

#include "uvu_ffmpeg_audio_core.h"
#include "uvu_jni_helpers.h"

#define LOG_TAG "UvUFfmpegAudio"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#define EXPECTED_AVCODEC_MAJOR 63
#define EXPECTED_AVUTIL_MAJOR 61
#define EXPECTED_SWRESAMPLE_MAJOR 7

#define UVU_ENCODING_PCM_16BIT 2
#define UVU_ENCODING_PCM_FLOAT 4

#define UVU_AUDIO_ERR_RECOVERABLE (-1)
#define UVU_AUDIO_ERR_FATAL (-2)

/* Compile-time guarantee that pure-C11 channel layout masks match FFmpeg ABI. */
_Static_assert(UVU_CH_LAYOUT_MONO == AV_CH_LAYOUT_MONO, "MONO mask mismatch");
_Static_assert(UVU_CH_LAYOUT_STEREO == AV_CH_LAYOUT_STEREO, "STEREO mask mismatch");
_Static_assert(UVU_CH_LAYOUT_SURROUND == AV_CH_LAYOUT_SURROUND, "SURROUND mask mismatch");
_Static_assert(UVU_CH_LAYOUT_QUAD == AV_CH_LAYOUT_QUAD, "QUAD mask mismatch");
_Static_assert(UVU_CH_LAYOUT_5POINT0_BACK == AV_CH_LAYOUT_5POINT0_BACK, "5.0 mask mismatch");
_Static_assert(UVU_CH_LAYOUT_5POINT1_BACK == AV_CH_LAYOUT_5POINT1_BACK, "5.1 mask mismatch");
_Static_assert(UVU_CH_LAYOUT_6POINT1_BACK == AV_CH_LAYOUT_6POINT1_BACK, "6.1 mask mismatch");
_Static_assert(UVU_CH_LAYOUT_7POINT1 == AV_CH_LAYOUT_7POINT1, "7.1 mask mismatch");

typedef struct {
    int initialized;
    int available;
    void *h_avutil;
    void *h_swresample;
    void *h_avcodec;

    __typeof__(avcodec_version) *avcodec_version;
    __typeof__(avcodec_find_decoder_by_name) *avcodec_find_decoder_by_name;
    __typeof__(avcodec_alloc_context3) *avcodec_alloc_context3;
    __typeof__(avcodec_free_context) *avcodec_free_context;
    __typeof__(avcodec_open2) *avcodec_open2;
    __typeof__(avcodec_flush_buffers) *avcodec_flush_buffers;
    __typeof__(avcodec_send_packet) *avcodec_send_packet;
    __typeof__(avcodec_receive_frame) *avcodec_receive_frame;

    __typeof__(av_packet_alloc) *av_packet_alloc;
    __typeof__(av_new_packet) *av_new_packet;
    __typeof__(av_packet_unref) *av_packet_unref;
    __typeof__(av_packet_free) *av_packet_free;

    __typeof__(av_frame_alloc) *av_frame_alloc;
    __typeof__(av_frame_unref) *av_frame_unref;
    __typeof__(av_frame_free) *av_frame_free;

    __typeof__(avutil_version) *avutil_version;
    __typeof__(av_malloc) *av_malloc;
    __typeof__(av_freep) *av_freep;
    __typeof__(av_channel_layout_default) *av_channel_layout_default;
    __typeof__(av_channel_layout_copy) *av_channel_layout_copy;
    __typeof__(av_channel_layout_uninit) *av_channel_layout_uninit;
    __typeof__(av_channel_layout_compare) *av_channel_layout_compare;
    __typeof__(av_get_bytes_per_sample) *av_get_bytes_per_sample;

    __typeof__(swresample_version) *swresample_version;
    __typeof__(swr_alloc_set_opts2) *swr_alloc_set_opts2;
    __typeof__(swr_init) *swr_init;
    __typeof__(swr_convert) *swr_convert;
    __typeof__(swr_get_out_samples) *swr_get_out_samples;
    __typeof__(swr_free) *swr_free;
} FfmpegAudioApi;

static FfmpegAudioApi g_api;
static pthread_once_t g_init_once = PTHREAD_ONCE_INIT;

static void *open_loaded_so(const char *soname) {
    void *h = dlopen(soname, RTLD_NOW | RTLD_NOLOAD);
    if (!h) {
        h = dlopen(soname, RTLD_NOW);
    }
    if (!h) {
        const char *err = dlerror();
        LOGE("dlopen(%s) failed: %s", soname, err ? err : "unknown");
    }
    return h;
}

#define LOAD_SYM(handle, field) do { \
    g_api.field = (__typeof__(g_api.field)) dlsym((handle), #field); \
    if (!g_api.field) { \
        LOGE("dlsym(%s) missing", #field); \
        return; \
    } \
} while (0)

static void init_ffmpeg_api_once(void) {
    memset(&g_api, 0, sizeof(g_api));
    g_api.initialized = 1;

    g_api.h_avutil = open_loaded_so("libavutil.so");
    g_api.h_swresample = open_loaded_so("libswresample.so");
    g_api.h_avcodec = open_loaded_so("libavcodec.so");
    if (!g_api.h_avutil || !g_api.h_swresample || !g_api.h_avcodec) {
        return;
    }

    LOAD_SYM(g_api.h_avutil, avutil_version);
    LOAD_SYM(g_api.h_swresample, swresample_version);
    LOAD_SYM(g_api.h_avcodec, avcodec_version);

    unsigned avc_maj = AV_VERSION_MAJOR(g_api.avcodec_version());
    unsigned avu_maj = AV_VERSION_MAJOR(g_api.avutil_version());
    unsigned swr_maj = AV_VERSION_MAJOR(g_api.swresample_version());
    if (avc_maj != EXPECTED_AVCODEC_MAJOR ||
        avu_maj != EXPECTED_AVUTIL_MAJOR ||
        swr_maj != EXPECTED_SWRESAMPLE_MAJOR) {
        LOGE("FFmpeg ABI mismatch: avcodec=%u avutil=%u swresample=%u (expected %d/%d/%d)",
             avc_maj, avu_maj, swr_maj,
             EXPECTED_AVCODEC_MAJOR, EXPECTED_AVUTIL_MAJOR, EXPECTED_SWRESAMPLE_MAJOR);
        return;
    }

    LOAD_SYM(g_api.h_avcodec, avcodec_find_decoder_by_name);
    LOAD_SYM(g_api.h_avcodec, avcodec_alloc_context3);
    LOAD_SYM(g_api.h_avcodec, avcodec_free_context);
    LOAD_SYM(g_api.h_avcodec, avcodec_open2);
    LOAD_SYM(g_api.h_avcodec, avcodec_flush_buffers);
    LOAD_SYM(g_api.h_avcodec, avcodec_send_packet);
    LOAD_SYM(g_api.h_avcodec, avcodec_receive_frame);
    LOAD_SYM(g_api.h_avcodec, av_packet_alloc);
    LOAD_SYM(g_api.h_avcodec, av_new_packet);
    LOAD_SYM(g_api.h_avcodec, av_packet_unref);
    LOAD_SYM(g_api.h_avcodec, av_packet_free);

    LOAD_SYM(g_api.h_avutil, av_frame_alloc);
    LOAD_SYM(g_api.h_avutil, av_frame_unref);
    LOAD_SYM(g_api.h_avutil, av_frame_free);
    LOAD_SYM(g_api.h_avutil, av_malloc);
    LOAD_SYM(g_api.h_avutil, av_freep);
    LOAD_SYM(g_api.h_avutil, av_channel_layout_default);
    LOAD_SYM(g_api.h_avutil, av_channel_layout_copy);
    LOAD_SYM(g_api.h_avutil, av_channel_layout_uninit);
    LOAD_SYM(g_api.h_avutil, av_channel_layout_compare);
    LOAD_SYM(g_api.h_avutil, av_get_bytes_per_sample);

    LOAD_SYM(g_api.h_swresample, swr_alloc_set_opts2);
    LOAD_SYM(g_api.h_swresample, swr_init);
    LOAD_SYM(g_api.h_swresample, swr_convert);
    LOAD_SYM(g_api.h_swresample, swr_get_out_samples);
    LOAD_SYM(g_api.h_swresample, swr_free);

    g_api.available = 1;
}

static int ensure_api(void) {
    pthread_once(&g_init_once, init_ffmpeg_api_once);
    return g_api.available;
}

typedef struct {
    AVCodecContext *codec_ctx;
    AVPacket *pkt;
    AVFrame *frame;
    SwrContext *swr;

    enum AVSampleFormat out_sample_fmt;
    int out_encoding;
    int out_sample_rate;
    int out_channels;
    int out_format_locked;

    /* Cached input format for mid-stream SwrContext reconfiguration. */
    int swr_in_rate;
    enum AVSampleFormat swr_in_fmt;
    AVChannelLayout swr_in_layout;
    int swr_has_in_layout;

    UvuPcmBuffer pcm;
} UvuAudioDecoderCtx;

static void destroy_ctx(UvuAudioDecoderCtx *ctx) {
    if (!ctx) return;
    if (ctx->swr) {
        g_api.swr_free(&ctx->swr);
    }
    if (ctx->swr_has_in_layout) {
        g_api.av_channel_layout_uninit(&ctx->swr_in_layout);
        ctx->swr_has_in_layout = 0;
    }
    if (ctx->frame) {
        g_api.av_frame_free(&ctx->frame);
    }
    if (ctx->pkt) {
        g_api.av_packet_free(&ctx->pkt);
    }
    if (ctx->codec_ctx) {
        /* avcodec_free_context also frees extradata allocated with av_malloc. */
        g_api.avcodec_free_context(&ctx->codec_ctx);
    }
    uvu_pcm_buffer_free(&ctx->pcm);
    free(ctx);
}

static int ensure_swr_for_frame(UvuAudioDecoderCtx *ctx, const AVFrame *frame) {
    int in_rate = frame->sample_rate > 0 ? frame->sample_rate : ctx->codec_ctx->sample_rate;
    if (in_rate <= 0) in_rate = 48000;
    enum AVSampleFormat in_fmt = (enum AVSampleFormat) frame->format;
    int in_channels = frame->ch_layout.nb_channels;
    if (in_channels <= 0) {
        in_channels = ctx->codec_ctx->ch_layout.nb_channels;
    }
    if (in_channels <= 0) {
        return -1;
    }

    AVChannelLayout normalized_in = {0};
    if (frame->ch_layout.nb_channels > 0 && frame->ch_layout.order != AV_CHANNEL_ORDER_UNSPEC) {
        if (g_api.av_channel_layout_copy(&normalized_in, &frame->ch_layout) < 0) {
            return -1;
        }
    } else {
        g_api.av_channel_layout_default(&normalized_in, in_channels);
    }

    int needs_reinit = 0;
    if (!ctx->swr ||
        ctx->swr_in_rate != in_rate ||
        ctx->swr_in_fmt != in_fmt ||
        !ctx->swr_has_in_layout ||
        g_api.av_channel_layout_compare(&ctx->swr_in_layout, &normalized_in) != 0) {
        needs_reinit = 1;
    }

    if (!needs_reinit) {
        g_api.av_channel_layout_uninit(&normalized_in);
        return 0;
    }

    if (ctx->swr) {
        g_api.swr_free(&ctx->swr);
    }
    if (ctx->swr_has_in_layout) {
        g_api.av_channel_layout_uninit(&ctx->swr_in_layout);
        ctx->swr_has_in_layout = 0;
    }

    int target_rate = ctx->out_format_locked ? ctx->out_sample_rate : in_rate;
    int target_channels = ctx->out_format_locked
        ? ctx->out_channels
        : (in_channels > UVU_AUDIO_MAX_OUT_CHANNELS ? UVU_AUDIO_MAX_OUT_CHANNELS : in_channels);
    if (target_channels <= 0) {
        g_api.av_channel_layout_uninit(&normalized_in);
        return -1;
    }

    AVChannelLayout out_layout = {0};
    uint64_t android_mask = android_standard_channel_mask(target_channels);
    if (android_mask != 0u) {
        out_layout.order = AV_CHANNEL_ORDER_NATIVE;
        out_layout.nb_channels = target_channels;
        out_layout.u.mask = android_mask;
    } else {
        g_api.av_channel_layout_default(&out_layout, target_channels);
    }

    SwrContext *swr = NULL;
    int ret = g_api.swr_alloc_set_opts2(
        &swr,
        &out_layout,
        ctx->out_sample_fmt,
        target_rate,
        &normalized_in,
        in_fmt,
        in_rate,
        0,
        NULL
    );
    g_api.av_channel_layout_uninit(&out_layout);
    if (ret < 0 || !swr) {
        g_api.av_channel_layout_uninit(&normalized_in);
        return -1;
    }
    ret = g_api.swr_init(swr);
    if (ret < 0) {
        g_api.swr_free(&swr);
        g_api.av_channel_layout_uninit(&normalized_in);
        return -1;
    }

    ctx->swr = swr;
    ctx->swr_in_rate = in_rate;
    ctx->swr_in_fmt = in_fmt;
    ctx->swr_in_layout = normalized_in;
    ctx->swr_has_in_layout = 1;
    ctx->out_sample_rate = target_rate;
    ctx->out_channels = target_channels;
    ctx->out_format_locked = 1;
    return 0;
}

static int drain_frames_into_pcm(UvuAudioDecoderCtx *ctx, int bytes_per_sample) {
    /* Drain decoded frames while preserving uniform (sample_rate, channel_count) per output buffer. */
    while (1) {
        g_api.av_frame_unref(ctx->frame);
        int recv_ret = g_api.avcodec_receive_frame(ctx->codec_ctx, ctx->frame);
        if (recv_ret == AVERROR(EAGAIN) || recv_ret == AVERROR_EOF) {
            return 0;
        }
        if (recv_ret < 0) {
            if (ctx->pcm.len > 0u) return 0;
            return UVU_AUDIO_ERR_RECOVERABLE;
        }

        if (ctx->frame->nb_samples <= 0) continue;

        /* ensure_swr_for_frame locks (out_sample_rate, out_channels) on the first real decoded frame
         * and seamlessly resamples/remixes any mid-stream channel or sample-rate switch into the
         * locked AudioSink format — avoiding pitch/speed glitches and EAGAIN boundary packet drops. */
        if (ensure_swr_for_frame(ctx, ctx->frame) < 0) {
            return UVU_AUDIO_ERR_FATAL;
        }

        int max_out_samples = g_api.swr_get_out_samples(ctx->swr, ctx->frame->nb_samples);
        if (max_out_samples <= 0) {
            if (ctx->frame->nb_samples > INT32_MAX - 32) {
                return UVU_AUDIO_ERR_FATAL;
            }
            max_out_samples = ctx->frame->nb_samples + 32;
        }
        if (ctx->out_channels <= 0 || bytes_per_sample <= 0) {
            return UVU_AUDIO_ERR_FATAL;
        }
        if (ensure_pcm_capacity_for_samples(
                &ctx->pcm,
                (size_t) max_out_samples,
                (size_t) ctx->out_channels,
                (size_t) bytes_per_sample) < 0) {
            return UVU_AUDIO_ERR_FATAL;
        }

        uint8_t *out_planes[1] = {ctx->pcm.data + ctx->pcm.len};
        int converted = g_api.swr_convert(
            ctx->swr,
            out_planes,
            max_out_samples,
            (const uint8_t * const *) ctx->frame->extended_data,
            ctx->frame->nb_samples
        );
        if (converted < 0 || converted > max_out_samples) {
            return UVU_AUDIO_ERR_FATAL;
        }
        size_t written = (size_t) converted * (size_t) ctx->out_channels * (size_t) bytes_per_sample;
        if (written > ctx->pcm.cap - ctx->pcm.len) {
            return UVU_AUDIO_ERR_FATAL;
        }
        ctx->pcm.len += written;
    }
}

static int write_out_meta(JNIEnv *env, jintArray jOutMeta, const UvuAudioDecoderCtx *ctx) {
    jint meta[4] = {
        (jint) ctx->pcm.len,
        ctx->out_sample_rate,
        ctx->out_channels,
        ctx->out_encoding
    };
    (*env)->SetIntArrayRegion(env, jOutMeta, 0, 4, meta);
    if (jni_check_clear(env)) {
        return UVU_AUDIO_ERR_FATAL;
    }
    return 0;
}

JNIEXPORT jboolean JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuFfmpegAudioBridge_nativeIsAvailable(
    JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    return ensure_api() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuFfmpegAudioBridge_nativeSupportsCodec(
    JNIEnv *env, jclass clazz, jstring jCodecName) {
    (void) clazz;
    if (!env || !ensure_api() || !jCodecName) return JNI_FALSE;

    const char *name = (*env)->GetStringUTFChars(env, jCodecName, NULL);
    if (jni_check_clear(env) || !name) {
        return JNI_FALSE;
    }
    const AVCodec *codec = g_api.avcodec_find_decoder_by_name(name);
    (*env)->ReleaseStringUTFChars(env, jCodecName, name);
    (void) jni_check_clear(env);
    return codec != NULL ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuFfmpegAudioBridge_nativeCreateDecoder(
    JNIEnv *env,
    jclass clazz,
    jstring jCodecName,
    jbyteArray jExtraData,
    jboolean outputFloat,
    jint rawSampleRate,
    jint rawChannelCount) {
    (void) clazz;
    if (!env || !ensure_api() || !jCodecName) return 0L;

    const char *name = NULL;
    UvuAudioDecoderCtx *ctx = NULL;
    int ok = 0;

    name = (*env)->GetStringUTFChars(env, jCodecName, NULL);
    if (jni_check_clear(env) || !name) {
        goto cleanup;
    }
    const AVCodec *codec = g_api.avcodec_find_decoder_by_name(name);
    (*env)->ReleaseStringUTFChars(env, jCodecName, name);
    name = NULL;
    if (jni_check_clear(env) || !codec) {
        goto cleanup;
    }

    ctx = (UvuAudioDecoderCtx *) calloc(1, sizeof(UvuAudioDecoderCtx));
    if (!ctx) {
        goto cleanup;
    }

    ctx->out_sample_fmt = outputFloat ? AV_SAMPLE_FMT_FLT : AV_SAMPLE_FMT_S16;
    ctx->out_encoding = outputFloat ? UVU_ENCODING_PCM_FLOAT : UVU_ENCODING_PCM_16BIT;
    ctx->out_sample_rate = rawSampleRate > 0 ? rawSampleRate : 48000;
    ctx->out_channels = rawChannelCount > 0 ? rawChannelCount : 2;

    ctx->codec_ctx = g_api.avcodec_alloc_context3(codec);
    ctx->pkt = g_api.av_packet_alloc();
    ctx->frame = g_api.av_frame_alloc();
    if (!ctx->codec_ctx || !ctx->pkt || !ctx->frame) {
        goto cleanup;
    }

    if (rawSampleRate > 0) {
        ctx->codec_ctx->sample_rate = rawSampleRate;
    }
    if (rawChannelCount > 0) {
        g_api.av_channel_layout_default(&ctx->codec_ctx->ch_layout, rawChannelCount);
    }

    if (jExtraData) {
        jsize extra_len = (*env)->GetArrayLength(env, jExtraData);
        if (jni_check_clear(env)) {
            goto cleanup;
        }
        if (extra_len > 0) {
            if ((size_t) extra_len > UVU_AUDIO_MAX_PCM_BYTES ||
                (size_t) extra_len > SIZE_MAX - (size_t) AV_INPUT_BUFFER_PADDING_SIZE) {
                goto cleanup;
            }
            uint8_t *extra_buf = (uint8_t *) g_api.av_malloc(
                (size_t) extra_len + (size_t) AV_INPUT_BUFFER_PADDING_SIZE);
            if (!extra_buf) {
                goto cleanup;
            }
            (*env)->GetByteArrayRegion(env, jExtraData, 0, extra_len, (jbyte *) extra_buf);
            if (jni_check_clear(env)) {
                g_api.av_freep(&extra_buf);
                goto cleanup;
            }
            memset(extra_buf + extra_len, 0, (size_t) AV_INPUT_BUFFER_PADDING_SIZE);
            ctx->codec_ctx->extradata = extra_buf;
            ctx->codec_ctx->extradata_size = (int) extra_len;
        }
    }

    /* Request optimal float/s16 decoding when supported by codec. */
    ctx->codec_ctx->request_sample_fmt = ctx->out_sample_fmt;

    int open_ret = g_api.avcodec_open2(ctx->codec_ctx, codec, NULL);
    if (open_ret < 0) {
        LOGE("avcodec_open2 failed: %d", open_ret);
        goto cleanup;
    }

    ok = 1;

cleanup:
    if (name) {
        (*env)->ReleaseStringUTFChars(env, jCodecName, name);
    }
    if (!ok) {
        destroy_ctx(ctx);
        return 0L;
    }
    return (jlong) (intptr_t) ctx;
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuFfmpegAudioBridge_nativeFlushDecoder(
    JNIEnv *env, jclass clazz, jlong handle) {
    (void) env;
    (void) clazz;
    UvuAudioDecoderCtx *ctx = (UvuAudioDecoderCtx *) (intptr_t) handle;
    if (!ctx || !ctx->codec_ctx || !ensure_api()) return;
    g_api.avcodec_flush_buffers(ctx->codec_ctx);
    ctx->pcm.len = 0u;
    if (ctx->frame) {
        g_api.av_frame_unref(ctx->frame);
    }
}

JNIEXPORT jint JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuFfmpegAudioBridge_nativeDecodePacket(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jobject inputByteBuffer,
    jint inputOffset,
    jint inputSize,
    jintArray jOutMeta) {
    (void) clazz;
    UvuAudioDecoderCtx *ctx = (UvuAudioDecoderCtx *) (intptr_t) handle;
    if (!env || !ctx || !ctx->codec_ctx || !ensure_api() || !jOutMeta) {
        return UVU_AUDIO_ERR_FATAL;
    }

    jsize meta_len = (*env)->GetArrayLength(env, jOutMeta);
    if (jni_check_clear(env) || meta_len < 4) {
        return UVU_AUDIO_ERR_FATAL;
    }

    ctx->pcm.len = 0u;
    int bytes_per_sample = g_api.av_get_bytes_per_sample(ctx->out_sample_fmt);
    if (bytes_per_sample <= 0) bytes_per_sample = 2;

    if (inputSize <= 0) {
        if (inputSize < 0) {
            /* 仅在显式 EOS 哨兵时向 FFmpeg 发送 NULL 包启动 EOF 排空（AC-3/EAC-3/TrueHD/DTS/AAC 尾帧）。 */
            g_api.avcodec_send_packet(ctx->codec_ctx, NULL);
        }
        int drain_err = drain_frames_into_pcm(ctx, bytes_per_sample);
        if (drain_err < 0) return drain_err;
        return write_out_meta(env, jOutMeta, ctx);
    }

    if (!inputByteBuffer) {
        return UVU_AUDIO_ERR_FATAL;
    }
    uint8_t *in_base = (uint8_t *) (*env)->GetDirectBufferAddress(env, inputByteBuffer);
    if (jni_check_clear(env) || !in_base) {
        return UVU_AUDIO_ERR_FATAL;
    }
    jlong in_cap = (*env)->GetDirectBufferCapacity(env, inputByteBuffer);
    if (jni_check_clear(env) || in_cap < 0) {
        return UVU_AUDIO_ERR_FATAL;
    }
    if (inputOffset < 0 || (jlong) inputOffset > in_cap ||
        (jlong) inputSize > in_cap - (jlong) inputOffset) {
        return UVU_AUDIO_ERR_FATAL;
    }

    /* Copy into FFmpeg-allocated packet guaranteeing AV_INPUT_BUFFER_PADDING_SIZE zeroed tail. */
    g_api.av_packet_unref(ctx->pkt);
    if (g_api.av_new_packet(ctx->pkt, (int) inputSize) < 0) {
        return UVU_AUDIO_ERR_FATAL;
    }
    memcpy(ctx->pkt->data, in_base + inputOffset, (size_t) inputSize);

    int send_ret = g_api.avcodec_send_packet(ctx->codec_ctx, ctx->pkt);
    if (send_ret == AVERROR(EAGAIN)) {
        /* Drain pending frames first, then retry sending the packet so it is never dropped. */
        int drain_err = drain_frames_into_pcm(ctx, bytes_per_sample);
        if (drain_err < 0) {
            g_api.av_packet_unref(ctx->pkt);
            return drain_err;
        }
        send_ret = g_api.avcodec_send_packet(ctx->codec_ctx, ctx->pkt);
    }
    g_api.av_packet_unref(ctx->pkt);
    if (send_ret < 0 && send_ret != AVERROR(EAGAIN)) {
        if (ctx->pcm.len > 0u) {
            return write_out_meta(env, jOutMeta, ctx);
        }
        return UVU_AUDIO_ERR_RECOVERABLE;
    }

    int drain_err = drain_frames_into_pcm(ctx, bytes_per_sample);
    if (drain_err < 0) {
        return drain_err;
    }

    return write_out_meta(env, jOutMeta, ctx);
}

JNIEXPORT jboolean JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuFfmpegAudioBridge_nativeCopyDecodedPcm(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jobject dstByteBuffer,
    jint byteCount) {
    (void) clazz;
    UvuAudioDecoderCtx *ctx = (UvuAudioDecoderCtx *) (intptr_t) handle;
    if (!env || !ctx || !dstByteBuffer || byteCount <= 0 ||
        (size_t) byteCount > ctx->pcm.len || !ctx->pcm.data) {
        return JNI_FALSE;
    }

    void *dst = (*env)->GetDirectBufferAddress(env, dstByteBuffer);
    if (jni_check_clear(env) || !dst) {
        return JNI_FALSE;
    }
    jlong cap = (*env)->GetDirectBufferCapacity(env, dstByteBuffer);
    if (jni_check_clear(env) || cap < (jlong) byteCount) {
        return JNI_FALSE;
    }

    memcpy(dst, ctx->pcm.data, (size_t) byteCount);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuFfmpegAudioBridge_nativeReleaseDecoder(
    JNIEnv *env, jclass clazz, jlong handle) {
    (void) env;
    (void) clazz;
    UvuAudioDecoderCtx *ctx = (UvuAudioDecoderCtx *) (intptr_t) handle;
    if (!ctx || !ensure_api()) return;
    destroy_ctx(ctx);
}

JNIEXPORT jboolean JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuFfmpegAudioBridge_nativeDownmixToStereo(
    JNIEnv *env,
    jclass clazz,
    jobject inBuf,
    jint inOff,
    jobject outBuf,
    jint outOff,
    jint frameCount,
    jint inChannels,
    jboolean isFloat,
    jint mode) {
    (void) clazz;
    if (!env || !inBuf || !outBuf || inOff < 0 || outOff < 0 || frameCount < 0) {
        return JNI_FALSE;
    }
    if (inChannels < 3 || inChannels > UVU_AUDIO_MAX_OUT_CHANNELS) {
        return JNI_FALSE;
    }
    if (mode != UVU_DOWNMIX_MODE_STANDARD && mode != UVU_DOWNMIX_MODE_DIALOGUE_BOOST) {
        return JNI_FALSE;
    }
    if (frameCount == 0) {
        return JNI_TRUE;
    }

    uint8_t *in_base = (uint8_t *) (*env)->GetDirectBufferAddress(env, inBuf);
    if (jni_check_clear(env) || !in_base) {
        return JNI_FALSE;
    }
    jlong in_cap = (*env)->GetDirectBufferCapacity(env, inBuf);
    if (jni_check_clear(env) || in_cap < 0) {
        return JNI_FALSE;
    }
    uint8_t *out_base = (uint8_t *) (*env)->GetDirectBufferAddress(env, outBuf);
    if (jni_check_clear(env) || !out_base) {
        return JNI_FALSE;
    }
    jlong out_cap = (*env)->GetDirectBufferCapacity(env, outBuf);
    if (jni_check_clear(env) || out_cap < 0) {
        return JNI_FALSE;
    }

    size_t sample_bytes = isFloat ? sizeof(float) : sizeof(int16_t);
    if (((size_t) inOff % sample_bytes) != 0u || ((size_t) outOff % sample_bytes) != 0u) {
        return JNI_FALSE;
    }

    size_t frames = (size_t) frameCount;
    size_t in_ch = (size_t) inChannels;
    if (frames > SIZE_MAX / in_ch) {
        return JNI_FALSE;
    }
    size_t in_samples_total = frames * in_ch;
    if (in_samples_total > SIZE_MAX / sample_bytes) {
        return JNI_FALSE;
    }
    size_t in_bytes = in_samples_total * sample_bytes;

    if (frames > SIZE_MAX / 2u || (frames * 2u) > SIZE_MAX / sample_bytes) {
        return JNI_FALSE;
    }
    size_t out_bytes = frames * 2u * sample_bytes;

    if ((size_t) inOff > (size_t) in_cap || in_bytes > (size_t) in_cap - (size_t) inOff) {
        return JNI_FALSE;
    }
    if ((size_t) outOff > (size_t) out_cap || out_bytes > (size_t) out_cap - (size_t) outOff) {
        return JNI_FALSE;
    }

    const uint8_t *in_ptr = in_base + (size_t) inOff;
    uint8_t *out_ptr = out_base + (size_t) outOff;
    if ((((uintptr_t) in_ptr) % sample_bytes) != 0u || (((uintptr_t) out_ptr) % sample_bytes) != 0u) {
        return JNI_FALSE;
    }

    int rc = isFloat
        ? uvu_audio_downmix_f32((const float *) in_ptr, frames, inChannels, mode, (float *) out_ptr)
        : uvu_audio_downmix_s16((const int16_t *) in_ptr, frames, inChannels, mode, (int16_t *) out_ptr);
    return rc == 0 ? JNI_TRUE : JNI_FALSE;
}
