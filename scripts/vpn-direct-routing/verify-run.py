from pathlib import Path
import json,hashlib,re,zipfile
import argparse
from receipt_checks import verify_body
parser=argparse.ArgumentParser(description="Verify exact source-bound VPN routing evidence")
parser.add_argument('phase',type=Path)
parser.add_argument('--build-phase',type=Path,required=True)
parser.add_argument('--receipt',type=Path,required=True)
parser.add_argument('--negative-controls',action='store_true')
args=parser.parse_args()
phase=args.phase; r=json.loads((phase/'result.json').read_text())
def sha(p):
 with Path(p).open('rb') as f:return hashlib.file_digest(f,'sha256').hexdigest()
assert r['exitCode']==0 and r['sourceUnchanged'];assert sha(phase/'source-before.json')==sha(phase/'source-after.json')==r['sourceBeforeSha256']==r['sourceAfterSha256'];assert sha(phase/'phase.log')==r['logSha256']
command=r['command'];run=Path(command[command.index('--output')+1]);receipt=json.loads((run/'receipt.json').read_text());assert not receipt.get('captureErrors')
inventory={s['path']:s for s in json.loads((phase/'source-before.json').read_text())}
assert sha(run/'runner-source.py')==inventory['scripts/core-android-integration/run-owned-avd.py']['sha256'];assert sha(run/'host-relay-source.py')==inventory['scripts/vpn-direct-routing/host-relay.py']['sha256']
build=args.build_phase;built=json.loads((build/'result.json').read_text());assert built['exitCode']==0 and built['sourceUnchanged']
buildinv={s['path']:s for s in json.loads((build/'source-before.json').read_text())}
for key in ['app/src/androidTest/kotlin/org/mihomet/app/VpnDirectRoutingInstrumentedTest.kt','scripts/core-android-integration/helper/ProofReceiver.java','scripts/core-android-integration/helper/AndroidManifest.xml','scripts/core-android-integration/helper/ProbeActivity.java']:
 assert inventory[key]['sha256']==buildinv[key]['sha256'],key
for artifact in r['artifacts']:assert sha(artifact['path'])==artifact['sha256']
assert [x['sha256'] for x in r['artifacts']]==[x['sha256'] for x in receipt['apks']]
assert r['artifacts'][0]['sha256']=='e04185e1a722b599b8855942a08be2f65ad180ac8410f7390f3d625f15f9589f'
with zipfile.ZipFile(r['artifacts'][0]['path']) as z:assert hashlib.sha256(z.read('lib/x86_64/libmihomo.so')).hexdigest()=='60a55a595be03e87b13d78a4be52c0d83fae779d61ced8ebd09e20503825131d'
for t in receipt['instrumentation']:
 text=(run/(t['class']+'.log')).read_text();assert t['passed'] and t['exitCode']==0;assert re.findall(r'(?m)^OK \(([1-9][0-9]*) tests?\)\s*$',text)==[str(t['expectedTests'])];assert all(e not in text for e in ['FAILURES!!!','INSTRUMENTATION_FAILED','INSTRUMENTATION_STATUS_CODE: -3','Process crashed'])
a=json.loads((run/'routing-immediate/routing.json').read_text());uidtext=(run/'package-uids.txt').read_text()
for pkg,key in [('org.mihomet.app','appUid'),('org.mihomet.coreintegration.probe','helperUid')]:assert int(re.search(r'package:'+re.escape(pkg)+r' uid:(\d+)',uidtext).group(1))==a[key]
snapshots={label:{key:(run/'routing-immediate'/f'{label}-{suffix}').read_text() for key,suffix in [
    ('rules','rules.txt'),('connectivity','connectivity.txt'),('runtime','runtime.yaml'),('core','core.log')]}
    for label in [b['label'] for b in a['branches']]}
rows=[json.loads(line) for line in (run/'host-relay/relay.jsonl').read_text().splitlines()]
teardown=json.loads((run/'host-relay/relay-teardown.json').read_text())
verified=verify_body(receipt,a,rows,teardown,snapshots)
help_text=(run/'wifi-command-help-initial.txt').read_text()
supported='set-wifi-enabled' in help_text
if supported:
 info=json.loads((run/'interruption.json').read_text())
 assert info['errors']==[] and info['restored'] and info['boundedDisableSeconds']==5
 assert info['serial']==receipt['serial'] and info['ownedPid']==receipt['ownedPid'] and info['ownedStartTicks']==receipt['ownedStartTicks']
 assert verified['interruption']
 for state in ['disabled','enabled']:
  matches=[x for x in receipt['commands'] if x['argv'][-5:]==['shell','cmd','wifi','set-wifi-enabled',state]]
  assert len(matches)==1 and matches[0]['exitCode']==0
 assert (run/'interruption-before.txt').read_text()!=(run/'interruption-during.txt').read_text()
 assert (run/'routing-immediate/interrupt-armed').read_text()=='ready\n'
else: assert verified['interruptionGap'] and not (run/'interruption-disable.txt').exists()
if args.negative_controls:
    import copy
    controls=[('invalid helper frame',lambda r,a,rows,t,s:next(q for q in a['requests'] if q['nonce']=='all-host-tcp').update(failureKind='invalid_frame')),
      ('helper never attempted socket I/O',lambda r,a,rows,t,s:next(q for q in a['requests'] if q['nonce']=='all-host-tcp').update(attempted=False)),
      ('OOM',lambda r,a,rows,t,s:r['cgroup'].update(memoryEvents='oom 1\noom_kill 0')),
      ('wrong actor UID',lambda r,a,rows,t,s:a['requests'][0].update(uid=a['helperUid'])),
      ('missing native host receipt',lambda r,a,rows,t,s:rows.__setitem__(slice(None),[x for x in rows if x.get('nonce')!='all-native-tcp'])),
      ('unexcluded app',lambda r,a,rows,t,s:s['all'].update(rules='10: from all fwmark 0x0/0x20000 iif lo uidrange 0-99999 lookup 1009\n20: from all oif tun0 uidrange 0-99999 lookup 1009')),
      ('missing reject',lambda r,a,rows,t,s:s['all'].update(core='')),
      ('stream split',lambda r,a,rows,t,s:next(x for x in rows if x.get('nonce')=='stable-stream').update(peer=['127.0.0.1',1])),
      ('abnormal teardown',lambda r,a,rows,t,s:r.update(normalTeardown=False))]
    if 'interruptionEvents' in a['branches'][0]:
        controls.append(('wrong recovered transport', lambda r,a,rows,t,s:[e.update(caps=e['caps'].replace('Transports: WIFI', 'Transports: CELLULAR'))
            for e in a['branches'][0]['interruptionEvents'] if e['event']=='capabilities']))
    for name,mutate in controls:
        values=copy.deepcopy([receipt,a,rows,teardown,snapshots]);mutate(*values)
        try:verify_body(*values)
        except AssertionError:continue
        raise AssertionError('Oracle accepted '+name)
    verified['rejectedNegativeControls']=[name for name,_ in controls]
verified.update({'phase':str(phase),'run':str(run),'sourceBeforeSha256':r['sourceBeforeSha256'],
    'artifacts':r['artifacts'],'readbackScriptSha256':sha(__file__),'checksSha256':sha(Path(__file__).with_name('receipt_checks.py'))})
args.receipt.write_text(json.dumps(verified,indent=2)+'\n')
print(json.dumps(verified,indent=2))
