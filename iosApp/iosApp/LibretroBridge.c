#include "LibretroBridge.h"

#include <dlfcn.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define RETRO_ENVIRONMENT_GET_CAN_DUPE            3
#define RETRO_ENVIRONMENT_GET_SYSTEM_DIRECTORY    9
#define RETRO_ENVIRONMENT_SET_PIXEL_FORMAT        10
#define RETRO_ENVIRONMENT_GET_VARIABLE            15
#define RETRO_ENVIRONMENT_SET_VARIABLES           16
#define RETRO_ENVIRONMENT_GET_VARIABLE_UPDATE     17
#define RETRO_ENVIRONMENT_SET_SUPPORT_NO_GAME     18
#define RETRO_ENVIRONMENT_GET_LOG_INTERFACE       27
#define RETRO_ENVIRONMENT_GET_SAVE_DIRECTORY      31
#define RETRO_ENVIRONMENT_SET_SYSTEM_AV_INFO      32
#define RETRO_ENVIRONMENT_SET_GEOMETRY            37
#define RETRO_ENVIRONMENT_GET_LANGUAGE            39
#define RETRO_ENVIRONMENT_GET_AUDIO_VIDEO_ENABLE  47

#define RETRO_MEMORY_SAVE_RAM 0

typedef bool (*retro_environment_t)(unsigned cmd, void *data);
typedef void (*retro_video_refresh_t)(const void *data, unsigned width, unsigned height, size_t pitch);
typedef void (*retro_audio_sample_t)(int16_t left, int16_t right);
typedef size_t (*retro_audio_sample_batch_t)(const int16_t *data, size_t frames);
typedef void (*retro_input_poll_t)(void);
typedef int16_t (*retro_input_state_t)(unsigned port, unsigned device, unsigned index, unsigned id);
typedef void (*retro_log_printf_t)(int level, const char *fmt, ...);

struct retro_log_callback {
    retro_log_printf_t log;
};

struct retro_variable {
    const char *key;
    const char *value;
};

struct retro_game_info {
    const char *path;
    const void *data;
    size_t size;
    const char *meta;
};

struct retro_system_info {
    const char *library_name;
    const char *library_version;
    const char *valid_extensions;
    bool need_fullpath;
    bool block_extract;
};

struct retro_game_geometry {
    unsigned base_width;
    unsigned base_height;
    unsigned max_width;
    unsigned max_height;
    float aspect_ratio;
};

struct retro_system_timing {
    double fps;
    double sample_rate;
};

struct retro_system_av_info {
    struct retro_game_geometry geometry;
    struct retro_system_timing timing;
};

typedef void (*fn_retro_init)(void);
typedef void (*fn_retro_deinit)(void);
typedef void (*fn_retro_set_environment)(retro_environment_t);
typedef void (*fn_retro_set_video_refresh)(retro_video_refresh_t);
typedef void (*fn_retro_set_audio_sample)(retro_audio_sample_t);
typedef void (*fn_retro_set_audio_sample_batch)(retro_audio_sample_batch_t);
typedef void (*fn_retro_set_input_poll)(retro_input_poll_t);
typedef void (*fn_retro_set_input_state)(retro_input_state_t);
typedef void (*fn_retro_get_system_info)(struct retro_system_info *info);
typedef void (*fn_retro_get_system_av_info)(struct retro_system_av_info *info);
typedef bool (*fn_retro_load_game)(const struct retro_game_info *game);
typedef void (*fn_retro_unload_game)(void);
typedef void (*fn_retro_run)(void);
typedef size_t (*fn_retro_serialize_size)(void);
typedef bool (*fn_retro_serialize)(void *data, size_t size);
typedef bool (*fn_retro_unserialize)(const void *data, size_t size);
typedef void *(*fn_retro_get_memory_data)(unsigned id);
typedef size_t (*fn_retro_get_memory_size)(unsigned id);

#define MAX_OPTIONS 128

typedef struct {
    char *key;
    char *value;
} nx_option_t;

static nx_option_t g_options[MAX_OPTIONS];
static size_t g_option_count = 0;

static void *g_dl = NULL;
static nx_retro_callbacks_t g_cb = {0};
static int g_pixel_format = NX_PIXEL_0RGB1555;
static char g_system_dir[1024] = {0};
static char g_saves_dir[1024] = {0};
static void *g_rom_buf = NULL;
static bool g_game_loaded = false;
static bool g_core_inited = false;

static fn_retro_init p_init = NULL;
static fn_retro_deinit p_deinit = NULL;
static fn_retro_set_environment p_set_env = NULL;
static fn_retro_set_video_refresh p_set_video = NULL;
static fn_retro_set_audio_sample p_set_audio = NULL;
static fn_retro_set_audio_sample_batch p_set_audio_batch = NULL;
static fn_retro_set_input_poll p_set_input_poll = NULL;
static fn_retro_set_input_state p_set_input_state = NULL;
static fn_retro_get_system_info p_get_sys_info = NULL;
static fn_retro_get_system_av_info p_get_av_info = NULL;
static fn_retro_load_game p_load_game = NULL;
static fn_retro_unload_game p_unload_game = NULL;
static fn_retro_run p_run = NULL;
static fn_retro_serialize_size p_serialize_size = NULL;
static fn_retro_serialize p_serialize = NULL;
static fn_retro_unserialize p_unserialize = NULL;
static fn_retro_get_memory_data p_get_mem_data = NULL;
static fn_retro_get_memory_size p_get_mem_size = NULL;

static void retro_log_cb(int level, const char *fmt, ...) {
    (void)level;
    va_list ap;
    va_start(ap, fmt);
    vfprintf(stderr, fmt, ap);
    va_end(ap);
}

static bool retro_env_cb(unsigned cmd, void *data) {
    switch (cmd) {
        case RETRO_ENVIRONMENT_GET_CAN_DUPE:
            if (data) *(bool *)data = true;
            return true;
        case RETRO_ENVIRONMENT_SET_PIXEL_FORMAT:
            if (data) g_pixel_format = *(const int *)data;
            return true;
        case RETRO_ENVIRONMENT_GET_SYSTEM_DIRECTORY:
            if (data) *(const char **)data = g_system_dir;
            return true;
        case RETRO_ENVIRONMENT_GET_SAVE_DIRECTORY:
            if (data) *(const char **)data = g_saves_dir;
            return true;
        case RETRO_ENVIRONMENT_GET_LOG_INTERFACE:
            if (data) ((struct retro_log_callback *)data)->log = retro_log_cb;
            return true;
        case RETRO_ENVIRONMENT_GET_VARIABLE: {
            struct retro_variable *var = (struct retro_variable *)data;
            if (!var || !var->key) return false;
            for (size_t i = 0; i < g_option_count; i++) {
                if (strcmp(g_options[i].key, var->key) == 0) {
                    var->value = g_options[i].value;
                    return true;
                }
            }
            var->value = NULL;
            return false;
        }
        case RETRO_ENVIRONMENT_GET_VARIABLE_UPDATE:
            if (data) *(bool *)data = false;
            return true;
        case RETRO_ENVIRONMENT_SET_VARIABLES:
        case RETRO_ENVIRONMENT_SET_SUPPORT_NO_GAME:
        case RETRO_ENVIRONMENT_SET_GEOMETRY:
        case RETRO_ENVIRONMENT_SET_SYSTEM_AV_INFO:
            return true;
        case RETRO_ENVIRONMENT_GET_LANGUAGE:
            if (data) *(unsigned *)data = 0;
            return true;
        case RETRO_ENVIRONMENT_GET_AUDIO_VIDEO_ENABLE:
            if (data) *(int *)data = 3;
            return true;
        default:
            return false;
    }
}

static void retro_video_cb(const void *data, unsigned width, unsigned height, size_t pitch) {
    if (data && g_cb.on_video) {
        g_cb.on_video(data, width, height, pitch, g_pixel_format, g_cb.ctx);
    }
}

static void retro_audio_cb(int16_t left, int16_t right) {
    if (g_cb.on_audio_batch) {
        int16_t buf[2] = { left, right };
        g_cb.on_audio_batch(buf, 1, g_cb.ctx);
    }
}

static size_t retro_audio_batch_cb(const int16_t *data, size_t frames) {
    if (data && frames > 0 && g_cb.on_audio_batch) {
        return g_cb.on_audio_batch(data, frames, g_cb.ctx);
    }
    return frames;
}

static void retro_input_poll_cb(void) {
}

static int16_t retro_input_state_cb(unsigned port, unsigned device, unsigned index, unsigned id) {
    if (g_cb.on_input_state) {
        return g_cb.on_input_state(port, device, index, id, g_cb.ctx);
    }
    return 0;
}

void nx_retro_clear_options(void) {
    for (size_t i = 0; i < g_option_count; i++) {
        free(g_options[i].key);
        free(g_options[i].value);
    }
    g_option_count = 0;
}

void nx_retro_set_option(const char *key, const char *value) {
    if (!key || !value || g_option_count >= MAX_OPTIONS) return;
    g_options[g_option_count].key = strdup(key);
    g_options[g_option_count].value = strdup(value);
    g_option_count++;
}

static void set_err(char *buf, size_t len, const char *msg) {
    if (buf && len > 0) {
        snprintf(buf, len, "%s", msg ? msg : "Unknown error");
    }
}

bool nx_retro_load(
    const char *core_path,
    const char *rom_path,
    const char *system_dir,
    const char *saves_dir,
    const nx_retro_callbacks_t *callbacks,
    double *out_fps,
    double *out_sample_rate,
    char *err_buf,
    size_t err_buf_len
) {
    nx_retro_unload();

    if (!core_path || !rom_path || !callbacks) {
        set_err(err_buf, err_buf_len, "Invalid core/rom path");
        return false;
    }

    g_cb = *callbacks;
    g_pixel_format = NX_PIXEL_0RGB1555;
    snprintf(g_system_dir, sizeof(g_system_dir), "%s", system_dir ? system_dir : "");
    snprintf(g_saves_dir, sizeof(g_saves_dir), "%s", saves_dir ? saves_dir : "");

    g_dl = dlopen(core_path, RTLD_NOW | RTLD_LOCAL);
    if (!g_dl) {
        set_err(err_buf, err_buf_len, dlerror());
        return false;
    }

    #define LOAD_SYM(var, name) do { \
        var = dlsym(g_dl, name); \
        if (!var) { set_err(err_buf, err_buf_len, "Missing symbol: " name); nx_retro_unload(); return false; } \
    } while (0)

    LOAD_SYM(p_init, "retro_init");
    LOAD_SYM(p_deinit, "retro_deinit");
    LOAD_SYM(p_set_env, "retro_set_environment");
    LOAD_SYM(p_set_video, "retro_set_video_refresh");
    LOAD_SYM(p_set_audio, "retro_set_audio_sample");
    LOAD_SYM(p_set_audio_batch, "retro_set_audio_sample_batch");
    LOAD_SYM(p_set_input_poll, "retro_set_input_poll");
    LOAD_SYM(p_set_input_state, "retro_set_input_state");
    LOAD_SYM(p_get_sys_info, "retro_get_system_info");
    LOAD_SYM(p_get_av_info, "retro_get_system_av_info");
    LOAD_SYM(p_load_game, "retro_load_game");
    LOAD_SYM(p_unload_game, "retro_unload_game");
    LOAD_SYM(p_run, "retro_run");
    p_serialize_size = (fn_retro_serialize_size)dlsym(g_dl, "retro_serialize_size");
    p_serialize = (fn_retro_serialize)dlsym(g_dl, "retro_serialize");
    p_unserialize = (fn_retro_unserialize)dlsym(g_dl, "retro_unserialize");
    p_get_mem_data = (fn_retro_get_memory_data)dlsym(g_dl, "retro_get_memory_data");
    p_get_mem_size = (fn_retro_get_memory_size)dlsym(g_dl, "retro_get_memory_size");

    #undef LOAD_SYM

    p_set_env(retro_env_cb);
    p_set_video(retro_video_cb);
    p_set_audio(retro_audio_cb);
    p_set_audio_batch(retro_audio_batch_cb);
    p_set_input_poll(retro_input_poll_cb);
    p_set_input_state(retro_input_state_cb);

    p_init();
    g_core_inited = true;

    struct retro_system_info sys_info = {0};
    p_get_sys_info(&sys_info);

    struct retro_game_info game_info = {0};
    game_info.path = rom_path;

    if (!sys_info.need_fullpath) {
        FILE *f = fopen(rom_path, "rb");
        if (!f) {
            set_err(err_buf, err_buf_len, "Failed to open ROM file");
            nx_retro_unload();
            return false;
        }
        fseek(f, 0, SEEK_END);
        long sz = ftell(f);
        fseek(f, 0, SEEK_SET);
        if (sz > 0) {
            g_rom_buf = malloc((size_t)sz);
            if (!g_rom_buf || fread(g_rom_buf, 1, (size_t)sz, f) != (size_t)sz) {
                fclose(f);
                set_err(err_buf, err_buf_len, "Failed to read ROM file");
                nx_retro_unload();
                return false;
            }
            game_info.data = g_rom_buf;
            game_info.size = (size_t)sz;
        }
        fclose(f);
    }

    if (!p_load_game(&game_info)) {
        set_err(err_buf, err_buf_len, "retro_load_game returned false");
        nx_retro_unload();
        return false;
    }
    g_game_loaded = true;

    struct retro_system_av_info av_info = {0};
    p_get_av_info(&av_info);
    if (out_fps) *out_fps = av_info.timing.fps > 1.0 ? av_info.timing.fps : 60.0;
    if (out_sample_rate) *out_sample_rate = av_info.timing.sample_rate > 100.0 ? av_info.timing.sample_rate : 44100.0;

    return true;
}

void nx_retro_run(void) {
    if (g_game_loaded && p_run) {
        p_run();
    }
}

void nx_retro_unload(void) {
    if (g_game_loaded && p_unload_game) {
        p_unload_game();
    }
    g_game_loaded = false;

    if (g_core_inited && p_deinit) {
        p_deinit();
    }
    g_core_inited = false;

    if (g_rom_buf) {
        free(g_rom_buf);
        g_rom_buf = NULL;
    }

    if (g_dl) {
        dlclose(g_dl);
        g_dl = NULL;
    }

    memset(&g_cb, 0, sizeof(g_cb));
    p_init = NULL;
    p_deinit = NULL;
    p_set_env = NULL;
    p_set_video = NULL;
    p_set_audio = NULL;
    p_set_audio_batch = NULL;
    p_set_input_poll = NULL;
    p_set_input_state = NULL;
    p_get_sys_info = NULL;
    p_get_av_info = NULL;
    p_load_game = NULL;
    p_unload_game = NULL;
    p_run = NULL;
    p_serialize_size = NULL;
    p_serialize = NULL;
    p_unserialize = NULL;
    p_get_mem_data = NULL;
    p_get_mem_size = NULL;
}

bool nx_retro_save_sram(const char *sram_path) {
    if (!g_game_loaded || !p_get_mem_data || !p_get_mem_size || !sram_path) return false;
    size_t sz = p_get_mem_size(RETRO_MEMORY_SAVE_RAM);
    void *ptr = p_get_mem_data(RETRO_MEMORY_SAVE_RAM);
    if (!ptr || sz == 0) return false;
    FILE *f = fopen(sram_path, "wb");
    if (!f) return false;
    size_t written = fwrite(ptr, 1, sz, f);
    fclose(f);
    return written == sz;
}

bool nx_retro_load_sram(const char *sram_path) {
    if (!g_game_loaded || !p_get_mem_data || !p_get_mem_size || !sram_path) return false;
    size_t sz = p_get_mem_size(RETRO_MEMORY_SAVE_RAM);
    void *ptr = p_get_mem_data(RETRO_MEMORY_SAVE_RAM);
    if (!ptr || sz == 0) return false;
    FILE *f = fopen(sram_path, "rb");
    if (!f) return false;
    size_t read_sz = fread(ptr, 1, sz, f);
    fclose(f);
    return read_sz > 0;
}

bool nx_retro_save_state(const char *state_path) {
    if (!g_game_loaded || !p_serialize_size || !p_serialize || !state_path) return false;
    size_t sz = p_serialize_size();
    if (sz == 0) return false;
    void *buf = malloc(sz);
    if (!buf) return false;
    bool ok = p_serialize(buf, sz);
    if (ok) {
        FILE *f = fopen(state_path, "wb");
        if (f) {
            ok = fwrite(buf, 1, sz, f) == sz;
            fclose(f);
        } else {
            ok = false;
        }
    }
    free(buf);
    return ok;
}

bool nx_retro_load_state(const char *state_path) {
    if (!g_game_loaded || !p_unserialize || !state_path) return false;
    FILE *f = fopen(state_path, "rb");
    if (!f) return false;
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (sz <= 0) {
        fclose(f);
        return false;
    }
    void *buf = malloc((size_t)sz);
    if (!buf) {
        fclose(f);
        return false;
    }
    bool ok = fread(buf, 1, (size_t)sz, f) == (size_t)sz && p_unserialize(buf, (size_t)sz);
    fclose(f);
    free(buf);
    return ok;
}
