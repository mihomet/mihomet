#!/usr/bin/env python3
"""Repackage a debug APK with an exact test ELF; never modifies source, pin or input APK."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import zipfile

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--apk', type=Path, required=True)
parser.add_argument('--elf', type=Path, required=True)
parser.add_argument('--abi', choices=['x86_64', 'arm64-v8a'], default='x86_64')
parser.add_argument('--sha256', required=True)
parser.add_argument('--size', type=int, required=True)
parser.add_argument('--sdk', type=Path, required=True)
parser.add_argument('--output', type=Path, required=True)
args = parser.parse_args()
output = args.output.resolve()
output.mkdir(parents=True, exist_ok=False)
elf = args.elf.read_bytes()
assert len(elf) == args.size and hashlib.sha256(elf).hexdigest() == args.sha256
machine = {'x86_64': 62, 'arm64-v8a': 183}[args.abi]
assert elf[:6] == b'\x7fELF\x02\x01' and int.from_bytes(elf[16:18], 'little') == 3, 'Expected a 64-bit Android PIE'
assert int.from_bytes(elf[18:20], 'little') == machine, 'ELF does not match requested ABI'
env = {**os.environ, 'JAVA_HOME': '/home/misha/.jdks/jdk-21', 'PATH': '/home/misha/.jdks/jdk-21/bin:' + os.environ.get('PATH', '')}
tools = args.sdk / 'build-tools/37.0.0'
ledger = []
def run(command):
    result = subprocess.run([str(x) for x in command], env=env, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=90)
    ledger.append({'argv': [str(x) for x in command], 'exitCode': result.returncode, 'output': result.stdout})
    assert result.returncode == 0, result.stdout
    return result.stdout

native = f'lib/{args.abi}/libmihomo.so'
original = run([tools/'aapt2', 'dump', 'badging', args.apk])
assert 'application-debuggable' in original and f"native-code: '{args.abi}'" in original
with zipfile.ZipFile(args.apk) as source, zipfile.ZipFile(output/'repacked.apk', 'w') as target:
    assert native in source.namelist()
    for info in source.infolist():
        if info.filename.startswith('META-INF/') and info.filename.upper().endswith(('.RSA', '.DSA', '.EC', '.SF', 'MANIFEST.MF')):
            continue
        if info.filename == native:
            info.compress_type = zipfile.ZIP_STORED
            info.extra = b''
            target.writestr(info, elf)
        else:
            target.writestr(info, source.read(info.filename))
run([tools/'zipalign', '-f', '-p', '4', output/'repacked.apk', output/'aligned.apk'])
run([tools/'apksigner', 'sign', '--ks', Path.home()/'.android/debug.keystore', '--ks-pass', 'pass:android', '--key-pass', 'pass:android', '--out', output/'app-test-core.apk', output/'aligned.apk'])
run([tools/'apksigner', 'verify', '--verbose', '--print-certs', output/'app-test-core.apk'])
run([tools/'zipalign', '-c', '-p', '4', output/'app-test-core.apk'])
badging = run([tools/'aapt2', 'dump', 'badging', output/'app-test-core.apk'])
assert f"native-code: '{args.abi}'" in badging
with zipfile.ZipFile(args.apk) as before, zipfile.ZipFile(output/'app-test-core.apk') as after:
    assert before.read('AndroidManifest.xml') == after.read('AndroidManifest.xml')
    assert after.read(native) == elf
    native_entries = [name for name in after.namelist() if name.startswith('lib/')]
    assert native_entries == [name for name in before.namelist() if name.startswith('lib/')]
    assert all(name.startswith(f'lib/{args.abi}/') for name in native_entries)
    assert all(before.read(name) == after.read(name) for name in before.namelist()
               if name != native and name in after.namelist())
receipt = {'abi': args.abi, 'inputApk': str(args.apk.resolve()), 'inputApkSha256': hashlib.sha256(args.apk.read_bytes()).hexdigest(), 'elf': str(args.elf.resolve()), 'nativeSha256': args.sha256, 'nativeBytes': len(elf), 'apk': str(output/'app-test-core.apk'), 'apkSha256': hashlib.sha256((output/'app-test-core.apk').read_bytes()).hexdigest(), 'manifestUnchanged': True, 'testOnly': True, 'sourcePinVersionSigningConfigurationChanged': False, 'commands': ledger}
(output/'receipt.json').write_text(json.dumps(receipt, indent=2)+'\n')
print(json.dumps({k: v for k, v in receipt.items() if k != 'commands'}, indent=2))
