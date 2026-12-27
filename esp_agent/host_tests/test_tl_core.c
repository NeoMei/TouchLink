#include "tl_core.h"

#include <assert.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static void test_bounded_json_parser(void)
{
    cJSON *root = NULL;
    const char *ok_msg = "{\"jsonrpc\":\"2.0\",\"id\":\"req_1\",\"method\":\"action.exec\",\"params\":{\"type\":\"esp_tap\",\"x\":500,\"y\":500}}";
    assert(tl_json_parse_bounded(ok_msg, strlen(ok_msg), TL_MAX_JSON_BYTES, &root) == TL_JSON_OK);
    assert(root != NULL);
    assert(strcmp(tl_json_unique_string(root, "method"), "action.exec") == 0);
    assert(strcmp(tl_json_unique_string(root, "id"), "req_1") == 0);
    cJSON_Delete(root);

    /* Reject duplicate discriminator keys */
    const char *dup_method = "{\"id\":\"1\",\"method\":\"observe.snapshot\",\"method\":\"action.exec\"}";
    assert(tl_json_parse_bounded(dup_method, strlen(dup_method), TL_MAX_JSON_BYTES, &root) == TL_JSON_OK);
    assert(tl_json_unique_field(root, "method") == NULL);
    assert(tl_json_unique_string(root, "method") == NULL);
    cJSON_Delete(root);

    /* Reject depth > 32 before cJSON recurses */
    char deep[256];
    size_t pos = 0;
    for (int i = 0; i < 33; i++) {
        deep[pos++] = '{';
        deep[pos++] = '"';
        deep[pos++] = 'a';
        deep[pos++] = '"';
        deep[pos++] = ':';
    }
    deep[pos++] = '1';
    for (int i = 0; i < 33; i++) {
        deep[pos++] = '}';
    }
    assert(tl_json_parse_bounded(deep, pos, TL_MAX_JSON_BYTES, &root) == TL_JSON_ERR_LIMIT);
    assert(root == NULL);

    /* Depth == 32 is accepted */
    pos = 0;
    for (int i = 0; i < 32; i++) {
        deep[pos++] = '{';
        deep[pos++] = '"';
        deep[pos++] = 'a';
        deep[pos++] = '"';
        deep[pos++] = ':';
    }
    deep[pos++] = '1';
    for (int i = 0; i < 32; i++) {
        deep[pos++] = '}';
    }
    assert(tl_json_parse_bounded(deep, pos, TL_MAX_JSON_BYTES, &root) == TL_JSON_OK);
    cJSON_Delete(root);

    /* Reject \u0000 NUL-truncation attack, embedded NUL, mismatched brackets, trailing garbage, non-object */
    const char *nul_esc = "{\"cmd\":\"ping\\u0000evil\"}";
    assert(tl_json_parse_bounded(nul_esc, strlen(nul_esc), TL_MAX_JSON_BYTES, &root) == TL_JSON_ERR_SYNTAX);

    const char raw_nul[] = {'{', '"', 'a', '"', ':', '"', 'b', '\0', '"', '}'};
    assert(tl_json_parse_bounded(raw_nul, sizeof(raw_nul), TL_MAX_JSON_BYTES, &root) == TL_JSON_ERR_SYNTAX);

    const char *mismatch = "{\"a\":[1,2}}";
    assert(tl_json_parse_bounded(mismatch, strlen(mismatch), TL_MAX_JSON_BYTES, &root) == TL_JSON_ERR_SYNTAX);

    const char *trailing = "{\"cmd\":\"ping\"} extra";
    assert(tl_json_parse_bounded(trailing, strlen(trailing), TL_MAX_JSON_BYTES, &root) == TL_JSON_ERR_SYNTAX);

    const char *arr_root = "[1, 2, 3]";
    assert(tl_json_parse_bounded(arr_root, strlen(arr_root), TL_MAX_JSON_BYTES, &root) == TL_JSON_ERR_SYNTAX);

    /* Reject size > max_bytes */
    assert(tl_json_parse_bounded(ok_msg, strlen(ok_msg), 16, &root) == TL_JSON_ERR_LIMIT);
}

static void test_fast_path_stop_detector(void)
{
    /* True stop / cancel commands */
    assert(tl_is_stop_command("stop", 4));
    assert(tl_is_stop_command("  stop\r\n", 8));
    const char *s1 = "{\"cmd\":\"stop\"}";
    assert(tl_is_stop_command(s1, strlen(s1)));
    const char *s2 = "{\"id\":\"99\", \"cmd\" : \"stop\" }";
    assert(tl_is_stop_command(s2, strlen(s2)));
    const char *s3 = "{\"jsonrpc\":\"2.0\",\"id\":\"rpc_1\",\"method\":\"task.cancel\",\"params\":{}}";
    assert(tl_is_stop_command(s3, strlen(s3)));
    const char *s4 = "{\"jsonrpc\":\"2.0\",\"id\":\"rpc_2\",\"method\":\"emergency.stop\"}";
    assert(tl_is_stop_command(s4, strlen(s4)));

    /* Must NEVER false-trigger when "stop" or "task.cancel" appears inside nested payloads! */
    const char *f1 = "{\"cmd\":\"text\",\"s\":\"stop\"}";
    assert(!tl_is_stop_command(f1, strlen(f1)));
    const char *f2 = "{\"cmd\":\"text\",\"s\":\"{\\\"cmd\\\":\\\"stop\\\"}\"}";
    assert(!tl_is_stop_command(f2, strlen(f2)));
    const char *f3 = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"action.exec\",\"params\":{\"type\":\"esp_text\",\"text\":\"\\\"task.cancel\\\"\"}}";
    assert(!tl_is_stop_command(f3, strlen(f3)));
    const char *f4 = "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"method\":\"action.batch\",\"steps\":[{\"method\":\"emergency.stop\"}]}";
    assert(!tl_is_stop_command(f4, strlen(f4)));

    /* Ambiguous duplicate keys fail closed */
    const char *dup1 = "{\"cmd\":\"stop\",\"cmd\":\"ping\"}";
    assert(!tl_is_stop_command(dup1, strlen(dup1)));
    const char *dup2 = "{\"cmd\":\"stop\",\"method\":\"action.exec\"}";
    assert(!tl_is_stop_command(dup2, strlen(dup2)));
}

static void test_wifi_selection_and_dhcp_grace(void)
{
    const int64_t grace = 18000000LL;
    assert(!tl_wifi_waiting_for_dhcp(10000000LL, 0, grace));
    assert(tl_wifi_waiting_for_dhcp(15000000LL, 10000000LL, grace));
    assert(tl_wifi_waiting_for_dhcp(27999999LL, 10000000LL, grace));
    assert(!tl_wifi_waiting_for_dhcp(28000000LL, 10000000LL, grace));

    const int64_t now = 50000000LL;
    tl_wifi_candidate_t cands[4] = {
        { .rssi = -42, .last_used = 10, .retry_after_us = now + 15000000LL }, /* strongest, but cooling down! */
        { .rssi = -58, .last_used = 5,  .retry_after_us = 0 },                /* eligible */
        { .rssi = -62, .last_used = 9,  .retry_after_us = 0 },                /* within 6 dB of #1 -> MRU wins! */
        { .rssi = -127,.last_used = 99, .retry_after_us = 0 },                /* not visible */
    };
    assert(tl_wifi_select_candidate(cands, 4, now) == 2);

    /* Once cooldown expires, the -42 dBm (>6 dB stronger) AP wins */
    assert(tl_wifi_select_candidate(cands, 4, now + 20000000LL) == 0);
}

static void test_trajectory_and_coords(void)
{
    assert(tl_norm_to_abs(-50) == 0);
    assert(tl_norm_to_abs(0) == 0);
    assert(tl_norm_to_abs(1000) == 32767);
    assert(tl_norm_to_abs(1500) == 32767);
    assert(tl_clamp_abs(-1) == 0);
    assert(tl_clamp_abs(40000) == 32767);

    assert(tl_minimum_jerk(-0.2f) == 0.0f);
    assert(tl_minimum_jerk(0.0f) == 0.0f);
    assert(fabsf(tl_minimum_jerk(0.5f) - 0.5f) < 1e-6f);
    assert(tl_minimum_jerk(1.0f) == 1.0f);
    assert(tl_minimum_jerk(1.3f) == 1.0f);

    float prev = 0.0f;
    for (int i = 1; i <= 100; i++) {
        float cur = tl_minimum_jerk((float)i / 100.0f);
        assert(cur >= prev);
        prev = cur;
    }
}

static size_t cobs_decode_ref(const uint8_t *in, size_t len, uint8_t *out)
{
    size_t r = 0, w = 0;
    while (r < len) {
        uint8_t code = in[r++];
        assert(code > 0 && r + code - 1 <= len);
        for (uint8_t k = 1; k < code; k++) {
            out[w++] = in[r++];
        }
        if (code != 255 && r < len) {
            out[w++] = 0;
        }
    }
    return w;
}

static void test_mirror_wire_codec(void)
{
    /* 1. Solid RGB565 stripe (240 x 16 x 2 = 7680 B) compresses to 4 bytes */
    uint8_t solid[240 * 16 * 2];
    for (size_t i = 0; i < sizeof(solid); i += 2) {
        solid[i] = 0x34;
        solid[i + 1] = 0x12;
    }
    uint8_t rle_out[sizeof(solid)];
    size_t rle_len = tl_mirror_rle_rgb565(solid, sizeof(solid), rle_out, sizeof(rle_out));
    assert(rle_len == 4);
    assert(rle_out[0] == (uint8_t)((240 * 16) & 0xFF));
    assert(rle_out[1] == (uint8_t)((240 * 16) >> 8));
    assert(rle_out[2] == 0x34 && rle_out[3] == 0x12);

    /* 2. Alternating pixels are not smaller in RLE -> returns 0 (raw fallback) */
    uint8_t noisy[128];
    for (size_t i = 0; i < sizeof(noisy); i++) {
        noisy[i] = (uint8_t)(i ^ 0x5AU);
    }
    assert(tl_mirror_rle_rgb565(noisy, sizeof(noisy), rle_out, sizeof(noisy)) == 0);

    /* 3. Frame a bottom 12-row stripe chunk for TouchLink 240x284 screen and verify COBS + CRC32 */
    uint8_t wire[1024];
    size_t wire_len = tl_mirror_frame_chunk(
        42, 240, 284, 272, 12, true, (uint16_t)rle_len, 0, rle_out, (uint16_t)rle_len, wire, sizeof(wire));
    assert(wire_len > 28);
    assert(wire[0] == 0x00 && wire[wire_len - 1] == 0x00);
    for (size_t i = 1; i + 1 < wire_len; i++) {
        assert(wire[i] != 0x00);
    }

    uint8_t decoded[1024];
    size_t dec_len = cobs_decode_ref(wire + 1, wire_len - 2, decoded);
    assert(dec_len == TL_MIRROR_HEADER_BYTES + rle_len + 4U);
    assert(memcmp(decoded, "LVM1", 4) == 0);
    uint32_t expected_crc = tl_crc32_le(0, decoded, dec_len - 4U);
    uint32_t wire_crc = (uint32_t)decoded[dec_len - 4] |
                        ((uint32_t)decoded[dec_len - 3] << 8) |
                        ((uint32_t)decoded[dec_len - 2] << 16) |
                        ((uint32_t)decoded[dec_len - 1] << 24);
    assert(expected_crc == wire_crc);
}

static void test_ble_cccd_and_cmd_sanitizer(void)
{
    const uint8_t cccd_notify[2] = {0x01, 0x00};
    const uint8_t cccd_indicate[2] = {0x02, 0x00};
    const uint8_t cccd_off[2] = {0x00, 0x00};
    const uint8_t not_cccd[2] = {'o', 'k'};
    assert(tl_ble_is_stale_cccd_payload(cccd_notify, 2));
    assert(tl_ble_is_stale_cccd_payload(cccd_indicate, 2));
    assert(tl_ble_is_stale_cccd_payload(cccd_off, 2));
    assert(!tl_ble_is_stale_cccd_payload(not_cccd, 2));
    assert(!tl_ble_is_stale_cccd_payload(cccd_notify, 1));

    bool noise = false;
    /* 2-byte stale CCCD {0x01, 0x00} is flagged as control noise, never passed to cmd_engine */
    assert(tl_cmd_sanitize_payload((const char *)cccd_notify, 2, &noise) == NULL && noise);
    /* Empty / whitespace-only frames are silently dropped as noise */
    assert(tl_cmd_sanitize_payload("  \r\n\t ", 6, &noise) == NULL && noise);
    /* Control chars (0x07 BEL, 0x7F DEL) are rejected */
    assert(tl_cmd_sanitize_payload("\x07ping", 5, &noise) == NULL && noise);
    assert(tl_cmd_sanitize_payload("ping\x7f", 5, &noise) == NULL && noise);

    /* Valid JSON, shorthand, and UTF-8 text pass cleanly */
    const char *j = "  {\"cmd\":\"ping\"}\r\n";
    const char *clean_j = tl_cmd_sanitize_payload(j, strlen(j), &noise);
    assert(clean_j != NULL && !noise && strncmp(clean_j, "{\"cmd\":\"ping\"}", 14) == 0);

    const char *utf8_cmd = "{\"cmd\":\"text\",\"text\":\"你好灵指\"}";
    const char *clean_u = tl_cmd_sanitize_payload(utf8_cmd, strlen(utf8_cmd), &noise);
    assert(clean_u == utf8_cmd && !noise);
}

static void test_cross_os_hid_and_swipe_braking(void)
{
    /* 1. OS profile parser */
    assert(tl_parse_os_mode("ios", TL_OS_ANDROID) == TL_OS_IOS);
    assert(tl_parse_os_mode("iPhone", TL_OS_ANDROID) == TL_OS_IOS);
    assert(tl_parse_os_mode("android", TL_OS_IOS) == TL_OS_ANDROID);
    assert(tl_parse_os_mode("unknown", TL_OS_IOS) == TL_OS_IOS);
    assert(strcmp(tl_os_mode_name(TL_OS_IOS), "ios") == 0);
    assert(strcmp(tl_os_mode_name(TL_OS_ANDROID), "android") == 0);

    /* 2. Consumer Control Home button: Android AC Home (0x0223) vs iOS Consumer Menu (0x0040) */
    assert(tl_consumer_usage_for_action("home", TL_OS_ANDROID) == 0x0223U);
    assert(tl_consumer_usage_for_action("home", TL_OS_IOS) == 0x0040U);
    assert(tl_consumer_usage_for_action("back", TL_OS_ANDROID) == 0x0224U);
    assert(tl_consumer_usage_for_action("vol_up", TL_OS_IOS) == 0x00E9U);
    assert(tl_consumer_usage_for_action("invalid_act", TL_OS_ANDROID) == 0U);

    /* 3. Cross-OS keyboard shortcuts: iOS Cmd+V (mod=0x08, code=25) vs Android Ctrl+V (mod=0x01, code=25) */
    uint8_t mod = 0, code = 0;
    assert(tl_hid_shortcut_for_action("paste", TL_OS_IOS, &mod, &code));
    assert(mod == 0x08U && code == 25U);
    assert(tl_hid_shortcut_for_action("paste", TL_OS_ANDROID, &mod, &code));
    assert(mod == 0x01U && code == 25U);
    assert(tl_hid_shortcut_for_action("select_all", TL_OS_IOS, &mod, &code));
    assert(mod == 0x08U && code == 4U);
    assert(tl_hid_shortcut_for_action("spotlight", TL_OS_IOS, &mod, &code));
    assert(mod == 0x08U && code == 44U);
    assert(!tl_hid_shortcut_for_action("nonexistent", TL_OS_IOS, &mod, &code));

    /* 4. Zero-inertia swipe braking dwell */
    assert(tl_swipe_brake_hold_ms(false, 0) == 0);
    assert(tl_swipe_brake_hold_ms(true, 0) == 185);
    assert(tl_swipe_brake_hold_ms(true, 30) == 80);
    assert(tl_swipe_brake_hold_ms(false, 220) == 220);
    assert(tl_swipe_brake_hold_ms(true, 9999) == 600);
}

int main(void)
{
    test_bounded_json_parser();
    test_fast_path_stop_detector();
    test_wifi_selection_and_dhcp_grace();
    test_trajectory_and_coords();
    test_mirror_wire_codec();
    test_ble_cccd_and_cmd_sanitizer();
    test_cross_os_hid_and_swipe_braking();
    printf("TL_CORE_HOST_TESTS_PASS\n");
    return 0;
}
