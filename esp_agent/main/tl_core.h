#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "cJSON.h"

#ifdef __cplusplus
extern "C" {
#endif

/**
 * Hardware-independent TouchLink core utilities:
 *  1. Bounded defensive JSON & RPC parsing (stack-safe depth/NUL/duplicate-key guards)
 *  2. Zero-false-positive fast-path emergency stop command detection
 *  3. Smart Wi-Fi candidate selection with DHCP grace window & failure cooldowns
 *  4. Minimum-jerk HID trajectory & coordinate clamping helpers
 *  5. USB screen mirror wire protocol (RGB565 RLE, COBS, LVM1 chunk framing + CRC32)
 *
 * Compiled into both ESP-IDF firmware and host ASan/UBSan unit tests.
 */

#define TL_MAX_JSON_BYTES        16384U
#define TL_MAX_JSON_DEPTH        32U

#define TL_MIRROR_ROWS_PER_STRIPE 16U
#define TL_MIRROR_CHUNK_BYTES     768U
#define TL_MIRROR_HEADER_BYTES    24U

typedef enum {
    TL_JSON_OK = 0,
    TL_JSON_ERR_ARG,
    TL_JSON_ERR_LIMIT,
    TL_JSON_ERR_SYNTAX,
} tl_json_err_t;

typedef enum {
    TL_OS_ANDROID = 0,
    TL_OS_IOS = 1,
} tl_os_mode_t;

typedef struct {
    int8_t rssi;            /* <= -127 means AP not visible */
    uint32_t last_used;     /* higher = more recently connected */
    int64_t retry_after_us; /* > now_us means cooling down after failure */
} tl_wifi_candidate_t;

/**
 * Parse a JSON object with pre-parse recursion depth, NUL (\0 and \u0000),
 * control-character, and trailing-byte validation so malformed frames can never
 * overflow small FreeRTOS task stacks inside cJSON.
 */
tl_json_err_t tl_json_parse_bounded(const char *json, size_t len, size_t max_bytes, cJSON **out_root);

/**
 * Return object member matching `name`, or NULL if missing OR duplicated.
 * Rejects duplicate ambiguous discriminator keys ("method", "cmd", "id", "type").
 */
const cJSON *tl_json_unique_field(const cJSON *object, const char *name);
const char *tl_json_unique_string(const cJSON *object, const char *name);

/**
 * Allocation-free fast-path emergency stop detector (<5ms path).
 * Matches shorthand "stop" or top-level JSON {"cmd":"stop"}, {"method":"task.cancel"},
 * {"method":"emergency.stop"} without false-triggering on nested text payloads
 * such as {"cmd":"text","s":"stop"} or {"action":{"text":"\"task.cancel\""}}.
 */
bool tl_is_stop_command(const char *s, size_t len);

/**
 * Detect a 2-byte BLE CCCD write ({0x00..0x03, 0x00}) that landed on NUS RX
 * because a bonded central reused a stale cached GATT handle table after a
 * firmware GATT layout update.
 */
bool tl_ble_is_stale_cccd_payload(const uint8_t *data, size_t len);

/**
 * Validate and left-trim a raw command buffer before feeding cmd_engine.
 * Rejects empty/whitespace-only frames, embedded NUL bytes, and non-whitespace
 * ASCII control characters (0x00..0x08, 0x0B..0x0C, 0x0E..0x1F, 0x7F), while
 * preserving valid UTF-8 multibyte text (>= 0x80). Sets `*out_is_noise = true`
 * and returns NULL when the frame should be dropped as non-command noise.
 */
const char *tl_cmd_sanitize_payload(const char *raw, size_t len, bool *out_is_noise);

/**
 * Returns true while an associated STA should keep waiting for DHCP assignment
 * rather than being torn down by the association timeout watchdog.
 */
bool tl_wifi_waiting_for_dhcp(int64_t now_us, int64_t associated_at_us, int64_t grace_us);

/**
 * Select best saved Wi-Fi candidate index (or -1 if none eligible).
 * Skips invisible APs (rssi <= -127) and cooling-down APs (retry_after_us > now_us).
 * Prefers stronger RSSI, breaking ties within 6 dB by higher `last_used` sequence.
 */
int tl_wifi_select_candidate(const tl_wifi_candidate_t *cands, size_t count, int64_t now_us);

/* ---------- Trajectory, Cross-OS HID & Coordinate Math ---------- */
int tl_clamp_int(int v, int lo, int hi);
uint16_t tl_clamp_abs(int32_t v);
uint16_t tl_norm_to_abs(int norm_0_1000);
float tl_minimum_jerk(float u);

/**
 * Compute finger end-dwell duration (in ms) before lifting at the end of a swipe
 * so mobile list views (Android VelocityTracker / iOS UIScrollView) brake cleanly
 * without inertial fling overshoot when `precise == true`.
 */
int tl_swipe_brake_hold_ms(bool precise, int requested_hold_ms);

/** Parse target OS profile ("ios" / "iphone" / "ipad" -> TL_OS_IOS, "android" -> TL_OS_ANDROID). */
tl_os_mode_t tl_parse_os_mode(const char *raw, tl_os_mode_t fallback);

/** Return wire string ("ios" or "android") for `os_mode`. */
const char *tl_os_mode_name(tl_os_mode_t os_mode);

/**
 * Map named system/media action to 16-bit HID Consumer Control usage (Page 0x0C).
 * On iOS, "home" maps to Consumer Menu (0x0040), whereas on Android "home" maps to AC Home (0x0223).
 */
uint16_t tl_consumer_usage_for_action(const char *act, tl_os_mode_t os_mode);

/**
 * Map named cross-OS keyboard shortcut ("paste", "copy", "cut", "select_all", "spotlight", "app_switcher")
 * to HID modifier mask + keycode (uses Left GUI / Command 0x08 on iOS vs Left Ctrl 0x01 on Android).
 */
bool tl_hid_shortcut_for_action(const char *act, tl_os_mode_t os_mode, uint8_t *out_mod, uint8_t *out_code);

/* ---------- USB Screen Mirror Wire Codec (LVM1 + RLE + COBS + CRC32) ---------- */
uint32_t tl_crc32_le(uint32_t init_crc, const uint8_t *data, size_t len);

/**
 * Little-endian RGB565 run-length encoder: emits (uint16 count, uint16 pixel) pairs.
 * Returns 0 when raw pixels are smaller or equal (never exceeds `capacity` or `byte_len - 1`).
 */
size_t tl_mirror_rle_rgb565(const uint8_t *pixels, size_t byte_len, uint8_t *out, size_t capacity);

/**
 * COBS encode `data[0..len)` into `out` (without leading/trailing 0x00 delimiters).
 * Caller must reserve at least `len + len / 254 + 2` bytes. Returns encoded length.
 */
size_t tl_mirror_cobs_encode(const uint8_t *data, size_t len, uint8_t *out);

/**
 * Frame one LVM1 chunk (24-byte header + payload slice + 4-byte CRC32, wrapped in
 * 0x00 ... 0x00 COBS delimiters). Returns wire frame length, or 0 on invalid bounds.
 */
size_t tl_mirror_frame_chunk(uint32_t seq_id,
                             uint16_t screen_w,
                             uint16_t screen_h,
                             uint16_t stripe_y,
                             uint16_t stripe_rows,
                             bool rle_encoded,
                             uint16_t stripe_total_bytes,
                             uint16_t chunk_offset,
                             const uint8_t *chunk_data,
                             uint16_t chunk_len,
                             uint8_t *out_wire,
                             size_t out_capacity);

#ifdef __cplusplus
}
#endif
