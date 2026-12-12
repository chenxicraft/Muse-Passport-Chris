#!/usr/bin/env python3
"""Prepare a signed GitHub Pages update site and separate installation files."""
import argparse
import hashlib
import html
import json
from pathlib import Path
import shutil
import subprocess
import sys
import zipfile

ROOT = Path(__file__).resolve().parents[1]
FLASH_LAYOUT = {
    "0x0": "bootloader/bootloader.bin",
    "0x10000": "partition_table/partition-table.bin",
    "0x1d000": "ota_data_initial.bin",
    "0x20000": "muse-gadget.bin",
}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--firmware-build", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--app-version", required=True)
    parser.add_argument("--app-code", type=int, required=True)
    parser.add_argument("--firmware-version", type=int, required=True)
    parser.add_argument("--app-note", action="append", default=[])
    parser.add_argument("--firmware-note", action="append", default=[])
    args = parser.parse_args()

    build = args.firmware_build
    flasher = json.loads((build / "flasher_args.json").read_text())
    if flasher["flash_files"] != FLASH_LAYOUT or flasher["extra_esptool_args"]["chip"] != "esp32c3":
        parser.error("Unexpected Passport USB flash layout")
    output = args.output
    site = output / "pages"
    assets = output / "release"
    assets.mkdir(parents=True)
    subprocess.run([sys.executable, str(ROOT / "server/stage_release.py"),
                    "--image", str(build / "muse-gadget.bin"), "--build", str(args.firmware_version),
                    "--apk", str(args.apk), "--apk-version", args.app_version,
                    "--apk-version-code", str(args.app_code), "--output", str(site),
                    "--archive", str(assets / "passport-site.tar.gz"),
                    *[arg for line in args.app_note for arg in ("--app-note", line)],
                    *[arg for line in args.firmware_note for arg in ("--firmware-note", line)]], check=True)
    shutil.copyfile(args.apk, assets / "Muse-Passport.apk")
    usb = site / "usb"
    usb.mkdir()
    files = {}
    with zipfile.ZipFile(assets / "Passport-USB.zip", "w", zipfile.ZIP_DEFLATED) as archive:
        flash_args = "--flash-mode dio --flash-freq 80m --flash-size keep\n"
        for offset, member in FLASH_LAYOUT.items():
            name = Path(member).name
            data = (build / member).read_bytes()
            (usb / name).write_bytes(data)
            archive.writestr(name, data)
            flash_args += f"{offset} {name}\n"
            files[name] = {"size": len(data), "sha256": hashlib.sha256(data).hexdigest()}
        archive.writestr("flash_args", flash_args)
        archive.writestr("README.txt",
            "For the FoloToy AI Passport with ESP32-C3. Identify the USB port before flashing.\n"
            "In this directory run esptool --chip esp32c3 --port YOUR_PORT write-flash @flash_args\n")
    firmware = json.loads((site / "latest.json").read_text())
    app = json.loads((site / "android/latest.json").read_text())
    (site / "install.json").write_text(json.dumps({
        "schema": 1, "board": firmware["target"], "version": firmware["version"], "files": files
    }, indent=2) + "\n")
    source = (ROOT / "server/public-homepage.html").read_text()
    for key, value in {"APK_PATH": app["apkPath"], "APP_VERSION": app["version"],
                       "FIRMWARE": firmware["version"]}.items():
        source = source.replace("{{" + key + "}}", html.escape(value))
    (site / "index.html").write_text(source, encoding="utf-8")
    guide = site / "guide"
    guide.mkdir()
    for screenshot in ("home.png", "pair.png", "firmware-home.png", "firmware-reply.png"):
        shutil.copyfile(ROOT / "docs/images" / screenshot, guide / screenshot)
    (site / ".nojekyll").touch()


if __name__ == "__main__":
    main()
