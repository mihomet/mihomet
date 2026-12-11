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
parser.add_argument('--instrumentation-timeout', type=int, default=420, help='Bound each requested class; host matrix needs a longer budget')
parser.add_argument('--test-class', action='append', help='Run these instrumentation classes instead of the default cohort')
parser.add_argument('--animation-scale', choices=['0', '1'], default='0', help='Use 1 for real attached-host animation checks')
parser.add_argument('--collect-external-files', action='store_true', help='Retain synthetic test screenshot artifacts from this fresh AVD')
parser.add_argument('--capture-startup', action='store_true', help='Capture the actual owned AVD cold-launch splash and first frames')
parser.add_argument('--widget-recreation', action='store_true', help='Kill only the owned app process and deliver a cached busy widget action')
parser.add_argument('--widget-host', action='store_true', help='Grant the task-only separate-UID widget host and collect its artifacts')
parser.add_argument('--avd-root', type=Path, help='Task-owned writable AVD directory inside this source worktree work/')
args = parser.parse_args()
repo = Path(__file__).resolve().parents[2]
output = args.output.resolve()
output.mkdir(parents=True, exist_ok=True)
shutil.copy2(Path(__file__).resolve(), output/'runner-source.py')
owned = args.avd_root.resolve() if args.avd_root else repo / 'work/client-quality/owned-ui-avds'
assert owned.is_relative_to(repo / 'work'), 'Writable AVDs must stay in task-owned work/'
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
settings.update({'hw.ramSize':'1536','hw.cpu.ncore':'2','disk.dataPartition.size':'2048M', 'hw.lcd.width':'1080' if args.widget_host else '480','hw.lcd.height':'1920' if args.widget_host else '800','hw.lcd.density':'240','hw.gpu.enabled':'yes','hw.gpu.mode':'swiftshader_indirect','fastboot.forceColdBoot':'yes'})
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
report={'api':args.api,'serial':serial,'avd':name,'avdDirectory':str(avd),'noPhysicalDevice':True,'apkInstalled':False,'instrumentation':[], 'animations':{'requestedScale':args.animation_scale, 'original':{}, 'configured':{}, 'restored':{}}}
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
        report['animations']['original'][setting]=adb('shell','settings','get','global',setting).stdout.strip()
        adb('shell','settings','put','global',setting,args.animation_scale)
        report['animations']['configured'][setting]=adb('shell','settings','get','global',setting).stdout.strip()
        assert report['animations']['configured'][setting] in {args.animation_scale,args.animation_scale+'.0'}
    apks=[repo/'app/build/outputs/apk/debug/app-x86_64-debug.apk',repo/'app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk',args.helper.resolve()]
    report['apks']=[]
    for apk in apks:
        assert apk.is_file(),apk
        report['apks'].append({'file':apk.name,'sha256':hashlib.sha256(apk.read_bytes()).hexdigest(),'bytes':apk.stat().st_size})
        adb('install','-r',str(apk),timeout=90)
    report['apkInstalled']=True
    if args.widget_host:
        help_result=adb('shell','appwidget',check=False)
        (output/'appwidget-help.txt').write_text(help_result.stdout)
        assert 'grantbind' in help_result.stdout, 'Confirm supported appwidget binding command first'
        adb('shell','appwidget','grantbind','--package','org.mihomet.clientquality.probe','--user','0')
    if args.api >= 33:
        adb('shell','pm','grant','org.mihomet.app','android.permission.POST_NOTIFICATIONS')
    if args.capture_startup:
        adb('shell','am','force-stop','org.mihomet.app')
        adb('shell','getprop','ro.kernel.qemu')
        record_command=[str(args.sdk/'platform-tools/adb'),'-s',serial,'shell','screenrecord',
            '--time-limit','12','--size','720x1280','--bit-rate','2000000','/sdcard/widget-quality-startup.mp4']
        with (output/'startup-screenrecord.log').open('w') as record_log:
            recorder=subprocess.Popen(record_command,env=env,stdout=record_log,stderr=subprocess.STDOUT)
            ledger.append({'command':record_command,'pid':recorder.pid})
            time.sleep(1)
            adb('shell','am','start','-n','org.mihomet.app/.ui.MainActivity')
            for frame in range(1,5):
                adb('shell','screencap','-p',f'/sdcard/widget-quality-startup-{frame}.png')
                adb('pull',f'/sdcard/widget-quality-startup-{frame}.png',str(output/f'startup-{frame}.png'))
            try: recorder.wait(timeout=17)
            except subprocess.TimeoutExpired:
                recorder.terminate()
                recorder.wait(timeout=5)
            report['startupCapture']={'recorderExitCode':recorder.returncode,'frames':4,'actualCompositor':True}
        adb('pull','/sdcard/widget-quality-startup.mp4',str(output/'startup.mp4'),check=False)
    if args.widget_recreation:
        assert args.widget_host, 'Actual process recreation needs the separate-UID host'
        report['recreation']=[]
        for mode,phase in [('ROOT','DISCONNECTING'),('VPN','CONNECTING')]:
            label=f'recreation-{mode}-{phase}'
            prepared=adb('shell','am','instrument','-w','-r','-e','class',
                'org.mihomet.app.WidgetBoundHostInstrumentedTest#leaveRenderedBusyActionForActualProcessRecreation',
                '-e','recreationMode',mode,'-e','recreationPhase',phase,
                'org.mihomet.app.test/androidx.test.runner.AndroidJUnitRunner',timeout=90,check=False)
            (output/f'{label}-prepare.log').write_text(prepared.stdout)
            assert prepared.returncode==0 and 'OK (1 test)' in prepared.stdout and 'FAILURES!!!' not in prepared.stdout, label
            before=json.loads(adb('shell','cat',f'/sdcard/Android/data/org.mihomet.app/files/widget-host/{label}-before.json').stdout)
            old_pid=str(before['oldAppPid'])
            adb('shell','am','kill','--user','0','org.mihomet.app')
            deadline=time.monotonic()+15
            while old_pid in adb('shell','pidof','org.mihomet.app',check=False).stdout.split() and time.monotonic()<deadline:
                time.sleep(0.25)
            assert old_pid not in adb('shell','pidof','org.mihomet.app',check=False).stdout.split(), 'Old app process did not die'
            host_command=['shell','am','start','-W','-n','org.mihomet.clientquality.probe/.WidgetHostActivity',
                '--es','language','en','--ef','fontScale','1.0','--ei','width','180','--ei','height','132']
            adb(*host_command,'--es','requestId',label+'-tap','--ez','tap','true')
            time.sleep(1)
            after=None
            deadline=time.monotonic()+60
            while time.monotonic()<deadline:
                adb(*host_command,'--es','requestId',label+'-after')
                time.sleep(0.6)
                snapshot=adb('shell','cat',f'/sdcard/Android/data/org.mihomet.clientquality.probe/files/{label}-after.json',check=False)
                if snapshot.returncode==0:
                    after=json.loads(snapshot.stdout)
                    if after.get('rendered') and not after.get('progress'): break
            assert after and after.get('rendered') and not after.get('progress'), f'Cached busy action did not recover: {after}'
            new_pids=adb('shell','pidof','org.mihomet.app',check=False).stdout.split()
            assert new_pids and old_pid not in new_pids, f'App process was not recreated: {old_pid}, {new_pids}'
            runtime=adb('logcat','-d','-v','threadtime','-s','MihometVpn:*','RootTProxyService:*','AndroidRuntime:*').stdout
            (output/f'{label}-runtime.log').write_text(runtime)
            if mode=='ROOT':
                assert 'ServiceState.stopService(service=ROOT' in runtime, 'Rendered ROOT STOP was not dispatched after process recreation'
            receipt={'case':label,'before':before,'after':after,'newAppPids':new_pids,'oldAppPid':old_pid,'passed':True,
                'scope':'Cached RemoteViews PendingIntent after actual app process death; ROOT is a synthetic state and stop-command check, no physical daemon/firewall claim'}
            report['recreation'].append(receipt)
            (output/f'{label}.json').write_text(json.dumps(receipt,indent=2)+'\n')
    classes=['ImportFlowInstrumentedTest','ClientFirstConnectionInstrumentedTest','UnderlyingNetworkTrackerInstrumentedTest','BootSettingsInstrumentedTest','ConversionSourceExportInstrumentedTest','ServersUiInstrumentedTest']
    if args.first_connection_only: classes=['ClientFirstConnectionInstrumentedTest']
    if args.test_class:
        assert not args.first_connection_only, 'Choose explicit classes or first-connection-only'
        classes=args.test_class
    for test in classes:
        print(f'API {args.api}: {test}',flush=True)
        result=adb('shell','am','instrument','-w','-r','-e','class',f'org.mihomet.app.{test}','org.mihomet.app.test/androidx.test.runner.AndroidJUnitRunner',timeout=args.instrumentation_timeout,check=False)
        (output/f'{test}.log').write_text(result.stdout)
        skipped=result.stdout.count('INSTRUMENTATION_STATUS_CODE: -3')
        passed=result.returncode==0 and 'OK (' in result.stdout and 'FAILURES!!!' not in result.stdout and 'INSTRUMENTATION_FAILED' not in result.stdout and skipped==0
        report['instrumentation'].append({'class':test,'passed':passed,'exitCode':result.returncode,'skippedTests':skipped})
        if not passed:
            print(f'API {args.api}: FAILED {test}; see {output}',flush=True)
            # Keep collecting independent classes; do not hide a first-connection failure.
    adb('pull','/sdcard/Android/data/org.mihomet.app/files/client-quality',str(output/'first-connection'),timeout=60,check=False)
    if args.collect_external_files:
        adb('pull','/sdcard/Android/data/org.mihomet.app/files',str(output/'external-files'),timeout=90)
    if args.widget_host:
        adb('pull','/sdcard/Android/data/org.mihomet.clientquality.probe/files',str(output/'host-files'),timeout=90,check=False)
        (output/'appwidget-state.txt').write_text(adb('shell','dumpsys','appwidget').stdout)
    (output/'package-uids.txt').write_text(adb('shell','pm','list','packages','-U','org.mihomet').stdout)
    (output/'final-vpn-state.txt').write_text(adb('shell','dumpsys','connectivity').stdout)
    (output/'app-services-after-tests.txt').write_text(adb('shell','dumpsys','activity','services','org.mihomet.app').stdout)
    (output/'app-runtime.log').write_text(adb('logcat','-d','-v','threadtime','-s','MihometVpn:*','AndroidRuntime:*','UnderlyingNetworkTracker:*',timeout=30).stdout)
    report['passed']=all(item['passed'] for item in report['instrumentation']) and all(item['passed'] for item in report.get('recreation', []))
except Exception as error:
    report['passed']=False
    report['error']=repr(error)
    try:
        (output/'failure-runtime.log').write_text(adb('logcat','-d','-v','threadtime','-s',
            'AndroidRuntime:*','ActivityTaskManager:*','ActivityManager:*','MihometWidget:*','MihometVpn:*','RootTProxy:*','RootTProxyService:*',timeout=30,check=False).stdout)
        (output/'failure-activities.txt').write_text(adb('shell','dumpsys','activity','activities',timeout=20,check=False).stdout)
        if args.collect_external_files:
            adb('pull','/sdcard/Android/data/org.mihomet.app/files',str(output/'failure-app-files'),timeout=60,check=False)
        if args.widget_host:
            adb('pull','/sdcard/Android/data/org.mihomet.clientquality.probe/files',str(output/'failure-host-files'),timeout=60,check=False)
    except Exception as capture_error:
        report['diagnosticCaptureError']=repr(capture_error)
    raise
finally:
    if process.poll() is None:
        try:
            for setting,value in report['animations']['original'].items():
                if value=='null': adb('shell','settings','delete','global',setting,timeout=10,check=False)
                else: adb('shell','settings','put','global',setting,value,timeout=10,check=False)
                report['animations']['restored'][setting]=adb('shell','settings','get','global',setting,timeout=10,check=False).stdout.strip()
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
