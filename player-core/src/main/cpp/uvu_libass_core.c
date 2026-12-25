#include "uvu_libass_core.h"

#include <limits.h>
#include <string.h>

uint32_t scale_dimmer_256(float hdr_dimmer) {
    if (hdr_dimmer != hdr_dimmer) {
        /* NaN: default safely to neutral 1.0 dimmer without UB float-to-uint cast. */
        return 256u;
    }
    if (hdr_dimmer < 0.1f) {
        hdr_dimmer = 0.1f;
    } else if (hdr_dimmer > 1.0f) {
        hdr_dimmer = 1.0f;
    }
    uint32_t scaled = (uint32_t) (hdr_dimmer * 256.0f + 0.5f);
    return scaled > 256u ? 256u : scaled;
}

int next_pow2(int v) {
    if (v <= 0) {
        return 0;
    }
    /* Largest power of two representable in a positive 32-bit signed int is 2^30. */
    const uint32_t max_signed_pow2 = UINT32_C(1) << 30;
    uint32_t uv = (uint32_t) v;
    if (uv > max_signed_pow2) {
        return 0;
    }
    uint32_t p = (uint32_t) UVU_ASS_ATLAS_MIN_DIM;
    while (p < uv) {
        p <<= 1u;
    }
    return (int) p;
}

void clear_bitmap_rect(
    uint8_t *pixels,
    int bmp_w,
    int bmp_h,
    uint32_t stride_bytes,
    int x0,
    int y0,
    int x1,
    int y1) {
    if (!pixels || bmp_w <= 0 || bmp_h <= 0 || stride_bytes == 0u) {
        return;
    }
    if ((size_t) bmp_w > SIZE_MAX / 4u || (size_t) stride_bytes < (size_t) bmp_w * 4u) {
        return;
    }
    if ((size_t) bmp_h > SIZE_MAX / (size_t) stride_bytes) {
        return;
    }

    if (x0 < 0) x0 = 0;
    if (y0 < 0) y0 = 0;
    if (x1 > bmp_w) x1 = bmp_w;
    if (y1 > bmp_h) y1 = bmp_h;
    if (x0 >= x1 || y0 >= y1) {
        return;
    }

    size_t row_bytes = (size_t) (x1 - x0) * 4u;
    size_t x_offset = (size_t) x0 * 4u;
    for (int y = y0; y < y1; y++) {
        memset(pixels + (size_t) y * (size_t) stride_bytes + x_offset, 0, row_bytes);
    }
}

int uvu_ass_blend_glyph_rgba(
    uint8_t *dst_pixels,
    int bmp_w,
    int bmp_h,
    uint32_t dst_stride_bytes,
    const UvuAssGlyph *glyph,
    uint32_t dim_256,
    UvuAssDirtyRect *dirty_out) {
    if (!dst_pixels || !glyph || !glyph->bitmap) {
        return 0;
    }
    if (bmp_w <= 0 || bmp_h <= 0 || glyph->w <= 0 || glyph->h <= 0 || glyph->stride < glyph->w) {
        return 0;
    }
    if (dst_stride_bytes == 0u ||
        (size_t) bmp_w > SIZE_MAX / 4u ||
        (size_t) dst_stride_bytes < (size_t) bmp_w * 4u ||
        (size_t) bmp_h > SIZE_MAX / (size_t) dst_stride_bytes) {
        return 0;
    }

    uint32_t col = glyph->color;
    uint32_t inv_a = 255u - (col & 0xFFu);
    if (inv_a == 0u) {
        return 0;
    }

    if (dim_256 > 256u) {
        dim_256 = 256u;
    }

    uint32_t r = (((col >> 24) & 0xFFu) * dim_256 + 128u) >> 8;
    uint32_t g = (((col >> 16) & 0xFFu) * dim_256 + 128u) >> 8;
    uint32_t b = (((col >> 8) & 0xFFu) * dim_256 + 128u) >> 8;
    if (r > 255u) r = 255u;
    if (g > 255u) g = 255u;
    if (b > 255u) b = 255u;

    /* Perform clipping in 64-bit signed arithmetic to prevent INT_MIN/INT_MAX overflow. */
    int64_t gx0 = (int64_t) glyph->dst_x;
    int64_t gy0 = (int64_t) glyph->dst_y;
    int64_t gx1 = gx0 + (int64_t) glyph->w;
    int64_t gy1 = gy0 + (int64_t) glyph->h;

    int64_t clip_x0 = gx0 < 0 ? 0 : gx0;
    int64_t clip_y0 = gy0 < 0 ? 0 : gy0;
    int64_t clip_x1 = gx1 > (int64_t) bmp_w ? (int64_t) bmp_w : gx1;
    int64_t clip_y1 = gy1 > (int64_t) bmp_h ? (int64_t) bmp_h : gy1;

    if (clip_x0 >= clip_x1 || clip_y0 >= clip_y1) {
        return 0;
    }

    int src_x0 = (int) (clip_x0 - gx0);
    int src_y0 = (int) (clip_y0 - gy0);
    int dst_x0 = (int) clip_x0;
    int dst_y0 = (int) clip_y0;
    int draw_w = (int) (clip_x1 - clip_x0);
    int draw_h = (int) (clip_y1 - clip_y0);

    if (dirty_out) {
        if (!dirty_out->any_drawn) {
            dirty_out->min_x = dst_x0;
            dirty_out->min_y = dst_y0;
            dirty_out->max_x = dst_x0 + draw_w;
            dirty_out->max_y = dst_y0 + draw_h;
            dirty_out->any_drawn = 1;
        } else {
            if (dst_x0 < dirty_out->min_x) dirty_out->min_x = dst_x0;
            if (dst_y0 < dirty_out->min_y) dirty_out->min_y = dst_y0;
            if (dst_x0 + draw_w > dirty_out->max_x) dirty_out->max_x = dst_x0 + draw_w;
            if (dst_y0 + draw_h > dirty_out->max_y) dirty_out->max_y = dst_y0 + draw_h;
        }
    }

    for (int row = 0; row < draw_h; row++) {
        const uint8_t *src_row =
            glyph->bitmap + (size_t) (src_y0 + row) * (size_t) glyph->stride + (size_t) src_x0;
        uint8_t *dst_row =
            dst_pixels + (size_t) (dst_y0 + row) * (size_t) dst_stride_bytes + (size_t) dst_x0 * 4u;

        for (int col_i = 0; col_i < draw_w; col_i++) {
            uint32_t k = src_row[col_i];
            if (k == 0u) continue;
            uint32_t eff_a = (inv_a * k + 127u) / 255u;
            if (eff_a == 0u) continue;

            uint32_t src_r = (r * eff_a + 127u) / 255u;
            uint32_t src_g = (g * eff_a + 127u) / 255u;
            uint32_t src_b = (b * eff_a + 127u) / 255u;

            uint8_t *p = dst_row + (size_t) col_i * 4u;
            if (eff_a == 255u || p[3] == 0u) {
                p[0] = (uint8_t) src_r;
                p[1] = (uint8_t) src_g;
                p[2] = (uint8_t) src_b;
                p[3] = (uint8_t) eff_a;
            } else {
                uint32_t inv_eff = 255u - eff_a;
                uint32_t out_r = src_r + ((uint32_t) p[0] * inv_eff + 127u) / 255u;
                uint32_t out_g = src_g + ((uint32_t) p[1] * inv_eff + 127u) / 255u;
                uint32_t out_b = src_b + ((uint32_t) p[2] * inv_eff + 127u) / 255u;
                uint32_t out_a = eff_a + ((uint32_t) p[3] * inv_eff + 127u) / 255u;
                p[0] = (uint8_t) (out_r > 255u ? 255u : out_r);
                p[1] = (uint8_t) (out_g > 255u ? 255u : out_g);
                p[2] = (uint8_t) (out_b > 255u ? 255u : out_b);
                p[3] = (uint8_t) (out_a > 255u ? 255u : out_a);
            }
        }
    }

    return 1;
}

int uvu_ass_pack_atlas_rects(
    const UvuAssAtlasRectIn *rects,
    int count,
    int max_dim,
    UvuAssAtlasRectOut *out_rects,
    UvuAssAtlasLayout *out_layout) {
    if (!out_layout) {
        return -1;
    }
    out_layout->atlas_w = 0;
    out_layout->atlas_h = 0;
    out_layout->packed_count = 0;

    if (count < 0) {
        return -1;
    }
    if (count == 0) {
        return 0;
    }
    if (!rects) {
        return -1;
    }
    if (max_dim < UVU_ASS_ATLAS_MIN_DIM || max_dim > UVU_ASS_ATLAS_MAX_DIM) {
        return -1;
    }

    int max_img_w = UVU_ASS_ATLAS_MIN_DIM;
    for (int i = 0; i < count; i++) {
        int w = rects[i].w;
        int h = rects[i].h;
        if (w <= 0 || h <= 0) {
            return -1;
        }
        /* Require 1px left/top border + 1px right/bottom gutter; guard before adding 2. */
        if (w > max_dim - 2 || h > max_dim - 2) {
            return -1;
        }
        int padded_w = w + 2;
        if (padded_w > max_img_w) {
            max_img_w = padded_w;
        }
    }

    int default_w = 1024;
    if (default_w > max_dim) {
        default_w = UVU_ASS_ATLAS_MIN_DIM;
        while (default_w <= max_dim / 2) {
            default_w <<= 1;
        }
    }
    int target_w = max_img_w > default_w ? max_img_w : default_w;
    int atlas_w = next_pow2(target_w);
    if (atlas_w <= 0 || atlas_w > max_dim) {
        return -1;
    }

    int64_t cur_x = 1;
    int64_t cur_y = 1;
    int64_t shelf_h = 0;
    for (int i = 0; i < count; i++) {
        int64_t pw = (int64_t) rects[i].w + 1;
        int64_t ph = (int64_t) rects[i].h + 1;
        if (cur_x + pw > (int64_t) atlas_w) {
            cur_x = 1;
            cur_y += shelf_h;
            shelf_h = 0;
        }
        if (cur_x + pw > (int64_t) atlas_w || cur_y + ph > (int64_t) max_dim) {
            return -1;
        }
        if (out_rects) {
            out_rects[i].atlas_x = (int) cur_x;
            out_rects[i].atlas_y = (int) cur_y;
        }
        cur_x += pw;
        if (ph > shelf_h) {
            shelf_h = ph;
        }
    }

    int64_t needed_h = cur_y + shelf_h;
    if (needed_h <= 0 || needed_h > (int64_t) max_dim) {
        return -1;
    }
    int atlas_h = next_pow2((int) needed_h);
    if (atlas_h <= 0 || atlas_h > max_dim) {
        return -1;
    }
    if ((size_t) atlas_w > SIZE_MAX / (size_t) atlas_h) {
        return -1;
    }

    out_layout->atlas_w = atlas_w;
    out_layout->atlas_h = atlas_h;
    out_layout->packed_count = count;
    return 0;
}

void uvu_ass_log_ring_init(UvuAssLogRing *ring) {
    if (!ring) {
        return;
    }
    memset(ring, 0, sizeof(*ring));
}

int uvu_ass_log_ring_push(UvuAssLogRing *ring, const char *msg) {
    if (!ring || !msg || msg[0] == '\0') {
        return 0;
    }
    if (ring->head < 0 || ring->head >= UVU_ASS_LOG_RING_CAPACITY ||
        ring->count < 0 || ring->count > UVU_ASS_LOG_RING_CAPACITY) {
        ring->head = 0;
        ring->count = 0;
    }

    int slot;
    if (ring->count < UVU_ASS_LOG_RING_CAPACITY) {
        slot = (ring->head + ring->count) % UVU_ASS_LOG_RING_CAPACITY;
        ring->count++;
    } else {
        slot = ring->head;
        ring->head = (ring->head + 1) % UVU_ASS_LOG_RING_CAPACITY;
    }

    size_t len = 0u;
    while (len < (size_t) (UVU_ASS_LOG_MSG_MAX_LEN - 1) && msg[len] != '\0') {
        len++;
    }
    memcpy(ring->entries[slot], msg, len);
    ring->entries[slot][len] = '\0';
    return 1;
}

int uvu_ass_log_ring_drain(
    UvuAssLogRing *ring,
    char out_entries[][UVU_ASS_LOG_MSG_MAX_LEN],
    int max_entries) {
    if (!ring || !out_entries || max_entries <= 0 || ring->count <= 0) {
        return 0;
    }
    if (ring->head < 0 || ring->head >= UVU_ASS_LOG_RING_CAPACITY ||
        ring->count > UVU_ASS_LOG_RING_CAPACITY) {
        ring->head = 0;
        ring->count = 0;
        return 0;
    }

    int to_drain = ring->count;
    if (to_drain > max_entries) {
        to_drain = max_entries;
    }

    for (int i = 0; i < to_drain; i++) {
        int idx = (ring->head + i) % UVU_ASS_LOG_RING_CAPACITY;
        memcpy(out_entries[i], ring->entries[idx], UVU_ASS_LOG_MSG_MAX_LEN);
        out_entries[i][UVU_ASS_LOG_MSG_MAX_LEN - 1] = '\0';
    }

    ring->head = (ring->head + to_drain) % UVU_ASS_LOG_RING_CAPACITY;
    ring->count -= to_drain;
    if (ring->count <= 0) {
        ring->head = 0;
        ring->count = 0;
    }
    return to_drain;
}
