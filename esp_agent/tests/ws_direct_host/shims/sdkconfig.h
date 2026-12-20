#pragma once

#define CONFIG_WS_TRANSPORT 1
#define CONFIG_WS_BUFFER_SIZE 1024
#define CONFIG_MBEDTLS_CERTIFICATE_BUNDLE 1

#include <net/if.h>
#include <stdlib.h>
#include <sys/types.h>

#ifndef ESP_STATIC_ANALYZER_CHECK
#define ESP_STATIC_ANALYZER_CHECK(cond, ret) do { (void)(cond); } while (0)
#endif

static inline ssize_t getrandom(void *buf, size_t buflen, unsigned int flags)
{
    (void)flags;
    arc4random_buf(buf, buflen);
    return (ssize_t)buflen;
}
