#ifndef UVU_LIBASS_CORE_H
#define UVU_LIBASS_CORE_H

#include <stddef.h>
#include <stdint.h>

/* Pure C11 libass rendering/packing/logging core (zero JNI, Android, or libass headers). */

#define UVU_ASS_LOG_RING_CAPACITY 32
#define UVU_ASS_LOG_MSG_MAX_LEN 240

#define UVU_ASS_ATLAS_MIN_DIM 64
#define UVU_ASS_ATLAS_MAX_DIM 4096

typedef struct UvuAssDirtyRect {
    int min_x;
    int min_y;
    int max_x;
    int max_y;
    int any_drawn;
} UvuAssDirtyRect;

typedef struct UvuAssGlyph {
    const uint8_t *bitmap;
    int w;
    int h;
    int stride;
    int dst_x;
    int dst_y;
    uint32_t color; /* libass 0xRRGGBBAA where AA=0x00 is opaque, 0xFF is transparent */
} UvuAssGlyph;

typedef struct UvuAssAtlasRectIn {
    int w;
    int h;
} UvuAssAtlasRectIn;

typedef struct UvuAssAtlasRectOut {
    int atlas_x;
    int atlas_y;
} UvuAssAtlasRectOut;

typedef struct UvuAssAtlasLayout {
    int atlas_w;
    int atlas_h;
    int packed_count;
} UvuAssAtlasLayout;

typedef struct UvuAssLogRing {
    char entries[UVU_ASS_LOG_RING_CAPACITY][UVU_ASS_LOG_MSG_MAX_LEN];
    int head;
    int count;
} UvuAssLogRing;

/**
 * Converts an HDR dimmer float in [0.1, 1.0] into a fixed-point scale in [26, 256].
 * Clamps out-of-range inputs; NaN defaults to neutral 256 (zero UB).
 */
uint32_t scale_dimmer_256(float hdr_dimmer);

/**
 * Returns the smallest power-of-two >= v with a floor of UVU_ASS_ATLAS_MIN_DIM (64).
 * Returns 0 on invalid inputs (v <= 0) or when the next power of two would overflow
 * a signed 32-bit int (v > (1 << 30), including INT_MAX).
 */
int next_pow2(int v);

/**
 * Zero-clears [x0, x1) x [y0, y1) inside an RGBA_8888 bitmap of dimensions
 * (bmp_w, bmp_h) and row stride [stride_bytes], clipping out-of-bounds, negative,
 * inverted, or zero-area rectangles safely.
 */
void clear_bitmap_rect(
    uint8_t *pixels,
    int bmp_w,
    int bmp_h,
    uint32_t stride_bytes,
    int x0,
    int y0,
    int x1,
    int y1);

/**
 * Composites a single 8-bit coverage glyph into a premultiplied RGBA_8888 bitmap
 * using [dim_256] HDR dimmer scaling and overflow-safe bounds clipping.
 * Updates [dirty_out] (if non-NULL) when pixels overlap the target bitmap.
 * Returns 1 if the glyph overlapped the bitmap and was processed, 0 otherwise.
 */
int uvu_ass_blend_glyph_rgba(
    uint8_t *dst_pixels,
    int bmp_w,
    int bmp_h,
    uint32_t dst_stride_bytes,
    const UvuAssGlyph *glyph,
    uint32_t dim_256,
    UvuAssDirtyRect *dirty_out);

/**
 * Shelf-packs [count] glyph rectangles into a power-of-two atlas with 1px gutters,
 * bounded by [max_dim] in [UVU_ASS_ATLAS_MIN_DIM, UVU_ASS_ATLAS_MAX_DIM].
 * Writes each packed origin to [out_rects] (if non-NULL) and final dimensions to
 * [out_layout]. Returns 0 on success, -1 on invalid input, overflow, or overflow
 * past [max_dim].
 */
int uvu_ass_pack_atlas_rects(
    const UvuAssAtlasRectIn *rects,
    int count,
    int max_dim,
    UvuAssAtlasRectOut *out_rects,
    UvuAssAtlasLayout *out_layout);

/**
 * Initializes or resets a log ring buffer to empty. Safe on NULL.
 */
void uvu_ass_log_ring_init(UvuAssLogRing *ring);

/**
 * Pushes a log message into the circular ring buffer, overwriting the oldest entry
 * when full and truncating cleanly to UVU_ASS_LOG_MSG_MAX_LEN - 1 bytes.
 * Ignores NULL or empty strings. Returns 1 if stored, 0 otherwise.
 */
int uvu_ass_log_ring_push(UvuAssLogRing *ring, const char *msg);

/**
 * Drains up to [max_entries] oldest messages in chronological order into
 * [out_entries], removing them from the ring buffer.
 * Returns the number of entries drained.
 */
int uvu_ass_log_ring_drain(
    UvuAssLogRing *ring,
    char out_entries[][UVU_ASS_LOG_MSG_MAX_LEN],
    int max_entries);

#endif /* UVU_LIBASS_CORE_H */
