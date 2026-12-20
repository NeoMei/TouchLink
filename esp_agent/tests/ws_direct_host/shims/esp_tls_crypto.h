#pragma once

#include <stddef.h>

int esp_crypto_sha1(const unsigned char *input, size_t ilen, unsigned char output[20]);
int esp_crypto_base64_encode(unsigned char *dst, size_t dlen, size_t *olen, const unsigned char *src, size_t slen);
