#pragma once

#include <stdint.h>
#include "esp_err.h"

#define ESP_ERR_ESP_TLS_BASE                    0x8000
#define ESP_ERR_ESP_TLS_TCP_CLOSED_FIN          (ESP_ERR_ESP_TLS_BASE + 0x0b)
#define ESP_ERR_ESP_TLS_CONNECTION_TIMEOUT      (ESP_ERR_ESP_TLS_BASE + 0x06)
#define ESP_ERR_ESP_TLS_FAILED_CONNECT_TO_HOST  (ESP_ERR_ESP_TLS_BASE + 0x07)

typedef enum {
    ESP_TLS_ERR_TYPE_NONE = 0,
    ESP_TLS_ERR_TYPE_ESP,
    ESP_TLS_ERR_TYPE_MBEDTLS,
    ESP_TLS_ERR_TYPE_SYSTEM,
} esp_tls_error_type_t;

struct esp_tls_last_error {
    esp_err_t last_error;
    int esp_tls_error_code;
    int esp_tls_flags;
};

typedef struct esp_tls_last_error esp_tls_last_error_t;
typedef struct esp_tls_last_error *esp_tls_error_handle_t;

static inline esp_err_t esp_tls_get_and_clear_last_error(esp_tls_error_handle_t h, int *esp_tls_code, int *esp_tls_flags)
{
    if (!h) {
        if (esp_tls_code) *esp_tls_code = 0;
        if (esp_tls_flags) *esp_tls_flags = 0;
        return ESP_OK;
    }
    esp_err_t last = h->last_error;
    if (esp_tls_code) *esp_tls_code = h->esp_tls_error_code;
    if (esp_tls_flags) *esp_tls_flags = h->esp_tls_flags;
    h->last_error = ESP_OK;
    h->esp_tls_error_code = 0;
    h->esp_tls_flags = 0;
    return last;
}

static inline esp_err_t esp_tls_get_and_clear_error_type(esp_tls_error_handle_t h, esp_tls_error_type_t type, int *code)
{
    (void)h;
    (void)type;
    if (code) *code = 0;
    return ESP_FAIL;
}
