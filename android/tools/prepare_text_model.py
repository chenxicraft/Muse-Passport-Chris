#!/usr/bin/env python3
"""Fetch the pinned Apache-2.0 Chinese model for the custom text edition."""
import hashlib
from pathlib import Path
import urllib.request
import zipfile
import io

URL='https://alphacephei.com/vosk/models/vosk-model-small-cn-0.22.zip'
SHA256='3af8b0e7e0f835ae9d414ce5df580237a3cfb08d586c9fbbb0f7ff29ad5b14ba'
root=Path(__file__).resolve().parents[1]/'app/src/main/assets/asr-cn'
if __name__=='__main__':
    with urllib.request.urlopen(URL,timeout=120) as response:
        data=response.read(64*1024*1024)
    if hashlib.sha256(data).hexdigest()!=SHA256:
        raise SystemExit('Model checksum mismatch; no files written')
    with zipfile.ZipFile(io.BytesIO(data)) as archive:
        for item in archive.infolist():
            path=Path(item.filename)
            if '..' in path.parts or path.is_absolute() or path.parts[0]!='vosk-model-small-cn-0.22':
                raise SystemExit('Unexpected archive path')
            if item.is_dir():continue
            target=root.joinpath(*path.parts[1:])
            target.parent.mkdir(parents=True,exist_ok=True)
            target.write_bytes(archive.read(item))
    print('Chinese offline model ready:',root)
