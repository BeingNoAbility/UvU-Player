#include "uvu_ffmpeg_audio_core.h"
#include "uvu_libass_core.h"

#include <limits.h>
#include <math.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static int g_tests_run = 0;

#define ASSERT_TRUE(cond) do { \
    if (!(cond)) { \
        fprintf(stderr, "FAIL %s:%d: condition failed: %s\n", __FILE__, __LINE__, #cond); \
        exit(1); \
    } \
} while (0)

#define ASSERT_EQ_INT(actual, expected) do { \
    int _a = (actual); \
    int _e = (expected); \
    if (_a != _e) { \
        fprintf(stderr, "FAIL %s:%d: %s == %d (expected %d)\n", __FILE__, __LINE__, #actual, _a, _e); \
        exit(1); \
    } \
} while (0)

#define ASSERT_EQ_U32(actual, expected) do { \
    uint32_t _a = (actual); \
    uint32_t _e = (expected); \
    if (_a != _e) { \
        fprintf(stderr, "FAIL %s:%d: %s == %u (expected %u)\n", __FILE__, __LINE__, #actual, _a, _e); \
        exit(1); \
    } \
} while (0)

#define ASSERT_EQ_U64(actual, expected) do { \
    uint64_t _a = (actual); \
    uint64_t _e = (expected); \
    if (_a != _e) { \
        fprintf(stderr, "FAIL %s:%d: %s == 0x%llx (expected 0x%llx)\n", \
                __FILE__, __LINE__, #actual, \
                (unsigned long long) _a, (unsigned long long) _e); \
        exit(1); \
    } \
} while (0)

#define ASSERT_EQ_SIZE(actual, expected) do { \
    size_t _a = (actual); \
    size_t _e = (expected); \
    if (_a != _e) { \
        fprintf(stderr, "FAIL %s:%d: %s == %zu (expected %zu)\n", __FILE__, __LINE__, #actual, _a, _e); \
        exit(1); \
    } \
} while (0)

static int popcount_u64(uint64_t v) {
    int c = 0;
    while (v != 0u) {
        c += (int) (v & 1u);
        v >>= 1u;
    }
    return c;
}

static void test_scale_dimmer_256(void) {
    g_tests_run++;
    ASSERT_EQ_U32(scale_dimmer_256(1.0f), 256u);
    ASSERT_EQ_U32(scale_dimmer_256(0.5f), 128u);
    ASSERT_EQ_U32(scale_dimmer_256(0.25f), 64u);
    ASSERT_EQ_U32(scale_dimmer_256(0.75f), 192u);
    ASSERT_EQ_U32(scale_dimmer_256(0.1f), 26u);

    /* Clamping out-of-range and infinities. */
    ASSERT_EQ_U32(scale_dimmer_256(0.0f), 26u);
    ASSERT_EQ_U32(scale_dimmer_256(-10.0f), 26u);
    ASSERT_EQ_U32(scale_dimmer_256(-INFINITY), 26u);
    ASSERT_EQ_U32(scale_dimmer_256(1.5f), 256u);
    ASSERT_EQ_U32(scale_dimmer_256(INFINITY), 256u);

    /* NaN must not trigger UBSan float-cast-overflow. */
    ASSERT_EQ_U32(scale_dimmer_256(NAN), 256u);
}

static void test_next_pow2(void) {
    g_tests_run++;
    /* <= 0 guards. */
    ASSERT_EQ_INT(next_pow2(0), 0);
    ASSERT_EQ_INT(next_pow2(-1), 0);
    ASSERT_EQ_INT(next_pow2(-64), 0);
    ASSERT_EQ_INT(next_pow2(INT_MIN), 0);

    /* Floor and normal powers of two. */
    ASSERT_EQ_INT(next_pow2(1), 64);
    ASSERT_EQ_INT(next_pow2(63), 64);
    ASSERT_EQ_INT(next_pow2(64), 64);
    ASSERT_EQ_INT(next_pow2(65), 128);
    ASSERT_EQ_INT(next_pow2(128), 128);
    ASSERT_EQ_INT(next_pow2(129), 256);
    ASSERT_EQ_INT(next_pow2(1024), 1024);
    ASSERT_EQ_INT(next_pow2(1025), 2048);
    ASSERT_EQ_INT(next_pow2(4096), 4096);
    ASSERT_EQ_INT(next_pow2(4097), 8192);

    /* INT_MAX / 2 and INT_MAX overflow guards. */
    ASSERT_EQ_INT(next_pow2(INT_MAX / 2), 1 << 30);
    ASSERT_EQ_INT(next_pow2(1 << 30), 1 << 30);
    ASSERT_EQ_INT(next_pow2((1 << 30) + 1), 0);
    ASSERT_EQ_INT(next_pow2(INT_MAX), 0);
}

static void test_clear_bitmap_rect(void) {
    g_tests_run++;

    /* Heap-allocate with stride padding so ASan catches any 1-byte overflow. */
    const int bmp_w = 8;
    const int bmp_h = 6;
    const uint32_t stride = (uint32_t) (bmp_w * 4 + 8);
    const size_t total_bytes = (size_t) stride * (size_t) bmp_h;
    uint8_t *pixels = (uint8_t *) malloc(total_bytes);
    ASSERT_TRUE(pixels != NULL);

    /* 1. Normal sub-rect clear leaves outer pixels & stride padding untouched. */
    memset(pixels, 0xAB, total_bytes);
    clear_bitmap_rect(pixels, bmp_w, bmp_h, stride, 2, 1, 6, 4);
    for (int y = 0; y < bmp_h; y++) {
        for (int x = 0; x < bmp_w; x++) {
            uint8_t *p = pixels + (size_t) y * stride + (size_t) x * 4u;
            uint8_t expected = (x >= 2 && x < 6 && y >= 1 && y < 4) ? 0x00u : 0xABu;
            ASSERT_EQ_U32(p[0], expected);
            ASSERT_EQ_U32(p[1], expected);
            ASSERT_EQ_U32(p[2], expected);
            ASSERT_EQ_U32(p[3], expected);
        }
        /* Stride padding bytes must remain untouched. */
        for (uint32_t pad = (uint32_t) bmp_w * 4u; pad < stride; pad++) {
            ASSERT_EQ_U32(pixels[(size_t) y * stride + pad], 0xABu);
        }
    }

    /* 2. Inverted, zero-width, zero-height, and completely off-screen rects are no-ops. */
    memset(pixels, 0xCD, total_bytes);
    clear_bitmap_rect(pixels, bmp_w, bmp_h, stride, 5, 1, 2, 4);   /* inverted x */
    clear_bitmap_rect(pixels, bmp_w, bmp_h, stride, 1, 4, 5, 2);   /* inverted y */
    clear_bitmap_rect(pixels, bmp_w, bmp_h, stride, 3, 1, 3, 4);   /* zero width */
    clear_bitmap_rect(pixels, bmp_w, bmp_h, stride, 1, 3, 5, 3);   /* zero height */
    clear_bitmap_rect(pixels, bmp_w, bmp_h, stride, -10, -10, 0, 0);
    clear_bitmap_rect(pixels, bmp_w, bmp_h, stride, bmp_w, bmp_h, bmp_w + 5, bmp_h + 5);
    clear_bitmap_rect(pixels, bmp_w, bmp_h, stride, 100, 100, 50, 50);
    for (size_t i = 0; i < total_bytes; i++) {
        ASSERT_EQ_U32(pixels[i], 0xCDu);
    }

    /* 3. Negative & out-of-bounds partial clipping (including INT_MIN/INT_MAX). */
    clear_bitmap_rect(pixels, bmp_w, bmp_h, stride, -5, -3, 2, 2);
    ASSERT_EQ_U32(pixels[0], 0u);
    ASSERT_EQ_U32(pixels[4], 0u);
    ASSERT_EQ_U32(pixels[8], 0xCDu);
    ASSERT_EQ_U32(pixels[(size_t) 2 * stride], 0xCDu);

    clear_bitmap_rect(pixels, bmp_w, bmp_h, stride, INT_MIN, INT_MIN, INT_MAX, INT_MAX);
    for (int y = 0; y < bmp_h; y++) {
        for (int x = 0; x < bmp_w * 4; x++) {
            ASSERT_EQ_U32(pixels[(size_t) y * stride + (size_t) x], 0u);
        }
        for (uint32_t pad = (uint32_t) bmp_w * 4u; pad < stride; pad++) {
            ASSERT_EQ_U32(pixels[(size_t) y * stride + pad], 0xCDu);
        }
    }

    /* 4. NULL and invalid dimensions / stride safety. */
    clear_bitmap_rect(NULL, bmp_w, bmp_h, stride, 0, 0, bmp_w, bmp_h);
    clear_bitmap_rect(pixels, 0, bmp_h, stride, 0, 0, 1, 1);
    clear_bitmap_rect(pixels, bmp_w, 0, stride, 0, 0, 1, 1);
    clear_bitmap_rect(pixels, -1, bmp_h, stride, 0, 0, 1, 1);
    clear_bitmap_rect(pixels, bmp_w, bmp_h, (uint32_t) (bmp_w * 4 - 1), 0, 0, 1, 1);

    free(pixels);

    /* 5. Exact 1x1 bitmap boundary (4 bytes allocated on heap). */
    uint8_t *one_px = (uint8_t *) malloc(4u);
    ASSERT_TRUE(one_px != NULL);
    memset(one_px, 0xFF, 4u);
    clear_bitmap_rect(one_px, 1, 1, 4u, 0, 0, 1, 1);
    ASSERT_EQ_U32(one_px[0], 0u);
    ASSERT_EQ_U32(one_px[3], 0u);
    free(one_px);
}

static void test_blend_glyph_rgba(void) {
    g_tests_run++;

    const int bmp_w = 8;
    const int bmp_h = 8;
    const uint32_t stride = (uint32_t) (bmp_w * 4 + 4);
    const size_t total_bytes = (size_t) stride * (size_t) bmp_h;
    uint8_t *dst = (uint8_t *) calloc(1, total_bytes);
    ASSERT_TRUE(dst != NULL);

    /* 1. Normal opaque white-orange glyph with full dimmer (256). */
    uint8_t g1_bmp[4] = {255u, 255u, 255u, 255u};
    UvuAssGlyph g1 = {
        .bitmap = g1_bmp,
        .w = 2,
        .h = 2,
        .stride = 2,
        .dst_x = 1,
        .dst_y = 2,
        .color = 0xFF804000u, /* R=255, G=128, B=64, inv_a=255 (opaque) */
    };
    UvuAssDirtyRect dirty = {bmp_w, bmp_h, 0, 0, 0};
    ASSERT_EQ_INT(uvu_ass_blend_glyph_rgba(dst, bmp_w, bmp_h, stride, &g1, 256u, &dirty), 1);
    ASSERT_EQ_INT(dirty.any_drawn, 1);
    ASSERT_EQ_INT(dirty.min_x, 1);
    ASSERT_EQ_INT(dirty.min_y, 2);
    ASSERT_EQ_INT(dirty.max_x, 3);
    ASSERT_EQ_INT(dirty.max_y, 4);

    uint8_t *p1 = dst + (size_t) 2 * stride + (size_t) 1 * 4u;
    ASSERT_EQ_U32(p1[0], 255u);
    ASSERT_EQ_U32(p1[1], 128u);
    ASSERT_EQ_U32(p1[2], 64u);
    ASSERT_EQ_U32(p1[3], 255u);

    /* 2. HDR dimmer 50% (dim_256 = 128) + translucent premul alpha-over on overlapping pixel (2,3). */
    uint8_t g2_bmp[4] = {255u, 255u, 255u, 255u};
    UvuAssGlyph g2 = {
        .bitmap = g2_bmp,
        .w = 2,
        .h = 2,
        .stride = 2,
        .dst_x = 2,
        .dst_y = 3,
        .color = 0x00FF0080u, /* R=0, G=255, B=0, col_a=128 => inv_a=127 (~50% alpha) */
    };
    ASSERT_EQ_INT(uvu_ass_blend_glyph_rgba(dst, bmp_w, bmp_h, stride, &g2, 128u, &dirty), 1);
    ASSERT_EQ_INT(dirty.min_x, 1);
    ASSERT_EQ_INT(dirty.min_y, 2);
    ASSERT_EQ_INT(dirty.max_x, 4);
    ASSERT_EQ_INT(dirty.max_y, 5);

    /* Unoverlapped pixel (3,4): dimmed green (128) premultiplied by alpha 127 => (128*127+127)/255 = 64. */
    uint8_t *p_unover = dst + (size_t) 4 * stride + (size_t) 3 * 4u;
    ASSERT_EQ_U32(p_unover[0], 0u);
    ASSERT_EQ_U32(p_unover[1], 64u);
    ASSERT_EQ_U32(p_unover[2], 0u);
    ASSERT_EQ_U32(p_unover[3], 127u);

    /* Overlapped pixel (2,3): src_over dst(255,128,64,255) with eff_a=127, inv_eff=128. */
    uint8_t *p_over = dst + (size_t) 3 * stride + (size_t) 2 * 4u;
    ASSERT_EQ_U32(p_over[0], 128u); /* (255*128+127)/255 = 128 */
    ASSERT_EQ_U32(p_over[1], 128u); /* 64 + (128*128+127)/255 = 64 + 64 = 128 */
    ASSERT_EQ_U32(p_over[2], 32u);  /* (64*128+127)/255 = 32 */
    ASSERT_EQ_U32(p_over[3], 255u);

    /* 3. Negative coordinate clipping: verify exact source offset mapping. */
    memset(dst, 0, total_bytes);
    uint8_t g_neg_bmp[16] = {
        0, 0, 0, 0,
        0, 0, 0, 0,
        0, 0, 255, 128,
        0, 0, 64, 255,
    };
    UvuAssGlyph g_neg = {
        .bitmap = g_neg_bmp,
        .w = 4,
        .h = 4,
        .stride = 4,
        .dst_x = -2,
        .dst_y = -2,
        .color = 0xFFFFFF00u,
    };
    UvuAssDirtyRect neg_dirty = {bmp_w, bmp_h, 0, 0, 0};
    ASSERT_EQ_INT(uvu_ass_blend_glyph_rgba(dst, bmp_w, bmp_h, stride, &g_neg, 256u, &neg_dirty), 1);
    ASSERT_EQ_INT(neg_dirty.min_x, 0);
    ASSERT_EQ_INT(neg_dirty.min_y, 0);
    ASSERT_EQ_INT(neg_dirty.max_x, 2);
    ASSERT_EQ_INT(neg_dirty.max_y, 2);
    ASSERT_EQ_U32(dst[3], 255u);               /* (0,0) <- src(2,2) == 255 */
    ASSERT_EQ_U32(dst[4 + 3], 128u);           /* (1,0) <- src(3,2) == 128 */
    ASSERT_EQ_U32(dst[stride + 3], 64u);       /* (0,1) <- src(2,3) == 64 */
    ASSERT_EQ_U32(dst[stride + 4 + 3], 255u);  /* (1,1) <- src(3,3) == 255 */

    /* 4. Extreme coordinates (INT_MIN/INT_MAX) & fully transparent / invalid args. */
    UvuAssGlyph g_extreme = g1;
    g_extreme.dst_x = INT_MIN;
    ASSERT_EQ_INT(uvu_ass_blend_glyph_rgba(dst, bmp_w, bmp_h, stride, &g_extreme, 256u, NULL), 0);
    g_extreme.dst_x = INT_MAX;
    ASSERT_EQ_INT(uvu_ass_blend_glyph_rgba(dst, bmp_w, bmp_h, stride, &g_extreme, 256u, NULL), 0);
    g_extreme.dst_x = 0;
    g_extreme.dst_y = INT_MIN;
    ASSERT_EQ_INT(uvu_ass_blend_glyph_rgba(dst, bmp_w, bmp_h, stride, &g_extreme, 256u, NULL), 0);
    g_extreme.dst_y = INT_MAX;
    ASSERT_EQ_INT(uvu_ass_blend_glyph_rgba(dst, bmp_w, bmp_h, stride, &g_extreme, 256u, NULL), 0);

    UvuAssGlyph g_trans = g1;
    g_trans.color = 0xFFFFFFFFu; /* AA = 0xFF => fully transparent */
    ASSERT_EQ_INT(uvu_ass_blend_glyph_rgba(dst, bmp_w, bmp_h, stride, &g_trans, 256u, NULL), 0);

    UvuAssGlyph g_bad = g1;
    g_bad.w = 0;
    ASSERT_EQ_INT(uvu_ass_blend_glyph_rgba(dst, bmp_w, bmp_h, stride, &g_bad, 256u, NULL), 0);
    g_bad = g1;
    g_bad.h = 0;
    ASSERT_EQ_INT(uvu_ass_blend_glyph_rgba(dst, bmp_w, bmp_h, stride, &g_bad, 256u, NULL), 0);
    g_bad = g1;
    g_bad.stride = 1; /* stride < w */
    ASSERT_EQ_INT(uvu_ass_blend_glyph_rgba(dst, bmp_w, bmp_h, stride, &g_bad, 256u, NULL), 0);
    g_bad = g1;
    g_bad.bitmap = NULL;
    ASSERT_EQ_INT(uvu_ass_blend_glyph_rgba(dst, bmp_w, bmp_h, stride, &g_bad, 256u, NULL), 0);

    ASSERT_EQ_INT(uvu_ass_blend_glyph_rgba(NULL, bmp_w, bmp_h, stride, &g1, 256u, NULL), 0);
    ASSERT_EQ_INT(uvu_ass_blend_glyph_rgba(dst, bmp_w, bmp_h, stride, NULL, 256u, NULL), 0);
    ASSERT_EQ_INT(uvu_ass_blend_glyph_rgba(dst, 0, bmp_h, stride, &g1, 256u, NULL), 0);
    ASSERT_EQ_INT(uvu_ass_blend_glyph_rgba(dst, bmp_w, bmp_h, 4u, &g1, 256u, NULL), 0);

    free(dst);

    /* 5. Exact 1-byte glyph & 1x1 (4-byte) bitmap boundary on heap (ASan tight bounds). */
    uint8_t *tiny_src = (uint8_t *) malloc(1u);
    uint8_t *tiny_dst = (uint8_t *) calloc(1, 4u);
    ASSERT_TRUE(tiny_src != NULL && tiny_dst != NULL);
    tiny_src[0] = 255u;
    UvuAssGlyph tiny_glyph = {
        .bitmap = tiny_src,
        .w = 1,
        .h = 1,
        .stride = 1,
        .dst_x = 0,
        .dst_y = 0,
        .color = 0x10203000u,
    };
    ASSERT_EQ_INT(uvu_ass_blend_glyph_rgba(tiny_dst, 1, 1, 4u, &tiny_glyph, 256u, NULL), 1);
    ASSERT_EQ_U32(tiny_dst[0], 0x10u);
    ASSERT_EQ_U32(tiny_dst[1], 0x20u);
    ASSERT_EQ_U32(tiny_dst[2], 0x30u);
    ASSERT_EQ_U32(tiny_dst[3], 0xFFu);
    free(tiny_src);
    free(tiny_dst);
}

static void test_pack_atlas_rects(void) {
    g_tests_run++;

    UvuAssAtlasLayout layout;

    /* 1. Empty count returns 0 with zero dimensions. */
    ASSERT_EQ_INT(uvu_ass_pack_atlas_rects(NULL, 0, UVU_ASS_ATLAS_MAX_DIM, NULL, &layout), 0);
    ASSERT_EQ_INT(layout.atlas_w, 0);
    ASSERT_EQ_INT(layout.atlas_h, 0);
    ASSERT_EQ_INT(layout.packed_count, 0);

    /* 2. Normal shelf-wrapping packing with overlap verification. */
    UvuAssAtlasRectIn rects[5] = {
        {600, 30},
        {400, 40}, /* 1 + 601 + 401 = 1003 <= 1024 -> same shelf */
        {500, 20}, /* wraps to shelf 2 at y = 1 + 41 = 42 */
        {520, 50}, /* 1 + 501 + 521 = 1023 <= 1024 -> exact fit on shelf 2 */
        {1, 1},    /* 1023 + 2 = 1025 > 1024 -> exact 1-byte shelf wrap to shelf 3 at y = 93 */
    };
    UvuAssAtlasRectOut out[5];
    ASSERT_EQ_INT(uvu_ass_pack_atlas_rects(rects, 5, UVU_ASS_ATLAS_MAX_DIM, out, &layout), 0);
    ASSERT_EQ_INT(layout.atlas_w, 1024);
    ASSERT_EQ_INT(layout.atlas_h, 128); /* 93 + 2 = 95 -> next_pow2(95) = 128 */
    ASSERT_EQ_INT(layout.packed_count, 5);

    ASSERT_EQ_INT(out[0].atlas_x, 1);
    ASSERT_EQ_INT(out[0].atlas_y, 1);
    ASSERT_EQ_INT(out[1].atlas_x, 602);
    ASSERT_EQ_INT(out[1].atlas_y, 1);
    ASSERT_EQ_INT(out[2].atlas_x, 1);
    ASSERT_EQ_INT(out[2].atlas_y, 42);
    ASSERT_EQ_INT(out[3].atlas_x, 502);
    ASSERT_EQ_INT(out[3].atlas_y, 42);
    ASSERT_EQ_INT(out[4].atlas_x, 1);
    ASSERT_EQ_INT(out[4].atlas_y, 93);

    /* Verify strict bounds and pairwise non-overlap with >= 1px gutter. */
    for (int i = 0; i < 5; i++) {
        ASSERT_TRUE(out[i].atlas_x >= 1 && out[i].atlas_x + rects[i].w < layout.atlas_w);
        ASSERT_TRUE(out[i].atlas_y >= 1 && out[i].atlas_y + rects[i].h < layout.atlas_h);
        for (int j = i + 1; j < 5; j++) {
            int sep_x = (out[i].atlas_x + rects[i].w + 1 <= out[j].atlas_x) ||
                        (out[j].atlas_x + rects[j].w + 1 <= out[i].atlas_x);
            int sep_y = (out[i].atlas_y + rects[i].h + 1 <= out[j].atlas_y) ||
                        (out[j].atlas_y + rects[j].h + 1 <= out[i].atlas_y);
            ASSERT_TRUE(sep_x || sep_y);
        }
    }

    /* 3. Exact max-size single glyph (4094 x 4094 inside 4096 x 4096) succeeds. */
    UvuAssAtlasRectIn max_fit[1] = {{4094, 4094}};
    UvuAssAtlasRectOut max_out[1];
    ASSERT_EQ_INT(uvu_ass_pack_atlas_rects(max_fit, 1, UVU_ASS_ATLAS_MAX_DIM, max_out, &layout), 0);
    ASSERT_EQ_INT(layout.atlas_w, 4096);
    ASSERT_EQ_INT(layout.atlas_h, 4096);
    ASSERT_EQ_INT(max_out[0].atlas_x, 1);
    ASSERT_EQ_INT(max_out[0].atlas_y, 1);

    /* 4. Exceeding max dimension (width or wrapped height) fails cleanly. */
    UvuAssAtlasRectIn too_wide[1] = {{4095, 16}};
    ASSERT_EQ_INT(uvu_ass_pack_atlas_rects(too_wide, 1, UVU_ASS_ATLAS_MAX_DIM, NULL, &layout), -1);

    UvuAssAtlasRectIn tall_overflow[3] = {{3000, 2000}, {3000, 2000}, {3000, 100}};
    ASSERT_EQ_INT(uvu_ass_pack_atlas_rects(tall_overflow, 3, UVU_ASS_ATLAS_MAX_DIM, NULL, &layout), -1);

    /* 5. Zero/negative dimensions and INT_MAX / INT_MAX/2 overflow guards. */
    UvuAssAtlasRectIn bad_zero_w[1] = {{0, 10}};
    UvuAssAtlasRectIn bad_zero_h[1] = {{10, 0}};
    UvuAssAtlasRectIn bad_neg[1] = {{-5, 10}};
    UvuAssAtlasRectIn bad_intmax[1] = {{INT_MAX, 10}};
    UvuAssAtlasRectIn bad_halfmax[1] = {{10, INT_MAX / 2}};
    ASSERT_EQ_INT(uvu_ass_pack_atlas_rects(bad_zero_w, 1, 4096, NULL, &layout), -1);
    ASSERT_EQ_INT(uvu_ass_pack_atlas_rects(bad_zero_h, 1, 4096, NULL, &layout), -1);
    ASSERT_EQ_INT(uvu_ass_pack_atlas_rects(bad_neg, 1, 4096, NULL, &layout), -1);
    ASSERT_EQ_INT(uvu_ass_pack_atlas_rects(bad_intmax, 1, 4096, NULL, &layout), -1);
    ASSERT_EQ_INT(uvu_ass_pack_atlas_rects(bad_halfmax, 1, 4096, NULL, &layout), -1);

    /* Invalid arguments & max_dim bounds. */
    ASSERT_EQ_INT(uvu_ass_pack_atlas_rects(rects, 5, 4096, out, NULL), -1);
    ASSERT_EQ_INT(uvu_ass_pack_atlas_rects(NULL, 1, 4096, out, &layout), -1);
    ASSERT_EQ_INT(uvu_ass_pack_atlas_rects(rects, -1, 4096, out, &layout), -1);
    ASSERT_EQ_INT(uvu_ass_pack_atlas_rects(rects, 1, 32, out, &layout), -1);
    ASSERT_EQ_INT(uvu_ass_pack_atlas_rects(rects, 1, 8192, out, &layout), -1);
    ASSERT_EQ_INT(uvu_ass_pack_atlas_rects(rects, 1, INT_MAX, out, &layout), -1);
}

static void test_log_ring(void) {
    g_tests_run++;

    UvuAssLogRing ring;
    uvu_ass_log_ring_init(&ring);
    uvu_ass_log_ring_init(NULL); /* NULL safety */

    char drained[UVU_ASS_LOG_RING_CAPACITY][UVU_ASS_LOG_MSG_MAX_LEN];

    /* Empty drain & NULL/empty push rejection. */
    ASSERT_EQ_INT(uvu_ass_log_ring_drain(&ring, drained, UVU_ASS_LOG_RING_CAPACITY), 0);
    ASSERT_EQ_INT(uvu_ass_log_ring_push(NULL, "hello"), 0);
    ASSERT_EQ_INT(uvu_ass_log_ring_push(&ring, NULL), 0);
    ASSERT_EQ_INT(uvu_ass_log_ring_push(&ring, ""), 0);
    ASSERT_EQ_INT(uvu_ass_log_ring_drain(&ring, drained, UVU_ASS_LOG_RING_CAPACITY), 0);
    ASSERT_EQ_INT(uvu_ass_log_ring_drain(NULL, drained, UVU_ASS_LOG_RING_CAPACITY), 0);
    ASSERT_EQ_INT(uvu_ass_log_ring_drain(&ring, NULL, UVU_ASS_LOG_RING_CAPACITY), 0);
    ASSERT_EQ_INT(uvu_ass_log_ring_drain(&ring, drained, 0), 0);

    /* Push 2x capacity: oldest half overwritten, newest 32 drained in FIFO order. */
    const int total = UVU_ASS_LOG_RING_CAPACITY * 2;
    for (int i = 0; i < total; i++) {
        char msg[32];
        snprintf(msg, sizeof(msg), "entry-%02d", i);
        ASSERT_EQ_INT(uvu_ass_log_ring_push(&ring, msg), 1);
    }
    int n = uvu_ass_log_ring_drain(&ring, drained, UVU_ASS_LOG_RING_CAPACITY);
    ASSERT_EQ_INT(n, UVU_ASS_LOG_RING_CAPACITY);
    for (int i = 0; i < UVU_ASS_LOG_RING_CAPACITY; i++) {
        char expected[32];
        snprintf(expected, sizeof(expected), "entry-%02d", i + UVU_ASS_LOG_RING_CAPACITY);
        ASSERT_EQ_INT(strcmp(drained[i], expected), 0);
    }
    ASSERT_EQ_INT(uvu_ass_log_ring_drain(&ring, drained, UVU_ASS_LOG_RING_CAPACITY), 0);

    /* Non-multiple wrap (capacity + 5) + partial drain. */
    for (int i = 0; i < UVU_ASS_LOG_RING_CAPACITY + 5; i++) {
        char msg[32];
        snprintf(msg, sizeof(msg), "wrap-%02d", i);
        ASSERT_EQ_INT(uvu_ass_log_ring_push(&ring, msg), 1);
    }
    ASSERT_EQ_INT(uvu_ass_log_ring_drain(&ring, drained, 10), 10);
    ASSERT_EQ_INT(strcmp(drained[0], "wrap-05"), 0);
    ASSERT_EQ_INT(strcmp(drained[9], "wrap-14"), 0);
    ASSERT_EQ_INT(uvu_ass_log_ring_drain(&ring, drained, UVU_ASS_LOG_RING_CAPACITY),
                  UVU_ASS_LOG_RING_CAPACITY - 10);
    ASSERT_EQ_INT(strcmp(drained[0], "wrap-15"), 0);
    ASSERT_EQ_INT(strcmp(drained[UVU_ASS_LOG_RING_CAPACITY - 11], "wrap-36"), 0);

    /* Long-string truncation + 1-byte string boundary (heap-allocated for ASan). */
    char *long_msg = (char *) malloc(512u);
    ASSERT_TRUE(long_msg != NULL);
    memset(long_msg, 'Z', 511u);
    long_msg[0] = 'A';
    long_msg[511] = '\0';
    ASSERT_EQ_INT(uvu_ass_log_ring_push(&ring, long_msg), 1);
    ASSERT_EQ_INT(uvu_ass_log_ring_push(&ring, "x"), 1);
    free(long_msg);

    ASSERT_EQ_INT(uvu_ass_log_ring_drain(&ring, drained, UVU_ASS_LOG_RING_CAPACITY), 2);
    ASSERT_EQ_SIZE(strlen(drained[0]), (size_t) (UVU_ASS_LOG_MSG_MAX_LEN - 1));
    ASSERT_EQ_INT(drained[0][0], 'A');
    ASSERT_EQ_INT(drained[0][UVU_ASS_LOG_MSG_MAX_LEN - 2], 'Z');
    ASSERT_EQ_INT(drained[0][UVU_ASS_LOG_MSG_MAX_LEN - 1], '\0');
    ASSERT_EQ_INT(strcmp(drained[1], "x"), 0);
}

static void test_android_standard_channel_mask(void) {
    g_tests_run++;

    const uint64_t expected[9] = {
        0u,
        UVU_CH_LAYOUT_MONO,
        UVU_CH_LAYOUT_STEREO,
        UVU_CH_LAYOUT_SURROUND,
        UVU_CH_LAYOUT_QUAD,
        UVU_CH_LAYOUT_5POINT0_BACK,
        UVU_CH_LAYOUT_5POINT1_BACK,
        UVU_CH_LAYOUT_6POINT1_BACK,
        UVU_CH_LAYOUT_7POINT1,
    };

    for (int ch = 1; ch <= 8; ch++) {
        uint64_t mask = android_standard_channel_mask(ch);
        ASSERT_EQ_U64(mask, expected[ch]);
        ASSERT_EQ_INT(popcount_u64(mask), ch);
    }

    /* Invalid channel counts return 0. */
    ASSERT_EQ_U64(android_standard_channel_mask(0), 0u);
    ASSERT_EQ_U64(android_standard_channel_mask(-1), 0u);
    ASSERT_EQ_U64(android_standard_channel_mask(INT_MIN), 0u);
    ASSERT_EQ_U64(android_standard_channel_mask(9), 0u);
    ASSERT_EQ_U64(android_standard_channel_mask(16), 0u);
    ASSERT_EQ_U64(android_standard_channel_mask(INT_MAX), 0u);
}

static void test_ensure_pcm_capacity(void) {
    g_tests_run++;

    /* NULL safety & double-free safety. */
    ASSERT_EQ_INT(ensure_pcm_capacity(NULL, 64u), -1);
    ASSERT_EQ_INT(ensure_pcm_capacity_for_samples(NULL, 64u, 2u, 2u), -1);
    uvu_pcm_buffer_free(NULL);

    UvuPcmBuffer buf = {0};

    /* 0 bytes needed succeeds without allocating. */
    ASSERT_EQ_INT(ensure_pcm_capacity(&buf, 0u), 0);
    ASSERT_TRUE(buf.data == NULL);
    ASSERT_EQ_SIZE(buf.cap, 0u);

    /* 1-byte boundary grows to UVU_AUDIO_INITIAL_PCM_CAP (65536). */
    ASSERT_EQ_INT(ensure_pcm_capacity(&buf, 1u), 0);
    ASSERT_TRUE(buf.data != NULL);
    ASSERT_EQ_SIZE(buf.cap, UVU_AUDIO_INITIAL_PCM_CAP);
    buf.data[0] = 0x5Au;
    buf.data[buf.cap - 1u] = 0xA5u;
    buf.len = 1u;

    /* Doubling growth preserves prior payload. */
    ASSERT_EQ_INT(ensure_pcm_capacity(&buf, UVU_AUDIO_INITIAL_PCM_CAP + 1u), 0);
    ASSERT_EQ_SIZE(buf.cap, UVU_AUDIO_INITIAL_PCM_CAP * 2u);
    ASSERT_EQ_U32(buf.data[0], 0x5Au);

    /* Growth up to exact max cap succeeds. */
    ASSERT_EQ_INT(ensure_pcm_capacity(&buf, UVU_AUDIO_MAX_PCM_BYTES), 0);
    ASSERT_EQ_SIZE(buf.cap, UVU_AUDIO_MAX_PCM_BYTES);
    ASSERT_EQ_U32(buf.data[0], 0x5Au);

    /* Rejection past UVU_AUDIO_MAX_PCM_BYTES & SIZE_MAX preserves existing buffer. */
    uint8_t *prev_ptr = buf.data;
    size_t prev_cap = buf.cap;
    ASSERT_EQ_INT(ensure_pcm_capacity(&buf, UVU_AUDIO_MAX_PCM_BYTES + 1u), -1);
    ASSERT_EQ_INT(ensure_pcm_capacity(&buf, SIZE_MAX), -1);
    ASSERT_EQ_INT(ensure_pcm_capacity(&buf, SIZE_MAX / 2u), -1);
    ASSERT_TRUE(buf.data == prev_ptr);
    ASSERT_EQ_SIZE(buf.cap, prev_cap);

    /* Sample multiplication & addition SIZE_MAX overflow guards. */
    buf.len = 0u;
    ASSERT_EQ_INT(ensure_pcm_capacity_for_samples(&buf, 0u, 2u, 2u), 0);
    ASSERT_EQ_INT(ensure_pcm_capacity_for_samples(&buf, 1024u, 6u, 4u), 0);
    ASSERT_EQ_INT(ensure_pcm_capacity_for_samples(&buf, 1024u, 0u, 4u), -1);
    ASSERT_EQ_INT(ensure_pcm_capacity_for_samples(&buf, 1024u, 2u, 0u), -1);
    ASSERT_EQ_INT(ensure_pcm_capacity_for_samples(&buf, 1u, SIZE_MAX, 2u), -1);
    ASSERT_EQ_INT(ensure_pcm_capacity_for_samples(&buf, SIZE_MAX / 4u + 1u, 2u, 2u), -1);
    ASSERT_EQ_INT(ensure_pcm_capacity_for_samples(&buf, SIZE_MAX, 1u, 1u), -1);

    buf.len = SIZE_MAX - 16u;
    ASSERT_EQ_INT(ensure_pcm_capacity_for_samples(&buf, 8u, 2u, 2u), -1);
    buf.len = 0u;

    /* Double-free safety. */
    uvu_pcm_buffer_free(&buf);
    ASSERT_TRUE(buf.data == NULL);
    ASSERT_EQ_SIZE(buf.cap, 0u);
    ASSERT_EQ_SIZE(buf.len, 0u);
    uvu_pcm_buffer_free(&buf);
}

extern void run_v13_native_core_tests(int *tests_run);

int main(void) {
    test_scale_dimmer_256();
    test_next_pow2();
    test_clear_bitmap_rect();
    test_blend_glyph_rgba();
    test_pack_atlas_rects();
    test_log_ring();
    test_android_standard_channel_mask();
    test_ensure_pcm_capacity();
    run_v13_native_core_tests(&g_tests_run);

    printf("ALL %d C11 NATIVE CORE ASAN/UBSAN TEST SUITES PASSED.\n", g_tests_run);
    return 0;
}
