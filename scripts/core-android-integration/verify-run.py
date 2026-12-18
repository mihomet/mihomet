#!/usr/bin/env python3
"""Read-only verification of a source-bound owned Android integration phase."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import zipfile

NEW = '60a55a595be03e87b13d78a4be52c0d83fae779d61ced8ebd09e20503825131d'
OLD = '16034559c83daa187d3452c3ab03ff7f705a092b449ad529b160c3069e29a600'

def digest(path):
    with path.open('rb') as source:
        return hashlib.file_digest(source, 'sha256').hexdigest()

def verify_body(run, admission, census, tunnel, logs, helper_uid):
    lane = run['lane']
    expected = NEW if lane == 'new' else OLD
    assert run['passed'] and run['normalTeardown'] and run['emulatorReaped']
    assert run['emulatorExitCode'] == run['shutdownCommandExitCode'] == 0
    assert run['memoryGate']['passed'] and run['memoryGate']['samples'] > 0
    assert run['memoryGate']['maxRssKiB'] <= 3*1024*1024 and run['memoryGate']['maxPssKiB'] <= 3*1024*1024
    assert run['guestMemTotalKiB'] <= 1024*1024 and run['lowRamQualification']
    assert int(run['cgroup']['memoryMax']) == 3*1024**3 and int(run['cgroup']['swapMax']) == 0
    # memory.max permits temporary overage during charge/reclaim. Preserve its exact
    # peak; qualification requires the configured cap, no OOM, and sampled RSS/PSS.
    assert int(run['cgroup']['memoryPeak']) > 0
    events = dict(line.split() for line in run['cgroup']['memoryEvents'].splitlines())
    assert int(events['oom']) == int(events['oom_kill']) == 0
    assert run['serial'].startswith('emulator-') and run['ownedPid'] > 0 and int(run['ownedStartTicks']) > 0
    assert admission['result'] == census['result'] == tunnel['result'] == 'PASS'
    assert admission['api'] == census['api'] == tunnel['api'] == run['api']
    assert admission['lane'] == lane and admission['nativeSha256'] == expected
    assert '/data/app/' in admission['nativePath'] and '/lib/' in admission['nativePath']
    assert admission['uid'] == census['uid'] == tunnel['appUid'] >= 10000
    assert admission['uid'] != helper_uid >= 10000
    assert admission['selinux'].startswith('u:r:untrusted_app')
    assert admission['temporaryProbe'] == 'PASS'
    assert admission['invalidRequirements'] == ['CORE_REQUIREMENTS_INVALID'] * 4
    assert census['imageFdsBefore'] == census['imageFdsAfter'] == 0
    assert census['fdsDuring'] > 0 and census['cancelledOwnedChild'] > 0 and census['childrenAfter'] == []
    if lane == 'new':
        assert admission['ownedPath'].startswith('/proc/') and '/fd/' in admission['ownedPath']
        assert 'mihomet.least-load.scoped-subjects' in admission['capabilities']
        assert tunnel['members'] == ['shared/observed a0']
        assert {'shared/manual', 'observer-only/n0'} <= set(tunnel['main'])
        assert 'shared/observed a0' not in tunnel['main']
        assert tunnel['secondScope']['members'] == ['Renamed leaf']
        assert tunnel['modeRefusalPreserved'] and tunnel['profileSwitchPreserved']
        assert tunnel['postOverrideRefusal']['code'] == 'CORE_REQUIREMENTS_INVALID'
        assert tunnel['postOverrideRefusal']['lastGoodPresent'] and not tunnel['postOverrideRefusal']['connected']
        assert tunnel['tunFdsBefore'] == tunnel['tunFdsAfterStop'] == tunnel['tunFdsAfterRefusal'] == 0
        assert tunnel['tunFdsActive'] > 0
        assert tunnel['watchdog']['oldReaped'] and int(tunnel['watchdog']['newPid']) != tunnel['watchdog']['oldPid']
        assert tunnel['stopInBackoff']['noReplacement'] and tunnel['stopInBackoff']['tunFdsAfter'] == 0
        relays = {label: tunnel[label+'Relay'] for label in ['selected', 'fallback', 'manual']}
        positive = {f'{label}-{protocol}': (protocol, label) for label in ['selected', 'fallback'] for protocol in ['tcp', 'udp']}
        positive.update({'watchdog-tcp': ('tcp', 'selected'), 'after-mode-refusal': ('tcp', 'selected'),
                         'after-profile-switch': ('tcp', 'selected'), 'before-backoff-stop': ('tcp', 'selected')})
        negatives = [f'{prefix}-{protocol}' for prefix in ['before', 'stopped', 'refused', 'backoff-stopped'] for protocol in ['tcp', 'udp']]
        for protocol in ['TCP', 'UDP']:
            for tag in ['shared/observed a0', 'outside/fallback']:
                assert re.search(r'\['+protocol+r'\].*203\.0\.113\.42:19808.*using PROXY\['+re.escape(tag)+r'\]', logs['core-before-watchdog.log'])
        assert all(record['request'] == 'GET /observe HTTP/1.1' for record in relays['manual'])
    else:
        assert admission['featureRefusalCode'] == 'CORE_DISCOVERY_FAILED'
        assert admission['unsupportedCliFlag'] and admission['unsupportedCliExitCode'] != 0
        assert tunnel['featureRefusal'] == 'CORE_DISCOVERY_FAILED' and tunnel['lastGoodPresent']
        assert tunnel['stopInBackoff'] and tunnel['tunFdsAfterStop'] == 0
        relays = {'legacy': tunnel['legacyRelay']}
        positive = {'legacy-selected-tcp': ('tcp', 'legacy'), 'legacy-selected-udp': ('udp', 'legacy'), 'legacy-restored': ('tcp', 'legacy')}
        negatives = [f'legacy-{prefix}-{protocol}' for prefix in ['before', 'refused', 'stopped'] for protocol in ['tcp', 'udp']]
    for request_id, (protocol, label) in positive.items():
        response = tunnel[request_id]
        assert response['uid'] == helper_uid and response['status'] == 200 and response['error'] == ''
        assert response['body'] == f'core-{protocol}-{label}'
        expected_request = f'GET /{request_id} HTTP/1.1' if protocol == 'tcp' else f'core-udp-{request_id}'
        assert any(item['request'] == expected_request and item['protocol'] == protocol and item['destination'] == '203.0.113.42' and item['port'] == 19808 for item in relays[label])
        assert all(not any(item['request'] == expected_request for item in records) for other, records in relays.items() if other != label)
    for request_id in negatives:
        response = tunnel[request_id]
        assert response['uid'] == helper_uid and response['status'] == -1 and response['body'] == '' and response['error']
        assert all(request_id not in item['request'] for records in relays.values() for item in records)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('phase', type=Path)
    parser.add_argument('--receipt', type=Path, required=True)
    args = parser.parse_args()
    phase = args.phase.resolve()
    result = json.loads((phase/'result.json').read_text())
    assert result['exitCode'] == 0 and result['sourceUnchanged']
    assert digest(phase/'source-before.json') == result['sourceBeforeSha256'] == result['sourceAfterSha256']
    assert digest(phase/'source-after.json') == result['sourceAfterSha256']
    assert digest(phase/'phase.log') == result['logSha256']
    argv = result['command']
    run_dir = Path(argv[argv.index('--output')+1]).resolve()
    run = json.loads((run_dir/'receipt.json').read_text())
    inventory = json.loads((phase/'source-before.json').read_text())
    runner = next(item for item in inventory if item['path'] == 'scripts/core-android-integration/run-owned-avd.py')
    assert digest(run_dir/'runner-source.py') == runner['sha256']
    for artifact in result['artifacts']:
        assert digest(Path(artifact['saved'])) == artifact['sha256']
    apk = Path(result['artifacts'][0]['saved'])
    with zipfile.ZipFile(apk) as source:
        assert len(source.namelist()) == len(set(source.namelist()))
        assert hashlib.sha256(source.read('lib/x86_64/libmihomo.so')).hexdigest() == (NEW if run['lane'] == 'new' else OLD)
    for entry in run['instrumentation']:
        text = (run_dir/(entry['class']+'.log')).read_text()
        assert entry['passed'] and entry['exitCode'] == 0
        assert re.findall(r'(?m)^OK \(([1-9][0-9]*) tests?\)\s*$', text) == [str(entry['expectedTests'])]
        assert all(bad not in text for bad in ['FAILURES!!!', 'INSTRUMENTATION_FAILED', 'INSTRUMENTATION_STATUS_CODE: -3'])
    directory = run_dir/'app-files/core-android-integration'
    lane = run['lane']
    admission = json.loads((directory/f'admission-{lane}.json').read_text())
    census = json.loads((directory/f'probe-census-{lane}.json').read_text())
    tunnel = json.loads((directory/('tunnel.json' if lane == 'new' else 'legacy-tunnel.json')).read_text())
    logs = {p.name: p.read_text() for p in directory.glob('core-*.log')}
    helper_uid = int(re.search(r'package:org\.mihomet\.coreintegration\.probe uid:(\d+)', (run_dir/'package-uids.txt').read_text()).group(1))
    verify_body(run, admission, census, tunnel, logs, helper_uid)
    startup_class = 'CoreAndroidTunnelInstrumentedTest#stopWhileWaitingForExecutableAdmissionDoesNotResurrect'
    if any(item['class'] == startup_class for item in run['instrumentation']):
        startup = json.loads((directory/'startup-cancellation.json').read_text())
        assert startup['result'] == 'PASS' and startup['pendingOwnershipCancelled']
        assert not startup['connected'] and startup['foregroundServiceGone']
        assert startup['tunFdsAfter'] == startup['imageFdsAfter'] == 0 and startup['childrenAfter'] == []
        for protocol in ['tcp', 'udp']:
            response = startup['startup-cancelled-'+protocol]
            assert response['uid'] == helper_uid and response['status'] == -1
            assert response['body'] == '' and response['error']
    controls = []
    for label in ['wrong-core', 'wrong-uid', 'nonzero-teardown', 'successful-negative']:
        copies = json.loads(json.dumps([run, admission, census, tunnel]))
        r, a, c, t = copies
        if label == 'wrong-core': a['nativeSha256'] = '0'*64
        elif label == 'wrong-uid': a['uid'] = 2000
        elif label == 'nonzero-teardown': r['emulatorExitCode'] = 42
        else: t['before-tcp' if lane == 'new' else 'legacy-before-tcp']['status'] = 200
        try: verify_body(r, a, c, t, logs, helper_uid)
        except AssertionError: controls.append(label)
        else: raise AssertionError('False-positive control accepted: '+label)
    files = [p for p in run_dir.rglob('*') if p.is_file() and 'avds' not in p.parts]
    args.receipt.parent.mkdir(parents=True, exist_ok=True)
    args.receipt.write_text(json.dumps({'result': 'PASS', 'verifierSha256': digest(Path(__file__)), 'phase': str(phase), 'lane': lane, 'api': run['api'],
        'scope': 'Owned rootless x86_64 Android app/core/TUN controlled separate-UID integration; no ARM/root/TProxy/protect-hook claim',
        'rejectedNegativeControls': controls, 'files': [{'path': str(p), 'sha256': digest(p), 'bytes': p.stat().st_size} for p in sorted(files)]}, indent=2)+'\n')
    print(f'PASS API{run["api"]} {lane}; raw results, source, APK/core identity, traffic, lifecycle and negative controls verified')

if __name__ == '__main__': main()
