"""Check the APK and application configuration without printing credentials."""

import os
import sys
import struct
import zipfile


def verify_metadata(apk):
    """Check the packaged ARM64 JNI library and all its load segments, including R8 builds."""
    path = "lib/arm64-v8a/libmetatube.so"
    if [p for p in apk.namelist() if p.endswith("/libmetatube.so")] != [path]:
        raise SystemExit("Expected the ARM64 MetaTube library exactly once")
    data = apk.read(path)
    if (data[:6] != b"\x7fELF\x02\x01" or struct.unpack_from("<HH", data, 16) != (3, 183)
            or b"Java_com_snaix_pikpak_library_metatube_NativeMetaTube_query\x00" not in data):
        raise SystemExit("Missing MetaTube ARM64 JNI bridge")
    offset = struct.unpack_from("<Q", data, 32)[0]
    size, count = struct.unpack_from("<HH", data, 54)
    loads = 0
    for i in range(count):
        kind, _, start, addr, _, _, _, align = struct.unpack_from("<IIQQQQQQ", data, offset + size * i)
        if kind == 1:
            loads += 1
            if align < 16384 or (start - addr) % 16384:
                raise SystemExit("MetaTube must support 16 KiB pages")
    if not loads:
        raise SystemExit("Missing loadable segments in MetaTube")
    for asset in ("licenses/metatube-sdk-go.txt", "licenses/metadata-go.txt",
                  "metadata/sources/jav321.json", "metadata/sources/javbus.json", "metadata/sources/missav.json"):
        if not apk.read("assets/" + asset).strip():
            raise SystemExit(f"Missing metadata asset {asset}")


with zipfile.ZipFile(sys.argv[1]) as apk:
    if any(name.rsplit("/", 1)[-1] in ("libpikpak_android.so", "pikpaktui-android-arm64-v8a-api1.so") for name in apk.namelist()):
        raise SystemExit("The APK must not contain PikPak Core")
    verify_metadata(apk)
    resources = apk.read("resources.arsc")
    for name in ("DANDANPLAY_APP_ID", "DANDANPLAY_APP_SECRET", "TMDB_API_READ_TOKEN"):
        value = os.environ[name].strip()
        if not value or not any(value.encode(enc) in resources for enc in ("utf-8", "utf-16le")):
            raise SystemExit(f"APK is missing {name}")
print("Verified Core-free APK, ARM64 MetaTube, notices and application configuration")
