#!/usr/bin/env python3
"""Build the bounded separate-UID emulator helper; invoke under the shared build lock."""
import argparse
import os
from pathlib import Path
import subprocess
import zipfile

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--sdk', required=True, type=Path)
parser.add_argument('--jdk', required=True, type=Path)
parser.add_argument('--output', required=True, type=Path)
parser.add_argument('--peer', action='store_true', help='Install beside the probe with a separate Android UID')
args = parser.parse_args()
source = Path(__file__).resolve().parent
output = args.output.resolve()
output.mkdir(parents=True, exist_ok=True)
if args.peer:
    peer = output / 'peer-source'
    peer.mkdir(exist_ok=True)
    for path in [*source.glob('*.java'), source / 'AndroidManifest.xml']:
        (peer / path.name).write_text(path.read_text().replace('org.mihomet.coreintegration.probe', 'org.mihomet.coreintegration.peer'))
    source = peer
classes = output / 'classes'
classes.mkdir(exist_ok=True)
platform = args.sdk / 'platforms/android-35/android.jar'
tools = args.sdk / 'build-tools/37.0.0'
env = {**os.environ, 'JAVA_HOME': str(args.jdk), 'PATH': str(args.jdk / 'bin') + os.pathsep + os.environ.get('PATH', '')}
def run(command):
    subprocess.run([str(part) for part in command], env=env, check=True)
run([args.jdk / 'bin/javac', '--release', '8', '-classpath', platform, '-d', classes, *sorted(source.glob('*.java'))])
run([tools / 'aapt2', 'link', '-o', output / 'resources.apk', '--manifest', source / 'AndroidManifest.xml', '-I', platform])
run([tools / 'd8', '--min-api', '26', '--lib', platform, '--output', output, *sorted(classes.rglob('*.class'))])
apk = output / 'core-integration-probe-unsigned.apk'
with zipfile.ZipFile(output / 'resources.apk') as original, zipfile.ZipFile(apk, 'w') as bundle:
    for item in original.infolist():
        bundle.writestr(item, original.read(item.filename))
    bundle.write(output / 'classes.dex', 'classes.dex')
run([tools / 'zipalign', '-f', '4', apk, output / 'aligned.apk'])
run([tools / 'apksigner', 'sign', '--ks', Path.home() / '.android/debug.keystore', '--ks-pass', 'pass:android', '--key-pass', 'pass:android', '--out', output / 'core-integration-probe.apk', output / 'aligned.apk'])
run([tools / 'apksigner', 'verify', output / 'core-integration-probe.apk'])
print(output / 'core-integration-probe.apk')
