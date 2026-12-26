#ifndef UVU_FFMPEG_AUDIO_CORE_H
#define UVU_FFMPEG_AUDIO_CORE_H

#include <stddef.h>
#include <stdint.h>

/* Pure C11 audio core helpers (zero JNI, Android, or FFmpeg header dependencies). */

#define UVU_AUDIO_MAX_OUT_CHANNELS 8
#define UVU_AUDIO_INITIAL_PCM_CAP ((size_t) 65536u)
#define UVU_AUDIO_MAX_PCM_BYTES ((size_t) (16u * 1024u * 1024u))

#define UVU_DOWNMIX_MODE_OFF 0
#define UVU_DOWNMIX_MODE_STANDARD 1
#define UVU_DOWNMIX_MODE_DIALOGUE_BOOST 2

/* Bit positions matching FFmpeg AV_CH_* / Android AudioTrack standard layouts. */
#define UVU_CH_FRONT_LEFT    (UINT64_C(1) << 0)
#define UVU_CH_FRONT_RIGHT   (UINT64_C(1) << 1)
#define UVU_CH_FRONT_CENTER  (UINT64_C(1) << 2)
#define UVU_CH_LOW_FREQUENCY (UINT64_C(1) << 3)
#define UVU_CH_BACK_LEFT     (UINT64_C(1) << 4)
#define UVU_CH_BACK_RIGHT    (UINT64_C(1) << 5)
#define UVU_CH_BACK_CENTER   (UINT64_C(1) << 8)
#define UVU_CH_SIDE_LEFT     (UINT64_C(1) << 9)
#define UVU_CH_SIDE_RIGHT    (UINT64_C(1) << 10)

#define UVU_CH_LAYOUT_MONO         (UVU_CH_FRONT_CENTER)
#define UVU_CH_LAYOUT_STEREO       (UVU_CH_FRONT_LEFT | UVU_CH_FRONT_RIGHT)
#define UVU_CH_LAYOUT_SURROUND     (UVU_CH_LAYOUT_STEREO | UVU_CH_FRONT_CENTER)
#define UVU_CH_LAYOUT_QUAD         (UVU_CH_LAYOUT_STEREO | UVU_CH_BACK_LEFT | UVU_CH_BACK_RIGHT)
#define UVU_CH_LAYOUT_5POINT0_BACK (UVU_CH_LAYOUT_SURROUND | UVU_CH_BACK_LEFT | UVU_CH_BACK_RIGHT)
#define UVU_CH_LAYOUT_5POINT1_BACK (UVU_CH_LAYOUT_5POINT0_BACK | UVU_CH_LOW_FREQUENCY)
#define UVU_CH_LAYOUT_6POINT1_BACK (UVU_CH_LAYOUT_5POINT1_BACK | UVU_CH_BACK_CENTER)
#define UVU_CH_LAYOUT_7POINT1      (UVU_CH_LAYOUT_5POINT1_BACK | UVU_CH_SIDE_LEFT | UVU_CH_SIDE_RIGHT)

typedef struct UvuPcmBuffer {
    uint8_t *data;
    size_t cap;
    size_t len;
} UvuPcmBuffer;

/**
 * Returns the standard Android AudioTrack / Media3 channel layout mask for
 * channel counts 1..8, or 0 for unsupported channel counts.
 */
uint64_t android_standard_channel_mask(int channels);

/**
 * Ensures [buf] has capacity for at least [needed_bytes] (capped at
 * UVU_AUDIO_MAX_PCM_BYTES) with strict SIZE_MAX overflow guards.
 * On failure, existing buffer ownership and contents remain intact.
 * Returns 0 on success, -1 on error.
 */
int ensure_pcm_capacity(UvuPcmBuffer *buf, size_t needed_bytes);

/**
 * Computes [buf->len + sample_count * channels * bytes_per_sample] with strict
 * SIZE_MAX multiplication/addition overflow guards, then calls
 * ensure_pcm_capacity(). Returns 0 on success, -1 on overflow or OOM.
 */
int ensure_pcm_capacity_for_samples(
    UvuPcmBuffer *buf,
    size_t sample_count,
    size_t channels,
    size_t bytes_per_sample);

/**
 * Releases the PCM buffer backing allocation and resets fields to zero.
 * Safe on NULL and safe to call repeatedly (idempotent / double-free safe).
 */
void uvu_pcm_buffer_free(UvuPcmBuffer *buf);

/**
 * Smooth soft clipper (linear inside [-0.85, 0.85], asymptotic toward +/-1.0).
 * Non-finite inputs (NaN / Inf) are sanitized to 0.0f.
 */
float uvu_soft_clip_f32(float x);

/**
 * Downmixes interleaved 3..8ch PCM float samples (Android standard channel order)
 * into 2ch stereo using STANDARD (ITU-R BS.775-3, LFE=0) or DIALOGUE_BOOST
 * (center +6dB over surrounds, LFE=0) with soft clipping.
 * Returns 0 on success, -1 on invalid arguments or overflow.
 */
int uvu_audio_downmix_f32(
    const float *in_samples,
    size_t frame_count,
    int in_channels,
    int mode,
    float *out_stereo);

/**
 * Downmixes interleaved 3..8ch PCM signed-16 samples into 2ch stereo.
 * Uses float normalization without INT16_MIN negation UB.
 * Returns 0 on success, -1 on invalid arguments or overflow.
 */
int uvu_audio_downmix_s16(
    const int16_t *in_samples,
    size_t frame_count,
    int in_channels,
    int mode,
    int16_t *out_stereo);

#endif /* UVU_FFMPEG_AUDIO_CORE_H */
