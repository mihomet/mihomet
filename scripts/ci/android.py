#!/usr/bin/env python3
"""Run explicit AndroidJUnit4 methods on the disposable emulator owned by the CI action.

No emulator creation, root, broad ADB selection, core replacement, host relay or skip-as-pass.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import time
import zipfile

from android_inventory import ROOT, AUTOMATIC, load, plan

APP = 'org.mihomet.app'
TEST_APP = APP + '.test'
RUNNER = TEST_APP + '/androidx.test.runner.AndroidJUnitRunner'
HELPERS = {'client': 'org.mihomet.clientquality.probe', 'native': 'org.mihomet.coreintegration.probe'}
LEGACY = 'core-v1.19.34-mihomet.1'
CAPABILITIES = {'mihomet.least-load.native-bounded-burst', 'mihomet.reality.mldsa65-verify',
                'mihomet.least-load.xray-observatory-finite', 'mihomet.least-load.scoped-subjects',
                'mihomet.android.connection-owner-uid'}


def sha(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def pin(path):
    fields = {}
    for line in path.read_text().splitlines():
        if line.strip() and not line.lstrip().startswith('#'):
            key, value = line.split('=', 1)
            if key in fields:
                raise ValueError('Duplicate pin field')
            fields[key] = value.strip()
    tag = fields['version']
    if not re.fullmatch(r'core-v\d+\.\d+\.\d+-mihomet\.\d+', tag):
        raise ValueError('Unrecognized core release identity')
    digest = fields['checksum.x86_64']
    if not re.fullmatch('[0-9a-f]{64}', digest) or int(fields['size.x86_64']) <= 0:
        raise ValueError('Invalid pinned x86 core')
    return {'tag': tag, 'version': tag.removeprefix('core-'), 'sha256': digest,
            'bytes': int(fields['size.x86_64']), 'lane': 'old' if tag == LEGACY else 'new'}


def certificate(text):
    certs = re.findall(r'(?mi)^Signer #[0-9]+ certificate SHA-256 digest: ([0-9a-f]{64})\s*$', text)
    if len(certs) != 1:
        raise ValueError('Expected exactly one verified debug signer')
    return certs[0].lower()


def check_native(apk, expected):
    with zipfile.ZipFile(apk) as archive:
        names = archive.namelist()
        if len(names) != len(set(names)):
            raise ValueError('Duplicate ZIP entries')
        native = [n for n in names if n.startswith('lib/')]
        if 'lib/x86_64/libmihomo.so' not in native or any(not n.startswith('lib/x86_64/') for n in native):
            raise ValueError('Use the single x86_64 debug APK')
        info = archive.getinfo('lib/x86_64/libmihomo.so')
        if info.file_size != expected['bytes']:
            raise ValueError('Packaged core size differs from the production pin')
        data = archive.read(info)
        if hashlib.sha256(data).hexdigest() != expected['sha256'] or data[:6] != b'\x7fELF\x02\x01' or int.from_bytes(data[18:20], 'little') != 62:
            raise ValueError('Packaged core digest/machine differs from the production pin')


def capability_lane(expected, code, text):
    if len(text.encode('utf-8')) > 16 * 1024:
        raise ValueError('Oversize native discovery output')
    if expected['lane'] == 'old':
        if code == 0 or 'flag provided but not defined: -capabilities' not in text:
            raise ValueError('Pinned historical image did not prove its unsupported discovery flag')
        return 'old'
    def unique(pairs):
        values = {}
        for key, value in pairs:
            if key in values:
                raise ValueError('Duplicate discovery field')
            values[key] = value
        return values
    if code != 0:
        raise ValueError('Pinned new image did not execute discovery')
    report = json.loads(text, object_pairs_hook=unique)
    if set(report) != {'meta', 'schemaVersion', 'implementation', 'version', 'capabilities'} or report['meta'] is not True or type(report['schemaVersion']) is not int or report['schemaVersion'] != 1 or report['implementation'] != 'mihomet-core' or report['version'] != expected['version']:
        raise ValueError('Invalid native discovery identity/schema')
    if not isinstance(report['capabilities'], list) or len(report['capabilities']) > 64:
        raise ValueError('Invalid discovery capability array')
    entries = {}
    for item in report['capabilities']:
        if set(item) != {'id', 'revision'} or item['id'] not in CAPABILITIES or item['id'] in entries or type(item['revision']) is not int or item['revision'] != 1:
            raise ValueError('Unknown/duplicate/unsupported capability')
        entries[item['id']] = item['revision']
    if not CAPABILITIES - {'mihomet.android.connection-owner-uid'} <= entries.keys():
        raise ValueError('Pinned new core lacks a tested native feature')
    return 'new'


def instrumentation_result(code, text, target):
    if code != 0 or re.findall(r'(?m)^OK \(([0-9]+) tests?\)\s*$', text) != ['1'] or re.findall(r'(?m)^INSTRUMENTATION_CODE: (-?\d+)\s*$', text) != ['-1']:
        raise ValueError('AndroidJUnitRunner did not complete exactly one test')
    if any(token in text for token in ['FAILURES!!!', 'INSTRUMENTATION_FAILED', 'Process crashed', 'INSTRUMENTATION_RESULT: shortMsg=']):
        raise ValueError('Instrumentation failure retained')
    klass, method = target.split('#')
    row = {}
    statuses = []
    for line in text.splitlines():
        if line.startswith('INSTRUMENTATION_STATUS: '):
            key, value = line.removeprefix('INSTRUMENTATION_STATUS: ').split('=', 1)
            row[key] = value
        elif line.startswith('INSTRUMENTATION_STATUS_CODE: '):
            statuses.append((int(line.split(': ', 1)[1]), row.get('class'), row.get('test'), row.get('numtests')))
            row = {}
    if statuses != [(1, klass, method, '1'), (0, klass, method, '1')]:
        raise ValueError('Wrong method, failure, assumption, skip or duplicate execution')
    return {'test': target, 'passed': True, 'tests': 1, 'skipped': 0}


class Device:
    def __init__(self, args, output):
        self.args, self.output, self.commands = args, output, []
        self.adb = [str(args.sdk / 'platform-tools/adb'), '-s', args.serial]

    def run(self, command, label, timeout=30, check=True):
        row = {'argv': [str(x) for x in command], 'log': label + '.log'}
        self.commands.append(row)
        try:
            result = subprocess.run(row['argv'], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=timeout)
        except subprocess.TimeoutExpired as error:
            text = error.stdout or b''
            if isinstance(text, bytes):
                text = text.decode('utf-8', errors='replace')
            (self.output / row['log']).write_text(text)
            row.update(timeout=True, exitCode=None)
            raise
        (self.output / row['log']).write_text(result.stdout)
        row['exitCode'] = result.returncode
        if check and result.returncode != 0:
            raise RuntimeError(f'Command failed: {label}, rc={result.returncode}; retained raw log')
        return result

    def call(self, *command, label, **kwargs):
        return self.run([*self.adb, *command], label, **kwargs)

    def identity(self):
        if not re.fullmatch(r'emulator-[0-9]+', self.args.serial):
            raise ValueError('An explicit emulator serial is required')
        name = self.call('emu', 'avd', 'name', label='avd-name').stdout.splitlines()[0]
        if name != self.args.avd_name:
            raise ValueError('Unexpected AVD; this runner owns no physical transport')
        for key, value in [('ro.kernel.qemu', '1'), ('ro.build.version.sdk', str(self.args.api)), ('ro.product.cpu.abi', 'x86_64')]:
            if self.call('shell', 'getprop', key, label=key).stdout.strip() != value:
                raise ValueError('Unexpected emulator identity: ' + key)
        if self.call('shell', 'id', '-u', label='shell-uid').stdout.strip() != '2000' or self.call('shell', 'getenforce', label='selinux').stdout.strip() != 'Enforcing':
            raise ValueError('This lane requires an unprivileged ADB shell and enforcing SELinux')

    def installed(self, package, apk, label):
        self.call('install', '--no-incremental', '-t', str(apk), label=label+'-install', timeout=120)
        path = self.call('shell', 'pm', 'path', package, label=label+'-path').stdout.strip()
        if not re.fullmatch(r'package:/data/app/[a-zA-Z0-9_.=/+~-]+/base.apk', path):
            raise ValueError('Expected one installed base APK')
        actual = self.call('shell', 'toybox', 'sha256sum', path[8:], label=label+'-installed-hash', timeout=60).stdout.split()
        if actual != [sha(apk), path[8:]]:
            raise ValueError('Installed APK differs from verified input')
        return path[8:]

    def clean(self, packages, label):
        # Per-method reset: no prior Koin/settings/Room/UI/core process or VPN consent is reused.
        for package in packages:
            self.call('shell', 'am', 'force-stop', package, label=label+'-stop-'+package)
        deadline = time.monotonic() + 5
        for sample in range(21):
            processes = self.call('shell', 'ps', '-A', '-o', 'UID,PID,PPID,NAME', label=label+'-processes-'+str(sample)).stdout
            rows = [line.split() for line in processes.splitlines()[1:] if line.split()]
            if not processes.splitlines() or processes.splitlines()[0].split() != ['UID', 'PID', 'PPID', 'NAME'] or any(len(row) < 4 or not all(field.isdecimal() for field in row[:3]) for row in rows):
                raise ValueError('Unrecognized process inventory; cannot prove fixture isolation')
            remaining = [row for row in rows if row[0] in getattr(self, 'uids', set())]
            if not remaining:
                break
            if time.monotonic() >= deadline or sample == 20:
                raise ValueError('A fixture UID process survived force-stop; retain evidence')
            time.sleep(.25)
        for package in packages:
            result = self.call('shell', 'pm', 'clear', package, label=label+'-clear-'+package)
            if result.stdout.strip() != 'Success':
                raise ValueError('Fixture data reset failed')
        self.call('shell', 'cmd', 'appops', 'reset', APP, label=label+'-reset-consent')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--lane', required=True, choices=sorted(AUTOMATIC))
    parser.add_argument('--api', required=True, type=int, choices=[26, 35])
    parser.add_argument('--serial', required=True)
    parser.add_argument('--avd-name', required=True)
    parser.add_argument('--sdk', required=True, type=Path)
    parser.add_argument('--build-tools', default='37.0.0')
    parser.add_argument('--apk', required=True, type=Path)
    parser.add_argument('--test-apk', required=True, type=Path)
    helpers = parser.add_mutually_exclusive_group()
    helpers.add_argument('--helper', type=Path)
    helpers.add_argument('--helper-dir', type=Path, help='Outputs of the existing lane-specific helper builder')
    parser.add_argument('--output', required=True, type=Path)
    args = parser.parse_args()
    if args.helper_dir and args.lane in HELPERS:
        name = 'client-quality-probe.apk' if args.lane == 'client' else 'core-integration-probe.apk'
        args.helper = args.helper_dir / name
    args.output.mkdir(parents=True, exist_ok=False)
    device = Device(args, args.output)
    expected = pin(ROOT / 'gradle/mihomo-core.properties')
    data, found = load()
    selected = plan(data, args.lane, args.api, expected['lane'] if args.lane == 'native' else None)
    report = {**selected, 'passed': False, 'executed': [], 'attempted': [], 'commands': device.commands, 'core': expected,
              'commit': os.environ.get('GITHUB_SHA'), 'inventory': sha(ROOT/'scripts/ci/android-tests.json'),
              'source': {str(Path(__file__).relative_to(ROOT)): sha(__file__),
                         **{row['source']: sha(ROOT/row['source']) for row in found.values()}}}
    packages = [APP, TEST_APP]
    installed = False
    try:
        tools = args.sdk / 'build-tools' / args.build_tools
        artifacts = [(APP, args.apk), (TEST_APP, args.test_apk)]
        if args.lane in HELPERS:
            if args.helper is None:
                raise ValueError('This lane requires its signed separate-UID helper')
            artifacts.append((HELPERS[args.lane], args.helper))
        elif args.helper is not None:
            raise ValueError('Platform lane does not use a helper')
        check_native(args.apk, expected)
        report['artifacts'] = []
        for package, path in artifacts:
            signed = device.run([tools/'apksigner', 'verify', '--verbose', '--print-certs', path], 'signer-'+package)
            badging = device.run([tools/'aapt2', 'dump', 'badging', path], 'badging-'+package).stdout
            names = re.findall(r"(?m)^package: name='([^']+)'", badging)
            if names != [package] or 'application-debuggable' not in badging:
                raise ValueError('Wrong package or non-debug test input')
            report['artifacts'].append({'package': package, 'sha256': sha(path), 'bytes': path.stat().st_size, 'signer': certificate(signed.stdout)})
        if len({row['signer'] for row in report['artifacts']}) != 1:
            raise ValueError('App, instrumentation and helper must use the same debug certificate')
        device.identity()
        paths = {}
        packages = []
        for package, path in artifacts:
            # A partial installation failure still stops/clears earlier fixture packages.
            installed = True
            packages.append(package)
            paths[package] = device.installed(package, path, package)
        uidtext = device.call('shell', 'pm', 'list', 'packages', '-U', label='installed-uids').stdout
        uids = {}
        for package in packages:
            match = re.findall(r'(?m)^package:' + re.escape(package) + r' uid:([0-9]+)\s*$', uidtext)
            if len(match) != 1 or int(match[0]) < 10000:
                raise ValueError('Missing actual application UID')
            uids[package] = match[0]
        if len(set(uids.values())) != len(uids):
            raise ValueError('Helper and app must have separate UIDs')
        report['uids'] = uids
        device.uids = set(uids.values())
        if args.lane == 'native':
            native = str(Path(paths[APP]).parent / 'lib/x86_64/libmihomo.so')
            digest = device.call('shell', 'toybox', 'sha256sum', native, label='native-installed-sha256', timeout=60).stdout.split()
            if digest != [expected['sha256'], native]:
                raise ValueError('Installed native image differs from the pin')
            version = device.call('shell', 'run-as', APP, native, '-v', label='native-version', timeout=8).stdout.splitlines()[0]
            if not version.startswith('Mihomo Meta ' + expected['version'] + ' '):
                raise ValueError('Installed core release stamp differs from the pin')
            discovery = device.call('shell', 'run-as', APP, native, '-capabilities', label='native-capabilities', timeout=8, check=False)
            report['actualCoreLane'] = capability_lane(expected, discovery.returncode, discovery.stdout)
        for index, target in enumerate(selected['selected']):
            label = f'{index+1:03d}-' + target.split('.', 3)[-1].replace('#', '-')
            folder = args.output / label
            folder.mkdir()
            device.clean(packages, label+'-before')
            if args.api >= 33:
                device.call('shell', 'pm', 'grant', APP, 'android.permission.POST_NOTIFICATIONS', label=label+'-notifications')
            for key in ['window_animation_scale', 'transition_animation_scale', 'animator_duration_scale']:
                device.call('shell', 'settings', 'put', 'global', key, '1', label=label+'-'+key)
            device.call('shell', 'input', 'keyevent', '82', label=label+'-unlock')
            if args.lane == 'client':
                device.call('shell', 'appwidget', 'grantbind', '--package', HELPERS['client'], '--user', '0', label=label+'-grantbind')
            extra = ['-e', 'coreLane', expected['lane'], '-e', 'expectedCoreSha256', expected['sha256']] if args.lane == 'native' else []
            attempt = {'test': target, 'log': label+'-instrumentation.log'}
            report['attempted'].append(attempt)
            try:
                raw = device.call('shell', 'am', 'instrument', '-w', '-r', '-e', 'class', target, *extra, RUNNER,
                                  label=label+'-instrumentation', timeout=480 if args.lane == 'native' else 420, check=False)
                attempt['exitCode'] = raw.returncode
                report['executed'].append(instrumentation_result(raw.returncode, raw.stdout, target))
            finally:
                # Capture failed assertions/timeouts before final force-stop or any package data reset.
                captures = [(['pull', '/sdcard/Android/data/'+APP+'/files', str(folder/'app-files')], 'files', 60),
                            (['logcat', '-d', '-t', '2000', '-v', 'threadtime'], 'logcat', 30),
                            (['shell', 'dumpsys', 'activity', 'services', APP], 'services', 30)]
                if args.lane == 'client':
                    captures += [(['shell', 'dumpsys', 'appwidget'], 'appwidget', 30),
                                 (['pull', '/sdcard/Android/data/'+HELPERS['client']+'/files', str(folder/'host-files')], 'host-files', 60)]
                for command, suffix, timeout in captures:
                    try:
                        capture = device.call(*command, label=label+'-'+suffix, check=False, timeout=timeout)
                        if capture.returncode and suffix in {'logcat', 'services', 'appwidget'}:
                            report.setdefault('captureErrors', []).append({'test': target, 'capture': suffix, 'exitCode': capture.returncode})
                    except Exception as error:
                        report.setdefault('captureErrors', []).append({'test': target, 'capture': suffix, 'error': type(error).__name__})
            (args.output/'progress.json').write_text(json.dumps(report, indent=2)+'\n')
        report['passed'] = len(report['executed']) == len(selected['selected']) and not report.get('captureErrors')
    except Exception as error:
        report.update(passed=False, error=type(error).__name__ + ': ' + str(error))
    finally:
        if installed:
            try:
                device.clean(packages, 'final')
                report['fixtureCleanup'] = True
            except Exception as error:
                report.update(passed=False, cleanupError=type(error).__name__ + ': ' + str(error))
        report['unexecutedSelected'] = [target for target in selected['selected'] if target not in {row['test'] for row in report['attempted']}]
        report['notPassedSelected'] = [target for target in selected['selected'] if target not in {row['test'] for row in report['executed']}]
        report['rawFiles'] = {str(f.relative_to(args.output)): sha(f) for f in sorted(args.output.rglob('*')) if f.is_file()}
        (args.output/'receipt.json').write_text(json.dumps(report, indent=2)+'\n')
    print(f"{args.lane}/API{args.api}: {len(report['executed'])}/{len(selected['selected'])} passed exact methods; passed={report['passed']}; other inventory methods are explicitly not executed")
    if not report['passed']:
        raise SystemExit(1)


if __name__ == '__main__':
    main()
