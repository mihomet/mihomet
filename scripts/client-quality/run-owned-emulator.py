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
parser.add_argument('--fail-fast', action='store_true', help='Retain the first failed cohort and stop before later expensive cohorts')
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
    ledger.append({'command':[str(x) for x in command], 'exitCode':result.returncode, 'completedAtUnix':time.time()})
    if check and result.returncode:
        raise RuntimeError(f'Command failed ({result.returncode}): {command}\n{result.stdout[-6000:]}')
    return result

if avd.exists():
    raise RuntimeError(f'Refusing to reuse an AVD: {avd}; preserve evidence and choose a new output before cleanup')
run([args.sdk / 'cmdline-tools/latest/bin/avdmanager', 'create', 'avd', '-n', name, '-k', f'system-images;android-{args.api};google_apis;x86_64', '-p', avd], timeout=60, input='no\n')
config = avd / 'config.ini'
settings = dict(line.split('=',1) for line in config.read_text().splitlines() if '=' in line)
settings.update({'hw.ramSize':'1536','hw.cpu.ncore':'2','disk.dataPartition.size':'2048M', 'hw.lcd.width':'720' if args.widget_host else '480','hw.lcd.height':'1280' if args.widget_host else '800','hw.lcd.density':'240','hw.gpu.enabled':'yes','hw.gpu.mode':'swiftshader_indirect','fastboot.forceColdBoot':'yes'})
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
    for filename in ['config.ini','hardware-qemu.ini']:
        if (avd/filename).exists(): shutil.copy2(avd/filename,output/('owned-'+filename))
    # First boot starts package setup/Google jobs well after sys.boot_completed. Measure
    # a quiet window before subjecting a new app process to the OS startup deadline.
    boot_started=time.monotonic()
    boot_samples=[]
    stable_samples=0
    previous_cpu=None
    boot_finished=args.api<35
    deadline=time.monotonic()+300
    while time.monotonic()<deadline:
        sample={'elapsedSeconds':round(time.monotonic()-boot_started,3)}
        raw=adb('shell','cat','/proc/stat').stdout
        fields=next(line for line in raw.splitlines() if line.startswith('cpu ')).split()[1:9]
        numbers=[int(value) for value in fields]
        total=sum(numbers); idle=numbers[3]+numbers[4]
        cpu_busy=None if previous_cpu is None or total==previous_cpu[0] else round(100*(1-(idle-previous_cpu[1])/(total-previous_cpu[0])),2)
        previous_cpu=(total,idle)
        sample['cpuBusyPercent']=cpu_busy
        sample['bootAnimation']=adb('shell','getprop','init.svc.bootanim',check=False).stdout.strip()
        broadcasts=adb('shell','dumpsys','activity','broadcasts',timeout=20).stdout
        # History is retained after boot. Only active/pending queue lines count.
        active=broadcasts.split('Historical broadcasts',1)[0]
        # Registered receiver IntentFilters also mention BOOT_COMPLETED while idle.
        sample['bootBroadcastPending']=any('BOOT_COMPLETED' in line and 'BroadcastRecord{' in line
            for line in active.splitlines())
        if not boot_finished:
            boot_runtime=adb('logcat','-d','-v','threadtime','-s','ActivityManager:I').stdout
            boot_finished='Finished processing BOOT_COMPLETED for u0' in boot_runtime
        sample['bootBroadcastFinished']=boot_finished
        pressure=adb('shell','cat','/proc/pressure/cpu','/proc/pressure/memory',check=False).stdout
        sample['pressure']=pressure.strip()
        quiet=cpu_busy is not None and cpu_busy<70 and sample['bootAnimation'] in {'','stopped'} and boot_finished and not sample['bootBroadcastPending']
        stable_samples=stable_samples+1 if quiet else 0
        sample['consecutiveQuietSamples']=stable_samples
        boot_samples.append(sample)
        (output/'boot-quiescence.json').write_text(json.dumps({'samples':boot_samples,'requiredConsecutiveSamples':5,'maximumCpuBusyPercent':70,'passed':stable_samples>=5},indent=2)+'\n')
        if stable_samples>=5: break
        time.sleep(3)
    else: raise TimeoutError('Owned fresh AVD did not reach the measured boot/quiescence window')
    report['bootQuiescence']={'passed':True,'elapsedSeconds':time.monotonic()-boot_started,'samples':len(boot_samples),'source':'boot-quiescence.json'}
    (output/'boot-broadcasts.txt').write_text(broadcasts)
    (output/'boot-runtime.log').write_text(adb('logcat','-d','-v','threadtime','-s','ActivityManager:*','BroadcastQueue:*','BroadcastQueueModernImpl:*').stdout)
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
                time.sleep(1)
                snapshot=adb('shell','cat',f'/sdcard/Android/data/org.mihomet.clientquality.probe/files/{label}-after.json',check=False)
                if snapshot.returncode==0:
                    after=json.loads(snapshot.stdout)
                    new_pids=adb('shell','pidof','org.mihomet.app',check=False).stdout.split()
                    runtime=adb('logcat','-d','-v','threadtime','-s','MihometWidget:*','RootTProxy:*').stdout
                    connect='true' if mode=='VPN' else 'false'
                    decoded=any(f'toggle mode={mode} connect={connect} pid={pid}' in runtime for pid in new_pids)
                    delivered=mode!='ROOT' or all(any(f'ROOT STOP {event} pid={pid}' in runtime for pid in new_pids) for event in ['accepted','finished'])
                    if after.get('rendered') and not after.get('progress') and decoded and delivered: break
            assert after and after.get('rendered') and not after.get('progress'), f'Cached busy action did not recover: {after}'
            new_pids=adb('shell','pidof','org.mihomet.app',check=False).stdout.split()
            assert new_pids and old_pid not in new_pids, f'App process was not recreated: {old_pid}, {new_pids}'
            # A reset spinner must not conceal a crashed STOP followed by sticky START recovery.
            recovered_pids=list(new_pids)
            stability_deadline=time.monotonic()+10
            while time.monotonic()<stability_deadline:
                time.sleep(1)
                assert adb('shell','pidof','org.mihomet.app',check=False).stdout.split()==recovered_pids, 'Recovered widget process crashed or restarted'
            runtime=adb('logcat','-d','-v','threadtime','-s','MihometApplication:*','MihometWidget:*','MihometVpn:*','RootTProxy:*','RootTProxyService:*','AndroidRuntime:*').stdout
            (output/f'{label}-runtime.log').write_text(runtime)
            connect='true' if mode=='VPN' else 'false'
            assert any(f'toggle mode={mode} connect={connect} pid={pid}' in runtime for pid in new_pids), 'Cached widget action did not preserve its rendered mode/action in the recreated process'
            if mode=='ROOT':
                for event in ['accepted','finished']:
                    assert any(f'ROOT STOP {event} pid={pid}' in runtime for pid in new_pids), f'Rendered ROOT STOP never {event} in its actual recreated service handler'
            assert not any(f'Process: org.mihomet.app, PID: {pid}' in runtime for pid in new_pids), 'Recovered app PID has a fatal runtime exception'
            receipt={'case':label,'before':before,'after':after,'newAppPids':new_pids,'oldAppPid':old_pid,'passed':True,
                'decodedModeAndActionInNewPid':True,'actualRootStopHandler':mode=='ROOT','actualRootStopFinished':mode=='ROOT','recoveredPidStableSeconds':10,
                'scope':'Cached RemoteViews PendingIntent after actual app process death; ROOT state is synthetic but STOP reaches the real service handler, no physical daemon/firewall claim'}
            report['recreation'].append(receipt)
            (output/f'{label}.json').write_text(json.dumps(receipt,indent=2)+'\n')
    classes=['ImportFlowInstrumentedTest','ClientFirstConnectionInstrumentedTest','UnderlyingNetworkTrackerInstrumentedTest','BootSettingsInstrumentedTest','ConversionSourceExportInstrumentedTest','ServersUiInstrumentedTest']
    if args.first_connection_only: classes=['ClientFirstConnectionInstrumentedTest']
    if args.test_class:
        assert not args.first_connection_only, 'Choose explicit classes or first-connection-only'
        classes=args.test_class
    report['requestedInstrumentationClasses']=classes
    for test in classes:
        print(f'API {args.api}: {test}',flush=True)
        result=adb('shell','am','instrument','-w','-r','-e','class',f'org.mihomet.app.{test}','org.mihomet.app.test/androidx.test.runner.AndroidJUnitRunner',timeout=args.instrumentation_timeout,check=False)
        (output/f'{test}.log').write_text(result.stdout)
        skipped=result.stdout.count('INSTRUMENTATION_STATUS_CODE: -3')
        passed=result.returncode==0 and 'OK (' in result.stdout and 'FAILURES!!!' not in result.stdout and 'INSTRUMENTATION_FAILED' not in result.stdout and skipped==0
        report['instrumentation'].append({'class':test,'passed':passed,'exitCode':result.returncode,'skippedTests':skipped})
        if not passed:
            print(f'API {args.api}: FAILED {test}; see {output}',flush=True)
            if args.fail_fast: break
            # Keep collecting independent classes; do not hide a first-connection failure.
    adb('pull','/sdcard/Android/data/org.mihomet.app/files/client-quality',str(output/'first-connection'),timeout=60,check=False)
    if args.collect_external_files:
        adb('pull','/sdcard/Android/data/org.mihomet.app/files',str(output/'external-files'),timeout=90)
    if args.widget_host:
        adb('pull','/sdcard/Android/data/org.mihomet.clientquality.probe/files',str(output/'host-files'),timeout=90,check=False)
        (output/'appwidget-state.txt').write_text(adb('shell','dumpsys','appwidget').stdout)
    (output/'package-uids.txt').write_text(adb('shell','pm','list','packages','-U','org.mihomet').stdout)
    (output/'wallpaper-state.txt').write_text(adb('shell','dumpsys','wallpaper').stdout)
    (output/'theme-overlay-state.txt').write_text(adb('shell','cmd','overlay','list','--user','0',check=False).stdout)
    (output/'theme-runtime.log').write_text(adb('logcat','-d','-v','threadtime','-s','ThemeOverlayController:*','ThemeOverlayApplier:*','WallpaperManagerService:*').stdout)
    (output/'final-vpn-state.txt').write_text(adb('shell','dumpsys','connectivity').stdout)
    (output/'app-services-after-tests.txt').write_text(adb('shell','dumpsys','activity','services','org.mihomet.app').stdout)
    (output/'app-runtime.log').write_text(adb('logcat','-d','-v','threadtime','-s','MihometApplication:*','MihometWidget:*','RootTProxy:*','RootTProxyService:*','MihometVpn:*','AndroidRuntime:*','UnderlyingNetworkTracker:*',timeout=30).stdout)
    report['passed']=len(report['instrumentation'])==len(classes) and all(item['passed'] for item in report['instrumentation']) and all(item['passed'] for item in report.get('recreation', []))
    if not report['passed']:
        raise AssertionError('Requested instrumentation failed; retain owned-AVD runtime/ANR diagnostics before cleanup')
except Exception as error:
    report['passed']=False
    report['error']=repr(error)
    try:
        (output/'failure-runtime.log').write_text(adb('logcat','-d','-v','threadtime','-s',
            'AndroidRuntime:*','ActivityTaskManager:*','ActivityManager:*','MihometWidget:*','MihometApplication:*','MihometVpn:*','RootTProxy:*','RootTProxyService:*','ThemeOverlayController:*','ThemeOverlayApplier:*','WallpaperManagerService:*',timeout=30,check=False).stdout)
        (output/'failure-activities.txt').write_text(adb('shell','dumpsys','activity','activities',timeout=20,check=False).stdout)
        for label,command in [('lastanr',['shell','dumpsys','activity','lastanr']),
                ('anr-dropbox',['shell','dumpsys','dropbox','--print','data_app_anr']),
                ('system-anr-dropbox',['shell','dumpsys','dropbox','--print','system_app_anr'])]:
            captured=adb(*command,timeout=30,check=False)
            (output/f'failure-{label}.txt').write_text(captured.stdout)
        # A full owned-AVD report retains actual ART/main-thread traces before deleting
        # the writable AVD; no phone, adbd root or other process is involved.
        if 'ANR in org.mihomet.app' in (output/'failure-runtime.log').read_text():
            captured=adb('bugreport',str(output/'failure-bugreport.zip'),timeout=180,check=False)
            (output/'failure-bugreport.log').write_text(captured.stdout)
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
