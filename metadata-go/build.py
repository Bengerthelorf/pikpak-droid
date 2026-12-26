"""Cross-compile the pinned SDK with a single verified transport for Android."""
import json
import os
from pathlib import Path
import platform
import plistlib
import shutil
import subprocess
import sys

module = "github.com/metatube-community/metatube-sdk-go"
output, cache = (Path(arg).resolve() for arg in sys.argv[1:3])
host = {"Darwin": "darwin-x86_64", "Linux": "linux-x86_64"}[platform.system()]
ndk = Path(os.environ.get("ANDROID_NDK_HOME") or Path(os.environ["ANDROID_HOME"]) / "ndk/27.3.13750724")
cc = ndk / "toolchains/llvm/prebuilt" / host / "bin/aarch64-linux-android26-clang"
if not cc.is_file():
    raise SystemExit("Install Android NDK r27d and set ANDROID_NDK_HOME")

tmp = Path(os.environ.get("TMPDIR") or cache / "tmp")
work = output / "work"
lib = output / "jni/arm64-v8a/libmetatube.so"
notices = output / "assets/licenses/metadata-go.txt"
dirs = {
    "GOCACHE": cache / "go-cache", "GOPATH": cache / "go", "GOMODCACHE": cache / "go/pkg/mod",
    "CLANG_MODULE_CACHE_PATH": cache / "clang-cache", "TMPDIR": tmp, "TMP": tmp, "TEMP": tmp,
    "GOTMPDIR": tmp, "XDG_CACHE_HOME": cache / "xdg",
}
if os.environ.get("PIKPAK_APP_BUILD_DIR") and host.startswith("darwin"):
    # The macOS wrapper keeps its build on removable storage. Resolve links even
    # when only the parent of a cache exists, and never assume a volume's name.
    checked = set()
    for path in [Path.cwd(), cc, output, work, lib, notices, *dirs.values()]:
        current = path.resolve()
        mount = next((p for p in (current, *current.parents) if p.is_mount()), None)
        if mount is None or mount == Path("/"):
            raise SystemExit("Native build path is outside mounted external storage")
        if mount not in checked:
            info = plistlib.loads(subprocess.check_output(["/usr/sbin/diskutil", "info", "-plist", str(mount)]))
            if info.get("Internal") is not False or info.get("MountPoint") != str(mount):
                raise SystemExit("External build volume missing")
            checked.add(mount)
for directory in [work, lib.parent, notices.parent, *dirs.values()]:
    directory.mkdir(exist_ok=True, parents=True)
os.environ.update({k: str(v) for k, v in dirs.items()})
os.environ.update(GOOS="android", GOARCH="arm64", GOENV="off", GOWORK="off", GOTELEMETRY="off",
                  CGO_ENABLED="1", CC=str(cc), CGO_LDFLAGS="-Wl,-z,max-page-size=16384")
if sys.argv[3] == "offline":
    os.environ.update(GOPROXY="off", GOTOOLCHAIN="local")


def go(*args):
    return subprocess.check_output(["go", *args], text=True).strip()


# Work exclusively on a generated copy. Never change the module cache or checkout.
source = Path(json.loads(go("mod", "download", "-json", module))["Dir"])
go("mod", "verify")
sdk = work / "sdk"
for file in source.rglob("*"):
    if file.is_file() and (file.name in ("go.mod", "go.sum") or file.suffix in (".go", ".graphql") and not file.name.endswith("_test.go")):
        dest = sdk / file.relative_to(source)
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(file, dest)
(sdk / "androidhttp").mkdir(exist_ok=True)
shutil.copyfile("androidhttp.go.in", sdk / "androidhttp/transport.go")


def patch(path, original, replacement, use_transport=True):
    dest = sdk / path
    text = dest.read_text()
    if text.count(original) != 1:
        raise SystemExit(f"Review SDK transport changes in {path}")
    if use_transport:
        text = text.replace("import (", f'import (\n\t"{module}/androidhttp"', 1)
    dest.write_text("// Modified for PikPak-Droid Android HTTPS policy.\n" + text.replace(original, replacement))


patch("provider/internal/scraper/scraper.go", "\treturn s\n}", "\ts.c.WithTransport(androidhttp.Transport)\n\treturn s\n}")
patch("common/fetch/fetch.go", "return New(c.StandardClient(), cfg)",
      "c.HTTPClient.Transport = androidhttp.Transport\n\tc.HTTPClient.Timeout = 9*time.Second\n\tc.RetryMax = 0\n\treturn New(c.StandardClient(), cfg)")
patch("provider/tokyo-hot/tokyo-hot.go", "InsecureSkipVerify: true", "InsecureSkipVerify: false", False)
patch("provider/fanza/fanza.go", "&http.Client{}", "&http.Client{Transport: androidhttp.Transport}")
patch("provider/fc2db/fc2db.go", "&http.Client{Timeout:", "&http.Client{Transport: androidhttp.Transport, Timeout:")
patch("provider/1pondo/core/core.go", "Transport: http.DefaultTransport.(*http.Transport).Clone(),", "Transport: androidhttp.Transport,")

mod = work / "metadata.mod"
mod.write_text(Path("go.mod").read_text() + f"\nreplace {module} => {json.dumps(str(sdk))}\n")
shutil.copyfile("go.sum", mod.with_suffix(".sum"))
flags = ["-mod=readonly", "-modfile=" + str(mod), "-buildvcs=false"]
go("build", *flags, "-p=4", "-trimpath", "-buildmode=c-shared", "-ldflags=-s -w", "-o", str(work / lib.name), ".")
shutil.copyfile(work / lib.name, lib)

# Package the license of each linked module, including the Go runtime.
modules = go("list", *flags, "-deps", "-f",
             "{{if .Module}}{{.Module.Path}}|{{.Module.Dir}}{{end}}", ".").splitlines()
with notices.open("w") as out:
    print("MetaTube SDK Go v1.4.1. Android modifications restrict HTTP transport and timeouts.", file=out)
    goroot = Path(go("env", "GOROOT"))
    go_license = goroot / "LICENSE"
    if not go_license.is_file() and goroot.name == "libexec":
        go_license = goroot.parent / "LICENSE"  # Homebrew
    print("\nGo runtime\n", go_license.read_text(), file=out)
    for item in sorted(set(modules)):
        name, _, folder = item.partition("|")
        if not folder or name == module or name == "pikpak-droid.local/metadata":
            continue
        for file in sorted(Path(folder).iterdir()):
            if file.is_file() and file.stem.lower() in ("license", "licence", "notice", "copying"):
                print("\n", name, file.name, "\n", file.read_text(errors="replace"), file=out)
