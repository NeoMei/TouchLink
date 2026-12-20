#pragma once

#include <stdint.h>

int64_t esp_timer_get_time(void);
void test_shim_advance_time_ms(int64_t delta_ms);
