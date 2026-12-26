#include "uvu_dovi_core.h"

#include <stdlib.h>
#include <string.h>

void uvu_dovi_scratch_init_inline(
    UvuDoviScratchBuf *buf,
    uint8_t *inline_storage,
    size_t inline_cap) {
    if (!buf) {
        return;
    }
    buf->data = inline_storage;
    buf->cap = inline_storage ? inline_cap : 0u;
    buf->len = 0u;
    buf->heap_owned = 0;
}

void uvu_dovi_scratch_free(UvuDoviScratchBuf *buf) {
    if (!buf) {
        return;
    }
    if (buf->heap_owned && buf->data) {
        free(buf->data);
    }
    buf->data = NULL;
    buf->cap = 0u;
    buf->len = 0u;
    buf->heap_owned = 0;
}

static int uvu_dovi_scratch_ensure(UvuDoviScratchBuf *buf, size_t needed) {
    if (!buf || needed == 0u || needed > UVU_DOVI_MAX_RPU_BYTES) {
        return -1;
    }
    if (buf->data && needed <= buf->cap) {
        return 0;
    }
    size_t next_cap = buf->cap > 0u ? buf->cap : 4096u;
    while (next_cap < needed) {
        if (next_cap > SIZE_MAX / 2u) {
            next_cap = UVU_DOVI_MAX_RPU_BYTES;
            break;
        }
        next_cap *= 2u;
        if (next_cap > UVU_DOVI_MAX_RPU_BYTES) {
            next_cap = UVU_DOVI_MAX_RPU_BYTES;
            break;
        }
    }
    if (next_cap < needed || next_cap > UVU_DOVI_MAX_RPU_BYTES) {
        return -1;
    }
    uint8_t *allocated = NULL;
    if (buf->heap_owned) {
        allocated = (uint8_t *) realloc(buf->data, next_cap);
    } else {
        allocated = (uint8_t *) malloc(next_cap);
    }
    if (!allocated) {
        return -1;
    }
    buf->data = allocated;
    buf->cap = next_cap;
    buf->heap_owned = 1;
    return 0;
}

int uvu_dovi_validate_nalu_slice(
    size_t arr_len,
    size_t offset,
    size_t length,
    const uint8_t *nalu) {
    if (arr_len == 0u || length < 3u || length > UVU_DOVI_MAX_RPU_BYTES) {
        return -1;
    }
    if (offset > arr_len || length > arr_len - offset) {
        return -1;
    }
    if (nalu) {
        uint8_t nal_type = (uint8_t) ((nalu[0] >> 1) & 0x3Fu);
        if (nal_type != UVU_DOVI_HEVC_NAL_UNSPEC62) {
            return -1;
        }
    }
    return 0;
}

int uvu_dovi_convert_rpu_to_81_core(
    const UvuDoviVtable *vt,
    const uint8_t *nalu,
    size_t len,
    UvuDoviScratchBuf *out_buf) {
    if (out_buf) {
        out_buf->len = 0u;
    }
    if (!vt || !nalu || !out_buf) {
        return -1;
    }
    if (!vt->parse_unspec62 || !vt->convert_mode || !vt->write_unspec62 ||
        !vt->rpu_free || !vt->data_free) {
        return -1;
    }
    if (uvu_dovi_validate_nalu_slice(len, 0u, len, nalu) != 0) {
        return -1;
    }

    RpuOpaque *rpu = NULL;
    const DoviData *out = NULL;
    int status = -1;

    rpu = vt->parse_unspec62(nalu, len);
    if (!rpu) {
        goto cleanup;
    }
    if (vt->convert_mode(rpu, UVU_DOVI_MODE_CONVERT_TO_81) != 0) {
        goto cleanup;
    }
    out = vt->write_unspec62(rpu);
    if (!out || !out->data || out->len == 0u || out->len > UVU_DOVI_MAX_RPU_BYTES) {
        goto cleanup;
    }
    if (uvu_dovi_scratch_ensure(out_buf, out->len) != 0) {
        goto cleanup;
    }

    memcpy(out_buf->data, out->data, out->len);
    out_buf->len = out->len;
    status = 0;

cleanup:
    if (out) {
        vt->data_free(out);
    }
    if (rpu) {
        vt->rpu_free(rpu);
    }
    if (status != 0) {
        out_buf->len = 0u;
    }
    return status;
}
