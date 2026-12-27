#include "ble_agent.h"
#include "tl_core.h"

#include <stdio.h>
#include <string.h>

#include "esp_log.h"
#include "esp_mac.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include "host/ble_hs.h"
#include "host/ble_store.h"
#include "host/util/util.h"
#include "nimble/nimble_port.h"
#include "nimble/nimble_port_freertos.h"
#include "nvs.h"
#include "services/gap/ble_svc_gap.h"
#include "services/gatt/ble_svc_gatt.h"

static const char *TAG = "ble_agent";

#define DEVICE_NAME "TouchLink"
#define HID_APPEARANCE_MOUSE 0x03C2

/* Standard 16-bit UUIDs */
#define UUID_SVC_DIS 0x180A
#define UUID_SVC_BAS 0x180F
#define UUID_SVC_HID 0x1812

#define UUID_CHR_MANUFACTURER 0x2A29
#define UUID_CHR_MODEL_NUM    0x2A24
#define UUID_CHR_PNP_ID       0x2A50
#define UUID_CHR_BATTERY_LVL  0x2A19

#define UUID_CHR_HID_INFO      0x2A4A
#define UUID_CHR_HID_RPT_MAP   0x2A4B
#define UUID_CHR_HID_CTRL_PT   0x2A4C
#define UUID_CHR_HID_REPORT    0x2A4D
#define UUID_CHR_HID_PROTO     0x2A4E
#define UUID_DSC_HID_RPT_REF   0x2908

#define RPT_ID_KEYBOARD  1
#define RPT_ID_MOUSE     2
#define RPT_ID_CONSUMER  3
#define RPT_ID_TOUCH     4
#define RPT_ID_TOUCH_MAX 5

#define RPT_REF_ARG(id, type) ((void *)(uintptr_t)(((uint32_t)(type) << 8) | (uint32_t)(id)))

/* Nordic UART Service (NUS) 128-bit UUIDs (little-endian byte order)
 * Service: 6E400001-B5A3-F393-E0A9-E50E24DCCA9E
 * RX:      6E400002-B5A3-F393-E0A9-E50E24DCCA9E (Phone -> ESP32)
 * TX:      6E400003-B5A3-F393-E0A9-E50E24DCCA9E (ESP32 -> Phone)
 */
static const ble_uuid128_t s_uuid_nus_svc = BLE_UUID128_INIT(
    0x9e, 0xca, 0xdc, 0x24, 0x0e, 0xe5, 0xa9, 0xe0,
    0x93, 0xf3, 0xa3, 0xb5, 0x01, 0x00, 0x40, 0x6e);
static const ble_uuid128_t s_uuid_nus_rx = BLE_UUID128_INIT(
    0x9e, 0xca, 0xdc, 0x24, 0x0e, 0xe5, 0xa9, 0xe0,
    0x93, 0xf3, 0xa3, 0xb5, 0x02, 0x00, 0x40, 0x6e);
static const ble_uuid128_t s_uuid_nus_tx = BLE_UUID128_INIT(
    0x9e, 0xca, 0xdc, 0x24, 0x0e, 0xe5, 0xa9, 0xe0,
    0x93, 0xf3, 0xa3, 0xb5, 0x03, 0x00, 0x40, 0x6e);

/* Composite HID Report Map:
 *   Report ID 1: Standard 8-byte Keyboard (modifier + reserved + 6 keys)
 *   Report ID 2: Standard 4-byte Relative Mouse (3 buttons + X + Y + Wheel)
 *   Report ID 3: 2-byte Consumer Control (16-bit usage: Home/Back/Vol/Media)
 */
static const uint8_t s_hid_report_map[] = {
    // --- Report ID 1: Keyboard ---
    0x05, 0x01,       // Usage Page (Generic Desktop)
    0x09, 0x06,       // Usage (Keyboard)
    0xA1, 0x01,       // Collection (Application)
    0x85, RPT_ID_KEYBOARD,
    0x05, 0x07,       //   Usage Page (Keyboard/Keypad)
    0x19, 0xE0,       //   Usage Minimum (Left Control)
    0x29, 0xE7,       //   Usage Maximum (Right GUI)
    0x15, 0x00,       //   Logical Minimum (0)
    0x25, 0x01,       //   Logical Maximum (1)
    0x75, 0x01,       //   Report Size (1)
    0x95, 0x08,       //   Report Count (8)
    0x81, 0x02,       //   Input (Data, Var, Abs) - Modifier byte
    0x95, 0x01,       //   Report Count (1)
    0x75, 0x08,       //   Report Size (8)
    0x81, 0x01,       //   Input (Const) - Reserved byte
    0x95, 0x06,       //   Report Count (6)
    0x75, 0x08,       //   Report Size (8)
    0x15, 0x00,       //   Logical Minimum (0)
    0x25, 0x65,       //   Logical Maximum (101)
    0x05, 0x07,       //   Usage Page (Keyboard/Keypad)
    0x19, 0x00,       //   Usage Minimum (0)
    0x29, 0x65,       //   Usage Maximum (101)
    0x81, 0x00,       //   Input (Data, Array) - 6 key codes
    0xC0,             // End Collection

    // --- Report ID 2: Relative Mouse ---
    0x05, 0x01,       // Usage Page (Generic Desktop)
    0x09, 0x02,       // Usage (Mouse)
    0xA1, 0x01,       // Collection (Application)
    0x85, RPT_ID_MOUSE,
    0x09, 0x01,       //   Usage (Pointer)
    0xA1, 0x00,       //   Collection (Physical)
    0x05, 0x09,       //     Usage Page (Button)
    0x19, 0x01,       //     Usage Minimum (Button 1)
    0x29, 0x03,       //     Usage Maximum (Button 3)
    0x15, 0x00,       //     Logical Minimum (0)
    0x25, 0x01,       //     Logical Maximum (1)
    0x95, 0x03,       //     Report Count (3)
    0x75, 0x01,       //     Report Size (1)
    0x81, 0x02,       //     Input (Data, Var, Abs)
    0x95, 0x01,       //     Report Count (1)
    0x75, 0x05,       //     Report Size (5)
    0x81, 0x03,       //     Input (Const, Var, Abs)
    0x05, 0x01,       //     Usage Page (Generic Desktop)
    0x09, 0x30,       //     Usage (X)
    0x09, 0x31,       //     Usage (Y)
    0x09, 0x38,       //     Usage (Wheel)
    0x15, 0x81,       //     Logical Minimum (-127)
    0x25, 0x7F,       //     Logical Maximum (127)
    0x75, 0x08,       //     Report Size (8)
    0x95, 0x03,       //     Report Count (3)
    0x81, 0x06,       //     Input (Data, Var, Rel)
    0xC0,             //   End Collection
    0xC0,             // End Collection

    // --- Report ID 3: Consumer Control ---
    0x05, 0x0C,       // Usage Page (Consumer)
    0x09, 0x01,       // Usage (Consumer Control)
    0xA1, 0x01,       // Collection (Application)
    0x85, RPT_ID_CONSUMER,
    0x15, 0x00,       //   Logical Minimum (0)
    0x26, 0xFF, 0x03, //   Logical Maximum (0x03FF)
    0x19, 0x00,       //   Usage Minimum (0)
    0x2A, 0xFF, 0x03, //   Usage Maximum (0x03FF)
    0x75, 0x10,       //   Report Size (16)
    0x95, 0x01,       //   Report Count (1)
    0x81, 0x00,       //   Input (Data, Array)
    0xC0,             // End Collection

    // --- Report ID 4: 2-Finger Multi-Touch Digitizer (Parallel Mode, 15 bytes) ---
    // Layout: [Slot0(6B): flags, id, X16, Y16] [Slot1(6B): flags, id, X16, Y16] [ContactCount(1B)] [ScanTime(2B)]
    // --- Report ID 5: Feature Report (1 byte): Contact Count Maximum = 2 ---
    0x05, 0x0D,       // Usage Page (Digitizers)
    0x09, 0x04,       // Usage (Touch Screen)
    0xA1, 0x01,       // Collection (Application)
    0x85, RPT_ID_TOUCH,
    // Finger 0 (6 bytes)
    0x09, 0x22,       //   Usage (Finger)
    0xA1, 0x02,       //   Collection (Logical)
    0x09, 0x42,       //     Usage (Tip Switch)
    0x15, 0x00,       //     Logical Minimum (0)
    0x25, 0x01,       //     Logical Maximum (1)
    0x75, 0x01,       //     Report Size (1)
    0x95, 0x01,       //     Report Count (1)
    0x81, 0x02,       //     Input (Data, Var, Abs) - Tip Switch (bit 0)
    0x09, 0x32,       //     Usage (In Range)
    0x81, 0x02,       //     Input (Data, Var, Abs) - In Range (bit 1)
    0x95, 0x06,       //     Report Count (6)
    0x81, 0x03,       //     Input (Const, Var, Abs) - Padding (6 bits)
    0x09, 0x51,       //     Usage (Contact Identifier)
    0x15, 0x00,       //     Logical Minimum (0)
    0x25, 0x7F,       //     Logical Maximum (127)
    0x75, 0x08,       //     Report Size (8)
    0x95, 0x01,       //     Report Count (1)
    0x81, 0x02,       //     Input (Data, Var, Abs) - Contact ID (1 byte)
    0x05, 0x01,       //     Usage Page (Generic Desktop)
    0x09, 0x30,       //     Usage (X)
    0x09, 0x31,       //     Usage (Y)
    0x15, 0x00,       //     Logical Minimum (0)
    0x26, 0xFF, 0x7F, //     Logical Maximum (32767)
    0x75, 0x10,       //     Report Size (16)
    0x95, 0x02,       //     Report Count (2)
    0x81, 0x02,       //     Input (Data, Var, Abs) - X16, Y16 (4 bytes)
    0xC0,             //   End Collection (Logical)
    // Finger 1 (6 bytes)
    0x05, 0x0D,       //   Usage Page (Digitizers)
    0x09, 0x22,       //   Usage (Finger)
    0xA1, 0x02,       //   Collection (Logical)
    0x09, 0x42,       //     Usage (Tip Switch)
    0x15, 0x00,       //     Logical Minimum (0)
    0x25, 0x01,       //     Logical Maximum (1)
    0x75, 0x01,       //     Report Size (1)
    0x95, 0x01,       //     Report Count (1)
    0x81, 0x02,       //     Input (Data, Var, Abs) - Tip Switch (bit 0)
    0x09, 0x32,       //     Usage (In Range)
    0x81, 0x02,       //     Input (Data, Var, Abs) - In Range (bit 1)
    0x95, 0x06,       //     Report Count (6)
    0x81, 0x03,       //     Input (Const, Var, Abs) - Padding (6 bits)
    0x09, 0x51,       //     Usage (Contact Identifier)
    0x15, 0x00,       //     Logical Minimum (0)
    0x25, 0x7F,       //     Logical Maximum (127)
    0x75, 0x08,       //     Report Size (8)
    0x95, 0x01,       //     Report Count (1)
    0x81, 0x02,       //     Input (Data, Var, Abs) - Contact ID (1 byte)
    0x05, 0x01,       //     Usage Page (Generic Desktop)
    0x09, 0x30,       //     Usage (X)
    0x09, 0x31,       //     Usage (Y)
    0x15, 0x00,       //     Logical Minimum (0)
    0x26, 0xFF, 0x7F, //     Logical Maximum (32767)
    0x75, 0x10,       //     Report Size (16)
    0x95, 0x02,       //     Report Count (2)
    0x81, 0x02,       //     Input (Data, Var, Abs) - X16, Y16 (4 bytes)
    0xC0,             //   End Collection (Logical)
    // Report-level Contact Count (1 byte) + Scan Time (2 bytes, 100us ticks)
    0x05, 0x0D,       //   Usage Page (Digitizers)
    0x09, 0x54,       //   Usage (Contact Count)
    0x15, 0x00,       //   Logical Minimum (0)
    0x25, 0x02,       //   Logical Maximum (2)
    0x75, 0x08,       //   Report Size (8)
    0x95, 0x01,       //   Report Count (1)
    0x81, 0x02,       //   Input (Data, Var, Abs) - Contact Count (1 byte)
    0x09, 0x56,       //   Usage (Scan Time)
    0x55, 0x0C,       //   Unit Exponent (-4 => 100us)
    0x66, 0x01, 0x10, //   Unit (SI Linear: Seconds)
    0x15, 0x00,       //   Logical Minimum (0)
    0x27, 0xFF, 0xFF, 0x00, 0x00, // Logical Maximum (65535)
    0x75, 0x10,       //   Report Size (16)
    0x95, 0x01,       //   Report Count (1)
    0x81, 0x02,       //   Input (Data, Var, Abs) - Scan Time (2 bytes)
    0x55, 0x00,       //   Unit Exponent (0)
    0x65, 0x00,       //   Unit (None)
    // Feature Report ID 5: Contact Count Maximum (required by Linux hid-multitouch / Android)
    0x85, RPT_ID_TOUCH_MAX,
    0x09, 0x55,       //   Usage (Contact Count Maximum)
    0x15, 0x00,       //   Logical Minimum (0)
    0x25, 0x02,       //   Logical Maximum (2)
    0x75, 0x08,       //   Report Size (8)
    0x95, 0x01,       //   Report Count (1)
    0xB1, 0x02,       //   Feature (Data, Var, Abs)
    0xC0,             // End Collection (Application)
};

/* HID Information: bcdHID=1.11, bCountryCode=0, Flags=NormallyConnectable(0x02) */
static const uint8_t s_hid_info[4] = { 0x11, 0x01, 0x00, 0x02 };
/* PnP ID: VendorIDSource=USB(0x02), VID=0x303A(Espressif), PID=0xA183, Ver=0x0100 */
static const uint8_t s_pnp_id[7] = { 0x02, 0x3A, 0x30, 0x83, 0xA1, 0x00, 0x01 };
static const char s_manufacturer[] = "Waveshare";
static const char s_model_num[] = "TouchLink-1.83";

static uint8_t s_own_addr_type = 0;
static uint16_t s_conn_handle = BLE_HS_CONN_HANDLE_NONE;
static ble_agent_state_t s_state = BLE_AGENT_STATE_INIT;
static char s_peer_addr_str[20] = "";

static uint8_t s_protocol_mode = 1; // 1 = Report Protocol
static uint8_t s_battery_level = 95;
static uint8_t s_last_kbd_rpt[8] = {0};
static uint8_t s_last_mouse_rpt[4] = {0};
static uint8_t s_last_cons_rpt[2] = {0};
static uint8_t s_last_touch_rpt[15] = {0};
static const uint8_t s_touch_max_contacts = 2;
static char s_last_tx_msg[512] = "{\"ready\":true}";
static SemaphoreHandle_t s_hid_mux = NULL;

/* GATT value handles */
static uint16_t s_hdl_bat_lvl = 0;
static uint16_t s_hdl_hid_kbd = 0;
static uint16_t s_hdl_hid_mouse = 0;
static uint16_t s_hdl_hid_cons = 0;
static uint16_t s_hdl_hid_touch = 0;
static uint16_t s_hdl_hid_touch_max = 0;
static uint16_t s_hdl_nus_tx = 0;

/* CCCD subscription flags */
static volatile bool s_sub_kbd = false;
static volatile bool s_sub_mouse = false;
static volatile bool s_sub_cons = false;
static volatile bool s_sub_touch = false;
static volatile bool s_sub_nus_tx = false;
static volatile bool s_app_active = false; /* true only when Mobile App actively subscribed or sent NUS data */
static bool s_sub_bat = false;
static bool s_encrypted = false;
static bool s_gatt_changed_pending_enc = false;

static ble_agent_rx_cb_t s_rx_cb = NULL;
static ble_agent_state_cb_t s_state_cb = NULL;

void ble_store_config_init(void);
static void start_advertising(void);

static void notify_state(ble_agent_state_t new_state)
{
    if (s_state != new_state) {
        s_state = new_state;
        if (s_state_cb) {
            s_state_cb(s_state, s_peer_addr_str);
        }
    }
}

static void refresh_hid_ready_state(void)
{
    if (s_conn_handle == BLE_HS_CONN_HANDLE_NONE) {
        notify_state(BLE_AGENT_STATE_ADVERTISING);
    } else if (s_encrypted && (s_sub_mouse || s_sub_kbd || s_sub_cons || s_sub_touch)) {
        notify_state(BLE_AGENT_STATE_HID_READY);
    } else {
        notify_state(BLE_AGENT_STATE_CONNECTED);
    }
}

/* ---------- GATT Access Callbacks ---------- */

static int gatt_access_dis(uint16_t conn_handle, uint16_t attr_handle,
                           struct ble_gatt_access_ctxt *ctxt, void *arg)
{
    (void)conn_handle;
    (void)attr_handle;
    (void)arg;
    uint16_t uuid16 = ble_uuid_u16(ctxt->chr->uuid);
    if (uuid16 == UUID_CHR_MANUFACTURER) {
        return os_mbuf_append(ctxt->om, s_manufacturer, strlen(s_manufacturer)) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
    }
    if (uuid16 == UUID_CHR_MODEL_NUM) {
        return os_mbuf_append(ctxt->om, s_model_num, strlen(s_model_num)) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
    }
    if (uuid16 == UUID_CHR_PNP_ID) {
        return os_mbuf_append(ctxt->om, s_pnp_id, sizeof(s_pnp_id)) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
    }
    return BLE_ATT_ERR_UNLIKELY;
}

static int gatt_access_bas(uint16_t conn_handle, uint16_t attr_handle,
                           struct ble_gatt_access_ctxt *ctxt, void *arg)
{
    (void)conn_handle;
    (void)attr_handle;
    (void)arg;
    if (ctxt->op == BLE_GATT_ACCESS_OP_READ_CHR) {
        return os_mbuf_append(ctxt->om, &s_battery_level, 1) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
    }
    return BLE_ATT_ERR_UNLIKELY;
}

static int gatt_access_hid(uint16_t conn_handle, uint16_t attr_handle,
                           struct ble_gatt_access_ctxt *ctxt, void *arg)
{
    (void)conn_handle;
    uintptr_t tag = (uintptr_t)arg;

    if (ctxt->op == BLE_GATT_ACCESS_OP_READ_DSC) {
        /* Report Reference Descriptor (0x2908): [report_id, report_type(1=Input, 3=Feature)] */
        uint8_t rpt_id = (uint8_t)(tag & 0xFF);
        uint8_t rpt_type = (uint8_t)((tag >> 8) & 0xFF);
        if (rpt_type == 0) rpt_type = 0x01;
        uint8_t ref[2] = { rpt_id, rpt_type };
        return os_mbuf_append(ctxt->om, ref, sizeof(ref)) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
    }

    uint16_t uuid16 = ble_uuid_u16(ctxt->chr->uuid);
    switch (uuid16) {
    case UUID_CHR_HID_INFO:
        return os_mbuf_append(ctxt->om, s_hid_info, sizeof(s_hid_info)) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;

    case UUID_CHR_HID_RPT_MAP:
        return os_mbuf_append(ctxt->om, s_hid_report_map, sizeof(s_hid_report_map)) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;

    case UUID_CHR_HID_PROTO:
        if (ctxt->op == BLE_GATT_ACCESS_OP_READ_CHR) {
            return os_mbuf_append(ctxt->om, &s_protocol_mode, 1) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
        } else if (ctxt->op == BLE_GATT_ACCESS_OP_WRITE_CHR) {
            uint16_t out_len = 0;
            ble_hs_mbuf_to_flat(ctxt->om, &s_protocol_mode, 1, &out_len);
            return 0;
        }
        return BLE_ATT_ERR_UNLIKELY;

    case UUID_CHR_HID_CTRL_PT:
        if (ctxt->op == BLE_GATT_ACCESS_OP_WRITE_CHR) {
            uint8_t cp = 0;
            uint16_t out_len = 0;
            ble_hs_mbuf_to_flat(ctxt->om, &cp, 1, &out_len);
            ESP_LOGD(TAG, "HID Control Point: %u", cp);
            return 0;
        }
        return BLE_ATT_ERR_UNLIKELY;

    case UUID_CHR_HID_REPORT:
        if (ctxt->op == BLE_GATT_ACCESS_OP_READ_CHR) {
            if (attr_handle == s_hdl_hid_kbd) {
                return os_mbuf_append(ctxt->om, s_last_kbd_rpt, sizeof(s_last_kbd_rpt)) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
            } else if (attr_handle == s_hdl_hid_mouse) {
                return os_mbuf_append(ctxt->om, s_last_mouse_rpt, sizeof(s_last_mouse_rpt)) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
            } else if (attr_handle == s_hdl_hid_cons) {
                return os_mbuf_append(ctxt->om, s_last_cons_rpt, sizeof(s_last_cons_rpt)) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
            } else if (attr_handle == s_hdl_hid_touch) {
                return os_mbuf_append(ctxt->om, s_last_touch_rpt, sizeof(s_last_touch_rpt)) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
            } else if (attr_handle == s_hdl_hid_touch_max) {
                return os_mbuf_append(ctxt->om, &s_touch_max_contacts, 1) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
            }
        }
        return 0;

    default:
        return BLE_ATT_ERR_UNLIKELY;
    }
}

static int gatt_access_nus(uint16_t conn_handle, uint16_t attr_handle,
                           struct ble_gatt_access_ctxt *ctxt, void *arg)
{
    (void)conn_handle;
    (void)attr_handle;
    uintptr_t is_rx = (uintptr_t)arg;

    if (is_rx && ctxt->op == BLE_GATT_ACCESS_OP_WRITE_CHR) {
        char buf[384];
        uint16_t len = OS_MBUF_PKTLEN(ctxt->om);
        if (len >= sizeof(buf)) {
            len = sizeof(buf) - 1;
        }
        uint16_t out_len = 0;
        ble_hs_mbuf_to_flat(ctxt->om, buf, len, &out_len);
        buf[out_len] = '\0';

        /* Self-heal bonded peers with a stale GATT handle cache (2-byte CCCD landing on NUS RX) */
        if (tl_ble_is_stale_cccd_payload((const uint8_t *)buf, out_len)) {
            ESP_LOGW(TAG, "Stale bonded GATT cache write (2B CCCD 0x%02x%02x on NUS RX) -> indicating Service Changed",
                     (unsigned)(uint8_t)buf[0], (unsigned)(uint8_t)buf[1]);
            ble_svc_gatt_changed(0x0001, 0xFFFF);
            return 0;
        }

        bool is_noise = false;
        const char *clean = tl_cmd_sanitize_payload(buf, out_len, &is_noise);
        if (!clean || is_noise) {
            ESP_LOGW(TAG, "Ignored non-command/control GATT RX frame (%u B)", out_len);
            return 0;
        }
        size_t clean_len = strlen(clean);

        /* Reject unencrypted sensitive config commands (wifi_set / server_set) */
        bool is_sensitive = (strstr(clean, "\"wifi_set\"") != NULL || strstr(clean, "\"server_set\"") != NULL);
        if (is_sensitive && !s_encrypted) {
            ESP_LOGW(TAG, "Rejected unencrypted sensitive GATT write (%u B)", (unsigned)clean_len);
            ble_agent_tx_notify("{\"ok\":false,\"err\":\"enc_required\"}");
            return BLE_ATT_ERR_INSUFFICIENT_ENC;
        }

        s_app_active = true;
        if (is_sensitive || strstr(clean, "\"text\"") != NULL) {
            ESP_LOGI(TAG, "GATT RX (%u B): [redacted sensitive payload]", (unsigned)clean_len);
        } else {
            ESP_LOGI(TAG, "GATT RX (%u B): %.96s", (unsigned)clean_len, clean);
        }
        if (s_rx_cb && clean_len > 0) {
            s_rx_cb(clean, clean_len);
        }
        return 0;
    }

    if (!is_rx && ctxt->op == BLE_GATT_ACCESS_OP_READ_CHR) {
        return os_mbuf_append(ctxt->om, s_last_tx_msg, strlen(s_last_tx_msg)) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
    }

    return BLE_ATT_ERR_UNLIKELY;
}

/* ---------- GATT Service Table ---------- */

static const struct ble_gatt_svc_def s_gatt_svcs[] = {
    /* 1. Device Information Service (0x180A) */
    {
        .type = BLE_GATT_SVC_TYPE_PRIMARY,
        .uuid = BLE_UUID16_DECLARE(UUID_SVC_DIS),
        .characteristics = (struct ble_gatt_chr_def[]) {
            {
                .uuid = BLE_UUID16_DECLARE(UUID_CHR_MANUFACTURER),
                .access_cb = gatt_access_dis,
                .flags = BLE_GATT_CHR_F_READ,
            },
            {
                .uuid = BLE_UUID16_DECLARE(UUID_CHR_MODEL_NUM),
                .access_cb = gatt_access_dis,
                .flags = BLE_GATT_CHR_F_READ,
            },
            {
                .uuid = BLE_UUID16_DECLARE(UUID_CHR_PNP_ID),
                .access_cb = gatt_access_dis,
                .flags = BLE_GATT_CHR_F_READ,
            },
            {0}
        },
    },
    /* 2. Battery Service (0x180F) */
    {
        .type = BLE_GATT_SVC_TYPE_PRIMARY,
        .uuid = BLE_UUID16_DECLARE(UUID_SVC_BAS),
        .characteristics = (struct ble_gatt_chr_def[]) {
            {
                .uuid = BLE_UUID16_DECLARE(UUID_CHR_BATTERY_LVL),
                .access_cb = gatt_access_bas,
                .val_handle = &s_hdl_bat_lvl,
                .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_NOTIFY,
            },
            {0}
        },
    },
    /* 3. Human Interface Device Service (0x1812) - HOGP */
    {
        .type = BLE_GATT_SVC_TYPE_PRIMARY,
        .uuid = BLE_UUID16_DECLARE(UUID_SVC_HID),
        .characteristics = (struct ble_gatt_chr_def[]) {
            {
                .uuid = BLE_UUID16_DECLARE(UUID_CHR_HID_INFO),
                .access_cb = gatt_access_hid,
                .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_READ_ENC,
            },
            {
                .uuid = BLE_UUID16_DECLARE(UUID_CHR_HID_RPT_MAP),
                .access_cb = gatt_access_hid,
                .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_READ_ENC,
            },
            {
                .uuid = BLE_UUID16_DECLARE(UUID_CHR_HID_CTRL_PT),
                .access_cb = gatt_access_hid,
                .flags = BLE_GATT_CHR_F_WRITE_NO_RSP | BLE_GATT_CHR_F_WRITE_ENC,
            },
            {
                .uuid = BLE_UUID16_DECLARE(UUID_CHR_HID_PROTO),
                .access_cb = gatt_access_hid,
                .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_WRITE_NO_RSP |
                         BLE_GATT_CHR_F_READ_ENC | BLE_GATT_CHR_F_WRITE_ENC,
            },
            /* Input Report 1: Keyboard */
            {
                .uuid = BLE_UUID16_DECLARE(UUID_CHR_HID_REPORT),
                .access_cb = gatt_access_hid,
                .val_handle = &s_hdl_hid_kbd,
                .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_NOTIFY | BLE_GATT_CHR_F_READ_ENC,
                .descriptors = (struct ble_gatt_dsc_def[]) {
                    {
                        .uuid = BLE_UUID16_DECLARE(UUID_DSC_HID_RPT_REF),
                        .att_flags = BLE_ATT_F_READ | BLE_ATT_F_READ_ENC,
                        .access_cb = gatt_access_hid,
                        .arg = (void *)(uintptr_t)RPT_ID_KEYBOARD,
                    },
                    {0}
                },
            },
            /* Input Report 2: Relative Mouse */
            {
                .uuid = BLE_UUID16_DECLARE(UUID_CHR_HID_REPORT),
                .access_cb = gatt_access_hid,
                .val_handle = &s_hdl_hid_mouse,
                .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_NOTIFY | BLE_GATT_CHR_F_READ_ENC,
                .descriptors = (struct ble_gatt_dsc_def[]) {
                    {
                        .uuid = BLE_UUID16_DECLARE(UUID_DSC_HID_RPT_REF),
                        .att_flags = BLE_ATT_F_READ | BLE_ATT_F_READ_ENC,
                        .access_cb = gatt_access_hid,
                        .arg = (void *)(uintptr_t)RPT_ID_MOUSE,
                    },
                    {0}
                },
            },
            /* Input Report 3: Consumer Control */
            {
                .uuid = BLE_UUID16_DECLARE(UUID_CHR_HID_REPORT),
                .access_cb = gatt_access_hid,
                .val_handle = &s_hdl_hid_cons,
                .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_NOTIFY | BLE_GATT_CHR_F_READ_ENC,
                .descriptors = (struct ble_gatt_dsc_def[]) {
                    {
                        .uuid = BLE_UUID16_DECLARE(UUID_DSC_HID_RPT_REF),
                        .att_flags = BLE_ATT_F_READ | BLE_ATT_F_READ_ENC,
                        .access_cb = gatt_access_hid,
                        .arg = (void *)(uintptr_t)RPT_ID_CONSUMER,
                    },
                    {0}
                },
            },
            /* Input Report 4: 2-Finger Multi-Touch Digitizer */
            {
                .uuid = BLE_UUID16_DECLARE(UUID_CHR_HID_REPORT),
                .access_cb = gatt_access_hid,
                .val_handle = &s_hdl_hid_touch,
                .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_NOTIFY | BLE_GATT_CHR_F_READ_ENC,
                .descriptors = (struct ble_gatt_dsc_def[]) {
                    {
                        .uuid = BLE_UUID16_DECLARE(UUID_DSC_HID_RPT_REF),
                        .att_flags = BLE_ATT_F_READ | BLE_ATT_F_READ_ENC,
                        .access_cb = gatt_access_hid,
                        .arg = RPT_REF_ARG(RPT_ID_TOUCH, 0x01),
                    },
                    {0}
                },
            },
            /* Feature Report 5: Multi-Touch Contact Count Maximum (=2) */
            {
                .uuid = BLE_UUID16_DECLARE(UUID_CHR_HID_REPORT),
                .access_cb = gatt_access_hid,
                .val_handle = &s_hdl_hid_touch_max,
                .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_READ_ENC,
                .descriptors = (struct ble_gatt_dsc_def[]) {
                    {
                        .uuid = BLE_UUID16_DECLARE(UUID_DSC_HID_RPT_REF),
                        .att_flags = BLE_ATT_F_READ | BLE_ATT_F_READ_ENC,
                        .access_cb = gatt_access_hid,
                        .arg = RPT_REF_ARG(RPT_ID_TOUCH_MAX, 0x03),
                    },
                    {0}
                },
            },
            {0}
        },
    },
    /* 4. Custom Command Service (Nordic UART UUID) */
    {
        .type = BLE_GATT_SVC_TYPE_PRIMARY,
        .uuid = &s_uuid_nus_svc.u,
        .characteristics = (struct ble_gatt_chr_def[]) {
            {
                .uuid = &s_uuid_nus_rx.u,
                .access_cb = gatt_access_nus,
                .arg = (void *)(uintptr_t)1,
                .flags = BLE_GATT_CHR_F_WRITE | BLE_GATT_CHR_F_WRITE_NO_RSP,
            },
            {
                .uuid = &s_uuid_nus_tx.u,
                .access_cb = gatt_access_nus,
                .arg = (void *)(uintptr_t)0,
                .val_handle = &s_hdl_nus_tx,
                .flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_NOTIFY,
            },
            {0}
        },
    },
    {0}
};

/* ---------- GAP Event Handling & Advertising ---------- */

static void request_fast_conn_params(uint16_t conn_handle)
{
    /* 7.5 ms (6 * 1.25ms) to 15.0 ms (12 * 1.25ms): up to 133Hz HID on modern Android, 15ms fallback on iOS */
    struct ble_gap_upd_params upd = {
        .itvl_min = 6,
        .itvl_max = 12,
        .latency = 0,
        .supervision_timeout = 400,
    };
    int rc = ble_gap_update_params(conn_handle, &upd);
    if (rc != 0) {
        ESP_LOGW(TAG, "ble_gap_update_params rc=%d", rc);
    }
    /* Prefer BLE 2M PHY for lower air latency */
    ble_gap_set_prefered_le_phy(conn_handle,
                                BLE_GAP_LE_PHY_2M_MASK | BLE_GAP_LE_PHY_1M_MASK,
                                BLE_GAP_LE_PHY_2M_MASK | BLE_GAP_LE_PHY_1M_MASK,
                                BLE_GAP_LE_PHY_CODED_ANY);
}

static int gap_event_cb(struct ble_gap_event *event, void *arg)
{
    (void)arg;
    struct ble_gap_conn_desc desc;
    int rc;

    switch (event->type) {
    case BLE_GAP_EVENT_CONNECT:
        if (event->connect.status == 0) {
            s_conn_handle = event->connect.conn_handle;
            s_encrypted = false;
            if (ble_gap_conn_find(s_conn_handle, &desc) == 0) {
                const uint8_t *a = desc.peer_id_addr.val;
                snprintf(s_peer_addr_str, sizeof(s_peer_addr_str),
                         "%02X:%02X:%02X:%02X:%02X:%02X",
                         a[5], a[4], a[3], a[2], a[1], a[0]);
                s_encrypted = desc.sec_state.encrypted;
            }
            ESP_LOGI(TAG, "Connected handle=%u peer=%s enc=%d itvl=%.2fms",
                     s_conn_handle, s_peer_addr_str, s_encrypted,
                     desc.conn_itvl * 1.25f);

            /* Initiate bonding/encryption immediately so iOS & Android bind HID */
            if (!s_encrypted) {
                rc = ble_gap_security_initiate(s_conn_handle);
                if (rc != 0) {
                    ESP_LOGW(TAG, "security_initiate rc=%d", rc);
                }
            } else {
                request_fast_conn_params(s_conn_handle);
            }
            refresh_hid_ready_state();
        } else {
            ESP_LOGW(TAG, "Connect failed status=%d, restarting adv", event->connect.status);
            start_advertising();
        }
        return 0;

    case BLE_GAP_EVENT_DISCONNECT:
        ESP_LOGI(TAG, "Disconnected reason=0x%02x", event->disconnect.reason);
        s_conn_handle = BLE_HS_CONN_HANDLE_NONE;
        s_peer_addr_str[0] = '\0';
        s_encrypted = false;
        s_sub_kbd = false;
        s_sub_mouse = false;
        s_sub_cons = false;
        s_sub_touch = false;
        s_sub_nus_tx = false;
        s_sub_bat = false;
        s_app_active = false;
        start_advertising();
        return 0;

    case BLE_GAP_EVENT_ENC_CHANGE:
        ESP_LOGI(TAG, "Encryption change status=%d", event->enc_change.status);
        if (event->enc_change.status == 0 &&
            ble_gap_conn_find(event->enc_change.conn_handle, &desc) == 0) {
            s_encrypted = desc.sec_state.encrypted;
            ESP_LOGI(TAG, "Link encrypted=%d bonded=%d itvl=%.2fms",
                     desc.sec_state.encrypted, desc.sec_state.bonded,
                     desc.conn_itvl * 1.25f);
            if (s_encrypted) {
                request_fast_conn_params(event->enc_change.conn_handle);
                if (s_gatt_changed_pending_enc) {
                    s_gatt_changed_pending_enc = false;
                    ESP_LOGI(TAG, "Delivering Service Changed indication to encrypted bonded peer");
                    ble_svc_gatt_changed(0x0001, 0xFFFF);
                }
            }
        }
        refresh_hid_ready_state();
        return 0;

    case BLE_GAP_EVENT_CONN_UPDATE:
        if (ble_gap_conn_find(event->conn_update.conn_handle, &desc) == 0) {
            ESP_LOGI(TAG, "Conn params updated: itvl=%.2fms latency=%u timeout=%ums",
                     desc.conn_itvl * 1.25f, desc.conn_latency,
                     desc.supervision_timeout * 10);
        }
        return 0;

    case BLE_GAP_EVENT_SUBSCRIBE:
        if (event->subscribe.attr_handle == s_hdl_hid_kbd) {
            s_sub_kbd = event->subscribe.cur_notify;
        } else if (event->subscribe.attr_handle == s_hdl_hid_mouse) {
            s_sub_mouse = event->subscribe.cur_notify;
        } else if (event->subscribe.attr_handle == s_hdl_hid_cons) {
            s_sub_cons = event->subscribe.cur_notify;
        } else if (event->subscribe.attr_handle == s_hdl_hid_touch) {
            s_sub_touch = event->subscribe.cur_notify;
        } else if (event->subscribe.attr_handle == s_hdl_nus_tx) {
            s_sub_nus_tx = event->subscribe.cur_notify;
            /* Only mark Mobile App active on explicit CCCD write, NOT stale bonded CCCD restore! */
            if (!event->subscribe.cur_notify) {
                s_app_active = false;
            } else if (event->subscribe.reason == BLE_GAP_SUBSCRIBE_REASON_WRITE) {
                s_app_active = true;
            }
        } else if (event->subscribe.attr_handle == s_hdl_bat_lvl) {
            s_sub_bat = event->subscribe.cur_notify;
        }
        ESP_LOGI(TAG, "Subscribe hdl=%u notify=%d (kbd=%d mouse=%d cons=%d touch=%d nus=%d)",
                 event->subscribe.attr_handle, event->subscribe.cur_notify,
                 s_sub_kbd, s_sub_mouse, s_sub_cons, s_sub_touch, s_sub_nus_tx);
        refresh_hid_ready_state();
        return 0;

    case BLE_GAP_EVENT_REPEAT_PAIRING:
        ESP_LOGW(TAG, "Repeat pairing requested, deleting old bond and retrying");
        rc = ble_gap_conn_find(event->repeat_pairing.conn_handle, &desc);
        if (rc == 0) {
            ble_store_util_delete_peer(&desc.peer_id_addr);
        }
        return BLE_GAP_REPEAT_PAIRING_RETRY;

    case BLE_GAP_EVENT_ADV_COMPLETE:
        if (s_conn_handle == BLE_HS_CONN_HANDLE_NONE) {
            start_advertising();
        }
        return 0;

    default:
        return 0;
    }
}

static void start_advertising(void)
{
    struct ble_hs_adv_fields adv_fields = {0};
    adv_fields.flags = BLE_HS_ADV_F_DISC_GEN | BLE_HS_ADV_F_BREDR_UNSUP;
    adv_fields.appearance = HID_APPEARANCE_MOUSE;
    adv_fields.appearance_is_present = 1;

    static const ble_uuid16_t hid_uuids[] = { BLE_UUID16_INIT(UUID_SVC_HID) };
    adv_fields.uuids16 = (ble_uuid16_t *)hid_uuids;
    adv_fields.num_uuids16 = 1;
    adv_fields.uuids16_is_complete = 1;

    adv_fields.name = (uint8_t *)DEVICE_NAME;
    adv_fields.name_len = strlen(DEVICE_NAME);
    adv_fields.name_is_complete = 1;

    int rc = ble_gap_adv_set_fields(&adv_fields);
    if (rc != 0) {
        ESP_LOGE(TAG, "ble_gap_adv_set_fields failed: %d", rc);
        return;
    }

    /* Scan response advertises the 128-bit NUS Command Service UUID */
    struct ble_hs_adv_fields rsp_fields = {0};
    rsp_fields.uuids128 = (ble_uuid128_t *)&s_uuid_nus_svc;
    rsp_fields.num_uuids128 = 1;
    rsp_fields.uuids128_is_complete = 1;

    rc = ble_gap_adv_rsp_set_fields(&rsp_fields);
    if (rc != 0) {
        ESP_LOGW(TAG, "ble_gap_adv_rsp_set_fields failed: %d", rc);
    }

    struct ble_gap_adv_params adv_params = {0};
    adv_params.conn_mode = BLE_GAP_CONN_MODE_UND;
    adv_params.disc_mode = BLE_GAP_DISC_MODE_GEN;
    adv_params.itvl_min = BLE_GAP_ADV_FAST_INTERVAL1_MIN;
    adv_params.itvl_max = BLE_GAP_ADV_FAST_INTERVAL1_MAX;

    rc = ble_gap_adv_start(s_own_addr_type, NULL, BLE_HS_FOREVER,
                           &adv_params, gap_event_cb, NULL);
    if (rc != 0) {
        ESP_LOGE(TAG, "ble_gap_adv_start failed: %d", rc);
        return;
    }

    ESP_LOGI(TAG, "Advertising as '%s' (HID 0x1812 + NUS GATT)", DEVICE_NAME);
    notify_state(BLE_AGENT_STATE_ADVERTISING);
}

static void on_nimble_reset(int reason)
{
    ESP_LOGE(TAG, "NimBLE reset reason=%d", reason);
    s_conn_handle = BLE_HS_CONN_HANDLE_NONE;
    s_encrypted = false;
    s_sub_kbd = false;
    s_sub_mouse = false;
    s_sub_cons = false;
    s_sub_touch = false;
    s_sub_nus_tx = false;
    s_app_active = false;
}

static void check_and_indicate_gatt_layout_change(void)
{
    char cur_sig[48];
    snprintf(cur_sig, sizeof(cur_sig), "tx%u_tm%u_t%u_b%u",
             (unsigned)s_hdl_nus_tx,
             (unsigned)s_hdl_hid_touch_max,
             (unsigned)s_hdl_hid_touch,
             (unsigned)s_hdl_bat_lvl);

    nvs_handle_t nvs = 0;
    char prev_sig[48] = "";
    bool changed = true;
    if (nvs_open("touchlink", NVS_READWRITE, &nvs) == ESP_OK) {
        size_t sz = sizeof(prev_sig);
        if (nvs_get_str(nvs, "gatt_sig", prev_sig, &sz) == ESP_OK &&
            strcmp(prev_sig, cur_sig) == 0) {
            changed = false;
        }
        if (changed) {
            nvs_set_str(nvs, "gatt_sig", cur_sig);
            nvs_commit(nvs);
        }
        nvs_close(nvs);
    }

    if (changed) {
        s_gatt_changed_pending_enc = true;
        ESP_LOGW(TAG, "GATT handle layout updated ('%s' -> '%s') -> indicating Service Changed (0x0001..0xFFFF)",
                 prev_sig[0] ? prev_sig : "legacy", cur_sig);
        ble_svc_gatt_changed(0x0001, 0xFFFF);
    }
}

static void on_nimble_sync(void)
{
    int rc = ble_hs_util_ensure_addr(0);
    if (rc != 0) {
        ESP_LOGE(TAG, "ble_hs_util_ensure_addr failed: %d", rc);
        return;
    }
    rc = ble_hs_id_infer_auto(0, &s_own_addr_type);
    if (rc != 0) {
        ESP_LOGE(TAG, "ble_hs_id_infer_auto failed: %d", rc);
        return;
    }
    uint8_t addr[6] = {0};
    ble_hs_id_copy_addr(s_own_addr_type, addr, NULL);
    ESP_LOGI(TAG, "BLE Ready | Addr: %02X:%02X:%02X:%02X:%02X:%02X",
             addr[5], addr[4], addr[3], addr[2], addr[1], addr[0]);
    check_and_indicate_gatt_layout_change();
    start_advertising();
}

static void nimble_host_task(void *param)
{
    (void)param;
    nimble_port_run();
    nimble_port_freertos_deinit();
}

/* ---------- Public API ---------- */

esp_err_t ble_agent_init(ble_agent_rx_cb_t rx_cb, ble_agent_state_cb_t state_cb)
{
    s_rx_cb = rx_cb;
    s_state_cb = state_cb;
    if (!s_hid_mux) {
        s_hid_mux = xSemaphoreCreateMutex();
    }

    esp_err_t ret = nimble_port_init();
    if (ret != ESP_OK) {
        ESP_LOGE(TAG, "nimble_port_init failed: %s", esp_err_to_name(ret));
        return ret;
    }

    ble_hs_cfg.reset_cb = on_nimble_reset;
    ble_hs_cfg.sync_cb = on_nimble_sync;
    ble_hs_cfg.store_status_cb = ble_store_util_status_rr;

    /* Just Works + Bonding + Secure Connections (iOS & Android HOGP compliant) */
    ble_hs_cfg.sm_io_cap = BLE_SM_IO_CAP_NO_IO;
    ble_hs_cfg.sm_bonding = 1;
    ble_hs_cfg.sm_mitm = 0;
    ble_hs_cfg.sm_sc = 1;
    ble_hs_cfg.sm_our_key_dist = BLE_SM_PAIR_KEY_DIST_ENC | BLE_SM_PAIR_KEY_DIST_ID;
    ble_hs_cfg.sm_their_key_dist = BLE_SM_PAIR_KEY_DIST_ENC | BLE_SM_PAIR_KEY_DIST_ID;

    ble_svc_gap_init();
    ble_svc_gatt_init();

    int rc = ble_gatts_count_cfg(s_gatt_svcs);
    if (rc != 0) {
        ESP_LOGE(TAG, "ble_gatts_count_cfg failed: %d", rc);
        return ESP_FAIL;
    }
    rc = ble_gatts_add_svcs(s_gatt_svcs);
    if (rc != 0) {
        ESP_LOGE(TAG, "ble_gatts_add_svcs failed: %d", rc);
        return ESP_FAIL;
    }

    ble_svc_gap_device_name_set(DEVICE_NAME);
    ble_svc_gap_device_appearance_set(HID_APPEARANCE_MOUSE);
    ble_store_config_init();

    nimble_port_freertos_init(nimble_host_task);
    return ESP_OK;
}

ble_agent_state_t ble_agent_get_state(void)
{
    return s_state;
}

bool ble_agent_is_connected(void)
{
    return s_conn_handle != BLE_HS_CONN_HANDLE_NONE;
}

bool ble_agent_is_hid_ready(void)
{
    return s_state == BLE_AGENT_STATE_HID_READY;
}

bool ble_agent_is_touch_ready(void)
{
    return s_encrypted && s_sub_touch;
}

bool ble_agent_is_app_connected(void)
{
    return s_conn_handle != BLE_HS_CONN_HANDLE_NONE && s_sub_nus_tx && s_app_active;
}

static esp_err_t send_notify_handle(uint16_t handle, const void *data, size_t len)
{
    if (s_conn_handle == BLE_HS_CONN_HANDLE_NONE || handle == 0) {
        return ESP_ERR_INVALID_STATE;
    }
    struct os_mbuf *om = ble_hs_mbuf_from_flat(data, len);
    if (!om) {
        return ESP_ERR_NO_MEM;
    }
    int rc = ble_gatts_notify_custom(s_conn_handle, handle, om);
    return rc == 0 ? ESP_OK : ESP_FAIL;
}

static esp_err_t send_notify_with_retry(uint16_t handle, const void *data, size_t len, int retries)
{
    esp_err_t rc = ESP_FAIL;
    for (int i = 0; i <= retries; i++) {
        rc = send_notify_handle(handle, data, len);
        if (rc == ESP_OK || rc == ESP_ERR_INVALID_STATE) {
            return rc;
        }
        vTaskDelay(pdMS_TO_TICKS(5));
    }
    return rc;
}

esp_err_t ble_agent_send_mouse(uint8_t buttons, int8_t dx, int8_t dy, int8_t wheel)
{
    if (s_hid_mux) xSemaphoreTake(s_hid_mux, pdMS_TO_TICKS(50));
    s_last_mouse_rpt[0] = buttons & 0x07;
    s_last_mouse_rpt[1] = (uint8_t)dx;
    s_last_mouse_rpt[2] = (uint8_t)dy;
    s_last_mouse_rpt[3] = (uint8_t)wheel;
    esp_err_t rc = s_sub_mouse
        ? send_notify_handle(s_hdl_hid_mouse, s_last_mouse_rpt, sizeof(s_last_mouse_rpt))
        : ESP_ERR_INVALID_STATE;
    if (s_hid_mux) xSemaphoreGive(s_hid_mux);
    return rc;
}

esp_err_t ble_agent_send_keyboard(uint8_t modifier, const uint8_t keys[6])
{
    if (s_hid_mux) xSemaphoreTake(s_hid_mux, pdMS_TO_TICKS(50));
    s_last_kbd_rpt[0] = modifier;
    s_last_kbd_rpt[1] = 0;
    if (keys) {
        memcpy(&s_last_kbd_rpt[2], keys, 6);
    } else {
        memset(&s_last_kbd_rpt[2], 0, 6);
    }
    esp_err_t rc = s_sub_kbd
        ? send_notify_handle(s_hdl_hid_kbd, s_last_kbd_rpt, sizeof(s_last_kbd_rpt))
        : ESP_ERR_INVALID_STATE;
    if (s_hid_mux) xSemaphoreGive(s_hid_mux);
    return rc;
}

esp_err_t ble_agent_send_consumer(uint16_t usage)
{
    if (s_hid_mux) xSemaphoreTake(s_hid_mux, pdMS_TO_TICKS(50));
    s_last_cons_rpt[0] = (uint8_t)(usage & 0xFF);
    s_last_cons_rpt[1] = (uint8_t)((usage >> 8) & 0xFF);
    esp_err_t rc = s_sub_cons
        ? send_notify_handle(s_hdl_hid_cons, s_last_cons_rpt, sizeof(s_last_cons_rpt))
        : ESP_ERR_INVALID_STATE;
    if (s_hid_mux) xSemaphoreGive(s_hid_mux);
    return rc;
}

esp_err_t ble_agent_send_multitouch(const ble_touch_contact_t *contacts, uint8_t count)
{
    if (count > 2) count = 2;
    if (count > 0 && !contacts) return ESP_ERR_INVALID_ARG;

    if (s_hid_mux) xSemaphoreTake(s_hid_mux, pdMS_TO_TICKS(50));
    memset(s_last_touch_rpt, 0, sizeof(s_last_touch_rpt));

    bool any_down = false;
    for (uint8_t i = 0; i < count; i++) {
        uint16_t x = contacts[i].x > 32767 ? 32767 : contacts[i].x;
        uint16_t y = contacts[i].y > 32767 ? 32767 : contacts[i].y;
        uint8_t off = i * 6;
        s_last_touch_rpt[off + 0] = contacts[i].down ? 0x03 : 0x00; /* bit0=TipSwitch, bit1=InRange */
        s_last_touch_rpt[off + 1] = contacts[i].id & 0x7F;
        s_last_touch_rpt[off + 2] = (uint8_t)(x & 0xFF);
        s_last_touch_rpt[off + 3] = (uint8_t)((x >> 8) & 0xFF);
        s_last_touch_rpt[off + 4] = (uint8_t)(y & 0xFF);
        s_last_touch_rpt[off + 5] = (uint8_t)((y >> 8) & 0xFF);
        if (contacts[i].down) any_down = true;
    }
    /* Contact Count: parallel mode reports how many contact slots in this frame carry valid press/release data */
    s_last_touch_rpt[12] = count;
    uint16_t scan_time = (uint16_t)((esp_timer_get_time() / 100LL) & 0xFFFF);
    s_last_touch_rpt[13] = (uint8_t)(scan_time & 0xFF);
    s_last_touch_rpt[14] = (uint8_t)((scan_time >> 8) & 0xFF);

    esp_err_t rc;
    if (!s_sub_touch) {
        rc = ESP_ERR_INVALID_STATE;
    } else if (!any_down) {
        /* Retry all-fingers-up release reports so touch never gets stuck on transient mbuf exhaustion */
        rc = send_notify_with_retry(s_hdl_hid_touch, s_last_touch_rpt, sizeof(s_last_touch_rpt), 3);
        if (count > 0 && rc == ESP_OK) {
            /* Emit trailing ContactCount=0 clear frame for iOS/iPadOS AssistiveTouch & strict HID digitizers */
            memset(s_last_touch_rpt, 0, sizeof(s_last_touch_rpt));
            uint16_t clear_scan = (uint16_t)(((esp_timer_get_time() / 100LL) + 1LL) & 0xFFFF);
            s_last_touch_rpt[13] = (uint8_t)(clear_scan & 0xFF);
            s_last_touch_rpt[14] = (uint8_t)((clear_scan >> 8) & 0xFF);
            send_notify_with_retry(s_hdl_hid_touch, s_last_touch_rpt, sizeof(s_last_touch_rpt), 2);
        }
    } else {
        rc = send_notify_handle(s_hdl_hid_touch, s_last_touch_rpt, sizeof(s_last_touch_rpt));
    }
    if (s_hid_mux) xSemaphoreGive(s_hid_mux);
    return rc;
}

esp_err_t ble_agent_send_touch(bool down, uint16_t x, uint16_t y)
{
    ble_touch_contact_t c = { .down = down, .id = 0, .x = x, .y = y };
    return ble_agent_send_multitouch(&c, 1);
}

void ble_agent_release_all(void)
{
    if (s_hid_mux) xSemaphoreTake(s_hid_mux, pdMS_TO_TICKS(80));
    if (s_sub_mouse) {
        memset(s_last_mouse_rpt, 0, sizeof(s_last_mouse_rpt));
        send_notify_with_retry(s_hdl_hid_mouse, s_last_mouse_rpt, sizeof(s_last_mouse_rpt), 2);
    }
    if (s_sub_kbd) {
        memset(s_last_kbd_rpt, 0, sizeof(s_last_kbd_rpt));
        send_notify_with_retry(s_hdl_hid_kbd, s_last_kbd_rpt, sizeof(s_last_kbd_rpt), 2);
    }
    if (s_sub_cons) {
        memset(s_last_cons_rpt, 0, sizeof(s_last_cons_rpt));
        send_notify_with_retry(s_hdl_hid_cons, s_last_cons_rpt, sizeof(s_last_cons_rpt), 2);
    }
    if (s_sub_touch) {
        /* Release BOTH finger slots (id=0 and id=1) cleanly */
        memset(s_last_touch_rpt, 0, sizeof(s_last_touch_rpt));
        s_last_touch_rpt[1] = 0;
        s_last_touch_rpt[7] = 1;
        s_last_touch_rpt[12] = 2;
        uint16_t scan_time = (uint16_t)((esp_timer_get_time() / 100LL) & 0xFFFF);
        s_last_touch_rpt[13] = (uint8_t)(scan_time & 0xFF);
        s_last_touch_rpt[14] = (uint8_t)((scan_time >> 8) & 0xFF);
        send_notify_with_retry(s_hdl_hid_touch, s_last_touch_rpt, sizeof(s_last_touch_rpt), 3);
        memset(s_last_touch_rpt, 0, sizeof(s_last_touch_rpt));
        uint16_t clear_scan = (uint16_t)(((esp_timer_get_time() / 100LL) + 1LL) & 0xFFFF);
        s_last_touch_rpt[13] = (uint8_t)(clear_scan & 0xFF);
        s_last_touch_rpt[14] = (uint8_t)((clear_scan >> 8) & 0xFF);
        send_notify_with_retry(s_hdl_hid_touch, s_last_touch_rpt, sizeof(s_last_touch_rpt), 2);
    }
    if (s_hid_mux) xSemaphoreGive(s_hid_mux);
}

esp_err_t ble_agent_tx_notify(const char *msg)
{
    if (!msg) {
        return ESP_ERR_INVALID_ARG;
    }
    snprintf(s_last_tx_msg, sizeof(s_last_tx_msg), "%s", msg);
    if (!s_sub_nus_tx) {
        return ESP_ERR_INVALID_STATE;
    }
    return send_notify_handle(s_hdl_nus_tx, s_last_tx_msg, strlen(s_last_tx_msg));
}

void ble_agent_set_battery_level(uint8_t level)
{
    if (level > 100) {
        level = 100;
    }
    s_battery_level = level;
    if (s_sub_bat) {
        send_notify_handle(s_hdl_bat_lvl, &s_battery_level, 1);
    }
}

esp_err_t ble_agent_clear_bonds(void)
{
    ESP_LOGW(TAG, "Clearing all BLE bonds...");
    if (s_conn_handle != BLE_HS_CONN_HANDLE_NONE) {
        ble_gap_terminate(s_conn_handle, BLE_ERR_REM_USER_CONN_TERM);
    }
    int rc = ble_store_clear();
    if (rc != 0) {
        ESP_LOGE(TAG, "ble_store_clear rc=%d", rc);
        return ESP_FAIL;
    }
    if (s_conn_handle == BLE_HS_CONN_HANDLE_NONE) {
        ble_gap_adv_stop();
        start_advertising();
    }
    return ESP_OK;
}

void ble_agent_get_mac_str(char *out, size_t len)
{
    if (!out || len == 0) return;
    uint8_t mac[6] = {0};
    if (esp_read_mac(mac, ESP_MAC_BT) == ESP_OK) {
        snprintf(out, len, "%02X:%02X:%02X:%02X:%02X:%02X",
                 mac[0], mac[1], mac[2], mac[3], mac[4], mac[5]);
    } else {
        snprintf(out, len, "00:00:00:00:00:00");
    }
}
