#!/usr/bin/env python3
"""Host counterpart of held APK inode and privately owned root image; never uses ADB."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile


def digest(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def run(path, *args):
    return subprocess.run([str(path), *args], env={}, stdout=subprocess.PIPE,
                          stderr=subprocess.PIPE, timeout=5, check=False)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--binaries', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    new = args.binaries / 'stage7-linux-amd64'
    old = args.binaries / 'stock-control-linux-amd64'
    results = {'binaries': {p.name: digest(p) for p in args.binaries.iterdir() if p.is_file()}, 'cases': []}
    with tempfile.TemporaryDirectory(prefix='owned-preflight-') as work:
        selected = Path(work) / 'selected'
        shutil.copyfile(new, selected)
        selected.chmod(0o500)
        fd = os.open(selected, os.O_RDONLY)
        try:
            held = Path(f'/proc/{os.getpid()}/fd/{fd}')
            identity = os.fstat(fd)
            discovery = run(held, '-capabilities')
            assert discovery.returncode == 0
            accepted = json.loads(discovery.stdout)
            shutil.copyfile(old, Path(work) / 'replacement')
            (Path(work) / 'replacement').chmod(0o500)
            os.replace(Path(work) / 'replacement', selected)
            assert run(selected, '-capabilities').returncode != 0
            assert json.loads(run(held, '-capabilities').stdout) == accepted
            config = Path(work) / 'config.yaml'
            config.write_text("dns: {enable: false}\nprofile: {store-selected: false}\nrules: ['MATCH,DIRECT']\n")
            child = subprocess.Popen([str(held), '-d', work, '-f', str(config)], env={},
                                     stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            try:
                import time
                deadline = time.monotonic() + 2
                while time.monotonic() < deadline:
                    actual = os.stat(f'/proc/{child.pid}/exe')
                    if (actual.st_dev, actual.st_ino) == (identity.st_dev, identity.st_ino):
                        break
                    time.sleep(.01)
                else:
                    raise AssertionError('launched inode differs')
                results['cases'].append({'case': 'held-inode-across-atomic-replacement', 'result': 'PASS', 'sha256': digest(held)})
            finally:
                child.kill()
                child.wait(timeout=3)
            # Root installs never rewrite this private per-start snapshot.
            root_image = Path(work) / 'owned-root'
            shutil.copyfile(new, root_image)
            root_image.chmod(0o500)
            report = run(root_image, '-capabilities')
            shutil.copyfile(old, Path(work) / 'replacement')
            os.replace(Path(work) / 'replacement', selected)
            assert json.loads(run(root_image, '-capabilities').stdout) == json.loads(report.stdout)
            assert run(root_image, '-t', '-d', work, '-f', str(config)).returncode == 0
            results['cases'].append({'case': 'private-root-snapshot-across-install', 'result': 'PASS', 'sha256': digest(root_image)})
        finally:
            os.close(fd)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(results, indent=2) + '\n')
    print(json.dumps(results, indent=2))


if __name__ == '__main__':
    main()
