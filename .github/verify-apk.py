"""Check the packaged Core and DanDanPlay configuration without printing credentials."""

import hashlib
import json
import os
from pathlib import Path
import sys
import zipfile

with zipfile.ZipFile(sys.argv[1]) as apk:
    manifest = json.loads(Path("core/bundled/manifest.json").read_text())
    core = apk.read("lib/arm64-v8a/libpikpak_android.so")
    if hashlib.sha256(core).hexdigest() != manifest["sha256"]:
        raise SystemExit("Packaged Core differs from core/bundled/manifest.json")
    resources = apk.read("resources.arsc")
    for name in ("DANDANPLAY_APP_ID", "DANDANPLAY_APP_SECRET"):
        value = os.environ[name].strip()
        if not value or not any(value.encode(enc) in resources for enc in ("utf-8", "utf-16le")):
            raise SystemExit(f"APK is missing {name}")
print("Verified bundled Core and DanDanPlay configuration")
