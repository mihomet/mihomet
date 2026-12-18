#!/usr/bin/env python3
"""Record an exact, serialized build/emulator phase and its source snapshot."""
import argparse
from datetime import datetime, timezone
import fcntl
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--label', required=True)
parser.add_argument('--evidence-dir', default='work/app-core-android-integration')
parser.add_argument('--reference-inputs', action='store_true', help='Hash existing APK/SO inputs without duplicating bytes')
parser.add_argument('command', nargs=argparse.REMAINDER)
args = parser.parse_args()
assert args.label and all(c.isalnum() or c in '-_' for c in args.label)
command = args.command[1:] if args.command[:1] == ['--'] else args.command
assert command
repo = Path(__file__).resolve().parents[2]
os.chdir(repo)
lock = open('/home/misha/Projects/mihomet-collaboration/build-resources.lock', 'a')
try: fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
except BlockingIOError: raise SystemExit('Shared resource lock is busy; no phase started')
affinity = sorted(os.sched_getaffinity(0))[:2]
os.sched_setaffinity(0, affinity)
evidence_dir = (repo/args.evidence_dir).resolve()
assert evidence_dir.is_relative_to(repo/'work')
base = evidence_dir/('phase-'+args.label)
base.mkdir(parents=True, exist_ok=False)

def sha(path):
    with path.open('rb') as stream: return hashlib.file_digest(stream, 'sha256').hexdigest()

def inventory():
    paths = subprocess.check_output(['git', 'ls-files', '--cached', '--others', '--exclude-standard', '-z']).decode().split('\0')
    return [{'path': p, 'sha256': sha(Path(p)), 'bytes': Path(p).stat().st_size}
            for p in sorted(set(paths)) if p and not p.startswith('work/') and Path(p).is_file()]

before = inventory()
(base/'source-before.json').write_text(json.dumps(before, indent=2)+'\n')
subprocess.run(['git', 'diff', '--binary', 'HEAD'], stdout=(base/'tracked-before.patch').open('wb'), check=True)
artifacts = []
for part in command:
    path = Path(part)
    if part.endswith(('.apk', '.so')) and path.is_file():
        target = base/(str(len(artifacts))+'-'+path.name)
        if not args.reference_inputs: shutil.copy2(path, target)
        artifacts.append({'path': str(path.resolve()), 'saved': None if args.reference_inputs else str(target), 'sha256': sha(path), 'bytes': path.stat().st_size})
env = {k: v for k, v in os.environ.items() if not k.startswith('KEYSTORE_') and k not in ['KEY_ALIAS', 'KEY_PASSWORD']}
env['JAVA_HOME'] = '/home/misha/.jdks/jdk-21'
env['PATH'] = env['JAVA_HOME']+'/bin:'+env.get('PATH', '')
receipt = {'command': command, 'start': datetime.now(timezone.utc).isoformat(), 'cpuAffinity': affinity, 'jdk': env['JAVA_HOME'], 'artifacts': artifacts}
(base/'started.json').write_text(json.dumps(receipt, indent=2)+'\n')
with (base/'phase.log').open('w') as log: result = subprocess.run(command, env=env, stdout=log, stderr=subprocess.STDOUT)
after = inventory()
(base/'source-after.json').write_text(json.dumps(after, indent=2)+'\n')
receipt.update({'exitCode': result.returncode, 'end': datetime.now(timezone.utc).isoformat(), 'sourceUnchanged': before == after, 'sourceBeforeSha256': sha(base/'source-before.json'), 'sourceAfterSha256': sha(base/'source-after.json'), 'logSha256': sha(base/'phase.log')})
(base/'result.json').write_text(json.dumps(receipt, indent=2)+'\n')
print(json.dumps(receipt, indent=2), flush=True)
raise SystemExit(result.returncode)
