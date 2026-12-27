#!/usr/bin/env python3
"""Package the universal Magisk / KernelSU / APatch Root Keep-Alive module zip
and extract the canonical watchdog script from RootWatchdogManager.kt so both
the Android App and the flashable module stay 100% identical."""

import os
import re
import sys
import zipfile
from pathlib import Path

ROOT_DIR = Path(__file__).resolve().parent
PROJECT_DIR = ROOT_DIR.parent
KT_FILE = PROJECT_DIR / "android/app/src/main/java/com/halna/voicediary/recording/RootWatchdogManager.kt"
SCRIPT_OUT = ROOT_DIR / "shengji_watchdog.sh"

EXEC_FILES = {
    "service.sh",
    "uninstall.sh",
    "customize.sh",
    "shengji_watchdog.sh",
    "META-INF/com/google/android/update-binary",
}

INCLUDE_FILES = [
    "module.prop",
    "customize.sh",
    "service.sh",
    "uninstall.sh",
    "shengji_watchdog.sh",
    "META-INF/com/google/android/update-binary",
    "META-INF/com/google/android/updater-script",
]


def sync_script_from_kotlin() -> str:
    text = KT_FILE.read_text(encoding="utf-8")
    m = re.search(r'val WATCHDOG_SCRIPT: String = """(.*?)"""', text, re.S)
    if not m:
        raise RuntimeError(f"Could not find WATCHDOG_SCRIPT in {KT_FILE}")
    raw = m.group(1)
    # Unescape Kotlin raw-string dollar escapes: ${'$'} -> $
    script = raw.replace("${'$'}", "$")
    # Normalize LF line endings
    script = script.replace("\r\n", "\n")
    if not script.endswith("\n"):
        script += "\n"
    SCRIPT_OUT.write_text(script, encoding="utf-8", newline="\n")
    os.chmod(SCRIPT_OUT, 0o755)
    return script


def read_version() -> str:
    prop = (ROOT_DIR / "module.prop").read_text(encoding="utf-8")
    m = re.search(r"^version=(.+)$", prop, re.M)
    return m.group(1).strip() if m else "v1.0.0"


def build_zip(out_path: Path) -> Path:
    out_path.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(out_path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for rel in INCLUDE_FILES:
            src = ROOT_DIR / rel
            if not src.exists():
                raise FileNotFoundError(f"Missing module file: {src}")
            data = src.read_bytes().replace(b"\r\n", b"\n")
            zi = zipfile.ZipInfo(rel)
            zi.create_system = 3  # Unix
            mode = 0o755 if rel in EXEC_FILES else 0o644
            zi.external_attr = (0o100000 | mode) << 16
            zf.writestr(zi, data, compress_type=zipfile.ZIP_DEFLATED)
    return out_path


def main() -> int:
    sync_script_from_kotlin()
    version = read_version()
    out_zip = ROOT_DIR / "dist" / f"ShengJi-RootKeepAlive-{version}.zip"
    build_zip(out_zip)
    print(f"Built module: {out_zip} ({out_zip.stat().st_size} bytes)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
