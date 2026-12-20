#include <arpa/inet.h>
#include <assert.h>
#include <netinet/in.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#include "cJSON.h"
#include "esp_timer.h"
#include "test_stubs.h"
#include "ws_direct.h"

static int s_ctrl_sock = -1;

static int ctrl_connect(int port)
{
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    assert(fd >= 0);
    struct sockaddr_in addr = {
        .sin_family = AF_INET,
        .sin_port = htons((uint16_t)port),
    };
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    int rc = connect(fd, (struct sockaddr *)&addr, sizeof(addr));
    assert(rc == 0);
    return fd;
}

static cJSON *ctrl_call(const char *json_line)
{
    size_t len = strlen(json_line);
    assert(send(s_ctrl_sock, json_line, len, 0) == (ssize_t)len);
    assert(send(s_ctrl_sock, "\n", 1, 0) == 1);

    char buf[16384];
    size_t pos = 0;
    while (pos + 1 < sizeof(buf)) {
        char ch;
        ssize_t r = recv(s_ctrl_sock, &ch, 1, 0);
        assert(r == 1);
        if (ch == '\n') break;
        buf[pos++] = ch;
    }
    buf[pos] = '\0';
    cJSON *root = cJSON_Parse(buf);
    assert(root != NULL);
    return root;
}

static int wait_for_mode(ws_direct_mode_t target, int timeout_ms)
{
    int elapsed = 0;
    while (elapsed < timeout_ms) {
        if (ws_direct_get_mode() == target) return 1;
        usleep(50000);
        elapsed += 50;
    }
    return ws_direct_get_mode() == target;
}

static int wait_for_stat_ge(const char *field, int target, int timeout_ms)
{
    int elapsed = 0;
    while (elapsed < timeout_ms) {
        cJSON *st = ctrl_call("{\"cmd\":\"get_stats\"}");
        int val = cJSON_GetObjectItem(st, field)->valueint;
        cJSON_Delete(st);
        if (val >= target) return 1;
        usleep(100000);
        elapsed += 100;
    }
    return 0;
}

static int wait_for_stat_eq(const char *field, int target, int timeout_ms)
{
    int elapsed = 0;
    while (elapsed < timeout_ms) {
        cJSON *st = ctrl_call("{\"cmd\":\"get_stats\"}");
        int val = cJSON_GetObjectItem(st, field)->valueint;
        cJSON_Delete(st);
        if (val == target) return 1;
        usleep(100000);
        elapsed += 100;
    }
    return 0;
}

int main(int argc, char **argv)
{
    if (argc < 3) {
        fprintf(stderr, "Usage: %s <ws_port> <ctrl_port> [--repro-only]\n", argv[0]);
        return 2;
    }
    int ws_port = atoi(argv[1]);
    int ctrl_port = atoi(argv[2]);
    bool repro_only = (argc >= 4 && strcmp(argv[3], "--repro-only") == 0);

    s_ctrl_sock = ctrl_connect(ctrl_port);

    char ws_url[128];
    snprintf(ws_url, sizeof(ws_url), "ws://127.0.0.1:%d/ws/v1/device", ws_port);
    stub_reset(ws_url, "esp_test_01", "tok_redacted");

    assert(ws_direct_init() == 0);

    /* 1. Initial connect + register + heartbeat */
    printf("[CASE 1] Initial connect, register, and heartbeat...\n");
    assert(wait_for_mode(WS_DIRECT_REGISTERED, 5000));
    assert(wait_for_stat_ge("register_count", 1, 2000));
    test_shim_advance_time_ms(15200);
    assert(wait_for_stat_ge("heartbeat_count", 1, 2000));
    printf("[PASS] CASE 1: registered and sent heartbeat\n");

    /* 2. Server sends server.draining + CLOSE 1012 */
    printf("[CASE 2] Server sends server.draining + CLOSE 1012 (restarting)...\n");
    cJSON_Delete(ctrl_call("{\"cmd\":\"send_draining_close\",\"code\":1012,\"reason\":\"Service restart\"}"));
    assert(wait_for_stat_eq("active_connections", 0, 3000));

    if (repro_only) {
        /* Wait 6 seconds and observe whether pre-fix firmware recovers */
        sleep(6);
        cJSON *st = ctrl_call("{\"cmd\":\"get_stats\"}");
        int regs = cJSON_GetObjectItem(st, "register_count")->valueint;
        int active = cJSON_GetObjectItem(st, "active_connections")->valueint;
        int echoes = cJSON_GetObjectItem(st, "close_echo_count")->valueint;
        cJSON_Delete(st);
        printf("[REPRO] mode=%d active_connections=%d register_count=%d close_echo_count=%d\n",
               (int)ws_direct_get_mode(), active, regs, echoes);
        if (regs < 2 || ws_direct_get_mode() != WS_DIRECT_REGISTERED) {
            printf("[REPRODUCED_BUG] After CLOSE 1012, client stayed stuck (mode=%d, regs=%d)\n",
                   (int)ws_direct_get_mode(), regs);
            return 10;
        }
        return 0;
    }

    /* Post-fix: should recover, re-register, and resume heartbeat */
    assert(wait_for_mode(WS_DIRECT_REGISTERED, 8000));
    assert(wait_for_stat_ge("register_count", 2, 3000));
    test_shim_advance_time_ms(15200);
    assert(wait_for_stat_ge("heartbeat_count", 2, 2000));
    printf("[PASS] CASE 2: recovered from CLOSE 1012, re-registered, and resumed heartbeat\n");

    /* 3. Repeated CLOSE 1012 rate-limiting (backoff check) */
    printf("[CASE 3] Repeated CLOSE 1012 rate limiting (no reconnect storm)...\n");
    cJSON_Delete(ctrl_call("{\"cmd\":\"reset_stats\"}"));
    cJSON_Delete(ctrl_call("{\"cmd\":\"set_auto_close\",\"code\":1012}"));
    /* Trigger first close */
    cJSON_Delete(ctrl_call("{\"cmd\":\"send_close\",\"code\":1012,\"reason\":\"Restart loop\"}"));
    /* Wait 7.5s: with 2s + 4s + 8s backoff, should get at most 3 reconnects (definitely <= 4, no 500ms storm!) */
    sleep(7);
    cJSON_Delete(ctrl_call("{\"cmd\":\"set_auto_close\",\"code\":0}"));
    cJSON *st3 = ctrl_call("{\"cmd\":\"get_stats\"}");
    int conns3 = cJSON_GetObjectItem(st3, "connections_total")->valueint;
    cJSON_Delete(st3);
    printf("  connections in 7s storm window = %d (expected bounded 1..4)\n", conns3);
    assert(conns3 >= 1 && conns3 <= 4);
    /* Now auto_close is off; wait for next backoff to recover cleanly */
    assert(wait_for_mode(WS_DIRECT_REGISTERED, 16000));
    printf("[PASS] CASE 3: backoff bounded storm (%d connects in 7s) and recovered once server healthy\n", conns3);

    /* 4. App takeover must yield and NOT reconnect, even after a prior CLOSE */
    printf("[CASE 4] Mobile App BLE NUS takeover yields WS and blocks reconnect...\n");
    cJSON_Delete(ctrl_call("{\"cmd\":\"reset_stats\"}"));
    stub_set_app_connected(true);
    assert(wait_for_mode(WS_DIRECT_YIELDED_APP, 3000));
    assert(wait_for_stat_eq("active_connections", 0, 3000));
    sleep(3);
    cJSON *st4 = ctrl_call("{\"cmd\":\"get_stats\"}");
    assert(cJSON_GetObjectItem(st4, "connections_total")->valueint == 0);
    cJSON_Delete(st4);
    printf("[PASS] CASE 4: yielded to App and stayed disconnected\n");

    /* 5. App release while Wi-Fi connected restores WS */
    printf("[CASE 5] Mobile App release with Wi-Fi up restores WS...\n");
    stub_set_app_connected(false);
    assert(wait_for_mode(WS_DIRECT_REGISTERED, 5000));
    assert(wait_for_stat_ge("register_count", 1, 2000));
    printf("[PASS] CASE 5: restored direct WS after App release\n");

    /* 6. Wi-Fi disconnect stops WS and blocks reconnect; Wi-Fi restore recovers */
    printf("[CASE 6] Wi-Fi disconnect stops WS and blocks reconnect...\n");
    cJSON_Delete(ctrl_call("{\"cmd\":\"reset_stats\"}"));
    stub_set_wifi_connected(false);
    assert(wait_for_mode(WS_DIRECT_OFFLINE, 3000));
    assert(wait_for_stat_eq("active_connections", 0, 3000));
    sleep(3);
    cJSON *st6 = ctrl_call("{\"cmd\":\"get_stats\"}");
    assert(cJSON_GetObjectItem(st6, "connections_total")->valueint == 0);
    cJSON_Delete(st6);
    stub_set_wifi_connected(true);
    assert(wait_for_mode(WS_DIRECT_REGISTERED, 5000));
    printf("[PASS] CASE 6: Wi-Fi disconnect quiet, Wi-Fi restore recovered\n");

    /* 7. Config switch reconnects with new device_id; empty config stays offline */
    printf("[CASE 7] Config switch reconnects with new identity; empty config stays offline...\n");
    cJSON_Delete(ctrl_call("{\"cmd\":\"reset_stats\"}"));
    stub_set_server_cfg(ws_url, "esp_test_02", "tok_redacted_2");
    ws_direct_notify_config_changed();
    assert(wait_for_stat_ge("register_count", 1, 5000));
    assert(wait_for_mode(WS_DIRECT_REGISTERED, 5000));
    cJSON *st7 = ctrl_call("{\"cmd\":\"get_stats\"}");
    assert(cJSON_GetObjectItem(st7, "active_connections")->valueint == 1);
    cJSON *reqlines = cJSON_GetObjectItem(st7, "req_lines");
    assert(cJSON_GetArraySize(reqlines) == 1);
    assert(strstr(cJSON_GetArrayItem(reqlines, 0)->valuestring, "device_id=esp_test_02") != NULL);
    cJSON_Delete(st7);

    /* Clear config -> must stop and NOT reconnect */
    stub_set_server_cfg("", "esp_test_02", "tok_redacted_2");
    ws_direct_notify_config_changed();
    assert(wait_for_mode(WS_DIRECT_OFFLINE, 3000));
    assert(wait_for_stat_eq("active_connections", 0, 3000));
    sleep(2);
    cJSON *st7b = ctrl_call("{\"cmd\":\"get_stats\"}");
    assert(cJSON_GetObjectItem(st7b, "active_connections")->valueint == 0);
    cJSON_Delete(st7b);
    /* Restore valid config */
    stub_set_server_cfg(ws_url, "esp_test_02", "tok_redacted_2");
    ws_direct_notify_config_changed();
    assert(wait_for_mode(WS_DIRECT_REGISTERED, 5000));
    printf("[PASS] CASE 7: config switch & empty config handling verified\n");

    /* 8. Avoid duplicate/stale queued actions across CLOSE 1012 */
    printf("[CASE 8] Queued stale action dropped on CLOSE 1012 (no duplicate/stale execution)...\n");
    stub_reset_counters();
    stub_set_cmd_delay_ms(300);
    cJSON_Delete(ctrl_call("{\"cmd\":\"send_action\",\"id\":\"act_inflight\"}"));
    usleep(50000);
    cJSON_Delete(ctrl_call("{\"cmd\":\"send_action\",\"id\":\"act_queued_stale\"}"));
    usleep(20000);
    cJSON_Delete(ctrl_call("{\"cmd\":\"send_draining_close\",\"code\":1012,\"reason\":\"Draining\"}"));
    assert(wait_for_stat_eq("active_connections", 0, 3000));
    stub_set_cmd_delay_ms(0);
    /* Recover */
    assert(wait_for_mode(WS_DIRECT_REGISTERED, 8000));
    int executed = stub_get_action_exec_count();
    int estops = stub_get_emergency_stop_count();
    printf("  executed=%d (must be 1, not 2!), emergency_stops=%d\n", executed, estops);
    assert(executed == 1);
    assert(estops >= 1);
    cJSON *st8 = ctrl_call("{\"cmd\":\"get_stats\"}");
    assert(cJSON_GetObjectItem(st8, "active_connections")->valueint == 1);
    cJSON *reg_ids = cJSON_GetObjectItem(st8, "reg_ids");
    int rcnt = cJSON_GetArraySize(reg_ids);
    assert(rcnt >= 2);
    assert(strcmp(cJSON_GetArrayItem(reg_ids, rcnt - 1)->valuestring,
                  cJSON_GetArrayItem(reg_ids, rcnt - 2)->valuestring) != 0);
    cJSON_Delete(st8);
    printf("[PASS] CASE 8: stale queued action dropped, unique reg_ids, single active session\n");

#ifdef WS_DIRECT_HAS_STOP_API
    /* 9. Explicit ws_direct_stop() blocks reconnect; ws_direct_start() resumes */
    printf("[CASE 9] Explicit ws_direct_stop() blocks reconnect; ws_direct_start() resumes...\n");
    cJSON_Delete(ctrl_call("{\"cmd\":\"reset_stats\"}"));
    ws_direct_stop();
    assert(ws_direct_get_mode() == WS_DIRECT_OFFLINE);
    assert(wait_for_stat_eq("active_connections", 0, 3000));
    sleep(3);
    cJSON *st9 = ctrl_call("{\"cmd\":\"get_stats\"}");
    assert(cJSON_GetObjectItem(st9, "connections_total")->valueint == 0);
    cJSON_Delete(st9);
    ws_direct_start();
    assert(wait_for_mode(WS_DIRECT_REGISTERED, 5000));
    printf("[PASS] CASE 9: explicit stop/start verified\n");
#endif

    /* 10. Unexpected TCP drop preserves auto_reconnect (30s) & emergency stop */
    printf("[CASE 10] Unexpected TCP drop triggers emergency stop and preserves auto_reconnect...\n");
    cJSON_Delete(ctrl_call("{\"cmd\":\"reset_stats\"}"));
    stub_reset_counters();
    cJSON_Delete(ctrl_call("{\"cmd\":\"drop_tcp\"}"));
    assert(wait_for_mode(WS_DIRECT_CONNECTING, 4000));
    assert(stub_get_emergency_stop_count() >= 1);
    printf("  waiting up to 34s for esp_websocket_client auto_reconnect (30s)...\n");
    assert(wait_for_mode(WS_DIRECT_REGISTERED, 35000));
    assert(wait_for_stat_ge("register_count", 1, 2000));
    printf("[PASS] CASE 10: unexpected TCP drop recovered via auto_reconnect\n");

    printf("\nALL HOST TESTS PASSED\n");
    close(s_ctrl_sock);
    return 0;
}
