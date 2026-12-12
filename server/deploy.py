#!/usr/bin/env python3
"""Run a Passport update website on a server using Docker Compose."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess
import sys
import time
from urllib.error import URLError
from urllib.request import build_opener, ProxyHandler

REMOTE = r'''
import fcntl, hashlib, json, os, pathlib, re, shutil, struct, sys, tarfile, tempfile
root = pathlib.Path(sys.argv[1])
if root.is_symlink() or not root.is_dir():
    raise SystemExit('Expected a standalone Passport web directory')
lock = os.open(root / '.passport-publish.lock', os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
fcntl.flock(lock, fcntl.LOCK_EX)
allowed = re.compile(r'(latest\.(bin|json)|health\.txt|index\.html|images/[a-f0-9]{64}\.bin|android/([a-f0-9]{64}\.apk|latest\.(bin|json)))\Z')
for dirname in ('images', 'android'):
    directory = root / dirname
    if directory.is_symlink():
        raise SystemExit('Unexpected symbolic link in Passport publish directory')
    directory.mkdir(exist_ok=True)
with tempfile.TemporaryDirectory(dir=str(root), prefix='.passport-publish-') as tmp:
    stage = pathlib.Path(tmp)
    entries = 0
    total = 0
    with tarfile.open(fileobj=sys.stdin.buffer, mode='r|*') as archive:
        for member in archive:
            entries += 1
            total += member.size
            name = member.name[2:] if member.name.startswith('./') else member.name
            if entries > 64 or total > 400_000_000:
                raise SystemExit('Release archive exceeds its size or entry limit')
            if member.isdir() and name.rstrip('/') in ('', '.', 'images', 'android'):
                continue
            if not member.isfile() or not allowed.fullmatch(name) or not 0 <= member.size <= 160_000_000:
                raise SystemExit('Unexpected archive entry')
            if name.endswith(('.html', '.json', 'health.txt')) and member.size > 16384:
                raise SystemExit('Release metadata exceeds its size limit')
            target = stage / name
            target.parent.mkdir(parents=True, exist_ok=True)
            with target.open('xb') as output:
                shutil.copyfileobj(archive.extractfile(member), output, 1024 * 1024)
            target.chmod(0o644)
    firmware = json.loads((stage / 'latest.json').read_text())
    android = json.loads((stage / 'android/latest.json').read_text())
    for entry, field, pattern in ((firmware, 'image', r'images/[a-f0-9]{64}\.bin'),
                                 (android, 'apkPath', r'android/[a-f0-9]{64}\.apk')):
        if not re.fullmatch(pattern, entry[field]):
            raise SystemExit('Invalid release path')
        payload = stage / entry[field]
        sha = hashlib.sha256()
        with payload.open('rb') as stream:
            for chunk in iter(lambda: stream.read(1024 * 1024), b''):
                sha.update(chunk)
        if payload.stat().st_size != entry['size'] or sha.hexdigest() != entry['sha256']:
            raise SystemExit('Uploaded payload failed verification')
    for entry, field, magic, base in ((firmware, 'build', b'PASSOTA1', 'latest'),
                                     (android, 'versionCode', b'PASSPAK1', 'android/latest')):
        manifest = (stage / (base + '.bin')).read_bytes()
        header = magic + struct.pack('<II', entry[field], entry['size']) + bytes.fromhex(entry['sha256'])
        if len(manifest) != 112 or manifest[:48] != header:
            raise SystemExit('Manifest metadata is inconsistent')
        current = root / (base + '.json')
        if current.exists():
            cached = json.loads(current.read_text())
            if entry[field] < cached[field] or (entry[field] == cached[field] and entry['sha256'] != cached['sha256']):
                raise SystemExit('Refusing a different release at the same or older version')
    # Commit immutable payloads before changing the latest manifests.
    for item in (firmware['image'], android['apkPath'], 'android/latest.json', 'latest.json', 'index.html',
                 'health.txt', 'android/latest.bin', 'latest.bin'):
        os.replace(str(stage / item), str(root / item))
print('Published Passport', firmware['version'], 'and Android', android['version'])
'''

HEALTH = b"passport-updates-v1\n"
PUBLIC_ROUTES = """/ /index.html /health.txt /latest.bin /latest.json /android/latest.bin /android/latest.json /images/* /android/*.apk"""


def domain_name(value):
    labels = value.lower().rstrip(".").split(".")
    if (len(labels) < 2 or labels[-1].isdigit() or len(value) > 253
            or not all(re.fullmatch(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?", label) for label in labels)):
        raise argparse.ArgumentTypeError("Use a public hostname, such as updates.example.org")
    return ".".join(labels)


def tcp_port(value):
    number = int(value)
    if not 1 <= number <= 65535:
        raise argparse.ArgumentTypeError("Use a port from 1 to 65535")
    return number


def write_config(path, content):
    if path.exists() or path.is_symlink():
        if path.is_symlink() or path.read_text() != content:
            raise SystemExit(f"Existing configuration differs: {path}. Choose a different --directory.")
    else:
        path.write_text(content)


def configure(directory, domain, port):
    address = domain or "http://:8080"
    caddy = f"""{address} {{
    root * /srv/passport
    @metadata path /latest.bin /latest.json /android/latest.bin /android/latest.json
    header @metadata Cache-Control "no-store"
    @assets path /images/* /android/*.apk
    header @assets Cache-Control "public, max-age=31536000, immutable"
    @public path {PUBLIC_ROUTES}
    route {{
        file_server @public
        respond 404
    }}
}}
"""
    site = {
        "image": "caddy:2-alpine",
        "restart": "unless-stopped",
        "ports": ["80:80", "443:443"] if domain else [f"127.0.0.1:{port}:8080"],
        "volumes": ["./site:/srv/passport:ro", "./Caddyfile:/etc/caddy/Caddyfile:ro",
                    "certificates:/data", "config:/config"],
    }
    compose = {"services": {"updates": site}, "volumes": {"certificates": {}, "config": {}}}
    write_config(directory / "Caddyfile", caddy)
    write_config(directory / "compose.json", json.dumps(compose, indent=2) + "\n")


def wait_for_http(base, timeout):
    opener = build_opener(ProxyHandler({}))
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            with opener.open(base + "/health.txt", timeout=5) as response:
                if response.read(len(HEALTH) + 1) == HEALTH:
                    return True
        except (OSError, URLError):
            pass
        time.sleep(2)
    return False


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--domain", type=domain_name, help="Public hostname with automatic HTTPS on ports 80 and 443")
    mode.add_argument("--http-port", type=tcp_port, help="Local HTTP port when using an existing HTTPS reverse proxy")
    parser.add_argument("--directory", type=Path, default=Path.home() / "passport-updates")
    parser.add_argument("--archive", type=Path, help="Optional compatible Passport site .tar or .tar.gz")
    args = parser.parse_args()
    directory = args.directory.expanduser().resolve()
    site = directory / "site"
    if site.is_symlink():
        parser.error("Choose a deployment directory without a symbolic-link site")
    site.mkdir(parents=True, exist_ok=True)
    configure(directory, args.domain, args.http_port)
    project = "passport-" + hashlib.sha256(str(directory).encode()).hexdigest()[:10]
    compose = ["docker", "compose", "--project-name", project, "-f", str(directory / "compose.json")]
    try:
        subprocess.run(compose + ["config", "--quiet"], check=True)
    except FileNotFoundError:
        raise SystemExit("Install Docker and the Docker Compose plugin on this server first")
    if args.archive:
        with args.archive.open("rb") as archive:
            subprocess.run([sys.executable, "-c", REMOTE, str(site)], stdin=archive, check=True)
    else:
        if not (site / "health.txt").exists():
            (site / "health.txt").write_bytes(HEALTH)
        if not (site / "index.html").exists():
            (site / "index.html").write_text(
                '<!doctype html><html lang="zh-CN"><meta charset="utf-8"><title>Muse Passport</title>'
                '<h1>更新服务已启动</h1><p>发布已签名的更新包后，App 才会看到版本信息。</p></html>',
                encoding="utf-8")
    subprocess.run(compose + ["up", "--detach"], check=True)
    base = f"https://{args.domain}" if args.domain else f"http://127.0.0.1:{args.http_port}"
    if not wait_for_http(base, 65):
        raise SystemExit(f"The service started but verification timed out at {base}/health.txt. Check DNS, ports and Compose logs.")
    if args.domain:
        print(f"Update server: {base}/")
    else:
        print(f"Reverse proxy origin: {base}/. Configure HTTPS on the proxy before using it in the App.")
    if not (site / "latest.bin").is_file() or not (site / "android/latest.bin").is_file():
        print("Publish a compatible signed release archive to add firmware and App versions.")


if __name__ == "__main__":
    main()
