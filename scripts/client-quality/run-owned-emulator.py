#!/usr/bin/env python3
"""Bounded app/UI/TUN checks on a freshly created task-owned AVD. Run under one outer build lock."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import time

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('--api', required=True, type=int, choices=[26, 35])
parser.add_argument('--sdk', required=True, type=Path)
parser.add_argument('--helper', required=True, type=Path)
parser.add_argument('--output', required=True, type=Path)
parser.add_argument('--first-connection-only', action='store_true', help='Retry only the first-connection gate on a fresh AVD')
args = parser.parse_args()
repo = Path(__file__).resolve().parents[2]
output = args.output.resolve()
output.mkdir(parents=True, exist_ok=True)
owned = repo / 'work/client-quality/owned-ui-avds'
owned.mkdir(parents=True, exist_ok=True)
name = f'client_quality_{args.api}'
avd = owned / f'{name}.avd'
env = {**os.environ, 'ANDROID_AVD_HOME': str(owned), 'JAVA_HOME': '/home/misha/.jdks/jdk-21'}
ledger = []
def run(command, timeout=30, check=True, **kwargs):
    result = subprocess.run([str(x) for x in command], env=env, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=timeout, **kwargs)
    ledger.append({'command':[str(x) for x in command], 'exitCode':result.returncode})
    if check and result.returncode:
        raise RuntimeError(f'Command failed ({result.returncode}): {command}\n{result.stdout[-6000:]}')
    return result

if avd.exists():
    raise RuntimeError(f'Refusing to reuse an AVD: {avd}; preserve evidence and choose a new output before cleanup')
run([args.sdk / 'cmdline-tools/latest/bin/avdmanager', 'create', 'avd', '-n', name, '-k', f'system-images;android-{args.api};google_apis;x86_64', '-p', avd], timeout=60, input='no\n')
config = avd / 'config.ini'
settings = dict(line.split('=',1) for line in config.read_text().splitlines() if '=' in line)
settings.update({'hw.ramSize':'1536','hw.cpu.ncore':'2','disk.dataPartition.size':'2048M', 'hw.lcd.width':'480','hw.lcd.height':'800','hw.lcd.density':'240','hw.gpu.enabled':'yes','hw.gpu.mode':'swiftshader_indirect','fastboot.forceColdBoot':'yes'})
config.write_text(''.join(f'{key}={value}\n' for key,value in settings.items()))
for port in range(5576, 5596, 2):
    sockets=[]
    try:
        for candidate in (port, port+1):
            probe=socket.socket(); sockets.append(probe); probe.bind(('127.0.0.1',candidate))
        break
    except OSError:
        continue
    finally:
        for probe in sockets: probe.close()
else: raise RuntimeError('No free emulator port pair')
serial=f'emulator-{port}'
log=(output/'emulator.log').open('w')
command=[str(args.sdk/'emulator/emulator'),'-avd',name,'-port',str(port),'-no-window','-no-snapshot','-no-boot-anim','-no-audio','-gpu','swiftshader_indirect','-no-metrics']
process=subprocess.Popen(command,env=env,stdout=log,stderr=subprocess.STDOUT)
ledger.append({'command':command,'pid':process.pid})
report={'api':args.api,'serial':serial,'avd':name,'avdDirectory':str(avd),'noPhysicalDevice':True,'apkInstalled':False,'instrumentation':[]}
def adb(*command, timeout=30, check=True):
    assert avd.is_relative_to(owned) and process.poll() is None, 'Owned emulator is not live'
    identity=run([args.sdk/'platform-tools/adb','-s',serial,'emu','avd','name'],timeout=10)
    assert identity.stdout.splitlines()[0].strip()==name, f'Ownership mismatch: {identity.stdout}'
    return run([args.sdk/'platform-tools/adb','-s',serial,*command],timeout=timeout,check=check)
try:
    print(f'Booting task-owned {name} on {serial}',flush=True)
    deadline=time.monotonic()+240
    while time.monotonic()<deadline:
        assert process.poll() is None, f'Owned emulator exited: {process.returncode}'
        try:
            if adb('shell','getprop','sys.boot_completed',timeout=10).stdout.strip()=='1': break
        except (RuntimeError,subprocess.TimeoutExpired): pass
        time.sleep(2)
    else: raise TimeoutError('Owned emulator boot did not complete')
    assert adb('shell','getprop','ro.kernel.qemu').stdout.strip()=='1'
    assert adb('shell','getprop','ro.build.version.sdk').stdout.strip()==str(args.api)
    adb('shell','input','keyevent','82')
    for setting in ('window_animation_scale','transition_animation_scale','animator_duration_scale'):
        adb('shell','settings','put','global',setting,'0')
    apks=[repo/'app/build/outputs/apk/debug/app-x86_64-debug.apk',repo/'app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk',args.helper.resolve()]
    report['apks']=[]
    for apk in apks:
        assert apk.is_file(),apk
        report['apks'].append({'file':apk.name,'sha256':hashlib.sha256(apk.read_bytes()).hexdigest(),'bytes':apk.stat().st_size})
        adb('install','-r',str(apk),timeout=90)
    report['apkInstalled']=True
    if args.api >= 33:
        adb('shell','pm','grant','org.mihomet.app','android.permission.POST_NOTIFICATIONS')
    classes=['ImportFlowInstrumentedTest','ClientFirstConnectionInstrumentedTest','UnderlyingNetworkTrackerInstrumentedTest','BootSettingsInstrumentedTest','ConversionSourceExportInstrumentedTest','ServersUiInstrumentedTest']
    if args.first_connection_only: classes=['ClientFirstConnectionInstrumentedTest']
    for test in classes:
        print(f'API {args.api}: {test}',flush=True)
        result=adb('shell','am','instrument','-w','-r','-e','class',f'org.mihomet.app.{test}','org.mihomet.app.test/androidx.test.runner.AndroidJUnitRunner',timeout=420,check=False)
        (output/f'{test}.log').write_text(result.stdout)
        passed=result.returncode==0 and 'OK (' in result.stdout and 'FAILURES!!!' not in result.stdout and 'INSTRUMENTATION_FAILED' not in result.stdout
        report['instrumentation'].append({'class':test,'passed':passed,'exitCode':result.returncode})
        if not passed:
            print(f'API {args.api}: FAILED {test}; see {output}',flush=True)
            # Keep collecting independent classes; do not hide a first-connection failure.
    adb('pull','/sdcard/Android/data/org.mihomet.app/files/client-quality',str(output/'first-connection'),timeout=60,check=False)
    (output/'package-uids.txt').write_text(adb('shell','pm','list','packages','-U','org.mihomet').stdout)
    (output/'final-vpn-state.txt').write_text(adb('shell','dumpsys','connectivity').stdout)
    (output/'app-services-after-tests.txt').write_text(adb('shell','dumpsys','activity','services','org.mihomet.app').stdout)
    (output/'app-runtime.log').write_text(adb('logcat','-d','-v','threadtime','-s','MihometVpn:*','AndroidRuntime:*','UnderlyingNetworkTracker:*',timeout=30).stdout)
    report['passed']=all(item['passed'] for item in report['instrumentation'])
except Exception as error:
    report['passed']=False
    report['error']=repr(error)
    raise
finally:
    if process.poll() is None:
        try:
            adb('shell','am','force-stop','org.mihomet.app',timeout=15,check=False)
            adb('emu','kill',timeout=10,check=False)
        except (RuntimeError,subprocess.TimeoutExpired,AssertionError): pass
        try: process.wait(timeout=20)
        except subprocess.TimeoutExpired:
            process.terminate()
            try: process.wait(timeout=10)
            except subprocess.TimeoutExpired: process.kill(); process.wait(timeout=5)
    log.close()
    report['emulatorExitCode']=process.returncode
    report['commands']=ledger
    (output/'verification.json').write_text(json.dumps(report,indent=2)+'\n')
    # This exact writable directory was just created by this invocation.
    shutil.rmtree(avd)
    (owned/f'{name}.ini').unlink(missing_ok=True)
assert report['passed'], f'Instrumentation failed: {output}/verification.json'
print(f'API {args.api}: all requested instrumented classes passed; owned emulator stopped',flush=True)
