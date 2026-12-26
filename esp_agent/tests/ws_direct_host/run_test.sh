#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ESP_AGENT_DIR="$(cd "$SCRIPT_DIR/../.." && pwd)"
IDF_PATH="${IDF_PATH:-$HOME/esp/esp-idf}"
WS_CLIENT_DIR="${WS_CLIENT_DIR:-$ESP_AGENT_DIR/managed_components/espressif__esp_websocket_client}"
CJSON_DIR="${CJSON_DIR:-$ESP_AGENT_DIR/managed_components/espressif__cjson/cJSON}"
BUILD_DIR="${BUILD_DIR:-$SCRIPT_DIR/.build}"
OUT_BIN="$BUILD_DIR/test_ws_direct"

mkdir -p "$BUILD_DIR"

EXTRA_CFLAGS=()
if grep -q "ws_direct_stop" "$ESP_AGENT_DIR/main/ws_direct.h"; then
    EXTRA_CFLAGS+=("-DWS_DIRECT_HAS_STOP_API=1")
fi

echo "Compiling host test against:"
echo "  ws_direct.c : $ESP_AGENT_DIR/main/ws_direct.c"
echo "  ws_client   : $WS_CLIENT_DIR/esp_websocket_client.c"
echo "  IDF_PATH    : $IDF_PATH"

clang -g -O1 -Wall -Wextra -Wno-unused-parameter -Wno-sign-compare -Wno-format -Wno-c23-extensions -pthread \
    -include "$SCRIPT_DIR/shims/sdkconfig.h" \
    ${EXTRA_CFLAGS[@]+"${EXTRA_CFLAGS[@]}"} \
    -I"$SCRIPT_DIR/shims" \
    -I"$ESP_AGENT_DIR/main" \
    -I"$WS_CLIENT_DIR/include" \
    -I"$CJSON_DIR" \
    -I"$IDF_PATH/components/tcp_transport/include" \
    -I"$IDF_PATH/components/tcp_transport/private_include" \
    -I"$IDF_PATH/components/http_parser" \
    "$SCRIPT_DIR/test_ws_direct.c" \
    "$SCRIPT_DIR/test_stubs.c" \
    "$SCRIPT_DIR/shims/host_shims.c" \
    "$ESP_AGENT_DIR/main/tl_core.c" \
    "$ESP_AGENT_DIR/main/ws_direct.c" \
    "$WS_CLIENT_DIR/esp_websocket_client.c" \
    "$IDF_PATH/components/tcp_transport/transport.c" \
    "$IDF_PATH/components/tcp_transport/transport_internal.c" \
    "$IDF_PATH/components/tcp_transport/transport_ws.c" \
    "$IDF_PATH/components/http_parser/http_parser.c" \
    "$CJSON_DIR/cJSON.c" \
    -o "$OUT_BIN"

SERVER_INFO_FILE="$BUILD_DIR/server_info.json"
rm -f "$SERVER_INFO_FILE"
python3 "$SCRIPT_DIR/ws_test_server.py" > "$SERVER_INFO_FILE" 2>&1 &
SRV_PID=$!
trap 'kill "$SRV_PID" 2>/dev/null || true' EXIT

for _ in $(seq 1 50); do
    if [[ -s "$SERVER_INFO_FILE" ]]; then
        break
    fi
    sleep 0.1
done

WS_PORT=$(python3 -c "import json; print(json.load(open('$SERVER_INFO_FILE'))['ws_port'])")
CTRL_PORT=$(python3 -c "import json; print(json.load(open('$SERVER_INFO_FILE'))['ctrl_port'])")
echo "Local test server listening: ws=127.0.0.1:$WS_PORT ctrl=127.0.0.1:$CTRL_PORT"

"$OUT_BIN" "$WS_PORT" "$CTRL_PORT" "$@"
