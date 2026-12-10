"""Check the APK and application configuration without printing credentials."""

import os
import sys
import zipfile

with zipfile.ZipFile(sys.argv[1]) as apk:
    if any(name.rsplit("/", 1)[-1] in ("libpikpak_android.so", "pikpaktui-android-arm64-v8a-api1.so") for name in apk.namelist()):
        raise SystemExit("The APK must not contain PikPak Core")
    resources = apk.read("resources.arsc")
    for name in ("DANDANPLAY_APP_ID", "DANDANPLAY_APP_SECRET", "TMDB_API_READ_TOKEN"):
        value = os.environ[name].strip()
        if not value or not any(value.encode(enc) in resources for enc in ("utf-8", "utf-16le")):
            raise SystemExit(f"APK is missing {name}")
print("Verified Core-free APK and application configuration")
