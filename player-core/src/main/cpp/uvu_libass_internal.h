#ifndef UVU_LIBASS_INTERNAL_H
#define UVU_LIBASS_INTERNAL_H

#include <jni.h>
#include <pthread.h>
#include <stddef.h>
#include <stdint.h>
#include <android/log.h>

#include <ass/ass.h>

#include "uvu_jni_helpers.h"
#include "uvu_libass_core.h"

#define UVU_ASS_LOG_TAG "UvULibAss"
#define UVU_ASS_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, UVU_ASS_LOG_TAG, __VA_ARGS__)
#define UVU_ASS_LOGW(...) __android_log_print(ANDROID_LOG_WARN, UVU_ASS_LOG_TAG, __VA_ARGS__)

#define RENDER_STATUS_UNCHANGED 0
#define RENDER_STATUS_RENDERED 1
#define RENDER_STATUS_CLEARED 2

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

typedef struct {
    int configured;
    int override_mode;
    double font_scale;
    char *font_name;
    double font_size;
    uint32_t primary_color;
    uint32_t outline_color;
    uint32_t back_color;
    int bold;
    double outline;
    double shadow;
    int border_style;
    int margin_v;
    double line_position;
} UvuAssStyleConfig;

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

    /* Cached primary & secondary style overrides. */
    UvuAssStyleConfig pri_style;
    UvuAssStyleConfig sec_style;

    int has_content;
    int last_x0;
    int last_y0;
    int last_x1;
    int last_y1;
    float last_dimmer;
    int last_render_primary;
    int last_render_secondary;
    int force_next_render;

    /* GLES ALPHA_8 atlas staging buffers (shelf-packed). */
    UvuAssAtlasRectIn *gl_pack_in;
    UvuAssAtlasRectOut *gl_pack_out;
    int gl_pack_cap;
    int *gl_quads;
    int gl_quads_cap;
    int gl_quad_count;
    uint8_t *gl_atlas;
    size_t gl_atlas_cap;
    int gl_atlas_w;
    int gl_atlas_h;

    /* Thread-safe warning/error ring buffer drained into AppLogger. */
    pthread_mutex_t log_mu;
    UvuAssLogRing log_ring;
} UvuAssCtx;

extern LibAssApi g_ass;

int uvu_ass_ensure_api(void);
int uvu_ass_replace_cstr(char **slot, const char *new_val);
void uvu_ass_apply_fonts_to_renderer(ASS_Renderer *r, const UvuAssCtx *ctx);
void uvu_ass_apply_geometry_to_renderer(ASS_Renderer *r, const UvuAssCtx *ctx);
void uvu_ass_apply_style_to_renderer(ASS_Renderer *r, const UvuAssStyleConfig *cfg);
ASS_Renderer *uvu_ass_init_renderer(UvuAssCtx *ctx, int is_secondary);
ASS_Renderer *uvu_ass_ensure_secondary_renderer(UvuAssCtx *ctx);
void uvu_ass_destroy_ctx(UvuAssCtx *ctx);

#endif /* UVU_LIBASS_INTERNAL_H */
