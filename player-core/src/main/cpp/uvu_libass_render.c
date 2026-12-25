#include "uvu_libass_internal.h"

#include <limits.h>
#include <stdlib.h>
#include <string.h>
#include <android/bitmap.h>

void uvu_ass_apply_fonts_to_renderer(ASS_Renderer *r, const UvuAssCtx *ctx) {
    if (!r || !ctx) return;
    g_ass.ass_set_fonts(
        r,
        ctx->default_font_path,
        ctx->default_font_family ? ctx->default_font_family : "sans-serif",
        ctx->font_config_path ? ASS_FONTPROVIDER_FONTCONFIG : ASS_FONTPROVIDER_AUTODETECT,
        ctx->font_config_path,
        1
    );
}

void uvu_ass_apply_geometry_to_renderer(ASS_Renderer *r, const UvuAssCtx *ctx) {
    if (!r || !ctx || ctx->frame_w <= 0 || ctx->frame_h <= 0) return;
    g_ass.ass_set_frame_size(r, ctx->frame_w, ctx->frame_h);
    if (ctx->storage_w > 0 && ctx->storage_h > 0) {
        g_ass.ass_set_storage_size(r, ctx->storage_w, ctx->storage_h);
    }
    g_ass.ass_set_margins(r, ctx->margin_t, ctx->margin_b, ctx->margin_l, ctx->margin_r);
    g_ass.ass_set_use_margins(r, ctx->use_margins ? 1 : 0);
    g_ass.ass_set_pixel_aspect(r, ctx->par > 0.0 ? ctx->par : 0.0);
}

void uvu_ass_apply_style_to_renderer(ASS_Renderer *r, const UvuAssStyleConfig *cfg) {
    if (!r || !cfg) return;
    g_ass.ass_set_line_position(r, cfg->line_position);

    if (cfg->override_mode <= 0) {
        /* ASS override = no: preserve script styling verbatim. */
        g_ass.ass_set_selective_style_override_enabled(r, ASS_OVERRIDE_DEFAULT);
        g_ass.ass_set_font_scale(r, 1.0);
    } else if (cfg->override_mode == 1) {
        /* ASS override = scale: selective font scale on dialogue only. */
        g_ass.ass_set_selective_style_override_enabled(r, ASS_OVERRIDE_BIT_SELECTIVE_FONT_SCALE);
        g_ass.ass_set_font_scale(r, cfg->font_scale > 0.1 ? cfg->font_scale : 1.0);
    } else {
        /* ASS override = force: apply user style + font scale on dialogue. */
        ASS_Style style;
        memset(&style, 0, sizeof(style));
        style.Name = "Default";
        style.FontName = (char *) (cfg->font_name && cfg->font_name[0] ? cfg->font_name : "sans-serif");
        style.FontSize = cfg->font_size > 4.0 ? cfg->font_size : 20.0;
        style.PrimaryColour = cfg->primary_color;
        style.SecondaryColour = cfg->primary_color;
        style.OutlineColour = cfg->outline_color;
        style.BackColour = cfg->back_color;
        style.Bold = cfg->bold ? 1 : 0;
        style.ScaleX = 1.0;
        style.ScaleY = 1.0;
        style.BorderStyle = cfg->border_style > 0 ? cfg->border_style : 1;
        style.Outline = cfg->outline >= 0.0 ? cfg->outline : 1.5;
        style.Shadow = cfg->shadow >= 0.0 ? cfg->shadow : 0.8;
        style.Alignment = VALIGN_SUB | HALIGN_CENTER;
        style.MarginL = 16;
        style.MarginR = 16;
        style.MarginV = cfg->margin_v >= 0 ? cfg->margin_v : 24;
        style.Encoding = 1;

        g_ass.ass_set_selective_style_override(r, &style);
        g_ass.ass_set_selective_style_override_enabled(
            r,
            ASS_OVERRIDE_BIT_STYLE | ASS_OVERRIDE_BIT_SELECTIVE_FONT_SCALE
        );
        g_ass.ass_set_font_scale(r, cfg->font_scale > 0.1 ? cfg->font_scale : 1.0);
    }
}

ASS_Renderer *uvu_ass_init_renderer(UvuAssCtx *ctx, int is_secondary) {
    if (!ctx || !ctx->lib) return NULL;
    ASS_Renderer *r = g_ass.ass_renderer_init(ctx->lib);
    if (!r) return NULL;

    g_ass.ass_set_hinting(r, ASS_HINTING_NONE);
    int glyph_max = is_secondary ? ctx->sec_glyph_cache_max : ctx->pri_glyph_cache_max;
    int bitmap_mb = is_secondary ? ctx->sec_bitmap_cache_mb : ctx->pri_bitmap_cache_mb;
    if (glyph_max > 0 || bitmap_mb > 0) {
        g_ass.ass_set_cache_limits(r, glyph_max, bitmap_mb);
    }
    uvu_ass_apply_fonts_to_renderer(r, ctx);
    uvu_ass_apply_geometry_to_renderer(r, ctx);

    const UvuAssStyleConfig *style = is_secondary ? &ctx->sec_style : &ctx->pri_style;
    if (style->configured) {
        uvu_ass_apply_style_to_renderer(r, style);
    } else if (is_secondary) {
        g_ass.ass_set_line_position(r, 100.0);
        g_ass.ass_set_font_scale(r, 0.85);
    }
    return r;
}

ASS_Renderer *uvu_ass_ensure_secondary_renderer(UvuAssCtx *ctx) {
    if (!ctx) return NULL;
    if (ctx->secondary_renderer) return ctx->secondary_renderer;
    ctx->secondary_renderer = uvu_ass_init_renderer(ctx, 1);
    return ctx->secondary_renderer;
}

static int ensure_gl_pack_capacity(UvuAssCtx *ctx, int count) {
    if (count <= ctx->gl_pack_cap) {
        return 0;
    }
    int next_cap = count < 128 ? 128 : (count <= INT_MAX / 2 ? count * 2 : count);
    if ((size_t) next_cap > SIZE_MAX / sizeof(UvuAssAtlasRectIn) ||
        (size_t) next_cap > SIZE_MAX / sizeof(UvuAssAtlasRectOut)) {
        return -1;
    }
    UvuAssAtlasRectIn *new_in =
        (UvuAssAtlasRectIn *) realloc(ctx->gl_pack_in, (size_t) next_cap * sizeof(UvuAssAtlasRectIn));
    if (!new_in) {
        return -1;
    }
    ctx->gl_pack_in = new_in;

    UvuAssAtlasRectOut *new_out =
        (UvuAssAtlasRectOut *) realloc(ctx->gl_pack_out, (size_t) next_cap * sizeof(UvuAssAtlasRectOut));
    if (!new_out) {
        return -1;
    }
    ctx->gl_pack_out = new_out;
    ctx->gl_pack_cap = next_cap;
    return 0;
}

static int ensure_gl_quads_capacity(UvuAssCtx *ctx, int count) {
    if (count <= ctx->gl_quads_cap) {
        return 0;
    }
    int next_cap = count < 128 ? 128 : (count <= INT_MAX / 2 ? count * 2 : count);
    if ((size_t) next_cap > SIZE_MAX / (7u * sizeof(int))) {
        return -1;
    }
    int *grown = (int *) realloc(ctx->gl_quads, (size_t) next_cap * 7u * sizeof(int));
    if (!grown) {
        return -1;
    }
    ctx->gl_quads = grown;
    ctx->gl_quads_cap = next_cap;
    return 0;
}

static int ensure_gl_atlas_capacity(UvuAssCtx *ctx, size_t atlas_bytes) {
    if (atlas_bytes <= ctx->gl_atlas_cap) {
        return 0;
    }
    uint8_t *grown = (uint8_t *) realloc(ctx->gl_atlas, atlas_bytes);
    if (!grown) {
        return -1;
    }
    ctx->gl_atlas = grown;
    ctx->gl_atlas_cap = atlas_bytes;
    return 0;
}

static void clear_full_bitmap(uint8_t *pixels, const AndroidBitmapInfo *info) {
    if (!pixels || !info || info->height == 0u || info->stride == 0u) {
        return;
    }
    if ((size_t) info->height > SIZE_MAX / (size_t) info->stride) {
        return;
    }
    memset(pixels, 0, (size_t) info->stride * (size_t) info->height);
}

JNIEXPORT jint JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeRenderToBitmap(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jlong timeMs,
    jobject bitmap,
    jfloat hdrDimmer,
    jintArray jOutDirtyRect,
    jboolean renderPrimary) {
    (void) clazz;
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!env || !ctx || !ctx->renderer || !bitmap || !uvu_ass_ensure_api()) {
        return RENDER_STATUS_UNCHANGED;
    }

    int want_primary = (renderPrimary == JNI_TRUE && ctx->track != NULL) ? 1 : 0;
    int want_secondary = (ctx->secondary_track != NULL && ctx->secondary_renderer != NULL) ? 1 : 0;
    int dimmer_changed = (hdrDimmer != ctx->last_dimmer);
    int mode_changed = (want_primary != ctx->last_render_primary) ||
                       (want_secondary != ctx->last_render_secondary);
    int forced = ctx->force_next_render || dimmer_changed || mode_changed;

    int pixels_locked = 0;
    jint status = RENDER_STATUS_UNCHANGED;

    if (!want_primary && !want_secondary) {
        if (!ctx->has_content && !forced) {
            return RENDER_STATUS_UNCHANGED;
        }
        AndroidBitmapInfo info;
        void *raw_pixels = NULL;
        if (AndroidBitmap_getInfo(env, bitmap, &info) == ANDROID_BITMAP_RESULT_SUCCESS &&
            info.format == ANDROID_BITMAP_FORMAT_RGBA_8888 &&
            AndroidBitmap_lockPixels(env, bitmap, &raw_pixels) == ANDROID_BITMAP_RESULT_SUCCESS &&
            raw_pixels) {
            pixels_locked = 1;
            int bmp_w = (int) info.width;
            int bmp_h = (int) info.height;
            if (ctx->has_content && !forced) {
                clear_bitmap_rect(
                    (uint8_t *) raw_pixels,
                    bmp_w,
                    bmp_h,
                    info.stride,
                    ctx->last_x0,
                    ctx->last_y0,
                    ctx->last_x1,
                    ctx->last_y1
                );
            } else {
                clear_full_bitmap((uint8_t *) raw_pixels, &info);
            }
        }
        ctx->has_content = 0;
        ctx->last_x0 = ctx->last_y0 = ctx->last_x1 = ctx->last_y1 = 0;
        ctx->last_dimmer = hdrDimmer;
        ctx->last_render_primary = 0;
        ctx->last_render_secondary = 0;
        ctx->force_next_render = 0;
        status = RENDER_STATUS_CLEARED;
        goto cleanup;
    }

    int ch1 = 0;
    int ch2 = 0;
    ASS_Image *head1 = want_primary
        ? g_ass.ass_render_frame(ctx->renderer, ctx->track, (long long) timeMs, &ch1)
        : NULL;
    ASS_Image *head2 = want_secondary
        ? g_ass.ass_render_frame(ctx->secondary_renderer, ctx->secondary_track, (long long) timeMs, &ch2)
        : NULL;
    if (ch1 == 0 && ch2 == 0 && !forced) {
        return RENDER_STATUS_UNCHANGED;
    }

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        info.width == 0u || info.height == 0u ||
        info.width > (uint32_t) INT_MAX || info.height > (uint32_t) INT_MAX) {
        return RENDER_STATUS_UNCHANGED;
    }

    void *raw_pixels = NULL;
    if (AndroidBitmap_lockPixels(env, bitmap, &raw_pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !raw_pixels) {
        return RENDER_STATUS_UNCHANGED;
    }
    pixels_locked = 1;

    uint8_t *pixels = (uint8_t *) raw_pixels;
    int bmp_w = (int) info.width;
    int bmp_h = (int) info.height;

    /* Clear only previous dirty bounding box (or full frame if forced/resized). */
    if (ctx->force_next_render || mode_changed) {
        clear_full_bitmap(pixels, &info);
    } else if (ctx->has_content) {
        clear_bitmap_rect(
            pixels,
            bmp_w,
            bmp_h,
            info.stride,
            ctx->last_x0,
            ctx->last_y0,
            ctx->last_x1,
            ctx->last_y1
        );
    }

    ctx->last_dimmer = hdrDimmer;
    ctx->last_render_primary = want_primary;
    ctx->last_render_secondary = want_secondary;
    ctx->force_next_render = 0;

    if (!head1 && !head2) {
        int had_content = ctx->has_content;
        ctx->has_content = 0;
        ctx->last_x0 = ctx->last_y0 = ctx->last_x1 = ctx->last_y1 = 0;
        status = (had_content || ch1 != 0 || ch2 != 0 || forced)
            ? RENDER_STATUS_CLEARED
            : RENDER_STATUS_UNCHANGED;
        goto cleanup;
    }

    uint32_t dim_256 = scale_dimmer_256(hdrDimmer);
    UvuAssDirtyRect dirty = {bmp_w, bmp_h, 0, 0, 0};

    /* Composite independent ASS_Renderer pools [head1, head2] in strict order (zero UAF). */
    ASS_Image *heads[2] = {head1, head2};
    for (int layer = 0; layer < 2; layer++) {
        for (ASS_Image *img = heads[layer]; img != NULL; img = img->next) {
            UvuAssGlyph glyph = {
                .bitmap = img->bitmap,
                .w = img->w,
                .h = img->h,
                .stride = img->stride,
                .dst_x = img->dst_x,
                .dst_y = img->dst_y,
                .color = img->color,
            };
            (void) uvu_ass_blend_glyph_rgba(pixels, bmp_w, bmp_h, info.stride, &glyph, dim_256, &dirty);
        }
    }

    AndroidBitmap_unlockPixels(env, bitmap);
    pixels_locked = 0;

    if (!dirty.any_drawn) {
        int had_content = ctx->has_content;
        ctx->has_content = 0;
        ctx->last_x0 = ctx->last_y0 = ctx->last_x1 = ctx->last_y1 = 0;
        return had_content ? RENDER_STATUS_CLEARED : RENDER_STATUS_UNCHANGED;
    }

    ctx->has_content = 1;
    ctx->last_x0 = dirty.min_x;
    ctx->last_y0 = dirty.min_y;
    ctx->last_x1 = dirty.max_x;
    ctx->last_y1 = dirty.max_y;

    if (jOutDirtyRect) {
        jsize rect_len = (*env)->GetArrayLength(env, jOutDirtyRect);
        if (!jni_check_clear(env) && rect_len >= 4) {
            jint rect[4] = {dirty.min_x, dirty.min_y, dirty.max_x, dirty.max_y};
            (*env)->SetIntArrayRegion(env, jOutDirtyRect, 0, 4, rect);
            (void) jni_check_clear(env);
        }
    }
    return RENDER_STATUS_RENDERED;

cleanup:
    if (pixels_locked) {
        AndroidBitmap_unlockPixels(env, bitmap);
    }
    return status;
}

JNIEXPORT jint JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativePrepareGlAtlas(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jlong timeMs,
    jfloat hdrDimmer,
    jintArray jOutMeta,
    jboolean renderPrimary) {
    (void) clazz;
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!env || !ctx || !ctx->renderer || !uvu_ass_ensure_api()) {
        return RENDER_STATUS_UNCHANGED;
    }

    int want_primary = (renderPrimary == JNI_TRUE && ctx->track != NULL) ? 1 : 0;
    int want_secondary = (ctx->secondary_track != NULL && ctx->secondary_renderer != NULL) ? 1 : 0;
    int mode_changed = (want_primary != ctx->last_render_primary) ||
                       (want_secondary != ctx->last_render_secondary);
    int forced = ctx->force_next_render || (hdrDimmer != ctx->last_dimmer) || mode_changed;

    if (!want_primary && !want_secondary) {
        ctx->gl_quad_count = 0;
        int had = ctx->has_content;
        ctx->has_content = 0;
        ctx->last_dimmer = hdrDimmer;
        ctx->last_render_primary = 0;
        ctx->last_render_secondary = 0;
        ctx->force_next_render = 0;
        return (had || forced) ? RENDER_STATUS_CLEARED : RENDER_STATUS_UNCHANGED;
    }

    int ch1 = 0;
    int ch2 = 0;
    ASS_Image *head1 = want_primary
        ? g_ass.ass_render_frame(ctx->renderer, ctx->track, (long long) timeMs, &ch1)
        : NULL;
    ASS_Image *head2 = want_secondary
        ? g_ass.ass_render_frame(ctx->secondary_renderer, ctx->secondary_track, (long long) timeMs, &ch2)
        : NULL;
    if (ch1 == 0 && ch2 == 0 && !forced) {
        return RENDER_STATUS_UNCHANGED;
    }

    ctx->last_dimmer = hdrDimmer;
    ctx->last_render_primary = want_primary;
    ctx->last_render_secondary = want_secondary;
    ctx->force_next_render = 0;

    if (!head1 && !head2) {
        ctx->gl_quad_count = 0;
        int had = ctx->has_content;
        ctx->has_content = 0;
        return (had || ch1 != 0 || ch2 != 0 || forced)
            ? RENDER_STATUS_CLEARED
            : RENDER_STATUS_UNCHANGED;
    }

    ASS_Image *heads[2] = {head1, head2};

    /* Count valid images across both renderers. */
    int count = 0;
    for (int layer = 0; layer < 2; layer++) {
        for (ASS_Image *img = heads[layer]; img != NULL; img = img->next) {
            if (img->w <= 0 || img->h <= 0 || !img->bitmap || img->stride < img->w) continue;
            if ((255u - (img->color & 0xFFu)) == 0u) continue;
            if (count == INT_MAX) {
                ctx->force_next_render = 1;
                return -1;
            }
            count++;
        }
    }

    if (count == 0) {
        ctx->gl_quad_count = 0;
        int had = ctx->has_content;
        ctx->has_content = 0;
        return had ? RENDER_STATUS_CLEARED : RENDER_STATUS_UNCHANGED;
    }

    if (ensure_gl_pack_capacity(ctx, count) < 0) {
        ctx->force_next_render = 1;
        return -1;
    }

    int idx = 0;
    for (int layer = 0; layer < 2; layer++) {
        for (ASS_Image *img = heads[layer]; img != NULL; img = img->next) {
            if (img->w <= 0 || img->h <= 0 || !img->bitmap || img->stride < img->w) continue;
            if ((255u - (img->color & 0xFFu)) == 0u) continue;
            ctx->gl_pack_in[idx].w = img->w;
            ctx->gl_pack_in[idx].h = img->h;
            idx++;
        }
    }

    UvuAssAtlasLayout layout;
    if (uvu_ass_pack_atlas_rects(
            ctx->gl_pack_in,
            count,
            UVU_ASS_ATLAS_MAX_DIM,
            ctx->gl_pack_out,
            &layout) < 0) {
        /* Single glyph or frame exceeds max GLES2 atlas bounds; fall back to Bitmap path. */
        ctx->force_next_render = 1;
        return -1;
    }

    if (ensure_gl_quads_capacity(ctx, count) < 0) {
        ctx->force_next_render = 1;
        return -1;
    }
    size_t atlas_bytes = (size_t) layout.atlas_w * (size_t) layout.atlas_h;
    if (ensure_gl_atlas_capacity(ctx, atlas_bytes) < 0) {
        ctx->force_next_render = 1;
        return -1;
    }
    memset(ctx->gl_atlas, 0, atlas_bytes);

    uint32_t dim_256 = scale_dimmer_256(hdrDimmer);
    int qi = 0;
    for (int layer = 0; layer < 2; layer++) {
        for (ASS_Image *img = heads[layer]; img != NULL; img = img->next) {
            if (img->w <= 0 || img->h <= 0 || !img->bitmap || img->stride < img->w) continue;
            uint32_t col = img->color;
            uint32_t inv_a = 255u - (col & 0xFFu);
            if (inv_a == 0u) continue;
            if (qi >= layout.packed_count) break;

            int ax = ctx->gl_pack_out[qi].atlas_x;
            int ay = ctx->gl_pack_out[qi].atlas_y;

            /* Row-by-row copy of exact w bytes (never read past w on last row). */
            for (int row = 0; row < img->h; row++) {
                const uint8_t *src = img->bitmap + (size_t) row * (size_t) img->stride;
                uint8_t *dst =
                    ctx->gl_atlas + (size_t) (ay + row) * (size_t) layout.atlas_w + (size_t) ax;
                memcpy(dst, src, (size_t) img->w);
            }

            uint32_t r = (((col >> 24) & 0xFFu) * dim_256 + 128u) >> 8;
            uint32_t g = (((col >> 16) & 0xFFu) * dim_256 + 128u) >> 8;
            uint32_t b = (((col >> 8) & 0xFFu) * dim_256 + 128u) >> 8;
            if (r > 255u) r = 255u;
            if (g > 255u) g = 255u;
            if (b > 255u) b = 255u;
            uint32_t packed_rgba = (r << 24) | (g << 16) | (b << 8) | inv_a;

            int *q = ctx->gl_quads + (size_t) qi * 7u;
            q[0] = img->dst_x;
            q[1] = img->dst_y;
            q[2] = img->w;
            q[3] = img->h;
            q[4] = ax;
            q[5] = ay;
            q[6] = (int) packed_rgba;
            qi++;
        }
    }

    ctx->gl_quad_count = qi;
    ctx->gl_atlas_w = layout.atlas_w;
    ctx->gl_atlas_h = layout.atlas_h;
    ctx->has_content = qi > 0 ? 1 : 0;

    if (jOutMeta) {
        jsize meta_len = (*env)->GetArrayLength(env, jOutMeta);
        if (jni_check_clear(env) || meta_len < 3) {
            ctx->force_next_render = 1;
            return -1;
        }
        jint meta[3] = {qi, layout.atlas_w, layout.atlas_h};
        (*env)->SetIntArrayRegion(env, jOutMeta, 0, 3, meta);
        if (jni_check_clear(env)) {
            ctx->force_next_render = 1;
            return -1;
        }
    }
    return qi > 0 ? RENDER_STATUS_RENDERED : RENDER_STATUS_CLEARED;
}

JNIEXPORT jboolean JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeCopyGlAtlas(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jintArray jOutQuads,
    jobject dstAtlasBuffer) {
    (void) clazz;
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!env || !ctx || !jOutQuads || !dstAtlasBuffer ||
        ctx->gl_quad_count <= 0 || !ctx->gl_quads || !ctx->gl_atlas) {
        return JNI_FALSE;
    }
    if (ctx->gl_quad_count > INT_MAX / 7 ||
        ctx->gl_atlas_w <= 0 || ctx->gl_atlas_h <= 0 ||
        (size_t) ctx->gl_atlas_w > SIZE_MAX / (size_t) ctx->gl_atlas_h) {
        return JNI_FALSE;
    }

    jsize needed_quads = (jsize) (ctx->gl_quad_count * 7);
    jsize q_len = (*env)->GetArrayLength(env, jOutQuads);
    if (jni_check_clear(env) || q_len < needed_quads) {
        return JNI_FALSE;
    }

    size_t atlas_bytes = (size_t) ctx->gl_atlas_w * (size_t) ctx->gl_atlas_h;
    if (atlas_bytes > ctx->gl_atlas_cap) {
        return JNI_FALSE;
    }

    void *dst = (*env)->GetDirectBufferAddress(env, dstAtlasBuffer);
    if (jni_check_clear(env) || !dst) {
        return JNI_FALSE;
    }
    jlong cap = (*env)->GetDirectBufferCapacity(env, dstAtlasBuffer);
    if (jni_check_clear(env) || cap < 0 || (uint64_t) cap < (uint64_t) atlas_bytes) {
        return JNI_FALSE;
    }

    (*env)->SetIntArrayRegion(env, jOutQuads, 0, needed_quads, ctx->gl_quads);
    if (jni_check_clear(env)) {
        return JNI_FALSE;
    }
    memcpy(dst, ctx->gl_atlas, atlas_bytes);
    return JNI_TRUE;
}
