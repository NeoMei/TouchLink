from __future__ import annotations

import json
import threading
from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient

from app.config import settings
from app.main import create_app

TENANT_KEY = "tk_demo_local_dev_key"
DEVICE_ID = "touchlink-demo-01"
DEVICE_TOKEN = "devtok_demo_local_dev_token"


def test_esp32_deep_telemetry_and_supported_methods(tmp_path: Path):
    db_url = f"sqlite+aiosqlite:///{tmp_path / 'esp_telemetry.db'}"
    app = create_app(database_url=db_url, bootstrap_demo=True, start_background_loops=False)

    with TestClient(app) as client:
        with client.websocket_connect(
            f"/ws/v1/device?device_id={DEVICE_ID}",
            headers={"Authorization": f"Bearer {DEVICE_TOKEN}"},
        ) as ws:
            ws.send_json(
                {
                    "jsonrpc": "2.0",
                    "id": "reg_esp_01",
                    "method": "device.register",
                    "params": {
                        "device_id": DEVICE_ID,
                        "pool_name": "clean_hw",
                        "device_type": "esp32",
                        "model": "TouchLink-ESP32S3",
                        "android_api": 0,
                        "screen_w": 1000,
                        "screen_h": 1000,
                        "capabilities": ["clean_os", "standalone_hw", "esp32_hid", "esp32_touch"],
                        "esp32_ready": True,
                        "esp32_touch_ready": True,
                        "esp32_battery": 92,
                        "protocol_version": "1.1",
                        "supported_methods": [
                            "action.exec",
                            "action.batch",
                            "observe.snapshot",
                            "device.capabilities",
                            "env.reset",
                            "task.cancel",
                            "emergency.stop",
                        ],
                        "firmware_version": "0.5.2-esp",
                        "reset_reason": "poweron",
                        "min_free_heap": 142000,
                        "largest_dma_block": 65536,
                        "psram_free": 7650000,
                        "wifi_channel": 6,
                        "wifi_disconnects": 1,
                        "cmd_executed": 18,
                        "cmd_errors": 0,
                        "cmd_max_us": 245000,
                    },
                }
            )
            ack = ws.receive_json()
            assert ack["result"]["ok"] is True

            ws.send_json(
                {
                    "jsonrpc": "2.0",
                    "method": "device.heartbeat",
                    "params": {
                        "capabilities": ["clean_os", "standalone_hw", "esp32_hid", "esp32_touch"],
                        "esp32_ready": True,
                        "esp32_touch_ready": True,
                        "esp32_battery": 91,
                        "uptime_s": 360,
                        "rssi": -49,
                        "min_free_heap": 140500,
                        "largest_dma_block": 65536,
                        "psram_free": 7640000,
                        "wifi_channel": 11,
                        "wifi_disconnects": 2,
                        "cmd_executed": 25,
                        "cmd_errors": 1,
                        "cmd_max_us": 310000,
                        "firmware_version": "0.5.2-esp",
                    },
                }
            )

            devs = client.get("/api/v1/devices", headers={"X-API-Key": TENANT_KEY})
            assert devs.status_code == 200
            esp_dev = next(d for d in devs.json() if d["device_id"] == DEVICE_ID)
            assert "emergency.stop" in esp_dev["supported_methods"]
            health = esp_dev["runtime_health"]
            assert health is not None
            assert health["largest_dma_block"] == 65536
            assert health["psram_free"] == 7640000
            assert health["wifi_channel"] == 11
            assert health["wifi_disconnects"] == 2
            assert health["cmd_executed"] == 25
            assert health["cmd_errors"] == 1
            assert health["cmd_max_us"] == 310000


def test_voice_live_sdp_proxy_and_tool_bridge(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    db_url = f"sqlite+aiosqlite:///{tmp_path / 'voice_live.db'}"
    monkeypatch.setattr(settings, "voice_live_api_key", "sk-test-live-server-only")
    monkeypatch.setattr(settings, "voice_live_base_url", "https://live.mock.openai.local")

    captured_requests: list[tuple[str, dict, dict]] = []

    def mock_handler(request: httpx.Request) -> httpx.Response:
        body = json.loads(request.content.decode("utf-8"))
        captured_requests.append((str(request.url), dict(request.headers), body))
        return httpx.Response(
            201,
            json={
                "id": "conn_or_sess_01",
                "sdp": "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n",
                "expires_at": 1900000000,
            },
        )

    app = create_app(database_url=db_url, bootstrap_demo=True, start_background_loops=False)
    app.state.voice_live_http_transport = httpx.MockTransport(mock_handler)

    sample_sdp = "v=0\r\no=- 42 2 IN IP4 192.168.1.50\r\ns=-\r\nt=0 0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"

    with TestClient(app) as client:
        # 1. Authenticate with ESP32 hardware Bearer token (no tenant API key or OpenAI key on device!)
        dev_headers = {
            "Authorization": f"Bearer {DEVICE_TOKEN}",
            "X-Device-Id": DEVICE_ID,
        }
        tools_res = client.get("/api/v1/voice/live/tools", headers=dev_headers)
        assert tools_res.status_code == 200
        tools_meta = tools_res.json()
        assert tools_meta["tools_json_bytes"] <= 4096
        assert len(tools_meta["tools"]) == 4

        # 2. Standard /v1/live/sessions signaling + Instant Connect (prepare=True) + GPT-6.2 prompt-caching format
        sdp_res = client.post(
            "/api/v1/voice/live/sdp",
            headers=dev_headers,
            json={
                "sdp": sample_sdp,
                "prepare": True,
                "responses_model": "gpt-6.2-mini",
                "responses_web_search": True,
            },
        )
        assert sdp_res.status_code == 201
        assert sdp_res.json()["sdp"].startswith("v=0")

        url, hdrs, upstream_payload = captured_requests[-1]
        assert url == "https://live.mock.openai.local/v1/live/connections"
        assert hdrs["authorization"] == "Bearer sk-test-live-server-only"
        # GPT-6.2 static instructions must be placed in session.input[0] developer message
        assert upstream_payload["session"]["input"][0]["role"] == "developer"
        delegated_tools = upstream_payload["session"]["delegation"]["responses"]["tools"]
        tool_names = {t.get("name") for t in delegated_tools if t.get("type") == "function"}
        assert "touchlink_emergency_stop" in tool_names
        assert any(t.get("type") == "web_search" for t in delegated_tools)

        # Reject invalid SDP without calling upstream
        bad_sdp = client.post("/api/v1/voice/live/sdp", headers=dev_headers, json={"sdp": "not-an-sdp"})
        assert bad_sdp.status_code == 400

        # 3. Connect ESP32 WS node and exercise voice tool calls including physical emergency.stop RPC!
        with client.websocket_connect(
            f"/ws/v1/device?device_id={DEVICE_ID}",
            headers={"Authorization": f"Bearer {DEVICE_TOKEN}"},
        ) as ws:
            ws.send_json(
                {
                    "jsonrpc": "2.0",
                    "id": "reg_1",
                    "method": "device.register",
                    "params": {
                        "device_id": DEVICE_ID,
                        "pool_name": "standard",
                        "device_type": "esp32",
                        "model": "TouchLink-ESP32S3",
                        "capabilities": ["intent", "a11y", "esp32_touch"],
                        "esp32_ready": True,
                        "esp32_touch_ready": True,
                    },
                }
            )
            assert ws.receive_json()["result"]["ok"] is True

            # List devices tool
            list_call = client.post(
                "/api/v1/voice/live/tool-call",
                headers=dev_headers,
                json={"name": "touchlink_list_devices", "arguments": "{\"online_only\":true}"},
            )
            assert list_call.status_code == 200
            assert list_call.json()["ok"] is True
            assert DEVICE_ID in list_call.json()["result_text"]
            assert len(list_call.json()["result_text"].encode("utf-8")) < 1024

            # Submit task tool (queued while we test emergency stop; disable online match by picking a non-running check or stop immediately)
            run_call = client.post(
                "/api/v1/voice/live/tool-call",
                headers={"X-API-Key": TENANT_KEY},
                json={
                    "name": "touchlink_run_task",
                    "arguments": {"app_group_code": "wechat_msg_check", "goal": "语音触发巡检"},
                },
            )
            assert run_call.status_code == 200
            tid = run_call.json()["data"]["task_id"]

            get_call = client.post(
                "/api/v1/voice/live/tool-call",
                headers={"X-API-Key": TENANT_KEY},
                json={"name": "touchlink_get_task", "arguments": {"task_id": tid}},
            )
            assert get_call.status_code == 200
            assert tid in get_call.json()["result_text"]

            # Background responder on the mock ESP32 WS to ACK emergency.stop
            got_stop_rpc = threading.Event()

            def responder():
                while not got_stop_rpc.is_set():
                    frame = ws.receive_json()
                    if frame.get("method") == "emergency.stop":
                        got_stop_rpc.set()
                        ws.send_json({"jsonrpc": "2.0", "id": frame["id"], "result": {"ok": True}})
                        return

            t_resp = threading.Thread(target=responder, daemon=True)
            t_resp.start()

            stop_call = client.post(
                "/api/v1/voice/live/tool-call",
                headers=dev_headers,
                json={"name": "touchlink_emergency_stop", "arguments": {"device_id": DEVICE_ID}},
            )
            t_resp.join(timeout=3.0)
            assert stop_call.status_code == 200
            assert got_stop_rpc.is_set()
            assert DEVICE_ID in stop_call.json()["data"]["stopped_devices"]
