#pragma once
#include <stdint.h>
#include <stddef.h>
#ifdef __cplusplus
extern "C" {
#endif
const char *lr_version(void);
const char *lr_addresses(void);
int lr_network(const char *address);
int lr_start(const char *web, const char *ip, const char *password, const char *keys,
             int width, int height, int input, int audio, int tls);
void lr_stop(void);
const char *lr_state(const char *keys);
int lr_command(const char *keys, const char *action, const char *code);
const char *lr_next_input(void);
void lr_video(const uint8_t *frame, size_t size, int keyframe, int avcc,
              const uint8_t *sps, size_t spsSize, const uint8_t *pps, size_t ppsSize);
void lr_audio(const float *interleaved, size_t samples);
#ifdef __cplusplus
}
#endif
