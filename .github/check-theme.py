#!/usr/bin/env python3
"""Check the package, One UI manifest entry and SESL XML in a release or Test APK."""
import argparse
import re
import subprocess
import sys


def check(apk, aapt, expected_package):
    def dump(kind, *args):
        return subprocess.check_output([aapt, "dump", kind, apk, *args]).decode(
            "utf-8", errors="replace"
        )

    manifest = dump("xmltree", "--file", "AndroidManifest.xml")
    package = re.search(r'\bpackage="([^"]+)"', manifest)
    if not package or package[1] != expected_package:
        raise ValueError(f"expected package {expected_package}")
    metas = re.split(r"(?m)^\s*E: ", manifest)
    if not any(
        block.startswith("meta-data ")
        and re.search(r'android:name(?:\([^)]+\))?="theming-meta"', block)
        and re.search(r'android:value(?:\([^)]+\))?="oneui_theme_meta"', block)
        for block in metas
    ):
        raise ValueError("missing the literal theming-meta registration")
    table = dump("resources")
    # R8 and AAPT2 can shorten the filename. Resolve its actual path from the table.
    entry = re.search(
        r"(?m)^\s*resource 0x[0-9a-fA-F]+ xml/oneui_theme_meta\s*\n\s*\(\) \(file\) (\S+)",
        table,
    )
    if not entry:
        raise ValueError("xml/oneui_theme_meta is missing from the resource table")
    xml = dump("xmltree", "--file", entry[1])
    for required in ("E: ThemeMetaData ", f'TargetPackageName="{expected_package}"', 'RefName="SESL"'):
        if required not in xml:
            raise ValueError(f"missing {required} in {entry[1]}")
    return entry[1]


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", nargs="+")
    parser.add_argument("--aapt2", default="aapt2", help="path to Android SDK aapt2")
    parser.add_argument("--qa", action="store_true", help="expect the .qa application ID")
    args = parser.parse_args()
    package = "com.snaix.pikpak.qa" if args.qa else "com.snaix.pikpak"
    failed = False
    for path in args.apk:
        try:
            print(f"PASS {path}  xml/oneui_theme_meta -> {check(path, args.aapt2, package)}")
        except (ValueError, OSError, subprocess.CalledProcessError) as error:
            print(f"FAIL {path}  {error}", file=sys.stderr)
            failed = True
    sys.exit(1 if failed else 0)
