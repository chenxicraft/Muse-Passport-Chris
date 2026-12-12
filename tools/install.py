#!/usr/bin/env python3
"""Install the official public Muse Passport builds without a source checkout."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
from urllib.request import urlopen
import zipfile

BASE = "https://chenxicraft.github.io/Muse-Passport-Chris/"
ANDROID_TOOLS = "https://dl.google.com/android/repository/platform-tools-latest-"
FLASH_FILES = (
    ("0x0", "bootloader.bin", 65536),
    ("0x10000", "partition-table.bin", 4096),
    ("0x1d000", "ota_data_initial.bin", 8192),
    ("0x20000", "muse-gadget.bin", 0x3e0000),
)


def metadata(name):
    with urlopen(BASE + name, timeout=20) as response:
        data = response.read(8193)
    if len(data) > 8192:
        raise ValueError("Unexpected installation manifest size")
    return json.loads(data)


def download(url, file, size=None, expected=None, maximum=160_000_000):
    digest = hashlib.sha256()
    length = 0
    temporary = file.with_suffix(file.suffix + ".partial")
    try:
        with urlopen(url, timeout=45) as response, temporary.open("wb") as target:
            for chunk in iter(lambda: response.read(1024 * 1024), b""):
                length += len(chunk)
                if length > (size if size is not None else maximum):
                    raise ValueError("Download exceeds its allowed size")
                digest.update(chunk)
                target.write(chunk)
        if size is not None and (length != size or digest.hexdigest() != expected):
            raise ValueError(f"Download failed verification: {file.name}")
        temporary.replace(file)
    finally:
        temporary.unlink(missing_ok=True)


def adb_path(work):
    found = shutil.which("adb")
    if found:
        return found
    adb = "adb.exe" if os.name == "nt" else "adb"
    sdk_roots = [os.environ.get("ANDROID_SDK_ROOT"), os.environ.get("ANDROID_HOME"),
                 str(Path.home() / "Library/Android/sdk"), str(Path.home() / "Android/Sdk"),
                 str(Path(os.environ.get("LOCALAPPDATA", "")) / "Android/Sdk")]
    for root in filter(None, sdk_roots):
        sdk = Path(root) / "platform-tools" / adb
        if sdk.is_file():
            return str(sdk)
    platform = {"darwin": "darwin", "linux": "linux", "win32": "windows"}.get(sys.platform)
    if platform is None:
        raise ValueError("Install Google Android Platform Tools and add adb to PATH")
    archive = work / "platform-tools.zip"
    print("Downloading Google Android Platform Tools…", flush=True)
    download(ANDROID_TOOLS + platform + ".zip", archive, maximum=70_000_000)
    filenames = [adb, "AdbWinApi.dll", "AdbWinUsbApi.dll"] if os.name == "nt" else [adb]
    with zipfile.ZipFile(archive) as bundle:
        for filename in filenames:
            with bundle.open("platform-tools/" + filename) as source, (work / filename).open("wb") as dest:
                shutil.copyfileobj(source, dest)
    result = work / adb
    result.chmod(0o755)
    return str(result)


def select_android(adb, serial):
    output = subprocess.check_output([adb, "devices"], text=True)
    devices = {row[0]: row[1] for line in output.splitlines()[1:] if len(row := line.split()) >= 2}
    if serial:
        if devices.get(serial) != "device":
            raise ValueError("That Android device is unavailable. Accept the USB debugging prompt on the phone.")
        return serial
    phones = [name for name, state in devices.items() if state == "device" and not name.startswith("emulator-")]
    if len(phones) != 1:
        raise ValueError("Connect one Android phone over USB and accept the USB debugging prompt, or specify --serial.")
    return phones[0]


def app_file(directory):
    release = metadata("android/latest.json")
    digest, size = release["sha256"], release["size"]
    if (not re.fullmatch(r"[a-f0-9]{64}", digest) or release["apkPath"] != f"android/{digest}.apk"
            or not isinstance(size, int) or not 4096 <= size <= 160_000_000):
        raise ValueError("Invalid App installation manifest")
    file = directory / "Muse-Passport.apk"
    download(BASE + release["apkPath"], file, size, digest)
    print(f"Muse Passport {release['version']}: {file}", flush=True)
    return file


def firmware_files(directory):
    release = metadata("install.json")
    if release.get("schema") != 1 or release.get("board") != "folotoy-passport-esp32c3":
        raise ValueError("Invalid Passport installation manifest")
    files = release["files"]
    if set(files) != {filename for _, filename, _ in FLASH_FILES}:
        raise ValueError("Unexpected set of firmware files")
    args = []
    for offset, name, limit in FLASH_FILES:
        entry = files[name]
        size, digest = entry["size"], entry["sha256"]
        if (not isinstance(size, int) or not 1 <= size <= limit or not re.fullmatch(r"[a-f0-9]{64}", digest)):
            raise ValueError("Invalid firmware section size or digest")
        out = directory / name
        download(BASE + "usb/" + name, out, size, digest)
        args += [offset, str(out)]
    print(f"Passport {release['version']}: {directory}", flush=True)
    return args


def esptool_command(work):
    if existing := shutil.which("esptool"):
        return [existing]
    env = work / "esptool-env"
    print("Preparing Espressif esptool in a temporary environment…", flush=True)
    subprocess.run([sys.executable, "-m", "venv", str(env)], check=True)
    python = env / ("Scripts/python.exe" if os.name == "nt" else "bin/python")
    subprocess.run([str(python), "-m", "pip", "install", "--disable-pip-version-check",
                    "esptool==5.2.0"], check=True)
    return [str(python), "-m", "esptool"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    action = parser.add_mutually_exclusive_group(required=True)
    action.add_argument("--app", action="store_true", help="Install the Android App over USB")
    action.add_argument("--firmware", action="store_true", help="Flash the FoloToy AI Passport over USB")
    parser.add_argument("--serial", help="Select the Android adb serial")
    parser.add_argument("--port", help="Confirmed FoloToy AI Passport USB serial port")
    parser.add_argument("--download-only", action="store_true", help="Get verified files without writes to devices")
    parser.add_argument("--output", type=Path, default=Path("passport-downloads"), help="Directory for --download-only")
    args = parser.parse_args()
    if args.firmware and not args.download_only and sys.version_info < (3, 10) and not shutil.which("esptool"):
        parser.error("Flashing requires Python 3.10 or later to install esptool automatically.")
    if args.firmware and not args.download_only and not args.port:
        if not sys.stdin.isatty():
            parser.error("Identify the actual Passport USB serial port and pass --port before flashing.")
        patterns = ("cu.usbmodem*", "cu.usbserial*") if sys.platform == "darwin" else ("ttyACM*", "ttyUSB*")
        ports = sorted(path for pattern in patterns for path in Path("/dev").glob(pattern))
        if ports:
            print("USB serial candidates: " + ", ".join(map(str, ports)))
        args.port = input("Enter the confirmed Passport USB serial port (or Enter to cancel): ").strip()
        if not args.port:
            raise SystemExit("Flash cancelled")
    if args.firmware and args.serial:
        parser.error("--serial applies to --app")
    if args.app and args.port:
        parser.error("--port applies to --firmware")

    with tempfile.TemporaryDirectory(prefix="passport-installer-") as temporary:
        work = Path(temporary)
        directory = args.output.resolve() if args.download_only else work
        directory.mkdir(parents=True, exist_ok=True)
        if args.app:
            if not args.download_only:
                adb = adb_path(work)
                serial = select_android(adb, args.serial)
            apk = app_file(directory)
            if not args.download_only:
                subprocess.run([adb, "-s", serial, "install", "-r", str(apk)], check=True)
        else:
            files = firmware_files(directory)
            if not args.download_only:
                esptool = esptool_command(work)
                subprocess.run(esptool + ["--chip", "esp32c3", "--port", args.port, "--baud", "460800",
                    "write-flash", "--flash-mode", "dio", "--flash-freq", "80m", "--flash-size", "keep",
                    *files], check=True)


if __name__ == "__main__":
    try:
        main()
    except (OSError, KeyError, ValueError, subprocess.CalledProcessError) as error:
        raise SystemExit(f"Muse Passport installer: {error}")
