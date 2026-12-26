#ifndef UVU_DOVI_CORE_H
#define UVU_DOVI_CORE_H

#include <stddef.h>
#include <stdint.h>

/* Pure C11 Dolby Vision Profile 7 -> 8.1 RPU conversion core (zero JNI/Android/dlfcn). */

#define UVU_DOVI_MAX_RPU_BYTES ((size_t) (4u * 1024u * 1024u))
#define UVU_DOVI_HEVC_NAL_UNSPEC62 62u
#define UVU_DOVI_MODE_CONVERT_TO_81 ((uint8_t) 2u)

/* Exact #[repr(C)] layout from quietvoid/dovi_tool dolby_vision/src/c_structs/buffers.rs. */
typedef struct DoviData {
    const uint8_t *data;
    size_t len;
} DoviData;

typedef struct RpuOpaque RpuOpaque;

typedef RpuOpaque *(*uvu_dovi_parse_unspec62_fn)(const uint8_t *buf, size_t len);
typedef int32_t (*uvu_dovi_convert_mode_fn)(RpuOpaque *ptr, uint8_t mode);
typedef const DoviData *(*uvu_dovi_write_unspec62_fn)(RpuOpaque *ptr);
typedef void (*uvu_dovi_rpu_free_fn)(RpuOpaque *ptr);
typedef void (*uvu_dovi_data_free_fn)(const DoviData *data);

typedef struct UvuDoviVtable {
    uvu_dovi_parse_unspec62_fn parse_unspec62;
    uvu_dovi_convert_mode_fn convert_mode;
    uvu_dovi_write_unspec62_fn write_unspec62;
    uvu_dovi_rpu_free_fn rpu_free;
    uvu_dovi_data_free_fn data_free;
} UvuDoviVtable;

/**
 * Reusable scratch output buffer capped at UVU_DOVI_MAX_RPU_BYTES.
 * Callers may optionally attach a stack inline buffer via uvu_dovi_scratch_init_inline()
 * to avoid heap allocations for common <4 KiB RPUs; overflow grows safely onto heap.
 */
typedef struct UvuDoviScratchBuf {
    uint8_t *data;
    size_t cap;
    size_t len;
    int heap_owned;
} UvuDoviScratchBuf;

void uvu_dovi_scratch_init_inline(UvuDoviScratchBuf *buf, uint8_t *inline_storage, size_t inline_cap);
void uvu_dovi_scratch_free(UvuDoviScratchBuf *buf);

/**
 * Validates slice bounds without 32/64-bit integer overflow and checks HEVC UNSPEC62
 * NAL unit type (type == 62) when [nalu] is non-NULL.
 * Returns 0 if valid, -1 if invalid.
 */
int uvu_dovi_validate_nalu_slice(
    size_t arr_len,
    size_t offset,
    size_t length,
    const uint8_t *nalu);

/**
 * Converts a HEVC UNSPEC62 (Dolby Vision Profile 7) NALU to Profile 8.1 (mode 2)
 * using [vt] and copies the serialized result into [out_buf].
 * Guarantees 100% cleanup of RpuOpaque and DoviData across all success/error paths.
 * Returns 0 on success, -1 on error (with out_buf->len reset to 0).
 */
int uvu_dovi_convert_rpu_to_81_core(
    const UvuDoviVtable *vt,
    const uint8_t *nalu,
    size_t len,
    UvuDoviScratchBuf *out_buf);

#endif /* UVU_DOVI_CORE_H */
