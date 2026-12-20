#pragma once

typedef struct {
    char version[32];
} esp_app_desc_t;

static inline const esp_app_desc_t *esp_app_get_description(void)
{
    static const esp_app_desc_t desc = { .version = "0.4.0-host-test" };
    return &desc;
}
