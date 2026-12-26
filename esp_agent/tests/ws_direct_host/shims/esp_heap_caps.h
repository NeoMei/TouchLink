#pragma once

#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>

#define MALLOC_CAP_DEFAULT  (1 << 0)
#define MALLOC_CAP_8BIT     (1 << 2)
#define MALLOC_CAP_DMA      (1 << 3)
#define MALLOC_CAP_SPIRAM   (1 << 10)
#define MALLOC_CAP_INTERNAL (1 << 11)

static inline size_t heap_caps_get_minimum_free_size(uint32_t caps)
{
    (void)caps;
    return 131072;
}

static inline size_t heap_caps_get_largest_free_block(uint32_t caps)
{
    (void)caps;
    return 65536;
}

static inline size_t heap_caps_get_free_size(uint32_t caps)
{
    (void)caps;
    return 7600000;
}

static inline void *heap_caps_malloc_prefer(size_t size, size_t num, ...)
{
    (void)num;
    return malloc(size);
}

static inline void *heap_caps_malloc(size_t size, uint32_t caps)
{
    (void)caps;
    return malloc(size);
}

static inline void *heap_caps_calloc(size_t n, size_t size, uint32_t caps)
{
    (void)caps;
    return calloc(n, size);
}

static inline void heap_caps_free(void *ptr)
{
    free(ptr);
}
