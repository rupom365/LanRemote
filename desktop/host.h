#pragma once
#include <stdint.h>
#include <stddef.h>
#ifdef __cplusplus
extern "C" {
#endif
const char *lr_version(void);
const char *lr_addresses(void);
int lr_network(const char *address);
// Routes use lr_network values: 1 is the local network, 2 is Cloudflare Mesh.
// An empty address leaves that route off. tls is 0 for HTTP, 1 for HTTPS, 2 to replace the CA.
// Mesh accepts the password only when meshPassword is set; otherwise it takes paired devices only.
int lr_start(const char *web, const char *lan, const char *mesh, const char *password, const char *keys,
             int width, int height, int input, int audio, int lanTls, int meshTls, int meshPassword);
// While sharing, an empty address closes the route and ends its sessions; an address opens it.
int lr_route(int route, const char *ip, int tls);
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
