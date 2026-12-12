#!/usr/bin/env python3
"""Fresh owned AVD qualification. Caller holds build-resources.lock for the whole phase."""
import argparse
import hashlib
import json
import os
import re
from pathlib import Path
import shutil
import socket
import subprocess
import time
import threading

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--api', type=int, required=True, choices=[26, 35])
parser.add_argument('--sdk', type=Path, required=True)
parser.add_argument('--apk', type=Path, required=True)
parser.add_argument('--test-apk', type=Path, required=True)
parser.add_argument('--helper', type=Path)
parser.add_argument('--core-sha256', required=True)
parser.add_argument('--lane', choices=['new', 'old'], default='new')
parser.add_argument('--test-class', action='append')
parser.add_argument('--output', type=Path, required=True)
args = parser.parse_args()
repo = Path(__file__).resolve().parents[2]
output = args.output.resolve()
assert output.is_relative_to(repo/'work')
output.mkdir(parents=True, exist_ok=False)
shutil.copy2(__file__, output/'runner-source.py')
owned = output/'avds'
owned.mkdir()
name = 'mihomet_core_' + str(args.api) + '_' + hashlib.sha256(str(output).encode()).hexdigest()[:10]
avd = owned/(name+'.avd')
env = {**os.environ, 'ANDROID_AVD_HOME': str(owned), 'JAVA_HOME': '/home/misha/.jdks/jdk-21'}
ledger = []
cgroup_relative = Path('/proc/self/cgroup').read_text().strip().split('::', 1)[1]
cgroup_path = Path('/sys/fs/cgroup')/cgroup_relative.lstrip('/')
report = {'api': args.api, 'lane': args.lane, 'avdName': name, 'commands': ledger, 'instrumentation': [], 'scope': 'Owned x86_64 rootless low-RAM emulator app/core integration; not physical root/ARM/TProxy.', 'cgroup': {'path': str(cgroup_path), 'memoryMax': (cgroup_path/'memory.max').read_text().strip(), 'swapMax': (cgroup_path/'memory.swap.max').read_text().strip()}}
process = None
start_ticks = None
log = None
memory_stop = threading.Event()
memory_thread = None
memory_samples = []
memory_errors = []


def sample_owned_memory():
    try:
        assert owned_live()
        values = {}
        for line in Path(f'/proc/{process.pid}/smaps_rollup').read_text().splitlines():
            if ':' in line:
                key, value = line.split(':', 1)
                if key in ['Rss', 'Pss', 'Private_Dirty', 'SwapPss']:
                    values[key+'KiB'] = int(value.strip().split()[0])
        values['at'] = time.time()
        memory_samples.append(values)
        (output/'host-memory.json').write_text(json.dumps(memory_samples, indent=2)+'\n')
        if values['RssKiB'] > 3*1024*1024 or values['PssKiB'] > 3*1024*1024:
            memory_errors.append('Owned emulator exceeded the 3 GiB host memory ceiling')
    except (OSError, AssertionError, ValueError) as error:
        if owned_live(): memory_errors.append(repr(error))


def monitor_owned_memory():
    while not memory_stop.is_set():
        sample_owned_memory()
        memory_stop.wait(1)

def run(command, timeout=30, check=True, **kwargs):
    argv = [str(x) for x in command]
    try:
        result = subprocess.run(argv, env=env, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=timeout, **kwargs)
        ledger.append({'argv': argv, 'exitCode': result.returncode, 'at': time.time()})
    except subprocess.TimeoutExpired:
        ledger.append({'argv': argv, 'timedOutSeconds': timeout, 'at': time.time()})
        raise
    if check and result.returncode:
        raise RuntimeError(f'Command exit {result.returncode}: {argv}: {result.stdout[-4000:]}')
    return result

def ticks(pid):
    return Path(f'/proc/{pid}/stat').read_text().rsplit(')', 1)[1].split()[19]

def owned_live():
    try:
        return process is not None and process.poll() is None and ticks(process.pid) == start_ticks
    except FileNotFoundError:
        return False

def adb(*command, timeout=30, check=True, enforce_memory=True):
    assert owned_live(), 'Owned emulator PID/start ticks do not match'
    if enforce_memory: assert not memory_errors, str(memory_errors)
    identity = run([args.sdk/'platform-tools/adb', '-s', serial, 'emu', 'avd', 'name'], timeout=10)
    assert identity.stdout.splitlines()[0].strip() == name, identity.stdout
    return run([args.sdk/'platform-tools/adb', '-s', serial, *command], timeout=timeout, check=check)

def finish_owned_emulator(adb_command, emulator, is_owned_live, receipt):
    """A reaped crash is a failed teardown; retain its AVD and receipt."""
    receipt.update({'normalTeardown': False, 'emulatorReaped': False})
    try:
        adb_command('shell', 'am', 'force-stop', 'org.mihomet.app', check=False)
        shutdown = adb_command('emu', 'kill', timeout=15, check=False)
        receipt['shutdownCommandExitCode'] = shutdown.returncode
        exit_code = emulator.wait(timeout=30)
        receipt.update({'emulatorExitCode': exit_code, 'emulatorReaped': True})
        if shutdown.returncode != 0 or exit_code != 0:
            raise RuntimeError(f'Owned shutdown refused or emulator failed: command={shutdown.returncode}, process={exit_code}')
        receipt['normalTeardown'] = True
    except Exception as error:
        receipt['teardownError'] = repr(error)
        if is_owned_live(): emulator.terminate()
        try: emulator.wait(timeout=15)
        except subprocess.TimeoutExpired:
            if is_owned_live(): emulator.kill()
            emulator.wait(timeout=10)
        receipt.update({'emulatorExitCode': emulator.poll(), 'emulatorReaped': True})

def instrumentation_passed(exit_code, text, expected_count):
    matches = re.findall(r"(?m)^OK \(([1-9][0-9]*) tests?\)\s*$", text)
    return exit_code == 0 and matches == [str(expected_count)] and all(bad not in text for bad in [
        'FAILURES!!!', 'INSTRUMENTATION_FAILED', 'INSTRUMENTATION_STATUS_CODE: -3', 'Process crashed'])

try:
    run([args.sdk/'cmdline-tools/latest/bin/avdmanager', 'create', 'avd', '-n', name, '-k', f'system-images;android-{args.api};google_apis;x86_64', '-p', avd], timeout=60, input='no\n')
    config = avd/'config.ini'
    settings = dict(line.split('=', 1) for line in config.read_text().splitlines() if '=' in line)
    settings.update({'hw.ramSize': '1024', 'hw.cpu.ncore': '2', 'disk.dataPartition.size': '2048M', 'hw.lcd.width': '480', 'hw.lcd.height': '800', 'hw.lcd.density': '240', 'hw.gpu.enabled': 'yes', 'hw.gpu.mode': 'swiftshader_indirect', 'fastboot.forceColdBoot': 'yes'})
    config.write_text(''.join(f'{k}={v}\n' for k, v in settings.items()))
    for port in range(5580, 5610, 2):
        sockets = []
        try:
            for candidate in [port, port+1]:
                sock = socket.socket(); sockets.append(sock); sock.bind(('127.0.0.1', candidate))
            break
        except OSError:
            continue
        finally:
            for sock in sockets: sock.close()
    else: raise RuntimeError('No free owned emulator port pair')
    serial = f'emulator-{port}'
    affinity = sorted(os.sched_getaffinity(0))[:2]
    command = ['taskset', '-c', ','.join(map(str, affinity)), str(args.sdk/'emulator/emulator'), '-avd', name, '-port', str(port), '-lowram', '-memory', '1024', '-cores', '2', '-no-window', '-no-snapshot', '-no-boot-anim', '-no-audio', '-gpu', 'swiftshader_indirect', '-no-metrics']
    log = (output/'emulator.log').open('w')
    process = subprocess.Popen(command, env=env, stdout=log, stderr=subprocess.STDOUT)
    start_ticks = ticks(process.pid)
    memory_thread = threading.Thread(target=monitor_owned_memory, daemon=True)
    memory_thread.start()
    report.update({'serial': serial, 'ownedPid': process.pid, 'ownedStartTicks': start_ticks, 'cpuAffinity': affinity, 'emulatorCommand': command})
    (output/'ownership.json').write_text(json.dumps(report, indent=2)+'\n')
    print(f'Owned {name}, {serial}, PID {process.pid}, ticks {start_ticks}', flush=True)
    deadline = time.monotonic()+240
    while time.monotonic() < deadline:
        assert owned_live()
        try:
            if adb('shell', 'getprop', 'sys.boot_completed', timeout=10).stdout.strip() == '1': break
        except (RuntimeError, subprocess.TimeoutExpired, AssertionError): pass
        time.sleep(2)
    else: raise TimeoutError('Fresh AVD boot deadline')
    assert adb('shell', 'getprop', 'ro.kernel.qemu').stdout.strip() == '1'
    assert adb('shell', 'getprop', 'ro.build.version.sdk').stdout.strip() == str(args.api)
    guest_memory = adb('shell', 'cat', '/proc/meminfo').stdout
    guest_total = int(re.search(r'MemTotal:\s+(\d+) kB', guest_memory).group(1))
    assert guest_total <= 1024*1024, 'Emulator launcher overrode the requested 1024 MiB guest memory'
    report['guestMemTotalKiB'] = guest_total
    report['lowRamQualification'] = True
    # Boot-completed alone precedes package/Google work. Require measured idle samples.
    deadline = time.monotonic()+300
    previous = None; quiet = 0; samples = []
    while time.monotonic() < deadline:
        raw = adb('shell', 'cat', '/proc/stat').stdout
        numbers = [int(x) for x in next(line for line in raw.splitlines() if line.startswith('cpu ')).split()[1:9]]
        total, idle = sum(numbers), numbers[3]+numbers[4]
        busy = None if previous is None or total == previous[0] else 100*(1-(idle-previous[1])/(total-previous[0]))
        previous = total, idle
        boot = adb('shell', 'getprop', 'init.svc.bootanim').stdout.strip()
        quiet = quiet+1 if busy is not None and busy < 70 and boot in ['', 'stopped'] else 0
        samples.append({'cpuBusyPercent': busy, 'quietSamples': quiet, 'bootAnimation': boot})
        (output/'boot-quiescence.json').write_text(json.dumps(samples, indent=2)+'\n')
        if quiet >= 5: break
        time.sleep(3)
    else: raise TimeoutError('Fresh AVD did not quiesce')
    for filename in ['config.ini', 'hardware-qemu.ini']:
        if (avd/filename).exists(): shutil.copy2(avd/filename, output/filename)
    adb('shell', 'input', 'keyevent', '82')
    for key in ['window_animation_scale', 'transition_animation_scale', 'animator_duration_scale']:
        adb('shell', 'settings', 'put', 'global', key, '0')
    report['apks'] = []
    for apk in [args.apk, args.test_apk, *([args.helper] if args.helper else [])]:
        report['apks'].append({'path': str(apk.resolve()), 'sha256': hashlib.sha256(apk.read_bytes()).hexdigest(), 'bytes': apk.stat().st_size})
        adb('install', '-r', str(apk.resolve()), timeout=90)
    if args.api >= 33: adb('shell', 'pm', 'grant', 'org.mihomet.app', 'android.permission.POST_NOTIFICATIONS')
    for test in args.test_class or ['CoreAndroidAdmissionInstrumentedTest']:
        assert re.fullmatch(r'[A-Za-z0-9_]+(?:#[A-Za-z0-9_]+)?', test)
        print(f'API{args.api} lane={args.lane}: {test}', flush=True)
        result = adb('shell', 'am', 'instrument', '-w', '-r', '-e', 'class', f'org.mihomet.app.{test}', '-e', 'coreLane', args.lane, '-e', 'expectedCoreSha256', args.core_sha256, 'org.mihomet.app.test/androidx.test.runner.AndroidJUnitRunner', timeout=480, check=False)
        (output/(test+'.log')).write_text(result.stdout)
        expected_count = 2 if test == 'CoreAndroidAdmissionInstrumentedTest' else 1
        passed = instrumentation_passed(result.returncode, result.stdout, expected_count)
        report['instrumentation'].append({'class': test, 'exitCode': result.returncode, 'passed': passed, 'expectedTests': expected_count})
        if not passed: raise AssertionError(f'{test} failed; see retained instrumentation log')
    assert not memory_errors, str(memory_errors)
    report['passed'] = True
except Exception as error:
    report.update({'passed': False, 'error': repr(error)})
    raise
finally:
    if owned_live():
        for label, command in [
            ('app-files', ['pull', '/sdcard/Android/data/org.mihomet.app/files', str(output/'app-files')]),
            ('app-services.txt', ['shell', 'dumpsys', 'activity', 'services', 'org.mihomet.app']),
            ('connectivity.txt', ['shell', 'dumpsys', 'connectivity']),
            ('package-uids.txt', ['shell', 'pm', 'list', 'packages', '-U', 'org.mihomet']),
            ('runtime.log', ['logcat', '-d', '-v', 'threadtime', '-s', 'AndroidRuntime:*', 'MihometVpn:*', 'RootTProxy:*', 'ActivityManager:*'])
        ]:
            try:
                captured = adb(*command, timeout=60, check=False, enforce_memory=False)
                (output/(label+'.log' if label == 'app-files' else label)).write_text(captured.stdout)
            except Exception as error: report.setdefault('captureErrors', []).append(repr(error))
        finish_owned_emulator(lambda *a, **kw: adb(*a, enforce_memory=False, **kw), process, owned_live, report)
    # Keep sampling during capture and shutdown; a resource failure must still allow owned cleanup.
    memory_stop.set()
    if memory_thread is not None: memory_thread.join(timeout=3)
    report['cgroup'].update({'memoryPeak': (cgroup_path/'memory.peak').read_text().strip(),
        'memoryEvents': (cgroup_path/'memory.events').read_text().strip()})
    report['memoryGate'] = {'passed': bool(memory_samples) and not memory_errors,
        'maxRssKiB': max((sample.get('RssKiB', 0) for sample in memory_samples), default=0),
        'maxPssKiB': max((sample.get('PssKiB', 0) for sample in memory_samples), default=0),
        'samples': len(memory_samples), 'errors': list(memory_errors),
        'sampledThroughTeardown': True, 'sealedAt': time.time()}
    if process is not None:
        report['emulatorExitCode'] = process.poll()
    if log: log.close()
    report['commands'] = ledger
    (output/'receipt.json').write_text(json.dumps(report, indent=2)+'\n')
    if process is not None and process.poll() is not None and report.get('normalTeardown') and report.get('passed'):
        shutil.rmtree(avd)
        (owned/(name+'.ini')).unlink(missing_ok=True)
assert report.get('passed') and report.get('normalTeardown') and report['memoryGate']['passed'], 'See owned receipt; do not claim an incomplete run'
print('PASS; own emulator normally stopped and reaped', flush=True)
