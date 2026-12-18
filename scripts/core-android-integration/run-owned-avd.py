#!/usr/bin/env python3
"""Fresh owned AVD qualification. Caller holds build-resources.lock for the whole phase."""
import argparse
import hashlib
import importlib.util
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
parser.add_argument('--profile-peer', type=Path, help='Second helper for the profile routing matrix')
parser.add_argument('--core-sha256', required=True)
parser.add_argument('--lane', choices=['new', 'old'], default='new')
parser.add_argument('--test-class', action='append')
parser.add_argument('--output', type=Path, required=True)
parser.add_argument('--routing-cancel-admission', action='store_true', help='Optional cancellation after routing matrix')
parser.add_argument('--direct-routing', action='store_true', help='Start owned host-loopback proof relay')
args = parser.parse_args()
repo = Path(__file__).resolve().parents[2]
output = args.output.resolve()
assert output.is_relative_to(repo/'work') or output.is_relative_to(repo/'build/routing')
profile_routes = args.profile_peer is not None
if profile_routes:
    assert args.helper and not args.direct_routing and args.lane == 'new'
    assert 'ProfileRoutingInstrumentedTest#twoApplicationsInOneTunnel' in (args.test_class or [])
with_relay = args.direct_routing or profile_routes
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
relay = None
process = None
start_ticks = None
log = None
memory_stop = threading.Event()
memory_thread = None
memory_samples = []
memory_errors = []
network_stop = threading.Event()
network_thread = None
network_errors = []
network_restored = True
wifi_toggle_supported = False


def sample_owned_memory():
    try:
        assert owned_live()
        values = {}
        for line in Path(f'/proc/{process.pid}/smaps_rollup').read_text().splitlines():
            if ':' in line:
                key, value = line.split(':', 1)
                if key in ['Rss', 'Pss', 'Private_Dirty', 'SwapPss']:
                    values[key+'KiB'] = int(value.strip().split()[0])
        if not {'RssKiB', 'PssKiB'} <= values.keys():
            raise ValueError('Incomplete smaps_rollup sample')
        values['at'] = time.time()
        memory_samples.append(values)
        (output/'host-memory.json').write_text(json.dumps(memory_samples, indent=2)+'\n')
        if values['RssKiB'] > 3*1024*1024 or values['PssKiB'] > 3*1024*1024:
            memory_errors.append('Owned emulator exceeded the 3 GiB host memory ceiling')
    except (ProcessLookupError, FileNotFoundError) as error:
        # Linux can detach the mm before waitpid observes exit. Only accept this
        # during an acknowledged shutdown of our own child, never for live work.
        if report.get('shutdownCommandExitCode') == 0:
            try:
                if process.wait(timeout=1) == 0: return
            except subprocess.TimeoutExpired:
                pass
        memory_errors.append(repr(error))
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


def interrupt_owned_wifi():
    """An app nonce arms one bounded toggle on this exact emulator, never the host."""
    global network_restored
    try:
        while not network_stop.wait(.1):
            with relay.lock:
                armed = any(row.get('nonce') == 'interrupt-ready' for row in relay.records)
            if armed:
                break
        else:
            return
        # A relay receipt precedes the app reading its reply. Wait for its explicit ACK
        # before disrupting that socket; otherwise the trigger itself races the toggle.
        deadline = time.monotonic() + 30
        while not network_stop.is_set():
            acknowledged = adb('shell', 'test', '-f', '/sdcard/Android/data/org.mihomet.app/files/vpn-direct-routing/interrupt-armed', check=False)
            if acknowledged.returncode == 0: break
            if time.monotonic() >= deadline: raise RuntimeError('App did not acknowledge interruption readiness')
            network_stop.wait(.2)
        else: return
        help_text = adb('shell', 'cmd', 'wifi', 'help', check=False).stdout
        (output/'wifi-command-help.txt').write_text(help_text)
        if 'set-wifi-enabled' not in help_text:
            (output/'interruption-unsupported.txt').write_text('Guest cmd wifi does not provide set-wifi-enabled; no network toggle performed.\n')
            return
        (output/'interruption-before.txt').write_text(adb('shell', 'dumpsys', 'connectivity').stdout)
        network_restored = False
        disabled = adb('shell', 'cmd', 'wifi', 'set-wifi-enabled', 'disabled')
        (output/'interruption-disable.txt').write_text(disabled.stdout)
        network_stop.wait(5)
        (output/'interruption-during.txt').write_text(adb('shell', 'dumpsys', 'connectivity').stdout)
    except Exception as error:
        network_errors.append(repr(error))
    finally:
        if not network_restored:
            try:
                enabled = adb('shell', 'cmd', 'wifi', 'set-wifi-enabled', 'enabled', enforce_memory=False)
                (output/'interruption-enable.txt').write_text(enabled.stdout)
                network_restored = True
            except Exception as error:
                network_errors.append(repr(error))
        (output/'interruption.json').write_text(json.dumps({'errors': network_errors,
            'restored': network_restored, 'serial': serial, 'ownedPid': process.pid,
            'ownedStartTicks': start_ticks, 'boundedDisableSeconds': 5}, indent=2)+'\n')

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
    if with_relay:
        # The SDK seed is read-only input; avoid retaining an identical 550 MiB copy.
        seed = args.sdk/f'system-images/android-{args.api}/google_apis/x86_64/userdata.img'
        copy = avd/'userdata.img'
        if copy.is_file():
            def digest(path):
                with path.open('rb') as stream: return hashlib.file_digest(stream, 'sha256').hexdigest()
            original = digest(copy)
            assert original == digest(seed), 'AVD seed differs from its installed SDK image'
            report['seedReference'] = {'path': str(copy), 'sdkPath': str(seed), 'sha256': original}
            copy.unlink()
            copy.symlink_to(seed)
    config = avd/'config.ini'
    settings = dict(line.split('=', 1) for line in config.read_text().splitlines() if '=' in line)
    guest_memory_mib = 1536 if with_relay else 1024
    settings.update({'hw.ramSize': str(guest_memory_mib), 'hw.cpu.ncore': '2', 'disk.dataPartition.size': '2048M', 'hw.lcd.width': '480', 'hw.lcd.height': '800', 'hw.lcd.density': '240', 'hw.gpu.enabled': 'yes', 'hw.gpu.mode': 'swiftshader_indirect', 'fastboot.forceColdBoot': 'yes'})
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
    command = ['taskset', '-c', ','.join(map(str, affinity)), str(args.sdk/'emulator/emulator'), '-avd', name, '-port', str(port), '-lowram', '-memory', str(guest_memory_mib), '-cores', '2', '-no-window', '-no-snapshot', '-no-boot-anim', '-no-audio', '-gpu', 'swiftshader_indirect', '-no-metrics']
    if with_relay: command += ['-feature', '-Vulkan']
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
    assert guest_total <= guest_memory_mib*1024, 'Emulator launcher overrode the requested guest memory'
    report['guestMemoryRequestedMiB'] = guest_memory_mib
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
    for apk in [args.apk, args.test_apk, *(x for x in (args.helper, args.profile_peer) if x)]:
        report['apks'].append({'path': str(apk.resolve()), 'sha256': hashlib.sha256(apk.read_bytes()).hexdigest(), 'bytes': apk.stat().st_size})
        adb('install', '-r', str(apk.resolve()), timeout=90)
    if args.api >= 33: adb('shell', 'pm', 'grant', 'org.mihomet.app', 'android.permission.POST_NOTIFICATIONS')
    if with_relay:
        relay_path = repo/'scripts/vpn-direct-routing/host-relay.py'
        spec = importlib.util.spec_from_file_location('vpn_host_relay', relay_path)
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        shutil.copy2(relay_path, output/'host-relay-source.py')
        relay = module.HostRelay(output/'host-relay', lifetime=600, profile_routes=profile_routes)
        if profile_routes:
            relay.config['profileRoutes'] = 'true'
    if args.direct_routing:
        wifi_help = adb('shell', 'cmd', 'wifi', 'help', check=False).stdout
        (output/'wifi-command-help-initial.txt').write_text(wifi_help)
        wifi_toggle_supported = 'set-wifi-enabled' in wifi_help
        relay.config.update({'wifiToggleSupported': str(wifi_toggle_supported).lower(),
            'cancelAdmission': str(args.routing_cancel_admission).lower()})
        network_thread = threading.Thread(target=interrupt_owned_wifi, daemon=True)
        network_thread.start()
    for test in args.test_class or ['CoreAndroidAdmissionInstrumentedTest']:
        assert re.fullmatch(r'[A-Za-z0-9_]+(?:#[A-Za-z0-9_]+)?', test)
        print(f'API{args.api} lane={args.lane}: {test}', flush=True)
        proof_args = [] if relay is None else [part for key, value in relay.config.items() for part in ['-e', 'proof_'+key, str(value)]]
        result = adb('shell', 'am', 'instrument', '-w', '-r', '-e', 'class', f'org.mihomet.app.{test}', '-e', 'coreLane', args.lane, '-e', 'expectedCoreSha256', args.core_sha256, *proof_args, 'org.mihomet.app.test/androidx.test.runner.AndroidJUnitRunner', timeout=480, check=False)
        (output/(test+'.log')).write_text(result.stdout)
        expected_count = 2 if test == 'CoreAndroidAdmissionInstrumentedTest' else 1
        passed = instrumentation_passed(result.returncode, result.stdout, expected_count)
        report['instrumentation'].append({'class': test, 'exitCode': result.returncode, 'passed': passed, 'expectedTests': expected_count})
        if args.direct_routing:
            captured = adb('pull', '/sdcard/Android/data/org.mihomet.app/files/vpn-direct-routing',
                str(output/'routing-immediate'), timeout=60, check=False, enforce_memory=False)
            (output/'routing-immediate-pull.log').write_text(captured.stdout)
            report['routingImmediateCaptureExitCode'] = captured.returncode
            assert captured.returncode == 0, 'Routing capture failed before optional later instrumentation'
        if profile_routes and test.startswith('ProfileRoutingInstrumentedTest'):
            adb('pull', '/sdcard/Android/data/org.mihomet.app/files/profile-routing', str(output/'proof'), timeout=60)
            module.check_profile_routes(output/'proof/uid.json', relay, args.api, args.core_sha256)
        if not passed: raise AssertionError(f'{test} failed; see retained instrumentation log')
    assert not memory_errors, str(memory_errors)
    assert not network_errors, str(network_errors)
    report['passed'] = True
except Exception as error:
    report.update({'passed': False, 'error': repr(error)})
    raise
finally:
    network_stop.set()
    if network_thread is not None:
        network_thread.join(timeout=45)
        if network_thread.is_alive() or network_errors or not network_restored:
            report.update({'passed': False, 'networkInterruptionErrors': network_errors, 'networkRestored': network_restored})
    if relay is not None:
        try: relay.close()
        except Exception as error:
            report.update({'passed': False, 'relayTeardownError': repr(error)})
    if owned_live():
        for label, command in [
            ('app-files', ['pull', '/sdcard/Android/data/org.mihomet.app/files', str(output/'app-files')]),
            ('app-services.txt', ['shell', 'dumpsys', 'activity', 'services', 'org.mihomet.app']),
            *([('guest-meminfo.txt', ['shell', 'cat', '/proc/meminfo']),
               ('guest-process-memory.txt', ['shell', 'dumpsys', 'meminfo']),
               ('guest-system-log.txt', ['logcat', '-d', '-b', 'all', '-t', '6000'])] if with_relay else []),
            ('connectivity.txt', ['shell', 'dumpsys', 'connectivity']),
            ('package-uids.txt', ['shell', 'pm', 'list', 'packages', '-U', 'org.mihomet']),
            ('runtime.log', ['logcat', '-d', '-v', 'threadtime', '-s', 'AndroidRuntime:*', 'MihometVpn:*', 'RootTProxy:*', 'ActivityManager:*', 'lmkd:*', 'lowmemorykiller:*'])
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
