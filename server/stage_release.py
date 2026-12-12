#!/usr/bin/env python3
"""Stage one firmware release for the standalone Passport update website."""
import argparse
import base64
import hashlib
import html
import json
from pathlib import Path
import shutil
import struct
import tarfile

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, utils


def write_json(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')


def signed_manifest(key, magic, build, size, digest):
    header = magic + struct.pack('<II', build, size) + digest
    signature = key.sign(header, ec.ECDSA(hashes.SHA256()))
    key.public_key().verify(signature, header, ec.ECDSA(hashes.SHA256()))
    r, s = utils.decode_dss_signature(signature)
    return header + r.to_bytes(32, 'big') + s.to_bytes(32, 'big')


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--image', type=Path, required=True)
    parser.add_argument('--key', type=Path, default=Path(__file__).resolve().parents[1] / '.private/ota-signing.pem')
    parser.add_argument('--apk', type=Path, required=True)
    parser.add_argument('--apk-version-code', type=int, required=True)
    parser.add_argument('--apk-version', required=True)
    parser.add_argument('--apk-package', default='org.musepassport.companion')
    parser.add_argument('--build', type=int, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--archive', type=Path, help='Also create a .tar.gz for one-command server deployment')
    parser.add_argument('--firmware-note', action='append', default=[])
    parser.add_argument('--app-note', action='append', default=[])
    args = parser.parse_args()
    for notes in (args.firmware_note, args.app_note):
        if len(notes) > 8 or any(not note.strip() or len(note.encode('utf-16-le')) > 360 for note in notes):
            parser.error('Use up to eight release notes with 180 characters per entry')
    image = args.image.read_bytes()
    version = f'1.0.5-ota.{args.build}'
    if not 0 < args.build <= 999999999 or not 4096 <= len(image) <= 0x3e0000:
        parser.error('Build number or image size is outside the Passport limits')
    # ESP-IDF application descriptor, following the image and first segment headers.
    if image[0] != 0xe9 or struct.unpack_from('<I', image, 0x20)[0] != 0xabcd5432:
        parser.error('Use the signed ESP32-C3 application binary, not a full flash image')
    if image[0x30:0x50].split(b'\0', 1)[0] != version.encode('ascii'):
        parser.error('The firmware build number must match its embedded project version')
    digest = hashlib.sha256(image).digest()
    key = serialization.load_pem_private_key(args.key.read_bytes(), password=None)
    if not isinstance(key, ec.EllipticCurvePrivateKey) or not isinstance(key.curve, ec.SECP256R1):
        parser.error('The release key must be an ECDSA P-256 private key')
    trust_file = Path(__file__).resolve().parents[1] / '.private/ota-public.der.b64'
    bound_key = base64.b64decode(trust_file.read_bytes())
    public_key = key.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)
    if public_key != bound_key:
        parser.error('The manifest key must match the key configured for both clients')
    manifest = signed_manifest(key, b'PASSOTA1', args.build, len(image), digest)
    apk_size = args.apk.stat().st_size
    if not 0 < args.apk_version_code <= 999999999 or not 4096 <= apk_size <= 160_000_000:
        parser.error('APK version code or size is outside the Passport limits')
    out = args.output
    (out / 'images').mkdir(parents=True, exist_ok=True)
    (out / 'android').mkdir(exist_ok=True)
    image_name = f'images/{digest.hex()}.bin'
    (out / image_name).write_bytes(image)
    with args.apk.open('rb') as f:
        apk_digest = hashlib.file_digest(f, 'sha256').digest()
    apk_hash = apk_digest.hex()
    apk_name = f'android/{apk_hash}.apk'
    shutil.copyfile(args.apk, out / apk_name)
    write_json(out / 'android/latest.json', {'package': args.apk_package, 'versionCode': args.apk_version_code,
               'version': args.apk_version, 'apkPath': apk_name, 'sha256': apk_hash, 'size': apk_size,
               'signedManifest': 'android/latest.bin', 'notes': args.app_note})
    (out / 'android/latest.bin').write_bytes(signed_manifest(key, b'PASSPAK1', args.apk_version_code, apk_size, apk_digest))
    write_json(out / 'latest.json', {'target': 'folotoy-passport-esp32c3', 'build': args.build, 'version': version,
               'size': len(image), 'sha256': digest.hex(), 'image': image_name, 'signedManifest': 'latest.bin',
               'notes': args.firmware_note})
    (out / 'health.txt').write_text('passport-updates-v1\n', encoding='utf-8')
    (out / 'index.html').write_text(f'''<!doctype html>
<html lang="zh-CN"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Muse Passport 更新</title><main><h1>Muse Passport 更新</h1>
<p>手机 App {html.escape(args.apk_version)}。<a href="{apk_name}">下载 Android APK</a>，或在 Muse Passport 中检查 App 更新。</p>
<p>设备固件 {version}。在手机 App 中检查并安装更新。</p></main></html>
''', encoding='utf-8')
    (out / 'latest.bin').write_bytes(manifest)
    if args.archive is not None:
        with tarfile.open(args.archive, 'w:gz', compresslevel=1) as archive:
            for name in (image_name, apk_name, 'latest.bin', 'latest.json', 'android/latest.bin',
                         'android/latest.json', 'index.html', 'health.txt'):
                archive.add(out / name, arcname=name, recursive=False)
    print(version, digest.hex(), len(image), apk_hash)


if __name__ == '__main__':
    main()
