#include "tl_core.h"

#include <ctype.h>
#include <string.h>

static void put_le16(uint8_t *p, uint16_t v)
{
    p[0] = (uint8_t)(v & 0xFFU);
    p[1] = (uint8_t)((v >> 8) & 0xFFU);
}

static void put_le32(uint8_t *p, uint32_t v)
{
    put_le16(p, (uint16_t)(v & 0xFFFFU));
    put_le16(p + 2, (uint16_t)((v >> 16) & 0xFFFFU));
}

tl_json_err_t tl_json_parse_bounded(const char *json, size_t len, size_t max_bytes, cJSON **out_root)
{
    if (!out_root) return TL_JSON_ERR_ARG;
    *out_root = NULL;
    if (!json || len == 0) return TL_JSON_ERR_ARG;

    size_t limit = (max_bytes > 0) ? max_bytes : TL_MAX_JSON_BYTES;
    if (len > limit) return TL_JSON_ERR_LIMIT;

    /* Pre-scan bounds recursion depth, bracket pairing, and embedded/escaped NULs
     * before cJSON allocates or recurses on constrained FreeRTOS task stacks. */
    uint32_t bracket_stack = 0; /* bit=1 for '{', bit=0 for '[' */
    unsigned depth = 0;
    bool in_string = false;
    bool escaped = false;

    for (size_t i = 0; i < len; i++) {
        unsigned char c = (unsigned char)json[i];
        if (c == '\0') {
            return TL_JSON_ERR_SYNTAX;
        }
        if (in_string) {
            if (c < 0x20U) {
                return TL_JSON_ERR_SYNTAX;
            }
            if (escaped) {
                escaped = false;
            } else if (c == '\\') {
                /* Reject \u0000 NUL truncation inside cJSON NUL-terminated strings */
                if (len - i >= 6 &&
                    json[i + 1] == 'u' &&
                    json[i + 2] == '0' &&
                    json[i + 3] == '0' &&
                    json[i + 4] == '0' &&
                    json[i + 5] == '0') {
                    return TL_JSON_ERR_SYNTAX;
                }
                escaped = true;
            } else if (c == '"') {
                in_string = false;
            }
        } else if (c == '"') {
            in_string = true;
        } else if (c == '{' || c == '[') {
            if (depth >= TL_MAX_JSON_DEPTH) {
                return TL_JSON_ERR_LIMIT;
            }
            if (c == '{') {
                bracket_stack |= (1U << depth);
            } else {
                bracket_stack &= ~(1U << depth);
            }
            depth++;
        } else if (c == '}' || c == ']') {
            if (depth == 0) {
                return TL_JSON_ERR_SYNTAX;
            }
            depth--;
            bool expected_brace = ((bracket_stack >> depth) & 1U) != 0;
            if ((c == '}') != expected_brace) {
                return TL_JSON_ERR_SYNTAX;
            }
        }
    }

    if (in_string || depth != 0) {
        return TL_JSON_ERR_SYNTAX;
    }

    const char *parse_end = NULL;
    cJSON *root = cJSON_ParseWithLengthOpts(json, len, &parse_end, false);
    if (!root) {
        return TL_JSON_ERR_SYNTAX;
    }
    while (parse_end && parse_end < json + len && isspace((unsigned char)*parse_end)) {
        parse_end++;
    }
    if (parse_end != json + len || !cJSON_IsObject(root)) {
        cJSON_Delete(root);
        return TL_JSON_ERR_SYNTAX;
    }

    *out_root = root;
    return TL_JSON_OK;
}

const cJSON *tl_json_unique_field(const cJSON *object, const char *name)
{
    if (!cJSON_IsObject(object) || !name || !name[0]) return NULL;
    const cJSON *found = NULL;
    const cJSON *child = NULL;
    cJSON_ArrayForEach(child, object) {
        if (child->string && strcmp(child->string, name) == 0) {
            if (found != NULL) {
                return NULL; /* Ambiguous duplicate key */
            }
            found = child;
        }
    }
    return found;
}

const char *tl_json_unique_string(const cJSON *object, const char *name)
{
    const cJSON *item = tl_json_unique_field(object, name);
    return (cJSON_IsString(item) && item->valuestring) ? item->valuestring : NULL;
}

/* Parse a JSON string token starting at `s[*idx]` (which must be '"'), copying up to
 * `out_cap - 1` unescaped bytes into `out` (if non-NULL). Advances `*idx` past closing '"'. */
static bool scan_json_string_token(const char *s, size_t len, size_t *idx, char *out, size_t out_cap, bool *truncated)
{
    if (*idx >= len || s[*idx] != '"') return false;
    (*idx)++;
    size_t w = 0;
    bool trunc = false;

    while (*idx < len) {
        unsigned char c = (unsigned char)s[*idx];
        (*idx)++;
        if (c == '"') {
            if (out && out_cap > 0) out[w] = '\0';
            if (truncated) *truncated = trunc;
            return true;
        }
        if (c < 0x20U) return false;
        if (c == '\\') {
            if (*idx >= len) return false;
            unsigned char esc = (unsigned char)s[*idx];
            (*idx)++;
            if (esc == 'u') {
                if (*idx + 4 > len) return false;
                /* Reject \u0000 in discriminator tokens */
                if (s[*idx] == '0' && s[*idx + 1] == '0' && s[*idx + 2] == '0' && s[*idx + 3] == '0') {
                    return false;
                }
                (*idx) += 4;
                c = '?';
            } else {
                c = esc;
            }
        }
        if (out && out_cap > 1) {
            if (w + 1 < out_cap) {
                out[w++] = (char)c;
            } else {
                trunc = true;
            }
        }
    }
    return false;
}

bool tl_is_stop_command(const char *s, size_t len)
{
    if (!s || len == 0) return false;
    while (len > 0 && isspace((unsigned char)*s)) {
        s++;
        len--;
    }
    while (len > 0 && isspace((unsigned char)s[len - 1])) {
        len--;
    }
    if (len == 4 && memcmp(s, "stop", 4) == 0) {
        return true;
    }
    if (len < 10 || s[0] != '{' || s[len - 1] != '}') {
        return false;
    }

    /* Scan ONLY top-level (depth == 1) key:value pairs so nested text strings
     * like {"cmd":"text","s":"stop"} or {"params":{"text":"\"task.cancel\""}}
     * can NEVER false-trigger an emergency stop, and duplicate keys fail closed. */
    unsigned depth = 0;
    bool expecting_key = false;
    bool seen_cmd = false;
    bool seen_method = false;
    bool is_stop = false;

    size_t i = 0;
    while (i < len) {
        unsigned char c = (unsigned char)s[i];
        if (isspace(c)) {
            i++;
            continue;
        }
        if (c == '{') {
            depth++;
            if (depth == 1) expecting_key = true;
            i++;
        } else if (c == '}') {
            if (depth == 0) return false;
            depth--;
            i++;
        } else if (c == '[') {
            depth++;
            i++;
        } else if (c == ']') {
            if (depth == 0) return false;
            depth--;
            i++;
        } else if (c == ',') {
            if (depth == 1) expecting_key = true;
            i++;
        } else if (c == '"') {
            if (depth == 1 && expecting_key) {
                char key[16] = "";
                bool key_trunc = false;
                if (!scan_json_string_token(s, len, &i, key, sizeof(key), &key_trunc)) {
                    return false;
                }
                while (i < len && isspace((unsigned char)s[i])) i++;
                if (i >= len || s[i] != ':') return false;
                i++; /* skip ':' */
                while (i < len && isspace((unsigned char)s[i])) i++;
                expecting_key = false;

                bool check_cmd = (!key_trunc && strcmp(key, "cmd") == 0);
                bool check_method = (!key_trunc && strcmp(key, "method") == 0);
                if (check_cmd) {
                    if (seen_cmd) return false; /* ambiguous duplicate "cmd" */
                    seen_cmd = true;
                }
                if (check_method) {
                    if (seen_method) return false; /* ambiguous duplicate "method" */
                    seen_method = true;
                }

                if ((check_cmd || check_method) && i < len && s[i] == '"') {
                    char val[24] = "";
                    bool val_trunc = false;
                    if (!scan_json_string_token(s, len, &i, val, sizeof(val), &val_trunc)) {
                        return false;
                    }
                    if (!val_trunc) {
                        if (check_cmd && strcmp(val, "stop") == 0) {
                            is_stop = true;
                        } else if (check_method &&
                                   (strcmp(val, "task.cancel") == 0 || strcmp(val, "emergency.stop") == 0)) {
                            is_stop = true;
                        } else {
                            /* Top-level cmd/method explicitly names another command */
                            is_stop = false;
                        }
                    }
                }
            } else {
                if (!scan_json_string_token(s, len, &i, NULL, 0, NULL)) {
                    return false;
                }
            }
        } else {
            i++;
        }
    }

    return (depth == 0) && is_stop && !(seen_cmd && seen_method);
}

bool tl_wifi_waiting_for_dhcp(int64_t now_us, int64_t associated_at_us, int64_t grace_us)
{
    if (associated_at_us <= 0 || grace_us <= 0) return false;
    int64_t elapsed = now_us - associated_at_us;
    return elapsed >= 0 && elapsed < grace_us;
}

static bool candidate_better(const tl_wifi_candidate_t *cand, const tl_wifi_candidate_t *best)
{
    int diff = (int)cand->rssi - (int)best->rssi;
    if (diff >= -6 && diff <= 6) {
        if (cand->last_used != best->last_used) {
            return cand->last_used > best->last_used;
        }
    }
    return cand->rssi > best->rssi;
}

int tl_wifi_select_candidate(const tl_wifi_candidate_t *cands, size_t count, int64_t now_us)
{
    if (!cands || count == 0) return -1;
    int best_idx = -1;
    for (size_t i = 0; i < count; i++) {
        if (cands[i].rssi <= -127) continue;
        if (cands[i].retry_after_us > now_us) continue;
        if (best_idx < 0 || candidate_better(&cands[i], &cands[best_idx])) {
            best_idx = (int)i;
        }
    }
    return best_idx;
}

int tl_clamp_int(int v, int lo, int hi)
{
    if (v < lo) return lo;
    if (v > hi) return hi;
    return v;
}

uint16_t tl_clamp_abs(int32_t v)
{
    if (v < 0) return 0;
    if (v > 32767) return 32767;
    return (uint16_t)v;
}

uint16_t tl_norm_to_abs(int norm_0_1000)
{
    int n = tl_clamp_int(norm_0_1000, 0, 1000);
    return (uint16_t)(((int32_t)n * 32767) / 1000);
}

float tl_minimum_jerk(float u)
{
    if (u <= 0.0f) return 0.0f;
    if (u >= 1.0f) return 1.0f;
    float u3 = u * u * u;
    return u3 * (10.0f - 15.0f * u + 6.0f * u * u);
}

int tl_swipe_brake_hold_ms(bool precise, int requested_hold_ms)
{
    if (!precise && requested_hold_ms <= 0) {
        return 0;
    }
    int base = (requested_hold_ms > 0) ? requested_hold_ms : 185;
    return tl_clamp_int(base, 80, 600);
}

static bool ascii_ieq(const char *a, const char *b)
{
    if (!a || !b) return false;
    while (*a && *b) {
        if (tolower((unsigned char)*a) != tolower((unsigned char)*b)) {
            return false;
        }
        a++;
        b++;
    }
    return *a == '\0' && *b == '\0';
}

tl_os_mode_t tl_parse_os_mode(const char *raw, tl_os_mode_t fallback)
{
    if (!raw || !raw[0]) return fallback;
    if (ascii_ieq(raw, "ios") || ascii_ieq(raw, "iphone") || ascii_ieq(raw, "ipad")) {
        return TL_OS_IOS;
    }
    if (ascii_ieq(raw, "android")) {
        return TL_OS_ANDROID;
    }
    return fallback;
}

const char *tl_os_mode_name(tl_os_mode_t os_mode)
{
    return (os_mode == TL_OS_IOS) ? "ios" : "android";
}

uint16_t tl_consumer_usage_for_action(const char *act, tl_os_mode_t os_mode)
{
    if (!act || !act[0]) return 0;
    if (ascii_ieq(act, "home")) {
        /* iOS maps Consumer Menu (0x0040) to physical Home button; Android uses AC Home (0x0223) */
        return (os_mode == TL_OS_IOS) ? 0x0040U : 0x0223U;
    }
    if (ascii_ieq(act, "back")) return 0x0224U;
    if (ascii_ieq(act, "search")) return 0x0221U;
    if (ascii_ieq(act, "play") || ascii_ieq(act, "play_pause")) return 0x00CDU;
    if (ascii_ieq(act, "vol_up")) return 0x00E9U;
    if (ascii_ieq(act, "vol_down")) return 0x00EAU;
    if (ascii_ieq(act, "next")) return 0x00B5U;
    if (ascii_ieq(act, "prev")) return 0x00B6U;
    if (ascii_ieq(act, "mute")) return 0x00E2U;
    if (ascii_ieq(act, "power") || ascii_ieq(act, "lock")) return 0x0030U;
    return 0;
}

bool tl_hid_shortcut_for_action(const char *act, tl_os_mode_t os_mode, uint8_t *out_mod, uint8_t *out_code)
{
    if (!act || !act[0] || !out_mod || !out_code) return false;
    const uint8_t primary_mod = (os_mode == TL_OS_IOS) ? 0x08U : 0x01U; /* Left GUI (Cmd) vs Left Ctrl */
    if (ascii_ieq(act, "paste")) {
        *out_mod = primary_mod;
        *out_code = 25U; /* 'v' */
        return true;
    }
    if (ascii_ieq(act, "copy")) {
        *out_mod = primary_mod;
        *out_code = 6U; /* 'c' */
        return true;
    }
    if (ascii_ieq(act, "cut")) {
        *out_mod = primary_mod;
        *out_code = 27U; /* 'x' */
        return true;
    }
    if (ascii_ieq(act, "select_all")) {
        *out_mod = primary_mod;
        *out_code = 4U; /* 'a' */
        return true;
    }
    if (ascii_ieq(act, "undo")) {
        *out_mod = primary_mod;
        *out_code = 29U; /* 'z' */
        return true;
    }
    if (ascii_ieq(act, "spotlight")) {
        *out_mod = 0x08U; /* GUI + Space opens Spotlight on iOS (and search on many Android ROMs) */
        *out_code = 44U;
        return true;
    }
    if (ascii_ieq(act, "app_switcher") || ascii_ieq(act, "recents")) {
        *out_mod = (os_mode == TL_OS_IOS) ? 0x08U : 0x04U; /* Cmd+Tab on iOS, Alt+Tab on Android */
        *out_code = 43U;
        return true;
    }
    return false;
}

uint32_t tl_crc32_le(uint32_t init_crc, const uint8_t *data, size_t len)
{
    uint32_t crc = ~init_crc;
    for (size_t i = 0; i < len; i++) {
        crc ^= data[i];
        for (int b = 0; b < 8; b++) {
            uint32_t mask = (uint32_t)(-(int32_t)(crc & 1U));
            crc = (crc >> 1) ^ (0xEDB88320U & mask);
        }
    }
    return ~crc;
}

size_t tl_mirror_rle_rgb565(const uint8_t *pixels, size_t byte_len, uint8_t *out, size_t capacity)
{
    if (!pixels || !out || byte_len == 0 || (byte_len & 1U) != 0) return 0;
    size_t used = 0;
    for (size_t i = 0; i < byte_len;) {
        size_t count = 1;
        while (i + 2 * count < byte_len && count < 65535U &&
               pixels[i] == pixels[i + 2 * count] &&
               pixels[i + 1] == pixels[i + 2 * count + 1]) {
            count++;
        }
        if (used + 4 >= byte_len || used + 4 > capacity) {
            return 0;
        }
        put_le16(out + used, (uint16_t)count);
        memcpy(out + used + 2, pixels + i, 2);
        used += 4;
        i += count * 2;
    }
    return used;
}

size_t tl_mirror_cobs_encode(const uint8_t *data, size_t len, uint8_t *out)
{
    size_t cursor = 1;
    size_t code_at = 0;
    uint8_t code = 1;
    for (size_t i = 0; i < len; i++) {
        if (data[i] == 0) {
            out[code_at] = code;
            code_at = cursor++;
            code = 1;
        } else {
            out[cursor++] = data[i];
            if (++code == 255) {
                out[code_at] = code;
                code_at = cursor++;
                code = 1;
            }
        }
    }
    out[code_at] = code;
    return cursor;
}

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
                             size_t out_capacity)
{
    if (!chunk_data || !out_wire || chunk_len == 0 || chunk_len > TL_MIRROR_CHUNK_BYTES) {
        return 0;
    }
    if ((uint32_t)chunk_offset + (uint32_t)chunk_len > (uint32_t)stripe_total_bytes) {
        return 0;
    }

    uint8_t packet[TL_MIRROR_HEADER_BYTES + TL_MIRROR_CHUNK_BYTES + 4U];
    const size_t body_len = TL_MIRROR_HEADER_BYTES + (size_t)chunk_len;
    const size_t pkt_len = body_len + 4U;
    const size_t min_wire_cap = pkt_len + (pkt_len / 254U) + 4U;
    if (out_capacity < min_wire_cap) {
        return 0;
    }

    memcpy(packet, "LVM1", 4);
    put_le32(packet + 4, seq_id);
    put_le16(packet + 8, screen_w);
    put_le16(packet + 10, screen_h);
    put_le16(packet + 12, stripe_y);
    put_le16(packet + 14, stripe_rows);
    put_le16(packet + 16, rle_encoded ? 1U : 0U);
    put_le16(packet + 18, stripe_total_bytes);
    put_le16(packet + 20, chunk_offset);
    put_le16(packet + 22, chunk_len);
    memcpy(packet + TL_MIRROR_HEADER_BYTES, chunk_data, chunk_len);

    uint32_t crc = tl_crc32_le(0, packet, body_len);
    put_le32(packet + body_len, crc);

    out_wire[0] = 0x00;
    size_t cobs_len = tl_mirror_cobs_encode(packet, pkt_len, out_wire + 1);
    out_wire[1 + cobs_len] = 0x00;
    return cobs_len + 2U;
}

bool tl_ble_is_stale_cccd_payload(const uint8_t *data, size_t len)
{
    if (!data || len != 2U) {
        return false;
    }
    return (data[1] == 0x00U && data[0] <= 0x03U);
}

const char *tl_cmd_sanitize_payload(const char *raw, size_t len, bool *out_is_noise)
{
    if (out_is_noise) {
        *out_is_noise = false;
    }
    if (!raw || len == 0U) {
        if (out_is_noise) *out_is_noise = true;
        return NULL;
    }

    for (size_t i = 0; i < len; i++) {
        uint8_t c = (uint8_t)raw[i];
        if (c == 0x00U || c == 0x7FU ||
            (c < 0x20U && c != (uint8_t)'\t' && c != (uint8_t)'\n' && c != (uint8_t)'\r')) {
            if (out_is_noise) *out_is_noise = true;
            return NULL;
        }
    }

    size_t start = 0;
    while (start < len) {
        uint8_t c = (uint8_t)raw[start];
        if (c == (uint8_t)' ' || c == (uint8_t)'\t' || c == (uint8_t)'\r' || c == (uint8_t)'\n') {
            start++;
        } else {
            break;
        }
    }

    if (start >= len) {
        if (out_is_noise) *out_is_noise = true;
        return NULL;
    }
    return raw + start;
}
