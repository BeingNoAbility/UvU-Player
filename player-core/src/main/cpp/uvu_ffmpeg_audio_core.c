#include "uvu_ffmpeg_audio_core.h"

#include <math.h>
#include <stdlib.h>

uint64_t android_standard_channel_mask(int channels) {
    /* Exact match for Android AudioTrack / Media3 Util.getAudioTrackChannelConfig(1..8). */
    switch (channels) {
        case 1: return UVU_CH_LAYOUT_MONO;
        case 2: return UVU_CH_LAYOUT_STEREO;
        case 3: return UVU_CH_LAYOUT_SURROUND;      /* FL | FR | FC */
        case 4: return UVU_CH_LAYOUT_QUAD;          /* FL | FR | BL | BR */
        case 5: return UVU_CH_LAYOUT_5POINT0_BACK;  /* FL | FR | FC | BL | BR */
        case 6: return UVU_CH_LAYOUT_5POINT1_BACK;  /* FL | FR | FC | LFE | BL | BR */
        case 7: return UVU_CH_LAYOUT_6POINT1_BACK;  /* FL | FR | FC | LFE | BL | BR | BC */
        case 8: return UVU_CH_LAYOUT_7POINT1;       /* FL | FR | FC | LFE | BL | BR | SL | SR */
        default: return 0u;
    }
}

int ensure_pcm_capacity(UvuPcmBuffer *buf, size_t needed_bytes) {
    if (!buf) {
        return -1;
    }
    if (needed_bytes > UVU_AUDIO_MAX_PCM_BYTES) {
        return -1;
    }
    if (needed_bytes == 0u || needed_bytes <= buf->cap) {
        return 0;
    }

    size_t next_cap = buf->cap > 0u ? buf->cap : UVU_AUDIO_INITIAL_PCM_CAP;
    if (next_cap > UVU_AUDIO_MAX_PCM_BYTES) {
        next_cap = UVU_AUDIO_MAX_PCM_BYTES;
    }
    while (next_cap < needed_bytes) {
        if (next_cap > SIZE_MAX / 2u) {
            next_cap = UVU_AUDIO_MAX_PCM_BYTES;
            break;
        }
        next_cap *= 2u;
        if (next_cap > UVU_AUDIO_MAX_PCM_BYTES) {
            next_cap = UVU_AUDIO_MAX_PCM_BYTES;
            break;
        }
    }
    if (next_cap < needed_bytes || next_cap > UVU_AUDIO_MAX_PCM_BYTES) {
        return -1;
    }

    uint8_t *grown = (uint8_t *) realloc(buf->data, next_cap);
    if (!grown) {
        return -1;
    }
    buf->data = grown;
    buf->cap = next_cap;
    return 0;
}

int ensure_pcm_capacity_for_samples(
    UvuPcmBuffer *buf,
    size_t sample_count,
    size_t channels,
    size_t bytes_per_sample) {
    if (!buf) {
        return -1;
    }
    if (sample_count == 0u) {
        return 0;
    }
    if (channels == 0u || bytes_per_sample == 0u) {
        return -1;
    }
    if (channels > SIZE_MAX / bytes_per_sample) {
        return -1;
    }
    size_t frame_bytes = channels * bytes_per_sample;
    if (sample_count > SIZE_MAX / frame_bytes) {
        return -1;
    }
    size_t add_bytes = sample_count * frame_bytes;
    if (buf->len > SIZE_MAX - add_bytes) {
        return -1;
    }
    return ensure_pcm_capacity(buf, buf->len + add_bytes);
}

void uvu_pcm_buffer_free(UvuPcmBuffer *buf) {
    if (!buf) {
        return;
    }
    free(buf->data);
    buf->data = NULL;
    buf->cap = 0u;
    buf->len = 0u;
}

float uvu_soft_clip_f32(float x) {
    if (!isfinite(x)) {
        return 0.0f;
    }
    const float knee = 0.85f;
    float ax = fabsf(x);
    if (ax <= knee) {
        return x;
    }
    const float headroom = 1.0f - knee;
    float excess = ax - knee;
    float compressed = knee + headroom * (excess / (excess + headroom));
    return x >= 0.0f ? compressed : -compressed;
}

typedef struct {
    float front;
    float center;
    float back;
    float side;
    float back_center;
} UvuDownmixWeights;

static UvuDownmixWeights resolve_downmix_weights(int in_channels, int mode) {
    UvuDownmixWeights w = {0.0f, 0.0f, 0.0f, 0.0f, 0.0f};
    if (mode == UVU_DOWNMIX_MODE_DIALOGUE_BOOST) {
        w.front = 0.58f;
        w.center = 0.78f;
        if (in_channels == 8) {
            w.back = 0.22f;
            w.side = 0.28f;
        } else if (in_channels == 7) {
            w.back = 0.28f;
            w.back_center = 0.28f;
        } else {
            w.back = 0.35f;
        }
    } else {
        /* ITU-R BS.775-3 with ~3 dB headroom and LFE=0. */
        w.front = 0.70710678f;
        w.center = 0.50f;
        if (in_channels == 8) {
            w.back = 0.35355339f;
            w.side = 0.35355339f;
        } else if (in_channels == 7) {
            w.back = 0.35355339f;
            w.back_center = 0.35355339f;
        } else {
            w.back = 0.50f;
        }
    }
    return w;
}

static inline float sanitize_f32(float v) {
    return isfinite(v) ? v : 0.0f;
}

static void mix_frame_f32(
    const float *frame,
    int in_channels,
    const UvuDownmixWeights *w,
    float *out_l,
    float *out_r) {
    float fl = sanitize_f32(frame[0]);
    float fr = sanitize_f32(frame[1]);
    float l = w->front * fl;
    float r = w->front * fr;

    switch (in_channels) {
        case 3: {
            float fc = sanitize_f32(frame[2]);
            l += w->center * fc;
            r += w->center * fc;
            break;
        }
        case 4: {
            float bl = sanitize_f32(frame[2]);
            float br = sanitize_f32(frame[3]);
            l += w->back * bl;
            r += w->back * br;
            break;
        }
        case 5: {
            float fc = sanitize_f32(frame[2]);
            float bl = sanitize_f32(frame[3]);
            float br = sanitize_f32(frame[4]);
            l += w->center * fc + w->back * bl;
            r += w->center * fc + w->back * br;
            break;
        }
        case 6: {
            float fc = sanitize_f32(frame[2]);
            /* frame[3] is LFE (intentionally suppressed). */
            float bl = sanitize_f32(frame[4]);
            float br = sanitize_f32(frame[5]);
            l += w->center * fc + w->back * bl;
            r += w->center * fc + w->back * br;
            break;
        }
        case 7: {
            float fc = sanitize_f32(frame[2]);
            float bl = sanitize_f32(frame[4]);
            float br = sanitize_f32(frame[5]);
            float bc = sanitize_f32(frame[6]);
            l += w->center * fc + w->back * bl + w->back_center * bc;
            r += w->center * fc + w->back * br + w->back_center * bc;
            break;
        }
        case 8: {
            float fc = sanitize_f32(frame[2]);
            float bl = sanitize_f32(frame[4]);
            float br = sanitize_f32(frame[5]);
            float sl = sanitize_f32(frame[6]);
            float sr = sanitize_f32(frame[7]);
            l += w->center * fc + w->back * bl + w->side * sl;
            r += w->center * fc + w->back * br + w->side * sr;
            break;
        }
        default:
            break;
    }

    *out_l = uvu_soft_clip_f32(l);
    *out_r = uvu_soft_clip_f32(r);
}

int uvu_audio_downmix_f32(
    const float *in_samples,
    size_t frame_count,
    int in_channels,
    int mode,
    float *out_stereo) {
    if (in_channels < 3 || in_channels > UVU_AUDIO_MAX_OUT_CHANNELS) {
        return -1;
    }
    if (mode != UVU_DOWNMIX_MODE_STANDARD && mode != UVU_DOWNMIX_MODE_DIALOGUE_BOOST) {
        return -1;
    }
    if (frame_count == 0u) {
        return 0;
    }
    if (!in_samples || !out_stereo) {
        return -1;
    }
    if (frame_count > SIZE_MAX / (size_t) in_channels) {
        return -1;
    }

    UvuDownmixWeights w = resolve_downmix_weights(in_channels, mode);
    size_t stride = (size_t) in_channels;
    for (size_t i = 0u; i < frame_count; ++i) {
        float l = 0.0f;
        float r = 0.0f;
        mix_frame_f32(in_samples + i * stride, in_channels, &w, &l, &r);
        out_stereo[i * 2u] = l;
        out_stereo[i * 2u + 1u] = r;
    }
    return 0;
}

static inline int16_t f32_to_s16_clamped(float v) {
    float scaled = roundf(v * 32767.0f);
    if (scaled >= 32767.0f) {
        return INT16_MAX;
    }
    if (scaled <= -32768.0f) {
        return INT16_MIN;
    }
    return (int16_t) scaled;
}

int uvu_audio_downmix_s16(
    const int16_t *in_samples,
    size_t frame_count,
    int in_channels,
    int mode,
    int16_t *out_stereo) {
    if (in_channels < 3 || in_channels > UVU_AUDIO_MAX_OUT_CHANNELS) {
        return -1;
    }
    if (mode != UVU_DOWNMIX_MODE_STANDARD && mode != UVU_DOWNMIX_MODE_DIALOGUE_BOOST) {
        return -1;
    }
    if (frame_count == 0u) {
        return 0;
    }
    if (!in_samples || !out_stereo) {
        return -1;
    }
    if (frame_count > SIZE_MAX / (size_t) in_channels) {
        return -1;
    }

    UvuDownmixWeights w = resolve_downmix_weights(in_channels, mode);
    size_t stride = (size_t) in_channels;
    float frame_f32[UVU_AUDIO_MAX_OUT_CHANNELS];
    for (size_t i = 0u; i < frame_count; ++i) {
        const int16_t *src = in_samples + i * stride;
        for (size_t c = 0u; c < stride; ++c) {
            frame_f32[c] = (float) src[c] / 32768.0f;
        }
        float l = 0.0f;
        float r = 0.0f;
        mix_frame_f32(frame_f32, in_channels, &w, &l, &r);
        out_stereo[i * 2u] = f32_to_s16_clamped(l);
        out_stereo[i * 2u + 1u] = f32_to_s16_clamped(r);
    }
    return 0;
}
