#include "uvu_ffmpeg_audio_core.h"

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
