#!/usr/bin/env python3
"""Generate a print/laser-ready TouchLink hardware back-label URL & QR payload for a device MAC.

Usage:
  python3 esp_agent/tools/gen_device_qr_label.py --mac 84:C7:BB:75:65:0A
"""

from __future__ import annotations

import argparse
import re
import sys


def main() -> int:
    parser = argparse.ArgumentParser(description="Generate TouchLink back-label QR payload")
    parser.add_argument("--mac", required=True, help="ESP32 Bluetooth MAC, e.g. 84:C7:BB:75:65:0A")
    parser.add_argument("--name", default="TouchLink", help="BLE advertised name (default: TouchLink)")
    args = parser.parse_args()

    mac = args.mac.strip().upper()
    if not re.match(r"^([0-9A-F]{2}:){5}[0-9A-F]{2}$", mac):
        print(f"Invalid Bluetooth MAC format: {mac}", file=sys.stderr)
        return 1

    url = f"https://touchlink.quukk.com/setup?ble={args.name}&mac={mac}"
    print(f"Device BLE Name : {args.name}")
    print(f"Bluetooth MAC   : {mac}")
    print(f"Back-Label QR   : {url}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
