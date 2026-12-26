#include <math.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "uvu_dovi_core.h"
#include "uvu_ffmpeg_audio_core.h"

#define V13_ASSERT_TRUE(expr) do { \
    if (!(expr)) { \
        fprintf(stderr, "FAIL %s:%d: %s\n", __FILE__, __LINE__, #expr); \
        exit(1); \
    } \
} while (0)

#define V13_ASSERT_NEAR(actual, expected, eps) do { \
    float _a = (actual); \
    float _e = (expected); \
    if (fabsf(_a - _e) > (eps)) { \
        fprintf(stderr, "FAIL %s:%d: expected %.6f got %.6f\n", __FILE__, __LINE__, _e, _a); \
        exit(1); \
    } \
} while (0)

static void test_audio_downmix_matrix_and_bounds(int *tests_run) {
    (*tests_run)++;

    /* Soft clipper linearity, symmetry, asymptote, and NaN/Inf sanitization. */
    V13_ASSERT_NEAR(uvu_soft_clip_f32(0.0f), 0.0f, 1e-6f);
    V13_ASSERT_NEAR(uvu_soft_clip_f32(0.5f), 0.5f, 1e-6f);
    V13_ASSERT_NEAR(uvu_soft_clip_f32(-0.85f), -0.85f, 1e-6f);
    float clipped_hi = uvu_soft_clip_f32(4.0f);
    V13_ASSERT_TRUE(clipped_hi > 0.85f && clipped_hi < 1.0f);
    V13_ASSERT_NEAR(uvu_soft_clip_f32(-4.0f), -clipped_hi, 1e-6f);
    V13_ASSERT_NEAR(uvu_soft_clip_f32(NAN), 0.0f, 1e-6f);
    V13_ASSERT_NEAR(uvu_soft_clip_f32(INFINITY), 0.0f, 1e-6f);
    V13_ASSERT_NEAR(uvu_soft_clip_f32(-INFINITY), 0.0f, 1e-6f);

    /* Argument validation & overflow guards. */
    float dummy_in[8] = {0};
    float dummy_out[2] = {0};
    V13_ASSERT_TRUE(uvu_audio_downmix_f32(dummy_in, 1u, 2, UVU_DOWNMIX_MODE_STANDARD, dummy_out) == -1);
    V13_ASSERT_TRUE(uvu_audio_downmix_f32(dummy_in, 1u, 9, UVU_DOWNMIX_MODE_STANDARD, dummy_out) == -1);
    V13_ASSERT_TRUE(uvu_audio_downmix_f32(dummy_in, 1u, 6, UVU_DOWNMIX_MODE_OFF, dummy_out) == -1);
    V13_ASSERT_TRUE(uvu_audio_downmix_f32(NULL, 1u, 6, UVU_DOWNMIX_MODE_STANDARD, dummy_out) == -1);
    V13_ASSERT_TRUE(uvu_audio_downmix_f32(dummy_in, 1u, 6, UVU_DOWNMIX_MODE_STANDARD, NULL) == -1);
    V13_ASSERT_TRUE(uvu_audio_downmix_f32(dummy_in, SIZE_MAX, 6, UVU_DOWNMIX_MODE_STANDARD, dummy_out) == -1);
    V13_ASSERT_TRUE(uvu_audio_downmix_f32(NULL, 0u, 6, UVU_DOWNMIX_MODE_STANDARD, NULL) == 0);

    /* 5.1 center-only signal: DIALOGUE_BOOST must boost center vs STANDARD, and LFE=1.0 must produce 0.0. */
    float frame_51_center[6] = {0.0f, 0.0f, 1.0f, 0.0f, 0.0f, 0.0f};
    float frame_51_lfe[6]    = {0.0f, 0.0f, 0.0f, 1.0f, 0.0f, 0.0f};
    float out_std[2] = {0};
    float out_dlg[2] = {0};
    V13_ASSERT_TRUE(uvu_audio_downmix_f32(frame_51_center, 1u, 6, UVU_DOWNMIX_MODE_STANDARD, out_std) == 0);
    V13_ASSERT_TRUE(uvu_audio_downmix_f32(frame_51_center, 1u, 6, UVU_DOWNMIX_MODE_DIALOGUE_BOOST, out_dlg) == 0);
    V13_ASSERT_NEAR(out_std[0], 0.50f, 1e-5f);
    V13_ASSERT_NEAR(out_std[1], 0.50f, 1e-5f);
    V13_ASSERT_NEAR(out_dlg[0], 0.78f, 1e-5f);
    V13_ASSERT_NEAR(out_dlg[1], 0.78f, 1e-5f);
    V13_ASSERT_TRUE(out_dlg[0] > out_std[0]);

    V13_ASSERT_TRUE(uvu_audio_downmix_f32(frame_51_lfe, 1u, 6, UVU_DOWNMIX_MODE_DIALOGUE_BOOST, out_dlg) == 0);
    V13_ASSERT_NEAR(out_dlg[0], 0.0f, 1e-6f);
    V13_ASSERT_NEAR(out_dlg[1], 0.0f, 1e-6f);

    /* 7.1 asymmetric surround + NaN sanitization. */
    float frame_71[8] = {0.5f, 0.0f, NAN, 1.0f, 0.4f, 0.0f, 0.4f, 0.0f};
    V13_ASSERT_TRUE(uvu_audio_downmix_f32(frame_71, 1u, 8, UVU_DOWNMIX_MODE_STANDARD, out_std) == 0);
    float expected_l = 0.70710678f * 0.5f + 0.35355339f * 0.4f + 0.35355339f * 0.4f;
    V13_ASSERT_NEAR(out_std[0], expected_l, 1e-4f);
    V13_ASSERT_NEAR(out_std[1], 0.0f, 1e-6f);

    /* 3ch, 4ch, 5ch, 7ch smoke & finite output checks. */
    for (int ch = 3; ch <= 8; ++ch) {
        float *in_ch = (float *) calloc((size_t) ch * 4u, sizeof(float));
        float out_ch[8] = {0};
        V13_ASSERT_TRUE(in_ch != NULL);
        for (size_t i = 0u; i < (size_t) ch * 4u; ++i) {
            in_ch[i] = (i % 2u == 0u) ? 0.6f : -0.4f;
        }
        V13_ASSERT_TRUE(uvu_audio_downmix_f32(in_ch, 4u, ch, UVU_DOWNMIX_MODE_STANDARD, out_ch) == 0);
        V13_ASSERT_TRUE(uvu_audio_downmix_f32(in_ch, 4u, ch, UVU_DOWNMIX_MODE_DIALOGUE_BOOST, out_ch) == 0);
        for (size_t i = 0u; i < 8u; ++i) {
            V13_ASSERT_TRUE(isfinite(out_ch[i]) && fabsf(out_ch[i]) <= 1.0f);
        }
        free(in_ch);
    }

    /* PCM s16 including INT16_MIN extreme values (must not UB or clip wildly). */
    int16_t s16_in[12] = {
        INT16_MIN, INT16_MIN, INT16_MIN, INT16_MIN, INT16_MIN, INT16_MIN,
        INT16_MAX, INT16_MAX, INT16_MAX, INT16_MAX, INT16_MAX, INT16_MAX
    };
    int16_t s16_out[4] = {0};
    V13_ASSERT_TRUE(uvu_audio_downmix_s16(s16_in, 2u, 6, UVU_DOWNMIX_MODE_DIALOGUE_BOOST, s16_out) == 0);
    V13_ASSERT_TRUE(s16_out[0] < -27000 && s16_out[1] < -27000);
    V13_ASSERT_TRUE(s16_out[2] > 27000 && s16_out[3] > 27000);
    V13_ASSERT_TRUE(uvu_audio_downmix_s16(s16_in, 1u, 2, UVU_DOWNMIX_MODE_STANDARD, s16_out) == -1);
}

/* Mock libdovi vtable with strict allocation accounting to catch any leak under LSan. */
struct RpuOpaque {
    uint8_t *payload;
    size_t len;
    uint8_t mode;
};

static int g_mock_live_rpu = 0;
static int g_mock_live_data = 0;
static int g_mock_fail_parse = 0;
static int g_mock_fail_convert = 0;
static int g_mock_fail_write = 0;
static size_t g_mock_override_out_len = 0u;

static RpuOpaque *mock_parse_unspec62(const uint8_t *buf, size_t len) {
    if (g_mock_fail_parse || !buf || len < 3u) {
        return NULL;
    }
    RpuOpaque *rpu = (RpuOpaque *) calloc(1u, sizeof(RpuOpaque));
    V13_ASSERT_TRUE(rpu != NULL);
    rpu->payload = (uint8_t *) malloc(len);
    V13_ASSERT_TRUE(rpu->payload != NULL);
    memcpy(rpu->payload, buf, len);
    rpu->len = len;
    g_mock_live_rpu++;
    return rpu;
}

static int32_t mock_convert_mode(RpuOpaque *ptr, uint8_t mode) {
    V13_ASSERT_TRUE(ptr != NULL);
    if (g_mock_fail_convert) {
        return -1;
    }
    ptr->mode = mode;
    return 0;
}

static const DoviData *mock_write_unspec62(RpuOpaque *ptr) {
    V13_ASSERT_TRUE(ptr != NULL);
    if (g_mock_fail_write) {
        return NULL;
    }
    DoviData *data = (DoviData *) calloc(1u, sizeof(DoviData));
    V13_ASSERT_TRUE(data != NULL);
    size_t out_len = g_mock_override_out_len > 0u ? g_mock_override_out_len : ptr->len;
    if (out_len <= UVU_DOVI_MAX_RPU_BYTES) {
        uint8_t *copy = (uint8_t *) malloc(out_len);
        V13_ASSERT_TRUE(copy != NULL);
        memset(copy, 0x5A, out_len);
        size_t copy_n = ptr->len < out_len ? ptr->len : out_len;
        memcpy(copy, ptr->payload, copy_n);
        copy[copy_n - 1u] = ptr->mode;
        data->data = copy;
    } else {
        /* Simulated oversized report with valid non-NULL pointer for guard testing. */
        static const uint8_t sentinel = 0x7Cu;
        data->data = &sentinel;
    }
    data->len = out_len;
    g_mock_live_data++;
    return data;
}

static void mock_rpu_free(RpuOpaque *ptr) {
    if (!ptr) return;
    free(ptr->payload);
    free(ptr);
    g_mock_live_rpu--;
}

static void mock_data_free(const DoviData *data) {
    if (!data) return;
    if (data->len <= UVU_DOVI_MAX_RPU_BYTES) {
        free((void *) data->data);
    }
    free((void *) data);
    g_mock_live_data--;
}

static void test_dovi_core_rpu_conversion_and_cleanup(int *tests_run) {
    (*tests_run)++;

    const uint8_t valid_nalu[5] = {0x7Cu, 0x01u, 0x19u, 0x08u, 0x00u};
    const uint8_t wrong_nal_type[5] = {0x40u, 0x01u, 0x19u, 0x08u, 0x00u};

    /* Slice bounds, 64-bit overflow, and HEVC UNSPEC62 header checks. */
    V13_ASSERT_TRUE(uvu_dovi_validate_nalu_slice(5u, 0u, 5u, valid_nalu) == 0);
    V13_ASSERT_TRUE(uvu_dovi_validate_nalu_slice(5u, 0u, 5u, wrong_nal_type) == -1);
    V13_ASSERT_TRUE(uvu_dovi_validate_nalu_slice(5u, 0u, 2u, valid_nalu) == -1);
    V13_ASSERT_TRUE(uvu_dovi_validate_nalu_slice(5u, 6u, 3u, valid_nalu) == -1);
    V13_ASSERT_TRUE(uvu_dovi_validate_nalu_slice(5u, SIZE_MAX - 1u, 4u, valid_nalu) == -1);
    V13_ASSERT_TRUE(uvu_dovi_validate_nalu_slice(UVU_DOVI_MAX_RPU_BYTES + 16u, 0u, UVU_DOVI_MAX_RPU_BYTES + 1u, valid_nalu) == -1);

    UvuDoviVtable vt = {
        mock_parse_unspec62,
        mock_convert_mode,
        mock_write_unspec62,
        mock_rpu_free,
        mock_data_free
    };

    /* Inline stack fast-path: zero heap ownership for small RPUs. */
    uint8_t inline_buf[64];
    UvuDoviScratchBuf scratch;
    uvu_dovi_scratch_init_inline(&scratch, inline_buf, sizeof(inline_buf));

    g_mock_live_rpu = 0;
    g_mock_live_data = 0;
    g_mock_fail_parse = 0;
    g_mock_fail_convert = 0;
    g_mock_fail_write = 0;
    g_mock_override_out_len = 0u;

    V13_ASSERT_TRUE(uvu_dovi_convert_rpu_to_81_core(&vt, valid_nalu, sizeof(valid_nalu), &scratch) == 0);
    V13_ASSERT_TRUE(scratch.len == sizeof(valid_nalu));
    V13_ASSERT_TRUE(scratch.heap_owned == 0);
    V13_ASSERT_TRUE(scratch.data[4] == UVU_DOVI_MODE_CONVERT_TO_81);
    V13_ASSERT_TRUE(g_mock_live_rpu == 0 && g_mock_live_data == 0);

    /* Heap growth path when output exceeds inline capacity (>64B), then buffer reuse. */
    g_mock_override_out_len = 8192u;
    V13_ASSERT_TRUE(uvu_dovi_convert_rpu_to_81_core(&vt, valid_nalu, sizeof(valid_nalu), &scratch) == 0);
    V13_ASSERT_TRUE(scratch.len == 8192u);
    V13_ASSERT_TRUE(scratch.heap_owned == 1);
    V13_ASSERT_TRUE(g_mock_live_rpu == 0 && g_mock_live_data == 0);

    /* Error branches: every branch must free RpuOpaque & DoviData cleanly. */
    g_mock_override_out_len = UVU_DOVI_MAX_RPU_BYTES + 1u;
    V13_ASSERT_TRUE(uvu_dovi_convert_rpu_to_81_core(&vt, valid_nalu, sizeof(valid_nalu), &scratch) == -1);
    V13_ASSERT_TRUE(scratch.len == 0u && g_mock_live_rpu == 0 && g_mock_live_data == 0);

    g_mock_override_out_len = 0u;
    g_mock_fail_write = 1;
    V13_ASSERT_TRUE(uvu_dovi_convert_rpu_to_81_core(&vt, valid_nalu, sizeof(valid_nalu), &scratch) == -1);
    V13_ASSERT_TRUE(g_mock_live_rpu == 0 && g_mock_live_data == 0);

    g_mock_fail_write = 0;
    g_mock_fail_convert = 1;
    V13_ASSERT_TRUE(uvu_dovi_convert_rpu_to_81_core(&vt, valid_nalu, sizeof(valid_nalu), &scratch) == -1);
    V13_ASSERT_TRUE(g_mock_live_rpu == 0 && g_mock_live_data == 0);

    g_mock_fail_convert = 0;
    g_mock_fail_parse = 1;
    V13_ASSERT_TRUE(uvu_dovi_convert_rpu_to_81_core(&vt, valid_nalu, sizeof(valid_nalu), &scratch) == -1);
    V13_ASSERT_TRUE(g_mock_live_rpu == 0 && g_mock_live_data == 0);

    /* Wrong NAL type & NULL guards. */
    g_mock_fail_parse = 0;
    V13_ASSERT_TRUE(uvu_dovi_convert_rpu_to_81_core(&vt, wrong_nal_type, sizeof(wrong_nal_type), &scratch) == -1);
    V13_ASSERT_TRUE(uvu_dovi_convert_rpu_to_81_core(NULL, valid_nalu, sizeof(valid_nalu), &scratch) == -1);

    /* Idempotent double-free safety. */
    uvu_dovi_scratch_free(&scratch);
    uvu_dovi_scratch_free(&scratch);
    V13_ASSERT_TRUE(scratch.data == NULL && scratch.cap == 0u && scratch.heap_owned == 0);
}

void run_v13_native_core_tests(int *tests_run);
void run_v13_native_core_tests(int *tests_run) {
    test_audio_downmix_matrix_and_bounds(tests_run);
    test_dovi_core_rpu_conversion_and_cleanup(tests_run);
}
