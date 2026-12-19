#pragma once
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
typedef struct {
    unsigned char ca[1024], cert[1024], key[256], fingerprint[32];
    int ca_len, cert_len, key_len;
} lr_identity;
int lr_issue(lr_identity *id, const unsigned char *ipv4, int count);
int lr_tls_begin(uintptr_t fd, const lr_identity *id);
int lr_tls_read(uintptr_t fd, char *data, int len);
int lr_tls_write(uintptr_t fd, const char *data, int len);
void lr_tls_end(void);
#ifdef __cplusplus
}
#endif
