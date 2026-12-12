#!/usr/bin/env python3
"""Validate and atomically publish staged Passport releases locally or over SSH."""
import argparse
from pathlib import Path
import shlex
import subprocess
import tarfile
import tempfile

from deploy import REMOTE



def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('release', type=Path)
    parser.add_argument('--ssh-host', help='Optional SSH destination, from your SSH config')
    parser.add_argument('--root', type=Path, required=True, help='Existing absolute path to the public update directory')
    args = parser.parse_args()
    if not args.root.is_absolute():
        parser.error('--root must be absolute, including for SSH destinations')
    if not args.release.is_dir():
        parser.error('Staging directory does not exist')
    with tempfile.TemporaryFile() as staged:
        with tarfile.open(fileobj=staged, mode='w') as archive:
            for file in sorted(args.release.rglob('*')):
                if file.is_file() and not file.is_symlink():
                    archive.add(file, arcname=file.relative_to(args.release))
        staged.seek(0)
        execute = ['python3', '-c', REMOTE, str(args.root)]
        if args.ssh_host:
            execute = ['ssh', '-o', 'BatchMode=yes', '-o', 'ConnectTimeout=10',
                       '--', args.ssh_host, shlex.join(execute)]
        subprocess.run(execute, stdin=staged, check=True)


if __name__ == '__main__':
    main()
