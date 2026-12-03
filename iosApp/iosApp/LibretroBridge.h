#ifndef LIBRETRO_BRIDGE_H
#define LIBRETRO_BRIDGE_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

enum {
    NX_PIXEL_0RGB1555 = 0,
    NX_PIXEL_XRGB8888 = 1,
    NX_PIXEL_RGB565   = 2
};

enum {
    NX_RETRO_DEVICE_JOYPAD = 1,
    NX_RETRO_DEVICE_ANALOG = 5
};

enum {
    NX_RETRO_JOYPAD_B      = 0,
    NX_RETRO_JOYPAD_Y      = 1,
    NX_RETRO_JOYPAD_SELECT = 2,
    NX_RETRO_JOYPAD_START  = 3,
    NX_RETRO_JOYPAD_UP     = 4,
    NX_RETRO_JOYPAD_DOWN   = 5,
    NX_RETRO_JOYPAD_LEFT   = 6,
    NX_RETRO_JOYPAD_RIGHT  = 7,
    NX_RETRO_JOYPAD_A      = 8,
    NX_RETRO_JOYPAD_X      = 9,
    NX_RETRO_JOYPAD_L      = 10,
    NX_RETRO_JOYPAD_R      = 11,
    NX_RETRO_JOYPAD_L2     = 12,
    NX_RETRO_JOYPAD_R2     = 13,
    NX_RETRO_JOYPAD_L3     = 14,
    NX_RETRO_JOYPAD_R3     = 15
};

typedef struct {
    void (*on_video)(const void *data, unsigned width, unsigned height, size_t pitch, int pixel_format, void *ctx);
    size_t (*on_audio_batch)(const int16_t *data, size_t frames, void *ctx);
    int16_t (*on_input_state)(unsigned port, unsigned device, unsigned index, unsigned id, void *ctx);
    void *ctx;
} nx_retro_callbacks_t;

void nx_retro_clear_options(void);
void nx_retro_set_option(const char *key, const char *value);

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
);

void nx_retro_run(void);
void nx_retro_unload(void);

bool nx_retro_save_sram(const char *sram_path);
bool nx_retro_load_sram(const char *sram_path);
bool nx_retro_save_state(const char *state_path);
bool nx_retro_load_state(const char *state_path);

#ifdef __cplusplus
}
#endif

#endif
