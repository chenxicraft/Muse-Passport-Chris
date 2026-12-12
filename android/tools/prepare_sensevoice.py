#!/usr/bin/env python3
"""Prepare the pinned Sherpa-ONNX Android SDK. Does not download model weights."""
import argparse
import hashlib
import os
from pathlib import Path
import subprocess
import tarfile
import tempfile
from urllib.request import urlretrieve


VERSION = "1.12.21"
SOURCE = f"https://codeload.github.com/k2-fsa/sherpa-onnx/tar.gz/refs/tags/v{VERSION}"
NATIVE = f"https://github.com/k2-fsa/sherpa-onnx/releases/download/v{VERSION}/sherpa-onnx-v{VERSION}-android.tar.bz2"
SOURCE_SHA = "cd5095adc7ec03e04835c828c050b82960dbca13dd3e29b6ca08e12dccea6efc"
NATIVE_SHA = "3ef3cb567669c274c896692821d47ee92b7ab7f11c2da566fc77a10c2ead57b5"


def checked_archive(local, url, digest, temporary):
    path = local or temporary
    if local is None:
        urlretrieve(url, path)
    with path.open("rb") as data:
        if hashlib.file_digest(data, "sha256").hexdigest() != digest:
            raise ValueError(f"Unexpected archive checksum for {path}")
    return path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", type=Path, help="Use a previously downloaded source archive")
    parser.add_argument("--native", type=Path, help="Use a previously downloaded Android archive")
    args = parser.parse_args()
    output = Path(__file__).resolve().parents[1] / "app" / ".sensevoice-sdk"
    jdk = Path(os.environ["JAVA_HOME"]) / "bin" if "JAVA_HOME" in os.environ else Path()
    with tempfile.TemporaryDirectory() as directory:
        temp = Path(directory)
        source = checked_archive(args.source, SOURCE, SOURCE_SHA, temp / "source.tar.gz")
        native = checked_archive(args.native, NATIVE, NATIVE_SHA, temp / "android.tar.bz2")
        prefix = f"sherpa-onnx-{VERSION}/sherpa-onnx/java-api/src/main/java/"
        with tarfile.open(source) as archive:
            archive.extractall(temp, members=[m for m in archive.getmembers()
                               if m.isfile() and m.name.startswith(prefix)], filter="data")
        api = temp / prefix
        classes = temp / "classes"
        classes.mkdir()
        subprocess.run([jdk / "javac", "--release", "11", "-sourcepath", api, "-d", classes,
                        api / "com/k2fsa/sherpa/onnx/OfflineRecognizer.java"], check=True)
        output.mkdir(parents=True, exist_ok=True)
        subprocess.run([jdk / "jar", "cf", output / "sherpa-offline.jar", "-C", classes, "."], check=True)
        with tarfile.open(native) as archive:
            for name in ("libonnxruntime.so", "libsherpa-onnx-jni.so"):
                member = f"./jniLibs/arm64-v8a/{name}"
                archive.extract(member, output, filter="data")
        print(output)


if __name__ == "__main__":
    main()
