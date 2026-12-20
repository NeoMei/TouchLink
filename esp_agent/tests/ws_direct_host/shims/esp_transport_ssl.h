#pragma once

#include "esp_transport.h"

struct ifreq;

static inline esp_transport_handle_t esp_transport_ssl_init(void) { return NULL; }
static inline void esp_transport_ssl_set_keep_alive(esp_transport_handle_t t, esp_transport_keep_alive_t *cfg) { (void)t; (void)cfg; }
static inline void esp_transport_ssl_set_interface_name(esp_transport_handle_t t, struct ifreq *if_name) { (void)t; (void)if_name; }
static inline void esp_transport_ssl_enable_global_ca_store(esp_transport_handle_t t) { (void)t; }
static inline void esp_transport_ssl_set_cert_data(esp_transport_handle_t t, const char *data, int len) { (void)t; (void)data; (void)len; }
static inline void esp_transport_ssl_set_cert_data_der(esp_transport_handle_t t, const char *data, int len) { (void)t; (void)data; (void)len; }
static inline void esp_transport_ssl_set_client_cert_data(esp_transport_handle_t t, const char *data, int len) { (void)t; (void)data; (void)len; }
static inline void esp_transport_ssl_set_client_cert_data_der(esp_transport_handle_t t, const char *data, int len) { (void)t; (void)data; (void)len; }
static inline void esp_transport_ssl_set_client_key_data(esp_transport_handle_t t, const char *data, int len) { (void)t; (void)data; (void)len; }
static inline void esp_transport_ssl_set_client_key_data_der(esp_transport_handle_t t, const char *data, int len) { (void)t; (void)data; (void)len; }
static inline void esp_transport_ssl_crt_bundle_attach(esp_transport_handle_t t, esp_err_t (*crt_bundle_attach)(void *conf)) { (void)t; (void)crt_bundle_attach; }
static inline void esp_transport_ssl_skip_common_name_check(esp_transport_handle_t t) { (void)t; }
static inline void esp_transport_ssl_set_common_name(esp_transport_handle_t t, const char *common_name) { (void)t; (void)common_name; }
