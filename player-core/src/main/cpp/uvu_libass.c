#include <jni.h>
#include <dlfcn.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <android/bitmap.h>
#include <android/log.h>

#include <ass/ass.h>

#define LOG_TAG "UvULibAss"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

#define RENDER_STATUS_UNCHANGED 0
#define RENDER_STATUS_RENDERED 1
#define RENDER_STATUS_CLEARED 2

#define LOG_RING_CAPACITY 32
#define LOG_MSG_MAX_LEN 240

typedef struct {
    int initialized;
    int available;
    void *h_mpv;

    __typeof__(ass_library_version) *ass_library_version;
    __typeof__(ass_library_init) *ass_library_init;
    __typeof__(ass_library_done) *ass_library_done;
    __typeof__(ass_set_fonts_dir) *ass_set_fonts_dir;
    __typeof__(ass_set_extract_fonts) *ass_set_extract_fonts;
    __typeof__(ass_set_message_cb) *ass_set_message_cb;
    __typeof__(ass_add_font) *ass_add_font;
    __typeof__(ass_clear_fonts) *ass_clear_fonts;
    __typeof__(ass_renderer_init) *ass_renderer_init;
    __typeof__(ass_renderer_done) *ass_renderer_done;
    __typeof__(ass_set_frame_size) *ass_set_frame_size;
    __typeof__(ass_set_storage_size) *ass_set_storage_size;
    __typeof__(ass_set_margins) *ass_set_margins;
    __typeof__(ass_set_use_margins) *ass_set_use_margins;
    __typeof__(ass_set_pixel_aspect) *ass_set_pixel_aspect;
    __typeof__(ass_set_font_scale) *ass_set_font_scale;
    __typeof__(ass_set_hinting) *ass_set_hinting;
    __typeof__(ass_set_line_position) *ass_set_line_position;
    __typeof__(ass_set_fonts) *ass_set_fonts;
    __typeof__(ass_set_selective_style_override_enabled) *ass_set_selective_style_override_enabled;
    __typeof__(ass_set_selective_style_override) *ass_set_selective_style_override;
    __typeof__(ass_set_cache_limits) *ass_set_cache_limits;
    __typeof__(ass_render_frame) *ass_render_frame;
    __typeof__(ass_new_track) *ass_new_track;
    __typeof__(ass_free_track) *ass_free_track;
    __typeof__(ass_process_codec_private) *ass_process_codec_private;
    __typeof__(ass_process_chunk) *ass_process_chunk;
    __typeof__(ass_set_check_readorder) *ass_set_check_readorder;
    __typeof__(ass_configure_prune) *ass_configure_prune;
    __typeof__(ass_flush_events) *ass_flush_events;
    __typeof__(ass_read_memory) *ass_read_memory;
} LibAssApi;

static LibAssApi g_ass;
static pthread_once_t g_ass_once = PTHREAD_ONCE_INIT;

#define LOAD_ASS_SYM(field) do { \
    g_ass.field = (__typeof__(g_ass.field)) dlsym(g_ass.h_mpv, #field); \
    if (!g_ass.field) { \
        LOGE("dlsym(%s) missing in libmpv.so", #field); \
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
        LOGE("dlopen(libmpv.so) failed: %s", dlerror());
        return;
    }

    LOAD_ASS_SYM(ass_library_version);
    int ver = g_ass.ass_library_version();
    /* libass BCD layout: 0x[M:4][mm:8][pp:8][rev:12] -> Major+Minor in bits 20..31 (>> 20).
     * Require same 0.17.x minor series AND >= 0.17.4 (ass_configure_prune). */
    if ((ver >> 20) != (LIBASS_VERSION >> 20) || ver < 0x01704000) {
        LOGE("libass ABI mismatch: runtime=0x%08x expected=0x%08x", ver, LIBASS_VERSION);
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

static int ensure_ass_api(void) {
    pthread_once(&g_ass_once, init_ass_api_once);
    return g_ass.available;
}

typedef struct {
    ASS_Library *lib;
    ASS_Renderer *renderer;
    ASS_Track *track;

    /* Lazily-allocated 2nd ASS_Renderer sharing ctx->lib (zero duplicate font RAM, zero head1 UAF). */
    ASS_Renderer *secondary_renderer;
    ASS_Track *secondary_track;
    int sec_glyph_cache_max;
    int sec_bitmap_cache_mb;

    /* Cached cache limits & font settings so primary/secondary renderer re-init identically. */
    int pri_glyph_cache_max;
    int pri_bitmap_cache_mb;
    char *font_config_path;
    char *default_font_path;
    char *default_font_family;

    /* Cached geometry for both renderers. */
    int frame_w;
    int frame_h;
    int storage_w;
    int storage_h;
    int margin_t;
    int margin_b;
    int margin_l;
    int margin_r;
    int use_margins;
    double par;

    /* Cached primary style override (re-applied when nativeClearFonts recreates primary renderer). */
    int pri_style_configured;
    int pri_override_mode;
    double pri_font_scale;
    char *pri_font_name;
    double pri_font_size;
    uint32_t pri_primary_color;
    uint32_t pri_outline_color;
    uint32_t pri_back_color;
    int pri_bold;
    double pri_outline;
    double pri_shadow;
    int pri_border_style;
    int pri_margin_v;
    double pri_line_position;

    /* Cached secondary style override (re-applied when secondary_renderer lazily initializes). */
    int sec_style_configured;
    int sec_override_mode;
    double sec_font_scale;
    char *sec_font_name;
    double sec_font_size;
    uint32_t sec_primary_color;
    uint32_t sec_outline_color;
    uint32_t sec_back_color;
    int sec_bold;
    double sec_outline;
    double sec_shadow;
    int sec_border_style;
    int sec_margin_v;
    double sec_line_position;

    int has_content;
    int last_x0;
    int last_y0;
    int last_x1;
    int last_y1;
    float last_dimmer;
    int last_render_primary;
    int last_render_secondary;
    int force_next_render;

    /* GLES ALPHA_8 atlas staging buffer (shelf-packed). */
    int *gl_quads;
    int gl_quads_cap;
    int gl_quad_count;
    uint8_t *gl_atlas;
    size_t gl_atlas_cap;
    int gl_atlas_w;
    int gl_atlas_h;

    /* Thread-safe warning/error ring buffer drained into AppLogger. */
    pthread_mutex_t log_mu;
    char log_ring[LOG_RING_CAPACITY][LOG_MSG_MAX_LEN];
    int log_count;
} UvuAssCtx;

static char *dup_cstr(const char *s) {
    if (!s) return NULL;
    size_t len = strlen(s);
    char *copy = (char *) malloc(len + 1);
    if (!copy) return NULL;
    memcpy(copy, s, len + 1);
    return copy;
}

static void replace_cstr(char **slot, const char *new_val) {
    free(*slot);
    *slot = dup_cstr(new_val);
}

static void apply_geometry_to_renderer(ASS_Renderer *r, const UvuAssCtx *ctx) {
    if (!r || ctx->frame_w <= 0 || ctx->frame_h <= 0) return;
    g_ass.ass_set_frame_size(r, ctx->frame_w, ctx->frame_h);
    if (ctx->storage_w > 0 && ctx->storage_h > 0) {
        g_ass.ass_set_storage_size(r, ctx->storage_w, ctx->storage_h);
    }
    g_ass.ass_set_margins(r, ctx->margin_t, ctx->margin_b, ctx->margin_l, ctx->margin_r);
    g_ass.ass_set_use_margins(r, ctx->use_margins ? 1 : 0);
    g_ass.ass_set_pixel_aspect(r, ctx->par > 0.0 ? ctx->par : 0.0);
}

static void apply_style_to_renderer(
    ASS_Renderer *r,
    int mode,
    double fontScale,
    const char *fontName,
    double fontSize,
    uint32_t primaryColorRgba,
    uint32_t outlineColorRgba,
    uint32_t backColorRgba,
    int bold,
    double outline,
    double shadow,
    int borderStyle,
    int marginV,
    double linePosition) {
    if (!r) return;
    g_ass.ass_set_line_position(r, linePosition);

    if (mode <= 0) {
        /* ASS override = no: preserve script styling verbatim. */
        g_ass.ass_set_selective_style_override_enabled(r, ASS_OVERRIDE_DEFAULT);
        g_ass.ass_set_font_scale(r, 1.0);
    } else if (mode == 1) {
        /* ASS override = scale: selective font scale on dialogue only. */
        g_ass.ass_set_selective_style_override_enabled(r, ASS_OVERRIDE_BIT_SELECTIVE_FONT_SCALE);
        g_ass.ass_set_font_scale(r, fontScale > 0.1 ? fontScale : 1.0);
    } else {
        /* ASS override = force: apply user style + font scale on dialogue. */
        ASS_Style style;
        memset(&style, 0, sizeof(style));
        style.Name = "Default";
        style.FontName = (char *) (fontName && fontName[0] ? fontName : "sans-serif");
        style.FontSize = fontSize > 4.0 ? fontSize : 20.0;
        style.PrimaryColour = primaryColorRgba;
        style.SecondaryColour = primaryColorRgba;
        style.OutlineColour = outlineColorRgba;
        style.BackColour = backColorRgba;
        style.Bold = bold ? 1 : 0;
        style.ScaleX = 1.0;
        style.ScaleY = 1.0;
        style.BorderStyle = borderStyle > 0 ? borderStyle : 1;
        style.Outline = outline >= 0.0 ? outline : 1.5;
        style.Shadow = shadow >= 0.0 ? shadow : 0.8;
        style.Alignment = VALIGN_SUB | HALIGN_CENTER;
        style.MarginL = 16;
        style.MarginR = 16;
        style.MarginV = marginV >= 0 ? marginV : 24;
        style.Encoding = 1;

        g_ass.ass_set_selective_style_override(r, &style);
        g_ass.ass_set_selective_style_override_enabled(
            r,
            ASS_OVERRIDE_BIT_STYLE | ASS_OVERRIDE_BIT_SELECTIVE_FONT_SCALE
        );
        g_ass.ass_set_font_scale(r, fontScale > 0.1 ? fontScale : 1.0);
    }
}

static ASS_Renderer *ensure_secondary_renderer(UvuAssCtx *ctx) {
    if (ctx->secondary_renderer) return ctx->secondary_renderer;
    if (!ctx->lib) return NULL;
    ASS_Renderer *r = g_ass.ass_renderer_init(ctx->lib);
    if (!r) return NULL;
    g_ass.ass_set_hinting(r, ASS_HINTING_NONE);
    if (ctx->sec_glyph_cache_max > 0 || ctx->sec_bitmap_cache_mb > 0) {
        g_ass.ass_set_cache_limits(r, ctx->sec_glyph_cache_max, ctx->sec_bitmap_cache_mb);
    }
    g_ass.ass_set_fonts(
        r,
        ctx->default_font_path,
        ctx->default_font_family ? ctx->default_font_family : "sans-serif",
        ctx->font_config_path ? ASS_FONTPROVIDER_FONTCONFIG : ASS_FONTPROVIDER_AUTODETECT,
        ctx->font_config_path,
        1
    );
    apply_geometry_to_renderer(r, ctx);
    if (ctx->sec_style_configured) {
        apply_style_to_renderer(
            r,
            ctx->sec_override_mode,
            ctx->sec_font_scale,
            ctx->sec_font_name,
            ctx->sec_font_size,
            ctx->sec_primary_color,
            ctx->sec_outline_color,
            ctx->sec_back_color,
            ctx->sec_bold,
            ctx->sec_outline,
            ctx->sec_shadow,
            ctx->sec_border_style,
            ctx->sec_margin_v,
            ctx->sec_line_position
        );
    } else {
        g_ass.ass_set_line_position(r, 100.0);
        g_ass.ass_set_font_scale(r, 0.85);
    }
    ctx->secondary_renderer = r;
    return r;
}

static void uvu_ass_msg_cb(int level, const char *fmt, va_list args, void *data) {
    /* Only capture FATAL/ERROR/WARN (level <= 2) to stay quiet and CR-017 safe. */
    if (level > 2 || !fmt) return;
    UvuAssCtx *ctx = (UvuAssCtx *) data;
    char buf[LOG_MSG_MAX_LEN];
    vsnprintf(buf, sizeof(buf), fmt, args);
    buf[sizeof(buf) - 1] = '\0';
    if (!ctx) return;

    pthread_mutex_lock(&ctx->log_mu);
    if (ctx->log_count < LOG_RING_CAPACITY) {
        strncpy(ctx->log_ring[ctx->log_count], buf, LOG_MSG_MAX_LEN - 1);
        ctx->log_ring[ctx->log_count][LOG_MSG_MAX_LEN - 1] = '\0';
        ctx->log_count++;
    }
    pthread_mutex_unlock(&ctx->log_mu);
}

static inline uint32_t scale_dimmer_256(float hdr_dimmer) {
    if (hdr_dimmer < 0.1f) hdr_dimmer = 0.1f;
    if (hdr_dimmer > 1.0f) hdr_dimmer = 1.0f;
    uint32_t s = (uint32_t) (hdr_dimmer * 256.0f + 0.5f);
    return s > 256 ? 256 : s;
}

static void clear_bitmap_rect(uint8_t *pixels, uint32_t stride_bytes, int x0, int y0, int x1, int y1) {
    if (x0 >= x1 || y0 >= y1) return;
    size_t row_bytes = (size_t) (x1 - x0) * 4u;
    for (int y = y0; y < y1; y++) {
        memset(pixels + (size_t) y * stride_bytes + (size_t) x0 * 4u, 0, row_bytes);
    }
}

static int next_pow2(int v) {
    int p = 64;
    while (p < v && p < 4096) p <<= 1;
    return p;
}

JNIEXPORT jboolean JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeIsAvailable(
    JNIEnv *env, jclass clazz) {
    return ensure_ass_api() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeCreate(
    JNIEnv *env,
    jclass clazz,
    jstring jFontsDir,
    jstring jFontConfigPath,
    jstring jDefaultFontPath,
    jstring jDefaultFontFamily,
    jint glyphCacheMax,
    jint bitmapCacheMb) {
    if (!ensure_ass_api()) return 0L;

    UvuAssCtx *ctx = (UvuAssCtx *) calloc(1, sizeof(UvuAssCtx));
    if (!ctx) return 0L;
    pthread_mutex_init(&ctx->log_mu, NULL);
    ctx->last_dimmer = 1.0f;
    ctx->force_next_render = 1;
    /* Cap secondary renderer cache strictly on 32-bit constrained TV (512 glyphs / 4 MiB). */
    ctx->pri_glyph_cache_max = glyphCacheMax;
    ctx->pri_bitmap_cache_mb = bitmapCacheMb;
    ctx->sec_glyph_cache_max = (glyphCacheMax > 0 && glyphCacheMax <= 1024) ? 512 : 1024;
    ctx->sec_bitmap_cache_mb = (bitmapCacheMb > 0 && bitmapCacheMb <= 8) ? 4 : 8;

    ctx->lib = g_ass.ass_library_init();
    if (!ctx->lib) {
        pthread_mutex_destroy(&ctx->log_mu);
        free(ctx);
        return 0L;
    }

    g_ass.ass_set_message_cb(ctx->lib, uvu_ass_msg_cb, ctx);
    g_ass.ass_set_extract_fonts(ctx->lib, 1);

    if (jFontsDir) {
        const char *dir = (*env)->GetStringUTFChars(env, jFontsDir, NULL);
        if (dir) {
            g_ass.ass_set_fonts_dir(ctx->lib, dir);
            (*env)->ReleaseStringUTFChars(env, jFontsDir, dir);
        }
    }

    ctx->renderer = g_ass.ass_renderer_init(ctx->lib);
    if (!ctx->renderer) {
        g_ass.ass_library_done(ctx->lib);
        pthread_mutex_destroy(&ctx->log_mu);
        free(ctx);
        return 0L;
    }

    g_ass.ass_set_hinting(ctx->renderer, ASS_HINTING_NONE);
    if (glyphCacheMax > 0 || bitmapCacheMb > 0) {
        g_ass.ass_set_cache_limits(ctx->renderer, glyphCacheMax, bitmapCacheMb);
    }

    const char *cfg = jFontConfigPath ? (*env)->GetStringUTFChars(env, jFontConfigPath, NULL) : NULL;
    const char *def_font = jDefaultFontPath ? (*env)->GetStringUTFChars(env, jDefaultFontPath, NULL) : NULL;
    const char *def_fam = jDefaultFontFamily ? (*env)->GetStringUTFChars(env, jDefaultFontFamily, NULL) : NULL;

    replace_cstr(&ctx->font_config_path, cfg);
    replace_cstr(&ctx->default_font_path, def_font);
    replace_cstr(&ctx->default_font_family, def_fam ? def_fam : "sans-serif");

    g_ass.ass_set_fonts(
        ctx->renderer,
        def_font,
        def_fam ? def_fam : "sans-serif",
        cfg ? ASS_FONTPROVIDER_FONTCONFIG : ASS_FONTPROVIDER_AUTODETECT,
        cfg,
        1
    );

    if (cfg) (*env)->ReleaseStringUTFChars(env, jFontConfigPath, cfg);
    if (def_font) (*env)->ReleaseStringUTFChars(env, jDefaultFontPath, def_font);
    if (def_fam) (*env)->ReleaseStringUTFChars(env, jDefaultFontFamily, def_fam);

    return (jlong) (intptr_t) ctx;
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeReloadFonts(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jstring jFontConfigPath,
    jstring jDefaultFontPath,
    jstring jDefaultFontFamily) {
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!ctx || !ctx->renderer || !ensure_ass_api()) return;

    const char *cfg = jFontConfigPath ? (*env)->GetStringUTFChars(env, jFontConfigPath, NULL) : NULL;
    const char *def_font = jDefaultFontPath ? (*env)->GetStringUTFChars(env, jDefaultFontPath, NULL) : NULL;
    const char *def_fam = jDefaultFontFamily ? (*env)->GetStringUTFChars(env, jDefaultFontFamily, NULL) : NULL;

    replace_cstr(&ctx->font_config_path, cfg);
    replace_cstr(&ctx->default_font_path, def_font);
    replace_cstr(&ctx->default_font_family, def_fam ? def_fam : "sans-serif");

    g_ass.ass_set_fonts(
        ctx->renderer,
        def_font,
        def_fam ? def_fam : "sans-serif",
        cfg ? ASS_FONTPROVIDER_FONTCONFIG : ASS_FONTPROVIDER_AUTODETECT,
        cfg,
        1
    );
    if (ctx->secondary_renderer) {
        g_ass.ass_set_fonts(
            ctx->secondary_renderer,
            def_font,
            def_fam ? def_fam : "sans-serif",
            cfg ? ASS_FONTPROVIDER_FONTCONFIG : ASS_FONTPROVIDER_AUTODETECT,
            cfg,
            1
        );
    }
    ctx->force_next_render = 1;

    if (cfg) (*env)->ReleaseStringUTFChars(env, jFontConfigPath, cfg);
    if (def_font) (*env)->ReleaseStringUTFChars(env, jDefaultFontPath, def_font);
    if (def_fam) (*env)->ReleaseStringUTFChars(env, jDefaultFontFamily, def_fam);
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeAddFont(
    JNIEnv *env, jclass clazz, jlong handle, jstring jName, jbyteArray jData) {
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!ctx || !ctx->lib || !jName || !jData || !ensure_ass_api()) return;

    jsize len = (*env)->GetArrayLength(env, jData);
    if (len <= 0) return;

    const char *name = (*env)->GetStringUTFChars(env, jName, NULL);
    jbyte *bytes = (*env)->GetByteArrayElements(env, jData, NULL);
    if (name && bytes) {
        g_ass.ass_add_font(ctx->lib, name, (const char *) bytes, (int) len);
    }
    if (bytes) (*env)->ReleaseByteArrayElements(env, jData, bytes, JNI_ABORT);
    if (name) (*env)->ReleaseStringUTFChars(env, jName, name);
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeClearFonts(
    JNIEnv *env, jclass clazz, jlong handle) {
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!ctx || !ctx->lib || !ensure_ass_api()) return;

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

    ASS_Renderer *rebuilt = g_ass.ass_renderer_init(ctx->lib);
    if (rebuilt) {
        g_ass.ass_set_hinting(rebuilt, ASS_HINTING_NONE);
        if (ctx->pri_glyph_cache_max > 0 || ctx->pri_bitmap_cache_mb > 0) {
            g_ass.ass_set_cache_limits(rebuilt, ctx->pri_glyph_cache_max, ctx->pri_bitmap_cache_mb);
        }
        g_ass.ass_set_fonts(
            rebuilt,
            ctx->default_font_path,
            ctx->default_font_family ? ctx->default_font_family : "sans-serif",
            ctx->font_config_path ? ASS_FONTPROVIDER_FONTCONFIG : ASS_FONTPROVIDER_AUTODETECT,
            ctx->font_config_path,
            1
        );
        apply_geometry_to_renderer(rebuilt, ctx);
        if (ctx->pri_style_configured) {
            apply_style_to_renderer(
                rebuilt,
                ctx->pri_override_mode,
                ctx->pri_font_scale,
                ctx->pri_font_name,
                ctx->pri_font_size,
                ctx->pri_primary_color,
                ctx->pri_outline_color,
                ctx->pri_back_color,
                ctx->pri_bold,
                ctx->pri_outline,
                ctx->pri_shadow,
                ctx->pri_border_style,
                ctx->pri_margin_v,
                ctx->pri_line_position
            );
        }
        ctx->renderer = rebuilt;
    } else {
        LOGE("ass_renderer_init failed after ass_clear_fonts");
    }

    ctx->has_content = 0;
    ctx->last_x0 = ctx->last_y0 = ctx->last_x1 = ctx->last_y1 = 0;
    ctx->last_render_primary = 0;
    ctx->last_render_secondary = 0;
    ctx->force_next_render = 1;
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeSetFrameGeometry(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jint frameW,
    jint frameH,
    jint storageW,
    jint storageH,
    jint marginT,
    jint marginB,
    jint marginL,
    jint marginR,
    jboolean useMargins,
    jdouble par) {
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!ctx || !ctx->renderer || !ensure_ass_api()) return;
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

    apply_geometry_to_renderer(ctx->renderer, ctx);
    if (ctx->secondary_renderer) {
        apply_geometry_to_renderer(ctx->secondary_renderer, ctx);
    }
    ctx->force_next_render = 1;
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeSetStyleOverride(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jint mode,
    jdouble fontScale,
    jstring jFontName,
    jdouble fontSize,
    jint primaryColorRgba,
    jint outlineColorRgba,
    jint backColorRgba,
    jboolean bold,
    jdouble outline,
    jdouble shadow,
    jint borderStyle,
    jint marginV,
    jdouble linePosition) {
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!ctx || !ctx->renderer || !ensure_ass_api()) return;

    const char *font_name = jFontName ? (*env)->GetStringUTFChars(env, jFontName, NULL) : NULL;
    ctx->pri_style_configured = 1;
    ctx->pri_override_mode = mode;
    ctx->pri_font_scale = fontScale;
    replace_cstr(&ctx->pri_font_name, font_name);
    ctx->pri_font_size = fontSize;
    ctx->pri_primary_color = (uint32_t) primaryColorRgba;
    ctx->pri_outline_color = (uint32_t) outlineColorRgba;
    ctx->pri_back_color = (uint32_t) backColorRgba;
    ctx->pri_bold = bold ? 1 : 0;
    ctx->pri_outline = outline;
    ctx->pri_shadow = shadow;
    ctx->pri_border_style = borderStyle;
    ctx->pri_margin_v = marginV;
    ctx->pri_line_position = linePosition;
    apply_style_to_renderer(
        ctx->renderer,
        ctx->pri_override_mode,
        ctx->pri_font_scale,
        ctx->pri_font_name,
        ctx->pri_font_size,
        ctx->pri_primary_color,
        ctx->pri_outline_color,
        ctx->pri_back_color,
        ctx->pri_bold,
        ctx->pri_outline,
        ctx->pri_shadow,
        ctx->pri_border_style,
        ctx->pri_margin_v,
        ctx->pri_line_position
    );
    if (font_name) (*env)->ReleaseStringUTFChars(env, jFontName, font_name);
    ctx->force_next_render = 1;
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeSetSecondaryStyleOverride(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jint mode,
    jdouble fontScale,
    jstring jFontName,
    jdouble fontSize,
    jint primaryColorRgba,
    jint outlineColorRgba,
    jint backColorRgba,
    jboolean bold,
    jdouble outline,
    jdouble shadow,
    jint borderStyle,
    jint marginV,
    jdouble linePosition) {
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!ctx || !ensure_ass_api()) return;

    const char *font_name = jFontName ? (*env)->GetStringUTFChars(env, jFontName, NULL) : NULL;
    ctx->sec_style_configured = 1;
    ctx->sec_override_mode = mode;
    ctx->sec_font_scale = fontScale;
    replace_cstr(&ctx->sec_font_name, font_name);
    ctx->sec_font_size = fontSize;
    ctx->sec_primary_color = (uint32_t) primaryColorRgba;
    ctx->sec_outline_color = (uint32_t) outlineColorRgba;
    ctx->sec_back_color = (uint32_t) backColorRgba;
    ctx->sec_bold = bold ? 1 : 0;
    ctx->sec_outline = outline;
    ctx->sec_shadow = shadow;
    ctx->sec_border_style = borderStyle;
    ctx->sec_margin_v = marginV;
    ctx->sec_line_position = linePosition;
    if (font_name) (*env)->ReleaseStringUTFChars(env, jFontName, font_name);

    if (ctx->secondary_renderer) {
        apply_style_to_renderer(
            ctx->secondary_renderer,
            ctx->sec_override_mode,
            ctx->sec_font_scale,
            ctx->sec_font_name,
            ctx->sec_font_size,
            ctx->sec_primary_color,
            ctx->sec_outline_color,
            ctx->sec_back_color,
            ctx->sec_bold,
            ctx->sec_outline,
            ctx->sec_shadow,
            ctx->sec_border_style,
            ctx->sec_margin_v,
            ctx->sec_line_position
        );
    }
    ctx->force_next_render = 1;
}

JNIEXPORT jboolean JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeOpenStreamingTrack(
    JNIEnv *env, jclass clazz, jlong handle, jbyteArray jCodecPrivate, jlong pruneDelayMs) {
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!ctx || !ctx->lib || !ensure_ass_api()) return JNI_FALSE;

    if (ctx->track) {
        g_ass.ass_free_track(ctx->track);
        ctx->track = NULL;
    }

    ASS_Track *track = g_ass.ass_new_track(ctx->lib);
    if (!track) return JNI_FALSE;

    if (jCodecPrivate) {
        jsize len = (*env)->GetArrayLength(env, jCodecPrivate);
        if (len > 0) {
            jbyte *data = (*env)->GetByteArrayElements(env, jCodecPrivate, NULL);
            if (data) {
                /* Strip trailing NUL padding if present in MKV CodecPrivate. */
                int trimmed = (int) len;
                while (trimmed > 0 && data[trimmed - 1] == 0) trimmed--;
                if (trimmed > 0) {
                    g_ass.ass_process_codec_private(track, (const char *) data, trimmed);
                }
                (*env)->ReleaseByteArrayElements(env, jCodecPrivate, data, JNI_ABORT);
            }
        }
    }

    g_ass.ass_set_check_readorder(track, 1);
    if (pruneDelayMs >= 0) {
        g_ass.ass_configure_prune(track, (long long) pruneDelayMs);
    }

    ctx->track = track;
    ctx->force_next_render = 1;
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeConfigurePrune(
    JNIEnv *env, jclass clazz, jlong handle, jlong pruneDelayMs) {
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!ctx || !ctx->track || pruneDelayMs < 0 || !ensure_ass_api()) return;
    g_ass.ass_configure_prune(ctx->track, (long long) pruneDelayMs);
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeProcessChunk(
    JNIEnv *env, jclass clazz, jlong handle, jbyteArray jChunk, jlong startMs, jlong durationMs) {
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!ctx || !ctx->track || !jChunk || !ensure_ass_api()) return;

    jsize len = (*env)->GetArrayLength(env, jChunk);
    if (len <= 0) return;

    jbyte *bytes = (*env)->GetByteArrayElements(env, jChunk, NULL);
    if (bytes) {
        g_ass.ass_process_chunk(
            ctx->track,
            (const char *) bytes,
            (int) len,
            (long long) startMs,
            (long long) durationMs
        );
        (*env)->ReleaseByteArrayElements(env, jChunk, bytes, JNI_ABORT);
    }
}

JNIEXPORT jboolean JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeOpenMemoryTrack(
    JNIEnv *env, jclass clazz, jlong handle, jbyteArray jScriptUtf8) {
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!ctx || !ctx->lib || !jScriptUtf8 || !ensure_ass_api()) return JNI_FALSE;

    if (ctx->track) {
        g_ass.ass_free_track(ctx->track);
        ctx->track = NULL;
    }

    jsize len = (*env)->GetArrayLength(env, jScriptUtf8);
    if (len <= 0) return JNI_FALSE;

    char *copy = (char *) malloc((size_t) len + 1);
    if (!copy) return JNI_FALSE;
    (*env)->GetByteArrayRegion(env, jScriptUtf8, 0, len, (jbyte *) copy);
    copy[len] = '\0';

    ASS_Track *track = g_ass.ass_read_memory(ctx->lib, copy, (size_t) len, NULL);
    free(copy);
    if (!track) return JNI_FALSE;

    ctx->track = track;
    ctx->force_next_render = 1;
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeOpenSecondaryMemoryTrack(
    JNIEnv *env, jclass clazz, jlong handle, jbyteArray jScriptUtf8) {
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!ctx || !ctx->lib || !jScriptUtf8 || !ensure_ass_api()) return JNI_FALSE;

    if (ctx->secondary_track) {
        g_ass.ass_free_track(ctx->secondary_track);
        ctx->secondary_track = NULL;
    }

    jsize len = (*env)->GetArrayLength(env, jScriptUtf8);
    if (len <= 0) return JNI_FALSE;

    if (!ensure_secondary_renderer(ctx)) return JNI_FALSE;

    char *copy = (char *) malloc((size_t) len + 1);
    if (!copy) return JNI_FALSE;
    (*env)->GetByteArrayRegion(env, jScriptUtf8, 0, len, (jbyte *) copy);
    copy[len] = '\0';

    ASS_Track *track = g_ass.ass_read_memory(ctx->lib, copy, (size_t) len, NULL);
    free(copy);
    if (!track) return JNI_FALSE;

    ctx->secondary_track = track;
    ctx->force_next_render = 1;
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeFlushEvents(
    JNIEnv *env, jclass clazz, jlong handle) {
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!ctx || !ctx->track || !ensure_ass_api()) return;
    g_ass.ass_flush_events(ctx->track);
    ctx->force_next_render = 1;
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeClearTrack(
    JNIEnv *env, jclass clazz, jlong handle) {
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!ctx || !ensure_ass_api()) return;
    if (ctx->track) {
        g_ass.ass_free_track(ctx->track);
        ctx->track = NULL;
    }
    ctx->force_next_render = 1;
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeClearSecondaryTrack(
    JNIEnv *env, jclass clazz, jlong handle) {
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!ctx || !ensure_ass_api()) return;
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
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!ctx || !ctx->renderer || !bitmap || !ensure_ass_api()) return RENDER_STATUS_UNCHANGED;

    int want_primary = (renderPrimary == JNI_TRUE && ctx->track != NULL) ? 1 : 0;
    int want_secondary = (ctx->secondary_track != NULL && ctx->secondary_renderer != NULL) ? 1 : 0;
    int dimmer_changed = (hdrDimmer != ctx->last_dimmer);
    int mode_changed = (want_primary != ctx->last_render_primary) || (want_secondary != ctx->last_render_secondary);
    int forced = ctx->force_next_render || dimmer_changed || mode_changed;

    if (!want_primary && !want_secondary) {
        if (!ctx->has_content && !forced) return RENDER_STATUS_UNCHANGED;
        AndroidBitmapInfo info;
        void *pixels = NULL;
        if (AndroidBitmap_getInfo(env, bitmap, &info) == ANDROID_BITMAP_RESULT_SUCCESS &&
            info.format == ANDROID_BITMAP_FORMAT_RGBA_8888 &&
            AndroidBitmap_lockPixels(env, bitmap, &pixels) == ANDROID_BITMAP_RESULT_SUCCESS && pixels) {
            int bmp_w = (int) info.width;
            int bmp_h = (int) info.height;
            if (ctx->has_content && !forced) {
                int cx0 = ctx->last_x0 < 0 ? 0 : (ctx->last_x0 > bmp_w ? bmp_w : ctx->last_x0);
                int cy0 = ctx->last_y0 < 0 ? 0 : (ctx->last_y0 > bmp_h ? bmp_h : ctx->last_y0);
                int cx1 = ctx->last_x1 < 0 ? 0 : (ctx->last_x1 > bmp_w ? bmp_w : ctx->last_x1);
                int cy1 = ctx->last_y1 < 0 ? 0 : (ctx->last_y1 > bmp_h ? bmp_h : ctx->last_y1);
                clear_bitmap_rect((uint8_t *) pixels, info.stride, cx0, cy0, cx1, cy1);
            } else {
                memset(pixels, 0, (size_t) info.stride * info.height);
            }
            AndroidBitmap_unlockPixels(env, bitmap);
        }
        ctx->has_content = 0;
        ctx->last_x0 = ctx->last_y0 = ctx->last_x1 = ctx->last_y1 = 0;
        ctx->last_dimmer = hdrDimmer;
        ctx->last_render_primary = 0;
        ctx->last_render_secondary = 0;
        ctx->force_next_render = 0;
        return RENDER_STATUS_CLEARED;
    }

    int ch1 = 0;
    int ch2 = 0;
    ASS_Image *head1 = want_primary ? g_ass.ass_render_frame(ctx->renderer, ctx->track, (long long) timeMs, &ch1) : NULL;
    ASS_Image *head2 = want_secondary ? g_ass.ass_render_frame(ctx->secondary_renderer, ctx->secondary_track, (long long) timeMs, &ch2) : NULL;
    if (ch1 == 0 && ch2 == 0 && !forced) {
        return RENDER_STATUS_UNCHANGED;
    }

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        return RENDER_STATUS_UNCHANGED;
    }
    void *raw_pixels = NULL;
    if (AndroidBitmap_lockPixels(env, bitmap, &raw_pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !raw_pixels) {
        return RENDER_STATUS_UNCHANGED;
    }

    uint8_t *pixels = (uint8_t *) raw_pixels;
    int bmp_w = (int) info.width;
    int bmp_h = (int) info.height;

    /* Clear only previous dirty bounding box (or full frame if forced/resized). */
    if (ctx->force_next_render || mode_changed) {
        memset(pixels, 0, (size_t) info.stride * info.height);
    } else if (ctx->has_content) {
        int cx0 = ctx->last_x0 < 0 ? 0 : ctx->last_x0;
        int cy0 = ctx->last_y0 < 0 ? 0 : ctx->last_y0;
        int cx1 = ctx->last_x1 > bmp_w ? bmp_w : ctx->last_x1;
        int cy1 = ctx->last_y1 > bmp_h ? bmp_h : ctx->last_y1;
        clear_bitmap_rect(pixels, info.stride, cx0, cy0, cx1, cy1);
    }

    ctx->last_dimmer = hdrDimmer;
    ctx->last_render_primary = want_primary;
    ctx->last_render_secondary = want_secondary;
    ctx->force_next_render = 0;

    if (!head1 && !head2) {
        int had_content = ctx->has_content;
        ctx->has_content = 0;
        ctx->last_x0 = ctx->last_y0 = ctx->last_x1 = ctx->last_y1 = 0;
        AndroidBitmap_unlockPixels(env, bitmap);
        return (had_content || ch1 != 0 || ch2 != 0 || forced) ? RENDER_STATUS_CLEARED : RENDER_STATUS_UNCHANGED;
    }

    uint32_t dim_256 = scale_dimmer_256(hdrDimmer);
    int min_x = bmp_w, min_y = bmp_h, max_x = 0, max_y = 0;
    int any_drawn = 0;

    /* Composite independent ASS_Renderer pools [head1, head2] in strict order (zero UAF). */
    ASS_Image *heads[2] = {head1, head2};
    for (int layer = 0; layer < 2; layer++) {
        for (ASS_Image *img = heads[layer]; img != NULL; img = img->next) {
            if (img->w <= 0 || img->h <= 0 || !img->bitmap) continue;

            uint32_t col = img->color;
            uint32_t inv_a = 255u - (col & 0xFFu);
            if (inv_a == 0u) continue;

            uint32_t r = (((col >> 24) & 0xFFu) * dim_256 + 128u) >> 8;
            uint32_t g = (((col >> 16) & 0xFFu) * dim_256 + 128u) >> 8;
            uint32_t b = (((col >> 8) & 0xFFu) * dim_256 + 128u) >> 8;
            if (r > 255u) r = 255u;
            if (g > 255u) g = 255u;
            if (b > 255u) b = 255u;

            int src_x0 = 0;
            int src_y0 = 0;
            int dst_x0 = img->dst_x;
            int dst_y0 = img->dst_y;
            int draw_w = img->w;
            int draw_h = img->h;

            if (dst_x0 < 0) {
                src_x0 = -dst_x0;
                draw_w += dst_x0;
                dst_x0 = 0;
            }
            if (dst_y0 < 0) {
                src_y0 = -dst_y0;
                draw_h += dst_y0;
                dst_y0 = 0;
            }
            if (dst_x0 + draw_w > bmp_w) draw_w = bmp_w - dst_x0;
            if (dst_y0 + draw_h > bmp_h) draw_h = bmp_h - dst_y0;
            if (draw_w <= 0 || draw_h <= 0) continue;

            if (dst_x0 < min_x) min_x = dst_x0;
            if (dst_y0 < min_y) min_y = dst_y0;
            if (dst_x0 + draw_w > max_x) max_x = dst_x0 + draw_w;
            if (dst_y0 + draw_h > max_y) max_y = dst_y0 + draw_h;
            any_drawn = 1;

            for (int row = 0; row < draw_h; row++) {
                const uint8_t *src_row = img->bitmap + (size_t) (src_y0 + row) * (size_t) img->stride + src_x0;
                uint8_t *dst_row = pixels + (size_t) (dst_y0 + row) * info.stride + (size_t) dst_x0 * 4u;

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
        }
    }

    AndroidBitmap_unlockPixels(env, bitmap);

    if (!any_drawn) {
        int had_content = ctx->has_content;
        ctx->has_content = 0;
        ctx->last_x0 = ctx->last_y0 = ctx->last_x1 = ctx->last_y1 = 0;
        return had_content ? RENDER_STATUS_CLEARED : RENDER_STATUS_UNCHANGED;
    }

    ctx->has_content = 1;
    ctx->last_x0 = min_x;
    ctx->last_y0 = min_y;
    ctx->last_x1 = max_x;
    ctx->last_y1 = max_y;

    if (jOutDirtyRect) {
        jint rect[4] = {min_x, min_y, max_x, max_y};
        (*env)->SetIntArrayRegion(env, jOutDirtyRect, 0, 4, rect);
    }
    return RENDER_STATUS_RENDERED;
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
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!ctx || !ctx->renderer || !ensure_ass_api()) return RENDER_STATUS_UNCHANGED;

    int want_primary = (renderPrimary == JNI_TRUE && ctx->track != NULL) ? 1 : 0;
    int want_secondary = (ctx->secondary_track != NULL && ctx->secondary_renderer != NULL) ? 1 : 0;
    int mode_changed = (want_primary != ctx->last_render_primary) || (want_secondary != ctx->last_render_secondary);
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
    ASS_Image *head1 = want_primary ? g_ass.ass_render_frame(ctx->renderer, ctx->track, (long long) timeMs, &ch1) : NULL;
    ASS_Image *head2 = want_secondary ? g_ass.ass_render_frame(ctx->secondary_renderer, ctx->secondary_track, (long long) timeMs, &ch2) : NULL;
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
        return (had || ch1 != 0 || ch2 != 0 || forced) ? RENDER_STATUS_CLEARED : RENDER_STATUS_UNCHANGED;
    }

    ASS_Image *heads[2] = {head1, head2};

    /* Count valid images across both renderers and shelf-pack into a single ALPHA_8 atlas. */
    int count = 0;
    int max_img_w = 64;
    for (int layer = 0; layer < 2; layer++) {
        for (ASS_Image *img = heads[layer]; img != NULL; img = img->next) {
            if (img->w <= 0 || img->h <= 0 || !img->bitmap) continue;
            if ((255u - (img->color & 0xFFu)) == 0u) continue;
            count++;
            if (img->w + 2 > max_img_w) max_img_w = img->w + 2;
        }
    }

    if (count == 0) {
        ctx->gl_quad_count = 0;
        int had = ctx->has_content;
        ctx->has_content = 0;
        return had ? RENDER_STATUS_CLEARED : RENDER_STATUS_UNCHANGED;
    }

    if (max_img_w > 4096) {
        /* Single glyph wider than max GLES2 atlas width; fall back to Bitmap path. */
        ctx->force_next_render = 1;
        return -1;
    }

    int atlas_w = next_pow2(max_img_w > 1024 ? max_img_w : 1024);
    if (atlas_w > 4096) atlas_w = 4096;

    /* First pass: compute exact shelf layout height. */
    int cur_x = 1, cur_y = 1, shelf_h = 0;
    for (int layer = 0; layer < 2; layer++) {
        for (ASS_Image *img = heads[layer]; img != NULL; img = img->next) {
            if (img->w <= 0 || img->h <= 0 || !img->bitmap) continue;
            if ((255u - (img->color & 0xFFu)) == 0u) continue;
            int pw = img->w + 1;
            int ph = img->h + 1;
            if (cur_x + pw > atlas_w) {
                cur_x = 1;
                cur_y += shelf_h;
                shelf_h = 0;
            }
            if (cur_x + img->w > atlas_w) {
                ctx->force_next_render = 1;
                return -1;
            }
            cur_x += pw;
            if (ph > shelf_h) shelf_h = ph;
        }
    }
    int atlas_h = next_pow2(cur_y + shelf_h + 1);
    if (atlas_h > 4096) {
        /* Extremely pathological frame; caller should fall back to Bitmap path. */
        ctx->force_next_render = 1;
        return -1;
    }

    if (count > ctx->gl_quads_cap) {
        int next_cap = count < 128 ? 128 : count * 2;
        int *grown = (int *) realloc(ctx->gl_quads, (size_t) next_cap * 7u * sizeof(int));
        if (!grown) {
            ctx->force_next_render = 1;
            return -1;
        }
        ctx->gl_quads = grown;
        ctx->gl_quads_cap = next_cap;
    }
    size_t atlas_bytes = (size_t) atlas_w * (size_t) atlas_h;
    if (atlas_bytes > ctx->gl_atlas_cap) {
        uint8_t *grown = (uint8_t *) realloc(ctx->gl_atlas, atlas_bytes);
        if (!grown) {
            ctx->force_next_render = 1;
            return -1;
        }
        ctx->gl_atlas = grown;
        ctx->gl_atlas_cap = atlas_bytes;
    }
    memset(ctx->gl_atlas, 0, atlas_bytes);

    uint32_t dim_256 = scale_dimmer_256(hdrDimmer);
    cur_x = 1;
    cur_y = 1;
    shelf_h = 0;
    int qi = 0;

    for (int layer = 0; layer < 2; layer++) {
        for (ASS_Image *img = heads[layer]; img != NULL; img = img->next) {
            if (img->w <= 0 || img->h <= 0 || !img->bitmap) continue;
            uint32_t col = img->color;
            uint32_t inv_a = 255u - (col & 0xFFu);
            if (inv_a == 0u) continue;

            int pw = img->w + 1;
            int ph = img->h + 1;
            if (cur_x + pw > atlas_w) {
                cur_x = 1;
                cur_y += shelf_h;
                shelf_h = 0;
            }
            if (cur_y + img->h > atlas_h || cur_x + img->w > atlas_w) break;

            /* Row-by-row copy of exact w bytes (NEVER read past w on last row). */
            for (int row = 0; row < img->h; row++) {
                const uint8_t *src = img->bitmap + (size_t) row * (size_t) img->stride;
                uint8_t *dst = ctx->gl_atlas + (size_t) (cur_y + row) * (size_t) atlas_w + (size_t) cur_x;
                memcpy(dst, src, (size_t) img->w);
            }

            uint32_t r = (((col >> 24) & 0xFFu) * dim_256 + 128u) >> 8;
            uint32_t g = (((col >> 16) & 0xFFu) * dim_256 + 128u) >> 8;
            uint32_t b = (((col >> 8) & 0xFFu) * dim_256 + 128u) >> 8;
            if (r > 255u) r = 255u;
            if (g > 255u) g = 255u;
            if (b > 255u) b = 255u;
            uint32_t packed_rgba = (r << 24) | (g << 16) | (b << 8) | inv_a;

            int *q = ctx->gl_quads + qi * 7;
            q[0] = img->dst_x;
            q[1] = img->dst_y;
            q[2] = img->w;
            q[3] = img->h;
            q[4] = cur_x;
            q[5] = cur_y;
            q[6] = (int) packed_rgba;
            qi++;

            cur_x += pw;
            if (ph > shelf_h) shelf_h = ph;
        }
    }

    ctx->gl_quad_count = qi;
    ctx->gl_atlas_w = atlas_w;
    ctx->gl_atlas_h = atlas_h;
    ctx->has_content = qi > 0 ? 1 : 0;

    if (jOutMeta) {
        jint meta[3] = {qi, atlas_w, atlas_h};
        (*env)->SetIntArrayRegion(env, jOutMeta, 0, 3, meta);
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
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!ctx || !jOutQuads || !dstAtlasBuffer || ctx->gl_quad_count <= 0) return JNI_FALSE;

    jsize q_len = (*env)->GetArrayLength(env, jOutQuads);
    if (q_len < ctx->gl_quad_count * 7) return JNI_FALSE;

    size_t atlas_bytes = (size_t) ctx->gl_atlas_w * (size_t) ctx->gl_atlas_h;
    void *dst = (*env)->GetDirectBufferAddress(env, dstAtlasBuffer);
    jlong cap = (*env)->GetDirectBufferCapacity(env, dstAtlasBuffer);
    if (!dst || cap < (jlong) atlas_bytes) return JNI_FALSE;

    (*env)->SetIntArrayRegion(env, jOutQuads, 0, ctx->gl_quad_count * 7, ctx->gl_quads);
    memcpy(dst, ctx->gl_atlas, atlas_bytes);
    return JNI_TRUE;
}

JNIEXPORT jobjectArray JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeDrainLogs(
    JNIEnv *env, jclass clazz, jlong handle) {
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!ctx) return NULL;

    pthread_mutex_lock(&ctx->log_mu);
    int n = ctx->log_count;
    if (n <= 0) {
        pthread_mutex_unlock(&ctx->log_mu);
        return NULL;
    }
    char copy[LOG_RING_CAPACITY][LOG_MSG_MAX_LEN];
    memcpy(copy, ctx->log_ring, (size_t) n * LOG_MSG_MAX_LEN);
    ctx->log_count = 0;
    pthread_mutex_unlock(&ctx->log_mu);

    jclass ba_cls = (*env)->FindClass(env, "[B");
    if (!ba_cls) return NULL;
    jobjectArray arr = (*env)->NewObjectArray(env, n, ba_cls, NULL);
    (*env)->DeleteLocalRef(env, ba_cls);
    if (!arr) return NULL;
    for (int i = 0; i < n; i++) {
        size_t len = strnlen(copy[i], LOG_MSG_MAX_LEN - 1);
        jbyteArray ba = (*env)->NewByteArray(env, (jsize) len);
        if (ba) {
            if (len > 0) {
                (*env)->SetByteArrayRegion(env, ba, 0, (jsize) len, (const jbyte *) copy[i]);
            }
            (*env)->SetObjectArrayElement(env, arr, i, ba);
            (*env)->DeleteLocalRef(env, ba);
        }
    }
    return arr;
}

JNIEXPORT void JNICALL
Java_io_github_beingnoability_uvuplayer_core_nativebridge_UvuLibAssBridge_nativeDestroy(
    JNIEnv *env, jclass clazz, jlong handle) {
    UvuAssCtx *ctx = (UvuAssCtx *) (intptr_t) handle;
    if (!ctx) return;

    if (ensure_ass_api()) {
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
    free(ctx->pri_font_name);
    free(ctx->sec_font_name);
    free(ctx->gl_quads);
    free(ctx->gl_atlas);
    pthread_mutex_destroy(&ctx->log_mu);
    free(ctx);
}
