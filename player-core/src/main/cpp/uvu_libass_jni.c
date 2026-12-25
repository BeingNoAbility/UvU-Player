#include "uvu_libass_internal.h"

#include <dlfcn.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

LibAssApi g_ass;
static pthread_once_t g_ass_once = PTHREAD_ONCE_INIT;

#define LOAD_ASS_SYM(field) do { \
    g_ass.field = (__typeof__(g_ass.field)) dlsym(g_ass.h_mpv, #field); \
    if (!g_ass.field) { \
        UVU_ASS_LOGE("dlsym(%s) missing in libmpv.so", #field); \
        return; \
    } \
} while (0)

static void init_ass_api_once(void) {
    memset(&g_ass, 0, sizeof(g_ass));
    g_ass.initialized = 1;

    g_ass.h_mpv = dlopen("libmpv.so", RTLD_NOW | RTLD_NOLOAD);
    if (!g_ass.h_mpv) {
        g_ass.h_mpv = dlopen("libmpv.so", RTLD_NOW);
    }
    if (!g_ass.h_mpv) {
        const char *err = dlerror();
        UVU_ASS_LOGE("dlopen(libmpv.so) failed: %s", err ? err : "unknown");
        return;
    }

    LOAD_ASS_SYM(ass_library_version);
    int ver = g_ass.ass_library_version();
    /* libass BCD layout: 0x[M:4][mm:8][pp:8][rev:12] -> Major+Minor in bits 20..31 (>> 20).
     * Require same 0.17.x minor series AND >= 0.17.4 (ass_configure_prune). */
    if ((ver >> 20) != (LIBASS_VERSION >> 20) || ver < 0x01704000) {
        UVU_ASS_LOGE("libass ABI mismatch: runtime=0x%08x expected=0x%08x", ver, LIBASS_VERSION);
        return;
    }

    LOAD_ASS_SYM(ass_library_init);
    LOAD_ASS_SYM(ass_library_done);
    LOAD_ASS_SYM(ass_set_fonts_dir);
    LOAD_ASS_SYM(ass_set_extract_fonts);
    LOAD_ASS_SYM(ass_set_message_cb);
    LOAD_ASS_SYM(ass_add_font);
    LOAD_ASS_SYM(ass_clear_fonts);
    LOAD_ASS_SYM(ass_renderer_init);
    LOAD_ASS_SYM(ass_renderer_done);
    LOAD_ASS_SYM(ass_set_frame_size);
    LOAD_ASS_SYM(ass_set_storage_size);
    LOAD_ASS_SYM(ass_set_margins);
    LOAD_ASS_SYM(ass_set_use_margins);
    LOAD_ASS_SYM(ass_set_pixel_aspect);
    LOAD_ASS_SYM(ass_set_font_scale);
    LOAD_ASS_SYM(ass_set_hinting);
    LOAD_ASS_SYM(ass_set_line_position);
    LOAD_ASS_SYM(ass_set_fonts);
    LOAD_ASS_SYM(ass_set_selective_style_override_enabled);
    LOAD_ASS_SYM(ass_set_selective_style_override);
    LOAD_ASS_SYM(ass_set_cache_limits);
    LOAD_ASS_SYM(ass_render_frame);
    LOAD_ASS_SYM(ass_new_track);
    LOAD_ASS_SYM(ass_free_track);
    LOAD_ASS_SYM(ass_process_codec_private);
    LOAD_ASS_SYM(ass_process_chunk);
    LOAD_ASS_SYM(ass_set_check_readorder);
    LOAD_ASS_SYM(ass_configure_prune);
    LOAD_ASS_SYM(ass_flush_events);
    LOAD_ASS_SYM(ass_read_memory);

    g_ass.available = 1;
}

int uvu_ass_ensure_api(void) {
    pthread_once(&g_ass_once, init_ass_api_once);
    return g_ass.available;
}

int uvu_ass_replace_cstr(char **slot, const char *new_val) {
    if (!slot) return -1;
    if (!new_val) {
        free(*slot);
        *slot = NULL;
        return 0;
    }
    size_t len = strlen(new_val);
    char *copy = (char *) malloc(len + 1u);
    if (!copy) return -1;
    memcpy(copy, new_val, len + 1u);
    free(*slot);
    *slot = copy;
    return 0;
}

#if defined(__GNUC__) || defined(__clang__)
__attribute__((format(printf, 2, 0)))
#endif
static void uvu_ass_msg_cb(int level, const char *fmt, va_list args, void *data) {
    /* Capture only FATAL/ERROR/WARN (level <= 2) so media paths and verbose diagnostics never leak to logs. */
    if (level > 2 || !fmt) return;
    UvuAssCtx *ctx = (UvuAssCtx *) data;
    if (!ctx) return;

    char buf[UVU_ASS_LOG_MSG_MAX_LEN];
    vsnprintf(buf, sizeof(buf), fmt, args);
    buf[sizeof(buf) - 1] = '\0';

    pthread_mutex_lock(&ctx->log_mu);
    (void) uvu_ass_log_ring_push(&ctx->log_ring, buf);
    pthread_mutex_unlock(&ctx->log_mu);
}

void uvu_ass_destroy_ctx(UvuAssCtx *ctx) {
    if (!ctx) return;

    if (uvu_ass_ensure_api()) {
        if (ctx->secondary_track) g_ass.ass_free_track(ctx->secondary_track);
        if (ctx->secondary_renderer) g_ass.ass_renderer_done(ctx->secondary_renderer);
        if (ctx->track) g_ass.ass_free_track(ctx->track);
        if (ctx->renderer) g_ass.ass_renderer_done(ctx->renderer);
        if (ctx->lib) {
            g_ass.ass_set_message_cb(ctx->lib, NULL, NULL);
            g_ass.ass_library_done(ctx->lib);
        }
    }
    free(ctx->font_config_path);
    free(ctx->default_font_path);
    free(ctx->default_font_family);
    free(ctx->pri_style.font_name);
    free(ctx->sec_style.font_name);
    free(ctx->gl_pack_in);
    free(ctx->gl_pack_out);
    free(ctx->gl_quads);
    free(ctx->gl_atlas);
    pthread_mutex_destroy(&ctx->log_mu);
    free(ctx);
}

static int load_font_settings_from_jni(
    JNIEnv *env, UvuAssCtx *ctx,
    jstring jFontConfigPath, jstring jDefaultFontPath, jstring jDefaultFontFamily) {
    const char *cfg = NULL;
    const char *def_font = NULL;
    const char *def_fam = NULL;
    int ok = 0;

    if (jFontConfigPath) {
        cfg = (*env)->GetStringUTFChars(env, jFontConfigPath, NULL);
        if (jni_check_clear(env) || !cfg) goto cleanup;
    }
    if (jDefaultFontPath) {
        def_font = (*env)->GetStringUTFChars(env, jDefaultFontPath, NULL);
        if (jni_check_clear(env) || !def_font) goto cleanup;
    }
    if (jDefaultFontFamily) {
        def_fam = (*env)->GetStringUTFChars(env, jDefaultFontFamily, NULL);
        if (jni_check_clear(env) || !def_fam) goto cleanup;
    }

    if (uvu_ass_replace_cstr(&ctx->font_config_path, cfg) < 0 ||
        uvu_ass_replace_cstr(&ctx->default_font_path, def_font) < 0 ||
        uvu_ass_replace_cstr(&ctx->default_font_family, def_fam ? def_fam : "sans-serif") < 0) {
        goto cleanup;
    }
    ok = 1;

cleanup:
    if (def_fam) (*env)->ReleaseStringUTFChars(env, jDefaultFontFamily, def_fam);
    if (def_font) (*env)->ReleaseStringUTFChars(env, jDefaultFontPath, def_font);
    if (cfg) (*env)->ReleaseStringUTFChars(env, jFontConfigPath, cfg);
    return ok ? 0 : -1;
}

static void update_style_override(
    JNIEnv *env, UvuAssCtx *ctx, UvuAssStyleConfig *target_cfg, ASS_Renderer *target_renderer,
    jint mode, jdouble fontScale, jstring jFontName, jdouble fontSize,
    jint primaryColorRgba, jint outlineColorRgba, jint backColorRgba,
    jboolean bold, jdouble outline, jdouble shadow, jint borderStyle,
    jint marginV, jdouble linePosition) {
    const char *font_name = NULL;
    if (jFontName) {
        font_name = (*env)->GetStringUTFChars(env, jFontName, NULL);
        if (jni_check_clear(env) || !font_name) goto cleanup;
    }

    target_cfg->configured = 1;
    target_cfg->override_mode = mode;
    target_cfg->font_scale = fontScale;
    (void) uvu_ass_replace_cstr(&target_cfg->font_name, font_name);
    target_cfg->font_size = fontSize;
    target_cfg->primary_color = (uint32_t) primaryColorRgba;
    target_cfg->outline_color = (uint32_t) outlineColorRgba;
    target_cfg->back_color = (uint32_t) backColorRgba;
    target_cfg->bold = bold ? 1 : 0;
    target_cfg->outline = outline;
    target_cfg->shadow = shadow;
    target_cfg->border_style = borderStyle;
    target_cfg->margin_v = marginV;
    target_cfg->line_position = linePosition;

    if (target_renderer) {
        uvu_ass_apply_style_to_renderer(target_renderer, target_cfg);
    }
    ctx->force_next_render = 1;

cleanup:
    if (font_name) (*env)->ReleaseStringUTFChars(env, jFontName, font_name);
}

static ASS_Track *read_memory_track_from_jbytes(JNIEnv *env, ASS_Library *lib, jbyteArray jScriptUtf8) {
    char *copy = NULL;
    ASS_Track *track = NULL;

    jsize len = (*env)->GetArrayLength(env, jScriptUtf8);
    if (jni_check_clear(env) || len <= 0 || (size_t) len == SIZE_MAX) {
        goto cleanup;
    }

    copy = (char *) malloc((size_t) len + 1u);
    if (!copy) goto cleanup;

    (*env)->GetByteArrayRegion(env, jScriptUtf8, 0, len, (jbyte *) copy);
    if (jni_check_clear(env)) goto cleanup;
    copy[len] = '\0';

    track = g_ass.ass_read_memory(lib, copy, (size_t) len, NULL);

cleanup:
    free(copy);
    return track;
}

JNIEXPORT jboolean JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeIsAvailable(
    JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    return uvu_ass_ensure_api() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeCreate(
    JNIEnv *env, jclass clazz,
    jstring jFontsDir, jstring jFontConfigPath,
    jstring jDefaultFontPath, jstring jDefaultFontFamily,
    jint glyphCacheMax, jint bitmapCacheMb) {
    (void) clazz;
    if (!env || !uvu_ass_ensure_api()) return 0L;

    const char *fonts_dir = NULL;
    UvuAssCtx *ctx = NULL;
    int ok = 0;

    if (jFontsDir) {
        fonts_dir = (*env)->GetStringUTFChars(env, jFontsDir, NULL);
        if (jni_check_clear(env) || !fonts_dir) goto cleanup;
    }

    ctx = (UvuAssCtx *) calloc(1, sizeof(UvuAssCtx));
    if (!ctx) goto cleanup;
    pthread_mutex_init(&ctx->log_mu, NULL);
    uvu_ass_log_ring_init(&ctx->log_ring);
    ctx->last_dimmer = 1.0f;
    ctx->force_next_render = 1;
    /* Cap secondary renderer cache strictly on 32-bit constrained TV (512 glyphs / 4 MiB). */
    ctx->pri_glyph_cache_max = glyphCacheMax;
    ctx->pri_bitmap_cache_mb = bitmapCacheMb;
    ctx->sec_glyph_cache_max = (glyphCacheMax > 0 && glyphCacheMax <= 1024) ? 512 : 1024;
    ctx->sec_bitmap_cache_mb = (bitmapCacheMb > 0 && bitmapCacheMb <= 8) ? 4 : 8;

    if (load_font_settings_from_jni(env, ctx, jFontConfigPath, jDefaultFontPath, jDefaultFontFamily) < 0) {
        goto cleanup;
    }

    ctx->lib = g_ass.ass_library_init();
    if (!ctx->lib) goto cleanup;

    g_ass.ass_set_message_cb(ctx->lib, uvu_ass_msg_cb, ctx);
    g_ass.ass_set_extract_fonts(ctx->lib, 1);
    if (fonts_dir) {
        g_ass.ass_set_fonts_dir(ctx->lib, fonts_dir);
    }

    ctx->renderer = uvu_ass_init_renderer(ctx, 0);
    if (!ctx->renderer) goto cleanup;

    ok = 1;

cleanup:
    if (fonts_dir) (*env)->ReleaseStringUTFChars(env, jFontsDir, fonts_dir);
    if (!ok) {
        uvu_ass_destroy_ctx(ctx);
        return 0L;
    }
    return (jlong) (intptr_t) ctx;
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeReloadFonts(
    JNIEnv *env, jclass clazz, jlong handle,
    jstring jFontConfigPath, jstring jDefaultFontPath, jstring jDefaultFontFamily) {
    (void) clazz;
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!env || !ctx || !ctx->renderer || !uvu_ass_ensure_api()) return;

    if (load_font_settings_from_jni(env, ctx, jFontConfigPath, jDefaultFontPath, jDefaultFontFamily) < 0) {
        return;
    }
    uvu_ass_apply_fonts_to_renderer(ctx->renderer, ctx);
    if (ctx->secondary_renderer) {
        uvu_ass_apply_fonts_to_renderer(ctx->secondary_renderer, ctx);
    }
    ctx->force_next_render = 1;
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeAddFont(
    JNIEnv *env, jclass clazz, jlong handle, jstring jName, jbyteArray jData) {
    (void) clazz;
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!env || !ctx || !ctx->lib || !jName || !jData || !uvu_ass_ensure_api()) return;

    const char *name = NULL;
    jbyte *bytes = NULL;

    jsize len = (*env)->GetArrayLength(env, jData);
    if (jni_check_clear(env) || len <= 0) goto cleanup;

    name = (*env)->GetStringUTFChars(env, jName, NULL);
    if (jni_check_clear(env) || !name) goto cleanup;

    bytes = (*env)->GetByteArrayElements(env, jData, NULL);
    if (jni_check_clear(env) || !bytes) goto cleanup;

    g_ass.ass_add_font(ctx->lib, name, (const char *) bytes, (int) len);

cleanup:
    if (bytes) (*env)->ReleaseByteArrayElements(env, jData, bytes, JNI_ABORT);
    if (name) (*env)->ReleaseStringUTFChars(env, jName, name);
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeClearFonts(
    JNIEnv *env, jclass clazz, jlong handle) {
    (void) env;
    (void) clazz;
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!ctx || !ctx->lib || !uvu_ass_ensure_api()) return;

    /* ass.h contract: ass_clear_fonts() is ONLY safe after all ASS_Track and ASS_Renderer
     * instances tied to ctx->lib have been destroyed. Free tracks & renderers first, clear fonts,
     * then rebuild the primary renderer with cached cache limits, fonts, geometry, and style. */
    if (ctx->secondary_track) {
        g_ass.ass_free_track(ctx->secondary_track);
        ctx->secondary_track = NULL;
    }
    if (ctx->secondary_renderer) {
        g_ass.ass_renderer_done(ctx->secondary_renderer);
        ctx->secondary_renderer = NULL;
    }
    if (ctx->track) {
        g_ass.ass_free_track(ctx->track);
        ctx->track = NULL;
    }
    if (ctx->renderer) {
        g_ass.ass_renderer_done(ctx->renderer);
        ctx->renderer = NULL;
    }

    g_ass.ass_clear_fonts(ctx->lib);

    ctx->renderer = uvu_ass_init_renderer(ctx, 0);
    if (!ctx->renderer) {
        UVU_ASS_LOGE("ass_renderer_init failed after ass_clear_fonts");
    }

    ctx->has_content = 0;
    ctx->last_x0 = ctx->last_y0 = ctx->last_x1 = ctx->last_y1 = 0;
    ctx->last_render_primary = 0;
    ctx->last_render_secondary = 0;
    ctx->force_next_render = 1;
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeSetFrameGeometry(
    JNIEnv *env, jclass clazz, jlong handle,
    jint frameW, jint frameH, jint storageW, jint storageH,
    jint marginT, jint marginB, jint marginL, jint marginR,
    jboolean useMargins, jdouble par) {
    (void) env;
    (void) clazz;
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!ctx || !ctx->renderer || !uvu_ass_ensure_api()) return;
    if (frameW <= 0 || frameH <= 0) return;

    ctx->frame_w = frameW;
    ctx->frame_h = frameH;
    ctx->storage_w = storageW;
    ctx->storage_h = storageH;
    ctx->margin_t = marginT;
    ctx->margin_b = marginB;
    ctx->margin_l = marginL;
    ctx->margin_r = marginR;
    ctx->use_margins = useMargins ? 1 : 0;
    ctx->par = par > 0.0 ? par : 0.0;

    uvu_ass_apply_geometry_to_renderer(ctx->renderer, ctx);
    if (ctx->secondary_renderer) {
        uvu_ass_apply_geometry_to_renderer(ctx->secondary_renderer, ctx);
    }
    ctx->force_next_render = 1;
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeSetStyleOverride(
    JNIEnv *env, jclass clazz, jlong handle,
    jint mode, jdouble fontScale, jstring jFontName, jdouble fontSize,
    jint primaryColorRgba, jint outlineColorRgba, jint backColorRgba,
    jboolean bold, jdouble outline, jdouble shadow, jint borderStyle,
    jint marginV, jdouble linePosition) {
    (void) clazz;
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!env || !ctx || !ctx->renderer || !uvu_ass_ensure_api()) return;

    update_style_override(
        env, ctx, &ctx->pri_style, ctx->renderer,
        mode, fontScale, jFontName, fontSize,
        primaryColorRgba, outlineColorRgba, backColorRgba,
        bold, outline, shadow, borderStyle, marginV, linePosition
    );
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeSetSecondaryStyleOverride(
    JNIEnv *env, jclass clazz, jlong handle,
    jint mode, jdouble fontScale, jstring jFontName, jdouble fontSize,
    jint primaryColorRgba, jint outlineColorRgba, jint backColorRgba,
    jboolean bold, jdouble outline, jdouble shadow, jint borderStyle,
    jint marginV, jdouble linePosition) {
    (void) clazz;
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!env || !ctx || !uvu_ass_ensure_api()) return;

    update_style_override(
        env, ctx, &ctx->sec_style, ctx->secondary_renderer,
        mode, fontScale, jFontName, fontSize,
        primaryColorRgba, outlineColorRgba, backColorRgba,
        bold, outline, shadow, borderStyle, marginV, linePosition
    );
}

JNIEXPORT jboolean JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeOpenStreamingTrack(
    JNIEnv *env, jclass clazz, jlong handle, jbyteArray jCodecPrivate, jlong pruneDelayMs) {
    (void) clazz;
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!env || !ctx || !ctx->lib || !uvu_ass_ensure_api()) return JNI_FALSE;

    if (ctx->track) {
        g_ass.ass_free_track(ctx->track);
        ctx->track = NULL;
    }

    ASS_Track *track = NULL;
    jbyte *data = NULL;
    jboolean result = JNI_FALSE;

    track = g_ass.ass_new_track(ctx->lib);
    if (!track) goto cleanup;

    if (jCodecPrivate) {
        jsize len = (*env)->GetArrayLength(env, jCodecPrivate);
        if (jni_check_clear(env)) goto cleanup;
        if (len > 0) {
            data = (*env)->GetByteArrayElements(env, jCodecPrivate, NULL);
            if (jni_check_clear(env) || !data) goto cleanup;
            /* Strip trailing NUL padding if present in MKV CodecPrivate. */
            int trimmed = (int) len;
            while (trimmed > 0 && data[trimmed - 1] == 0) trimmed--;
            if (trimmed > 0) {
                g_ass.ass_process_codec_private(track, (const char *) data, trimmed);
            }
            (*env)->ReleaseByteArrayElements(env, jCodecPrivate, data, JNI_ABORT);
            data = NULL;
            if (jni_check_clear(env)) goto cleanup;
        }
    }

    g_ass.ass_set_check_readorder(track, 1);
    if (pruneDelayMs >= 0) {
        g_ass.ass_configure_prune(track, (long long) pruneDelayMs);
    }

    ctx->track = track;
    track = NULL;
    ctx->force_next_render = 1;
    result = JNI_TRUE;

cleanup:
    if (data) (*env)->ReleaseByteArrayElements(env, jCodecPrivate, data, JNI_ABORT);
    if (track) g_ass.ass_free_track(track);
    return result;
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeConfigurePrune(
    JNIEnv *env, jclass clazz, jlong handle, jlong pruneDelayMs) {
    (void) env;
    (void) clazz;
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!ctx || !ctx->track || pruneDelayMs < 0 || !uvu_ass_ensure_api()) return;
    g_ass.ass_configure_prune(ctx->track, (long long) pruneDelayMs);
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeProcessChunk(
    JNIEnv *env, jclass clazz, jlong handle, jbyteArray jChunk, jlong startMs, jlong durationMs) {
    (void) clazz;
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!env || !ctx || !ctx->track || !jChunk || !uvu_ass_ensure_api()) return;

    jbyte *bytes = NULL;
    jsize len = (*env)->GetArrayLength(env, jChunk);
    if (jni_check_clear(env) || len <= 0) goto cleanup;

    bytes = (*env)->GetByteArrayElements(env, jChunk, NULL);
    if (jni_check_clear(env) || !bytes) goto cleanup;

    g_ass.ass_process_chunk(
        ctx->track, (const char *) bytes, (int) len,
        (long long) startMs, (long long) durationMs
    );

cleanup:
    if (bytes) (*env)->ReleaseByteArrayElements(env, jChunk, bytes, JNI_ABORT);
}

JNIEXPORT jboolean JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeOpenMemoryTrack(
    JNIEnv *env, jclass clazz, jlong handle, jbyteArray jScriptUtf8) {
    (void) clazz;
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!env || !ctx || !ctx->lib || !jScriptUtf8 || !uvu_ass_ensure_api()) return JNI_FALSE;

    if (ctx->track) {
        g_ass.ass_free_track(ctx->track);
        ctx->track = NULL;
    }
    ASS_Track *track = read_memory_track_from_jbytes(env, ctx->lib, jScriptUtf8);
    if (!track) return JNI_FALSE;

    ctx->track = track;
    ctx->force_next_render = 1;
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeOpenSecondaryMemoryTrack(
    JNIEnv *env, jclass clazz, jlong handle, jbyteArray jScriptUtf8) {
    (void) clazz;
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!env || !ctx || !ctx->lib || !jScriptUtf8 || !uvu_ass_ensure_api()) return JNI_FALSE;

    if (ctx->secondary_track) {
        g_ass.ass_free_track(ctx->secondary_track);
        ctx->secondary_track = NULL;
    }
    if (!uvu_ass_ensure_secondary_renderer(ctx)) return JNI_FALSE;

    ASS_Track *track = read_memory_track_from_jbytes(env, ctx->lib, jScriptUtf8);
    if (!track) return JNI_FALSE;

    ctx->secondary_track = track;
    ctx->force_next_render = 1;
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeFlushEvents(
    JNIEnv *env, jclass clazz, jlong handle) {
    (void) env;
    (void) clazz;
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!ctx || !ctx->track || !uvu_ass_ensure_api()) return;
    g_ass.ass_flush_events(ctx->track);
    ctx->force_next_render = 1;
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeClearTrack(
    JNIEnv *env, jclass clazz, jlong handle) {
    (void) env;
    (void) clazz;
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!ctx || !uvu_ass_ensure_api()) return;
    if (ctx->track) {
        g_ass.ass_free_track(ctx->track);
        ctx->track = NULL;
    }
    ctx->force_next_render = 1;
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeClearSecondaryTrack(
    JNIEnv *env, jclass clazz, jlong handle) {
    (void) env;
    (void) clazz;
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!ctx || !uvu_ass_ensure_api()) return;
    if (ctx->secondary_track) {
        g_ass.ass_free_track(ctx->secondary_track);
        ctx->secondary_track = NULL;
    }
    if (ctx->secondary_renderer) {
        g_ass.ass_renderer_done(ctx->secondary_renderer);
        ctx->secondary_renderer = NULL;
    }
    ctx->force_next_render = 1;
}

JNIEXPORT jobjectArray JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeDrainLogs(
    JNIEnv *env, jclass clazz, jlong handle) {
    (void) clazz;
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!env || !ctx) return NULL;

    char copy[UVU_ASS_LOG_RING_CAPACITY][UVU_ASS_LOG_MSG_MAX_LEN];
    pthread_mutex_lock(&ctx->log_mu);
    int n = uvu_ass_log_ring_drain(&ctx->log_ring, copy, UVU_ASS_LOG_RING_CAPACITY);
    pthread_mutex_unlock(&ctx->log_mu);
    if (n <= 0) return NULL;

    jclass ba_cls = NULL;
    jobjectArray arr = NULL;
    jbyteArray ba = NULL;
    int ok = 0;

    ba_cls = (*env)->FindClass(env, "[B");
    if (jni_check_clear(env) || !ba_cls) goto cleanup;

    arr = (*env)->NewObjectArray(env, n, ba_cls, NULL);
    if (jni_check_clear(env) || !arr) goto cleanup;

    for (int i = 0; i < n; i++) {
        copy[i][UVU_ASS_LOG_MSG_MAX_LEN - 1] = '\0';
        size_t len = strlen(copy[i]);
        ba = (*env)->NewByteArray(env, (jsize) len);
        if (jni_check_clear(env) || !ba) goto cleanup;

        if (len > 0u) {
            (*env)->SetByteArrayRegion(env, ba, 0, (jsize) len, (const jbyte *) copy[i]);
            if (jni_check_clear(env)) goto cleanup;
        }
        (*env)->SetObjectArrayElement(env, arr, i, ba);
        if (jni_check_clear(env)) goto cleanup;

        (*env)->DeleteLocalRef(env, ba);
        ba = NULL;
    }

    ok = 1;

cleanup:
    if (ba) (*env)->DeleteLocalRef(env, ba);
    if (ba_cls) (*env)->DeleteLocalRef(env, ba_cls);
    if (!ok && arr) {
        (*env)->DeleteLocalRef(env, arr);
        arr = NULL;
    }
    return arr;
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeDestroy(
    JNIEnv *env, jclass clazz, jlong handle) {
    (void) env;
    (void) clazz;
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    uvu_ass_destroy_ctx(ctx);
}
