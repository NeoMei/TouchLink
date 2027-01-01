"""Build the public origin's assetlinks.json from a verified, signed Android APK."""
import argparse
import json
from pathlib import Path
import re
import subprocess


def association(apk: Path, build_tools: Path) -> list[dict]:
    package = subprocess.check_output([build_tools / "aapt", "dump", "badging", apk], text=True)
    if not package.startswith("package: name='com.touchlink.android' "):
        raise ValueError("Unexpected application id")
    report = subprocess.check_output(
        [build_tools / "apksigner", "verify", "--print-certs", apk], text=True,
    )
    digests = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})$", report, re.M)
    if not digests:
        raise ValueError("Missing verified signing certificate")
    return [{
        "relation": ["delegate_permission/common.handle_all_urls"],
        "target": {
            "namespace": "android_app",
            "package_name": "com.touchlink.android",
            "sha256_cert_fingerprints": [bytes.fromhex(item).hex(":").upper() for item in digests],
        },
    }]


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("build_tools", type=Path)
    parser.add_argument("apk", type=Path)
    args = parser.parse_args()
    print(json.dumps(association(args.apk, args.build_tools), indent=2))
